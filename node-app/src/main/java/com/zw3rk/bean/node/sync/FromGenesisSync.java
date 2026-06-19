/*
 * Copyright 2026 zw3rk pte. ltd.
 * Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.zw3rk.bean.node.sync;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.chainsync.EraHeaderPoint;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Trustless from-genesis sync over N2N (M8-net) with <b>parallel multi-connection BlockFetch</b>. A
 * single ChainSync connection streams the chain's headers in order (the canonical sequence of
 * points); those points are batched into fixed-size <b>units</b> and fetched concurrently across N
 * BlockFetch connections (to one or several peers). Since single-peer BlockFetch is
 * request/response (one range in flight, RTT-bound), N connections give ~N× the download — the
 * chain is linear so blocks must be <em>applied</em> in order, but they can be <em>fetched</em> out
 * of order and reordered before the store.
 *
 * <pre>
 *   header  (1 conn) ── ordered points ──▶ unitQueue ──▶ fetch workers (N conns, parallel)
 *                                                              │ (seq, blocks)
 *                                                              ▼
 *                                              reorder buffer ──▶ store (apply in seq order)
 * </pre>
 *
 * Backpressure: a permit semaphore bounds the units in flight (memory). KeepAlive probes keep every
 * connection live. Consensus (header) enforcement is layered separately (the staking-ledger long
 * pole); this is the ledger + structural-continuity sync that produces the download + validated
 * store.
 */
public final class FromGenesisSync {

  /** A peer to connect to. */
  public record Peer(String host, int port) {}

  /** A unit of work: a contiguous run of points (a BlockFetch range), with its chain-order seq. */
  private record Unit(long seq, List<Point> points) {}

  private static final int CHAINSYNC_PIPELINE = 500; // peer resets above ~1000; 500 is safe
  private static final long KEEP_ALIVE_INTERVAL_MILLIS = 20_000;

  private final List<Peer> peers;
  private final long networkMagic;
  private final long byronSlotsPerEpoch;
  private final ChainStore store;
  private final int unitSize;
  private final int fetchConnections;

  public FromGenesisSync(
      List<Peer> peers,
      long networkMagic,
      long byronSlotsPerEpoch,
      ChainStore store,
      int unitSize,
      int fetchConnections) {
    if (peers.isEmpty()) {
      throw new IllegalArgumentException("need at least one peer");
    }
    this.peers = List.copyOf(peers);
    this.networkMagic = networkMagic;
    this.byronSlotsPerEpoch = byronSlotsPerEpoch;
    this.store = store;
    this.unitSize = unitSize;
    this.fetchConnections = fetchConnections;
  }

  /** What one sync run accomplished. */
  public record Result(long blocksStored, long chainLinkViolations, long witnessViolations) {}

  public Result run(long maxBlocks) {
    List<Mux> muxes = new ArrayList<>();
    List<Thread> threads = new ArrayList<>();
    AtomicReference<Throwable> failure = new AtomicReference<>();
    AtomicBoolean stop = new AtomicBoolean(false);
    // Reorder buffer + completion coordination, all guarded by `lock`.
    Object lock = new Object();
    Map<Long, List<byte[]>> ready = new HashMap<>();
    long[] totalUnits = {-1}; // set by the header stage when it knows the final unit count
    BlockingQueue<Unit> unitQueue = new ArrayBlockingQueue<>(2 * fetchConnections + 2);
    Semaphore inFlight = new Semaphore(3 * fetchConnections + 2); // bounds produced-but-unconsumed
    try {
      // Header connection — the first pool peer that connects AND accepts our intersection. On a
      // RESUME we intersect at the stored tip so the stream yields only the new blocks; on a fresh
      // store, at origin. Re-streaming from origin onto a non-empty store re-fetches the whole
      // chain
      // and re-appends what is already stored (M8-net #28). (Discovered peers are a mixed bag —
      // many
      // are firewalled or won't serve, so we try each until one accepts.)
      List<Point> intersect = resumeIntersect(store.resumePoint());
      ChainSyncClient cs = null;
      int headerIdx = -1;
      for (int i = 0; i < peers.size() && cs == null; i++) {
        Mux m = openOrNull(peers.get(i), 15_000);
        if (m == null) {
          continue;
        }
        ChainSyncClient c = new ChainSyncClient(m.channel(MiniProtocolId.CHAIN_SYNC));
        if (c.findIntersect(intersect) instanceof ChainSyncMessage.IntersectFound) {
          muxes.add(m);
          threads.add(keepAlive(new KeepAliveClient(m.channel(MiniProtocolId.KEEP_ALIVE)), stop));
          cs = c;
          headerIdx = i;
        } else {
          m.close();
        }
      }
      if (cs == null) {
        throw new ProtocolException("no peer accepted the resume/origin intersection " + intersect);
      }
      final ChainSyncClient header = cs;
      cs.requestNext(); // consume the cursor's initial RollBackward (to the intersect point)

      // Header stage: collect ordered point-units, bounded by the in-flight semaphore.
      threads.add(
          Thread.ofVirtual()
              .name("sync-header")
              .start(
                  () -> {
                    long seq = 0;
                    try {
                      while (seq * unitSize < maxBlocks && !stop.get()) {
                        inFlight.acquire();
                        long room = maxBlocks - seq * (long) unitSize;
                        List<Point> pts = collectUnit(header, (int) Math.min(unitSize, room));
                        if (pts.isEmpty()) {
                          inFlight.release();
                          break; // tip
                        }
                        Unit unit = new Unit(seq++, pts);
                        while (!stop.get() && !unitQueue.offer(unit, 200, TimeUnit.MILLISECONDS)) {
                          // retry — stop-aware so a full queue can't wedge shutdown
                        }
                        if (pts.size() < unitSize) {
                          break; // tip reached mid-unit
                        }
                      }
                    } catch (InterruptedException e) {
                      Thread.currentThread().interrupt();
                    } catch (Throwable t) {
                      fail(failure, stop, t);
                    } finally {
                      synchronized (lock) {
                        totalUnits[0] = seq;
                        lock.notifyAll();
                      }
                    }
                  }));

      // Fetch workers: drain the peer pool (skipping the header peer + any that won't connect),
      // each established connection a parallel fetcher. A short timeout fails dead peers fast.
      AtomicInteger activeFetchers = new AtomicInteger(0);
      int established = 0;
      for (int i = 0; i < peers.size() && established < fetchConnections; i++) {
        if (i == headerIdx) {
          continue; // the backbones cap connections per IP — don't double up on the header peer
        }
        Mux fetchMux = openOrNull(peers.get(i), 5_000);
        if (fetchMux == null) {
          continue;
        }
        muxes.add(fetchMux);
        BlockFetchClient bf = new BlockFetchClient(fetchMux.channel(MiniProtocolId.BLOCK_FETCH));
        threads.add(
            keepAlive(new KeepAliveClient(fetchMux.channel(MiniProtocolId.KEEP_ALIVE)), stop));
        activeFetchers.incrementAndGet();
        threads.add(
            Thread.ofVirtual()
                .name("sync-fetch-" + established)
                .start(
                    () ->
                        fetchWorker(
                            bf,
                            unitQueue,
                            ready,
                            lock,
                            totalUnits,
                            failure,
                            stop,
                            activeFetchers)));
        established++;
      }
      if (established == 0) {
        throw new ProtocolException("no fetch peer connected (pool of " + peers.size() + ")");
      }
      System.out.println("[from-genesis] fetch connections established: " + established);

      // Store stage (this thread): apply units strictly in chain order.
      long nextSeq = 0;
      try {
        while (true) {
          List<byte[]> batch;
          synchronized (lock) {
            while (!ready.containsKey(nextSeq)
                && failure.get() == null
                && !(totalUnits[0] >= 0 && nextSeq >= totalUnits[0])) {
              lock.wait(1000);
            }
            if (failure.get() != null) {
              break;
            }
            if (!ready.containsKey(nextSeq)) {
              break; // header done and no unit at nextSeq → all consumed
            }
            batch = ready.remove(nextSeq);
          }
          store.applyAndStore(batch);
          inFlight.release();
          nextSeq++;
        }
      } catch (Throwable t) {
        fail(failure, stop, t);
      }

      stop.set(true);
      synchronized (lock) {
        lock.notifyAll();
      }
      inFlight.release(fetchConnections + 2); // unblock the header if it parked on acquire
      for (Thread t : threads) {
        t.interrupt();
      }
      for (Thread t : threads) {
        join(t);
      }
      Throwable t = failure.get();
      if (t != null) {
        throw new ProtocolException("from-genesis sync failed: " + t, t);
      }
      return new Result(
          store.storedBlocks(), store.chainLinkViolations(), store.replay().witnessViolations());
    } finally {
      for (Mux m : muxes) {
        try {
          m.close();
        } catch (RuntimeException ignored) {
          // closing on the way out
        }
      }
    }
  }

  /**
   * One fetch worker: pull units, BlockFetch each as a range, unwrap, deposit into the reorder map.
   * On a connection failure it <b>re-queues its in-progress unit and retires</b> — the sync carries
   * on across the surviving workers (the public relays reset under load, so a single drop must not
   * abort a multi-hour sync). The run fails only if the <em>last</em> fetcher dies.
   */
  private void fetchWorker(
      BlockFetchClient bf,
      BlockingQueue<Unit> unitQueue,
      Map<Long, List<byte[]>> ready,
      Object lock,
      long[] totalUnits,
      AtomicReference<Throwable> failure,
      AtomicBoolean stop,
      AtomicInteger activeFetchers) {
    Unit current = null;
    try {
      while (!stop.get()) {
        current = unitQueue.poll(200, TimeUnit.MILLISECONDS);
        if (current == null) {
          synchronized (lock) {
            if (totalUnits[0] >= 0 && unitQueue.isEmpty()) {
              activeFetchers.decrementAndGet(); // clean exit: all units taken
              return;
            }
          }
          continue;
        }
        List<byte[]> raw =
            bf.fetchRange(
                current.points().get(0),
                current.points().get(current.points().size() - 1),
                current.points().size());
        List<byte[]> bare = new ArrayList<>(raw.size());
        for (byte[] b : raw) {
          bare.add(unwrap(b));
        }
        synchronized (lock) {
          ready.put(current.seq(), bare);
          lock.notifyAll();
        }
        current = null;
      }
      activeFetchers.decrementAndGet();
    } catch (InterruptedException e) {
      activeFetchers.decrementAndGet();
      Thread.currentThread().interrupt();
    } catch (Throwable t) {
      // Connection died: hand the in-progress unit back for another worker, then retire.
      if (current != null) {
        try {
          unitQueue.put(current);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
      if (activeFetchers.decrementAndGet() == 0) {
        fail(failure, stop, t); // last fetcher gone — the sync cannot proceed
        synchronized (lock) {
          lock.notifyAll();
        }
      } else {
        System.err.println(
            "[fetch] worker retired (" + t + "); " + activeFetchers.get() + " fetcher(s) left");
      }
    }
  }

  /** Collect up to {@code n} ordered points via pipelined ChainSync rounds (≤ the pipeline cap). */
  private List<Point> collectUnit(ChainSyncClient cs, int n) {
    List<Point> pts = new ArrayList<>(n);
    while (pts.size() < n) {
      List<Point> round = nextWindow(cs, Math.min(CHAINSYNC_PIPELINE, n - pts.size()));
      if (round.isEmpty()) {
        break; // tip
      }
      pts.addAll(round);
      if (round.size() < Math.min(CHAINSYNC_PIPELINE, n - (pts.size() - round.size()))) {
        break; // tip mid-round
      }
    }
    return pts;
  }

  /**
   * Pipeline {@code w} {@code MsgRequestNext} and collect that many RollForward points, draining
   * the rest at the peer's tip (the first non-RollForward reply).
   */
  private List<Point> nextWindow(ChainSyncClient cs, int w) {
    for (int i = 0; i < w; i++) {
      cs.sendRequestNext();
    }
    List<Point> points = new ArrayList<>(w);
    int outstanding = w;
    for (int i = 0; i < w; i++) {
      ChainSyncMessage m = cs.receiveNext();
      outstanding--;
      if (m instanceof ChainSyncMessage.RollForward rf) {
        EraHeaderPoint p = EraHeaderPoint.fromNs8Header(rf.header(), byronSlotsPerEpoch);
        points.add(new Point(p.slot(), p.headerHash()));
      } else {
        break;
      }
    }
    for (int i = 0; i < outstanding; i++) {
      cs.receiveNext();
    }
    return points;
  }

  private Mux connect(Peer peer, int timeoutMs) {
    Mux mux = Mux.connectTcp(peer.host(), peer.port(), timeoutMs);
    HandshakeResult hs =
        HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), networkMagic);
    if (!(hs instanceof HandshakeResult.Accepted)) {
      mux.close();
      throw new ProtocolException("handshake refused by " + peer + ": " + hs);
    }
    return mux;
  }

  /**
   * Connect+handshake, or {@code null} (logged) if the peer can't be reached — for pool draining.
   */
  private Mux openOrNull(Peer peer, int timeoutMs) {
    try {
      return connect(peer, timeoutMs);
    } catch (RuntimeException e) {
      System.err.println("[peer] " + peer + " skipped: " + e.getMessage());
      return null;
    }
  }

  /**
   * The ChainSync intersect points to (re)start the header stream from: the stored tip when
   * resuming (so the stream yields only new blocks), else {@link Point#ORIGIN} for a fresh store.
   * Package-private and pure for unit testing (M8-net #28).
   */
  static List<Point> resumeIntersect(Optional<Point> resumePoint) {
    return resumePoint.map(p -> List.<Point>of(p)).orElse(List.of(Point.ORIGIN));
  }

  private static void fail(AtomicReference<Throwable> failure, AtomicBoolean stop, Throwable t) {
    failure.compareAndSet(null, t);
    stop.set(true);
  }

  private static void join(Thread t) {
    try {
      t.join();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /** A KeepAlive prober pinging every 20 s until {@code stop} — keeps a connection live. */
  private static Thread keepAlive(KeepAliveClient ka, AtomicBoolean stop) {
    return Thread.ofVirtual()
        .name("sync-keepalive")
        .start(
            () -> {
              int cookie = 0;
              while (!stop.get()) {
                try {
                  Thread.sleep(KEEP_ALIVE_INTERVAL_MILLIS);
                  if (stop.get()) {
                    return;
                  }
                  ka.probe(cookie++ & 0xffff);
                } catch (InterruptedException e) {
                  return;
                } catch (RuntimeException e) {
                  return; // connection going away — the main stages report the real cause
                }
              }
            });
  }

  /** BlockFetch delivers blocks as {@code #6.24(bstr .cbor block)}; unwrap to the bare block. */
  static byte[] unwrap(byte[] block) {
    CborReader r = new CborReader(MemorySegment.ofArray(block));
    return r.peekMajorType() == 6 ? r.readCborInCbor().toArray(ValueLayout.JAVA_BYTE) : block;
  }
}
