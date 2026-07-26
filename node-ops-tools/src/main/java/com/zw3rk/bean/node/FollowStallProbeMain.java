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
package com.zw3rk.bean.node;

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.node.n2n.ChainSyncPipeline;
import com.zw3rk.bean.node.n2n.N2nFollowSession;
import com.zw3rk.bean.node.n2n.N2nFollowSessionFactory;
import com.zw3rk.bean.node.n2n.N2nFollowSessions;
import com.zw3rk.bean.node.n2n.PipelinedFollow;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Cause-B follow-stall reproduction probe (fix/follow-stall-stale-forge RCA). The live producers'
 * multi-peer follow freezes for 1–6.5 min: EVERY peer thread parks in {@code MuxChannel.receive}
 * via {@link PipelinedFollow#receive} while the peers' ChainSync servers go silent — although
 * keepalives keep flowing on the same muxes and the network chain keeps advancing (thread-dump +
 * mux-termination evidence, 2026-07-17). To pin whether the wedge is a client-side pipelined-window
 * desync (requests believed in flight that the server does not owe) or a genuine server-side
 * silence, this probe drives the exact production {@link ChainSyncPipeline} window and {@link
 * PipelinedFollow#receive} consume semantics over the neutral pure-initiator transport from {@link
 * N2nFollowSessions#initiatorOnly}. Unlike the retained active duplex transport, the neutral
 * session advertises initiator-only and no peer sharing. It logs EVERY protocol event with the
 * window state, so a reproduced freeze yields the message-level truth the node's logs lack.
 *
 * <p>Diagnostic-only: no chain state, no validation, no adoption — the per-peer mirror of the
 * candidate-fragment tip (what the active consume loop feeds {@link PipelinedFollow#receive} as
 * {@code received}) is a hash/blockNo deque. Mirrors the consume loop's reconnect behaviour (fresh
 * session + fresh pipeline + empty fragment).
 *
 * <p>Run: {@code nix develop -c gradle :node-ops-tools:followStallProbe -PprobeArgs="--magic 2 --minutes
 * 9 --out /tmp/probe.log --peers host:port,host:port,..."}
 */
public final class FollowStallProbeMain {

  private FollowStallProbeMain() {}

  /**
   * Per-RollForward processing delay, mimicking the producer's flush latency (selection monitor +
   * body fetch + ledger apply between receiving a header and issuing the next RequestNext). The
   * probe-vs-producer discriminator: the bare probe (0 ms) never wedges; if injecting the
   * producer's realistic latency reproduces the freeze, the wedge needs slow at-tip processing.
   */
  private static long handleDelayMillis;

  /** Global wall-clock of the last RollForward any peer delivered (stall detector input). */
  private static final AtomicLong lastGlobalRollForwardMillis =
      new AtomicLong(System.currentTimeMillis());

  /** Global best block number seen (progress heartbeat). */
  private static final AtomicLong bestBlockNo = new AtomicLong(Long.MIN_VALUE);

  /** Per-peer one-line state for the stall dump. */
  private record PeerView(
      long inFlight, long received, long peerTip, String lastEvent, long lastEventMillis) {}

  private static final Map<String, PeerView> views = new ConcurrentHashMap<>();

  /**
   * Warm-start anchor (slot:hashhex) persisted at exit so a follow-up run can intersect BEHIND the
   * live edge: the initial depth-16 window fill is then answered instantly by catch-up RollForwards
   * instead of draining one-per-block for ~6 minutes, so each bounded run spends its whole window
   * in the steady state where the live wedge strikes. Set from the newest delivered header.
   */
  private static volatile String newestPoint;

  public static void main(String[] args) throws Exception {
    long magic = 2; // preview
    long minutes = 9;
    Path out = Path.of("follow-stall-probe.log");
    Path anchorFile = null;
    List<String> peers = new ArrayList<>();
    for (int i = 0; i < args.length; i++) {
      switch (args[i]) {
        case "--magic" -> magic = Long.parseLong(args[++i]);
        case "--minutes" -> minutes = Long.parseLong(args[++i]);
        case "--out" -> out = Path.of(args[++i]);
        case "--anchor-file" -> anchorFile = Path.of(args[++i]);
        case "--handle-delay-ms" -> handleDelayMillis = Long.parseLong(args[++i]);
        case "--peers" -> peers.addAll(Arrays.asList(args[++i].split(",")));
        default -> throw new IllegalArgumentException("unknown arg " + args[i]);
      }
    }
    if (peers.isEmpty()) {
      throw new IllegalArgumentException("--peers required");
    }
    Point warmAnchor = null;
    if (anchorFile != null && Files.exists(anchorFile)) {
      String[] sh = Files.readString(anchorFile).trim().split(":");
      warmAnchor = Point.at(Long.parseLong(sh[0]), java.util.HexFormat.of().parseHex(sh[1]));
    }
    final Point warm = warmAnchor;
    long deadline = System.currentTimeMillis() + minutes * 60_000;
    try (PrintWriter log =
        new PrintWriter(Files.newBufferedWriter(out), false)) { // manual flush per line batch
      N2nFollowSessionFactory factory = N2nFollowSessions.initiatorOnly(magic);
      List<Thread> threads = new ArrayList<>();
      for (String peer : peers) {
        threads.add(
            Thread.ofVirtual()
                .name("probe-" + peer)
                .start(() -> runPeer(factory, peer, log, deadline, warm)));
      }
      // Stall detector + heartbeat on the main thread.
      long lastHeartbeat = 0;
      boolean stallAnnounced = false;
      while (System.currentTimeMillis() < deadline) {
        Thread.sleep(2_000);
        long now = System.currentTimeMillis();
        long quiet = now - lastGlobalRollForwardMillis.get();
        if (now - lastHeartbeat >= 30_000) {
          lastHeartbeat = now;
          logLine(
              log,
              "HEARTBEAT best=" + bestBlockNo.get() + " quietMs=" + quiet + " peers=" + views.size());
        }
        if (quiet > 120_000 && !stallAnnounced) {
          stallAnnounced = true;
          dumpAll(log, "PROBE-STALL quietMs=" + quiet);
        } else if (quiet <= 60_000) {
          if (stallAnnounced) {
            dumpAll(log, "PROBE-RECOVERED");
          }
          stallAnnounced = false;
        }
      }
      dumpAll(log, "PROBE-EXIT");
      // Threads are virtual + blocked in uninterruptible reads; the JVM exit reaps them.
      log.flush();
    }
    if (anchorFile != null && newestPoint != null) {
      Files.writeString(anchorFile, newestPoint);
    }
    System.exit(0);
  }

  private static synchronized void logLine(PrintWriter log, String line) {
    log.println(System.currentTimeMillis() + " " + line);
    log.flush();
  }

  private static void dumpAll(PrintWriter log, String banner) {
    logLine(log, banner);
    long now = System.currentTimeMillis();
    views.forEach(
        (peer, v) ->
            logLine(
                log,
                "  STATE "
                    + peer
                    + " inFlight="
                    + v.inFlight()
                    + " received="
                    + v.received()
                    + " peerTip="
                    + v.peerTip()
                    + " last="
                    + v.lastEvent()
                    + "@-"
                    + (now - v.lastEventMillis())
                    + "ms"));
  }

  /** The production consume loop, minus validation/selection: connect → intersect → pipeline. */
  private static void runPeer(
      N2nFollowSessionFactory factory,
      String peer,
      PrintWriter log,
      long deadline,
      Point warmAnchor) {
    boolean warmTried = false;
    while (System.currentTimeMillis() < deadline) {
      try (N2nFollowSession session = factory.connect(peer)) {
        logLine(log, peer + " CONNECT");
        // Warm anchor first (a recent point persisted by the previous run): intersecting BEHIND
        // the live edge lets the depth-16 fill drain instantly via catch-up, so the whole bounded
        // run observes the steady state. Falls back to live-edge tip anchoring.
        if (warmAnchor != null && !warmTried) {
          warmTried = true;
          ChainSyncMessage warmReply = session.findIntersect(List.of(warmAnchor));
          if (warmReply instanceof ChainSyncMessage.IntersectFound) {
            logLine(log, peer + " ANCHORED-WARM slot=" + warmAnchor.slotNo());
            consume(session, peer, log, deadline);
            sleep(2_000);
            continue;
          }
          logLine(log, peer + " WARM-MISS " + warmReply);
        }
        // Live-edge anchor: learn the peer's tip from the intersect reply's tip field, then
        // intersect AT that tip — the probe's analog of openFragment's checkpoint intersect (the
        // producer's store is already at the live edge, so production intersects there too).
        ChainSyncMessage probeReply = session.findIntersect(List.of(Point.ORIGIN));
        Point tipPoint =
            switch (probeReply) {
              case ChainSyncMessage.IntersectFound f -> f.tip().point();
              case ChainSyncMessage.IntersectNotFound n -> n.tip().point();
              default -> null;
            };
        if (tipPoint == null || tipPoint.isOrigin()) {
          logLine(log, peer + " NO-TIP " + probeReply);
          sleep(5_000);
          continue;
        }
        ChainSyncMessage anchored = session.findIntersect(List.of(tipPoint));
        if (!(anchored instanceof ChainSyncMessage.IntersectFound)) {
          logLine(log, peer + " ANCHOR-MISS " + anchored);
          sleep(5_000);
          continue;
        }
        logLine(log, peer + " ANCHORED slot=" + tipPoint.slotNo());
        consume(session, peer, log, deadline);
      } catch (RuntimeException e) {
        logLine(log, peer + " DISCONNECT " + e);
      }
      sleep(2_000); // production reconnectBackoffMillis ballpark
    }
  }

  /** Mirror of serveWhileConnected's hot consume loop (pipeline depth 16, fragment tip mirror). */
  private static void consume(
      N2nFollowSession session, String peer, PrintWriter log, long deadline) {
    ChainSyncPipeline pipe = new ChainSyncPipeline(16);
    // Fragment-tip mirror: (headerHash, blockNo) of every delivered header, bounded like the
    // fragment window. received = last entry's blockNo, MIN_VALUE while empty — the exact value
    // serveWhileConnected computes from state.fragment.tip().
    Deque<Object[]> mirror = new ArrayDeque<>();
    boolean cursorPositioned = false;
    while (System.currentTimeMillis() < deadline) {
      long received = mirror.isEmpty() ? Long.MIN_VALUE : (long) mirror.peekLast()[1];
      long beforeInFlight = pipe.inFlight();
      ChainSyncMessage reply = PipelinedFollow.receive(session, pipe, received);
      long sent = Math.max(0, pipe.inFlight() - beforeInFlight + (isFinal(reply) ? 1 : 0));
      long now = System.currentTimeMillis();
      String detail;
      switch (reply) {
        case ChainSyncMessage.RollForward rf -> {
          BlockHeader h = BlockHeader.decode(rf.header());
          detail =
              "RF blk=" + h.blockNo() + " slot=" + h.slot() + " tipBlk=" + rf.tip().blockNo();
          if (h.isParsed()) {
            mirror.addLast(new Object[] {h.headerHash(), h.blockNo()});
            while (mirror.size() > 4096) {
              mirror.removeFirst();
            }
            if (h.blockNo() > bestBlockNo.get()) {
              newestPoint = h.slot() + ":" + java.util.HexFormat.of().formatHex(h.headerHash());
            }
          }
          lastGlobalRollForwardMillis.set(now);
          bestBlockNo.accumulateAndGet(h.blockNo(), Math::max);
          if (handleDelayMillis > 0) {
            sleep(handleDelayMillis); // mimic the producer's flush (select+fetch+apply) latency
          }
        }
        case ChainSyncMessage.RollBackward rb -> {
          detail = "RB slot=" + rb.point().slotNo() + " tipBlk=" + rb.tip().blockNo();
          if (cursorPositioned && !rb.point().isOrigin()) {
            boolean found = false;
            for (Object[] e : mirror) {
              if (Arrays.equals((byte[]) e[0], rb.point().hash())) {
                found = true;
                break;
              }
            }
            if (!found) {
              // below the mirror window — production re-intersects on reconnect
              logLine(log, peer + " RB-BELOW-ANCHOR");
              return;
            }
            while (!mirror.isEmpty()
                && !Arrays.equals((byte[]) mirror.peekLast()[0], rb.point().hash())) {
              mirror.removeLast();
            }
          }
        }
        case ChainSyncMessage.AwaitReply ignored -> detail = "AWAIT";
        case ChainSyncMessage.Done ignored -> {
          logLine(log, peer + " DONE");
          return;
        }
        default -> detail = String.valueOf(reply);
      }
      cursorPositioned = true;
      logLine(
          log,
          peer
              + " RECV "
              + detail
              + " sent="
              + sent
              + " inFlight="
              + pipe.inFlight()
              + " received="
              + received
              + " peerTip="
              + pipe.peerTip());
      views.put(
          peer,
          new PeerView(
              pipe.inFlight(),
              mirror.isEmpty() ? Long.MIN_VALUE : (long) mirror.peekLast()[1],
              pipe.peerTip(),
              detail,
              now));
    }
  }

  private static boolean isFinal(ChainSyncMessage m) {
    return !(m instanceof ChainSyncMessage.AwaitReply);
  }

  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
