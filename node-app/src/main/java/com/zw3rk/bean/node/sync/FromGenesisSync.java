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
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Trustless from-genesis sync over N2N (M8-net, stage 3): intersect at <b>origin</b> on a peer,
 * stream the chain forward, and feed every block through the {@link ChainStore} (validate + chain-
 * link + store) — building the settled chain from the network with no Mithril snapshot.
 *
 * <p>Throughput shape: ChainSync is <b>pipelined</b> — a window of {@code MsgRequestNext} is sent
 * ahead and the headers collected in one round-trip — then the whole window is {@link
 * BlockFetchClient#fetchRange fetched as one range} (one request → the batch). The header→{@link
 * Point} per era comes from {@link EraHeaderPoint#fromNs8Header} (Byron + segwit, verified live).
 * BlockFetch delivers blocks {@code #6.24}-wrapped, so each is unwrapped before the store.
 *
 * <p>Consensus (header) enforcement is layered separately (the staking-ledger long pole); this is
 * the ledger + structural-continuity sync that produces the download and the validated store.
 */
public final class FromGenesisSync {

  private final String host;
  private final int port;
  private final long networkMagic;
  private final long byronSlotsPerEpoch;
  private final ChainStore store;
  private final int window;

  public FromGenesisSync(
      String host,
      int port,
      long networkMagic,
      long byronSlotsPerEpoch,
      ChainStore store,
      int window) {
    this.host = host;
    this.port = port;
    this.networkMagic = networkMagic;
    this.byronSlotsPerEpoch = byronSlotsPerEpoch;
    this.store = store;
    this.window = window;
  }

  /** What one sync run accomplished. */
  public record Result(long blocksStored, long chainLinkViolations, long witnessViolations) {}

  /** Sentinels (identity-compared) marking end-of-stream on the inter-stage queues. */
  private static final List<Point> END_POINTS = new ArrayList<>();

  private static final List<byte[]> END_BLOCKS = new ArrayList<>();

  private static final long KEEP_ALIVE_INTERVAL_MILLIS = 20_000;

  /**
   * Sync forward from origin until {@code maxBlocks} blocks are stored or the peer's tip is
   * reached, as a <b>three-stage overlapped pipeline</b> so the ChainSync round-trip, the
   * BlockFetch download, and the (CPU-bound) validate+store run concurrently instead of serially —
   * hiding the network RTT behind the download and the download behind validation:
   *
   * <ol>
   *   <li><b>header</b> — pipeline ChainSync, push windows of points to {@code pointWindows};
   *   <li><b>fetch</b> — BlockFetch each window as a range, unwrap, push to {@code blockBatches};
   *   <li><b>store</b> (this thread) — {@link ChainStore#applyAndStore} each batch in order.
   * </ol>
   *
   * Bounded queues give backpressure; a KeepAlive prober keeps the connection live across long
   * runs. Order is preserved end-to-end (each stage is single-threaded and FIFO).
   */
  public Result run(long maxBlocks) {
    try (Mux mux = Mux.connectTcp(host, port, 15_000)) {
      HandshakeResult hs =
          HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), networkMagic);
      if (!(hs instanceof HandshakeResult.Accepted)) {
        throw new ProtocolException("handshake refused: " + hs);
      }
      ChainSyncClient cs = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
      BlockFetchClient bf = new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH));
      KeepAliveClient ka = new KeepAliveClient(mux.channel(MiniProtocolId.KEEP_ALIVE));

      if (!(cs.findIntersect(List.of(Point.ORIGIN)) instanceof ChainSyncMessage.IntersectFound)) {
        throw new ProtocolException("peer did not accept the origin intersection");
      }
      cs.requestNext(); // the cursor's RollBackward to origin (consume it)

      BlockingQueue<List<Point>> pointWindows = new ArrayBlockingQueue<>(4);
      BlockingQueue<List<byte[]>> blockBatches = new ArrayBlockingQueue<>(4);
      AtomicReference<Throwable> failure = new AtomicReference<>();
      AtomicBoolean stop = new AtomicBoolean(false);

      Thread headerStage =
          Thread.ofVirtual()
              .name("sync-header")
              .start(
                  () -> {
                    try {
                      long produced = 0;
                      while (produced < maxBlocks && !stop.get()) {
                        int w = (int) Math.min(window, maxBlocks - produced);
                        List<Point> pts = nextWindow(cs, w);
                        if (pts.isEmpty()) {
                          break; // reached the peer's tip
                        }
                        pointWindows.put(pts);
                        produced += pts.size();
                      }
                    } catch (Throwable t) {
                      fail(failure, stop, t);
                    } finally {
                      putQuietly(pointWindows, END_POINTS);
                    }
                  });

      Thread fetchStage =
          Thread.ofVirtual()
              .name("sync-fetch")
              .start(
                  () -> {
                    boolean sawEnd = false;
                    try {
                      while (!stop.get()) {
                        List<Point> pts = pointWindows.take();
                        if (pts == END_POINTS) {
                          sawEnd = true;
                          break;
                        }
                        List<byte[]> raw =
                            bf.fetchRange(pts.get(0), pts.get(pts.size() - 1), pts.size());
                        List<byte[]> bare = new ArrayList<>(raw.size());
                        for (byte[] b : raw) {
                          bare.add(unwrap(b));
                        }
                        blockBatches.put(bare);
                      }
                    } catch (Throwable t) {
                      fail(failure, stop, t);
                    } finally {
                      // Only when we did NOT consume END normally (error/stop): drain so the header
                      // stage's pending put unblocks and it can finish (it always puts END last).
                      if (!sawEnd) {
                        drain(pointWindows, END_POINTS);
                      }
                      putQuietly(blockBatches, END_BLOCKS);
                    }
                  });

      Thread keepAlive = startKeepAlive(ka, stop);

      try {
        List<byte[]> batch;
        while ((batch = blockBatches.take()) != END_BLOCKS) {
          store.applyAndStore(batch);
        }
      } catch (Throwable t) {
        fail(failure, stop, t);
        drain(blockBatches, END_BLOCKS); // unblock the fetch stage so it can finish
      }

      stop.set(true);
      headerStage.join();
      fetchStage.join();
      keepAlive.interrupt();
      Throwable t = failure.get();
      if (t != null) {
        throw new ProtocolException("from-genesis sync failed: " + t, t);
      }
      return new Result(
          store.storedBlocks(), store.chainLinkViolations(), store.replay().witnessViolations());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new ProtocolException("from-genesis sync interrupted", e);
    }
  }

  private static void fail(AtomicReference<Throwable> failure, AtomicBoolean stop, Throwable t) {
    failure.compareAndSet(null, t);
    stop.set(true);
  }

  private static <T> void putQuietly(BlockingQueue<T> q, T sentinel) {
    try {
      q.put(sentinel);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /**
   * Drain {@code q} until its end {@code sentinel}, so a producer blocked on {@code put} unblocks.
   */
  private static <T> void drain(BlockingQueue<T> q, T sentinel) {
    try {
      while (q.take() != sentinel) {
        // discard
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /**
   * A KeepAlive prober that pings every 20 s until {@code stop} — keeps a long sync's link alive.
   */
  private static Thread startKeepAlive(KeepAliveClient ka, AtomicBoolean stop) {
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
                  return; // connection going away — let the main stages report the real cause
                }
              }
            });
  }

  /**
   * Pipeline {@code w} {@code MsgRequestNext} and collect that many RollForward points. Stops early
   * (returning fewer) at the first non-RollForward reply — the peer's tip (AwaitReply) or a
   * RollBackward — which a from-genesis run only meets once it has caught up.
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
        break; // tip/rollback — drain the rest so the channel stays in sync
      }
    }
    for (int i = 0; i < outstanding; i++) {
      cs.receiveNext();
    }
    return points;
  }

  /** BlockFetch delivers blocks as {@code #6.24(bstr .cbor block)}; unwrap to the bare block. */
  static byte[] unwrap(byte[] block) {
    CborReader r = new CborReader(MemorySegment.ofArray(block));
    return r.peekMajorType() == 6 ? r.readCborInCbor().toArray(ValueLayout.JAVA_BYTE) : block;
  }
}
