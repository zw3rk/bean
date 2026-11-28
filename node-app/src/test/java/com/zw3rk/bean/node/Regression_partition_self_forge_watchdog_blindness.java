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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for the <b>partition self-forge watchdog blind spot</b> (observed live TWICE on
 * leios/magic-164, 2026-07): the producer is <em>partitioned</em> — peers connected, keepalives
 * flowing, but ZERO network blocks delivered — yet its own solo forges keep advancing the tip. The
 * live signature: {@code ⛓ followed} lines stop entirely, {@code ⚒️ forged} continues, no STALL
 * escalation; the node soloed a doomed fork ~2,400 blocks behind the real network before a manual
 * restart (an earlier ~12 min episode cost 61 orphans).
 *
 * <p><b>The masking mechanism.</b> Every stall watchdog keys on {@code ChainDb.tipVersion()}
 * ({@code MultiPeerFollower.follow} feeds it to both {@code FollowStallWatchdog}s), and {@code
 * ChainDb.addBlockLocked} bumps {@code tipVersion} for EVERY appended block — including the forge
 * loop's own {@code addBlock}. {@code FollowStallWatchdog.stalled} treats ANY tip change as
 * progress ({@code tipVersion != lastTipVersion → lastProgressMillis = now}), so on a dense net
 * (leios f=0.05, bean holding ~30% election share ⇒ a self-forge every ~60–70 s on average, well
 * inside the 150 s window) the quiet/stall window is reset forever while ZERO network blocks flow.
 * The #177 fast peer-ahead path can't fire either: the candidate fragments froze at the
 * partition-time network height and bean's solo fork grows PAST them, so {@code peerAheadByHeight}
 * is false. The #197 density escalation is never even consulted — it runs only after the (never
 * firing) watchdog fires.
 *
 * <p><b>The fix under test:</b> the follow loop tracks the last NETWORK-delivered adoption
 * separately (a {@code selectAndMaybeSwitch} SWITCHED commit — the only path that adopts
 * peer-fetched blocks; self-forged appends never stamp it) and escalates {@code
 * forceReconnectAll()} when the delivery drought is statistically implausible under the configured
 * #197 density — expected network blocks ≈ activeSlotsPerSecond × drought − ourOwnForgesInDrought
 * (the self-calibrating share estimate), judged by the existing {@code quietWindowImplausible} e⁻⁷
 * bar. Density unconfigured (0.0, the default) keeps the watch off, mirroring #197's gating.
 */
final class Regression_partition_self_forge_watchdog_blindness {

  private static final byte[] ISSUER = filled(32, 0xA0);
  static final Tip ANY_TIP = new Tip(Point.ORIGIN, 0);
  private static final List<byte[]> EMPTY_BODY_SEGMENTS =
      List.of(
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0xA0},
          new byte[] {(byte) 0x80});

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] bodyHashOf(List<byte[]> segments) {
    byte[] concat = new byte[segments.size() * 32];
    for (int i = 0; i < segments.size(); i++) {
      System.arraycopy(Blake2b.hash256(segments.get(i)), 0, concat, i * 32, 32);
    }
    return Blake2b.hash256(concat);
  }

  /** A decodable bare Conway header (same shape as the MultiPeerFollowerTest harness). */
  private static byte[] bare(long blockNo, long slot, byte[] prevHash, int vrf) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(blockNo)
        .writeUInt(slot)
        .writeEncoded(prevHash.length == 0 ? new byte[] {(byte) 0xf6} : new CborWriter().writeBytes(prevHash).toByteArray())
        .writeBytes(ISSUER)
        .writeBytes(filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(filled(64, vrf))
        .writeBytes(filled(80, 0x44))
        .writeUInt(1)
        .writeBytes(bodyHashOf(EMPTY_BODY_SEGMENTS))
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x55))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x66))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(filled(448, 0x77))
        .toByteArray();
  }

  static byte[] hdr(long blockNo, long slot, byte[] prevHash, int vrf) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockHeader.CONWAY_ERA)
        .writeEncoded(bare(blockNo, slot, prevHash, vrf))
        .toByteArray();
  }

  static ChainDb.Block toBlock(byte[] ns8) {
    BlockHeader h = BlockHeader.decode(ns8);
    return new ChainDb.Block(
        h.blockNo(), h.slot(), h.headerHash(), h.prevHash(), ns8, new byte[] {0x01});
  }

  static Supplier<PeerHeaderValidator> validatorFactory() {
    return () ->
        new PeerHeaderValidator(
            new PraosNonces(
                new Nonce(filled(32, 0x01)),
                new Nonce(filled(32, 0x02)),
                new Nonce(filled(32, 0x03)),
                new Nonce(filled(32, 0x04)),
                new Nonce(filled(32, 0x05))),
            0L,
            new HashMap<>(),
            -1L,
            Map.of(),
            EpochSchedule.forNetwork("preview"),
            100L,
            (raw, nonce, sigma, lead, vrfHash) -> true,
            2160);
  }

  static final class NoopSink implements BlockSink {
    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }

  /**
   * The live partition shape as a peer: connects, answers findIntersect (so the mux/keepalive layer
   * looks perfectly healthy), then serves NOTHING — {@code requestNext} parks until the session is
   * force-closed (the keepalive-masked silent ChainSync). Only {@link
   * MultiPeerFollower#forceReconnectAll} (via the escalation under test) closes it.
   */
  private static final class SilentPeer extends SplitPeerSessionAdapter {
    final CountDownLatch released = new CountDownLatch(1);
    final AtomicInteger closes;

    SilentPeer(AtomicInteger closes) {
      this.closes = closes;
    }

    @Override
    public ChainSyncMessage findIntersect(List<Point> points) {
      // Claim the first offered point (our tip) so the consume loop proceeds to requestNext.
      return new ChainSyncMessage.IntersectFound(points.get(0), ANY_TIP);
    }

    @Override
    protected ChainSyncMessage receiveSentRequest() {
      try {
        released.await(); // the partition: connected but silent, forever
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      throw new ProtocolException("session closed (silent partition peer)");
    }

    @Override
    public List<byte[]> fetchRange(Point from, Point to) {
      return List.of();
    }

    @Override
    public void close() {
      closes.incrementAndGet();
      released.countDown();
    }
  }

  /**
   * THE BLIND SPOT (red before the fix): peers are connected and healthy at the transport level but
   * deliver ZERO blocks, while our own forges keep advancing the tip. With the #197 density
   * configured, the follow loop MUST escalate a forced reconnect once the delivery drought is
   * implausible — today it never does (the self-forged tipVersion bumps reset every stall window),
   * so the node solos a doomed fork indefinitely.
   *
   * <p>The density is set absurdly high (1000 blocks/s) purely so the implausibility bar (~7
   * expected network blocks) is crossed within one 4 s watchdog tick — the decision math is
   * identical to the live f=0.05 case, just at test speed.
   */
  @Test
  @Timeout(90)
  void partitionedProducerEscalatesDespiteItsOwnForgesAdvancingTheTip(
      @TempDir java.nio.file.Path dir) throws Exception {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    byte[] prev = new byte[0];
    List<byte[]> headers = new ArrayList<>();
    for (int n = 0; n <= 3; n++) {
      byte[] h = hdr(n, 100L * n, prev, 0x40);
      db.addBlock(toBlock(h));
      headers.add(h);
      prev = BlockHeader.decode(h).headerHash();
    }

    AtomicInteger closes = new AtomicInteger();
    List<SilentPeer> peers = java.util.Collections.synchronizedList(new ArrayList<>());
    MultiPeerFollower.PeerSessionFactory factory =
        address -> {
          SilentPeer p = new SilentPeer(closes);
          peers.add(p);
          return p;
        };
    MultiPeerFollower follower =
        new MultiPeerFollower(
            db,
            new ReorgCoordinator(db, new NoopSink()),
            new MultiPeerSelection(ChainOrder.conway()),
            validatorFactory(),
            8,
            factory,
            Point.ORIGIN,
            0L,
            // #197-style density gating: the watch is ON because the density is configured.
            MultiPeerConfig.builder().activeSlotsPerSecond(1000.0).build());

    AtomicBoolean running = new AtomicBoolean(true);
    Thread follow =
        Thread.ofVirtual()
            .name("partition-follow")
            .start(() -> follower.follow(List.of("silent-peer"), running::get));

    try {
      // Self-forge while the peer stays silent: extend the tip once a second (the mask). The forge
      // loop's ChainDb.addBlock is exactly this append — tipVersion bumps on every one.
      long deadline = System.currentTimeMillis() + 30_000;
      long blockNo = 4;
      long slot = 400;
      while (System.currentTimeMillis() < deadline && closes.get() == 0) {
        byte[] h = hdr(blockNo, slot, prev, 0x40);
        db.addBlock(toBlock(h));
        prev = BlockHeader.decode(h).headerHash();
        blockNo++;
        slot += 100;
        Thread.sleep(1_000);
      }

      // F2 (b): silent peers show no candidate tip at all — the frozen class, the 7-block bar.
      assertEquals(
          ForgeSyncGate.DroughtEvidence.PEERS_FROZEN,
          follower.lastPartitionEvidence() == null ? null : follower.lastPartitionEvidence().kind(),
          "the silent-peer partition fires on the frozen-peers evidence");
      assertTrue(
          closes.get() >= 1,
          "PARTITION BLIND SPOT: zero network blocks were delivered for an implausible window"
              + " (density configured) while self-forges advanced the tip — the follow loop must"
              + " escalate forceReconnectAll, but no session was ever force-closed: the self-forged"
              + " tipVersion bumps masked every stall watchdog");
      // PROBLEM 1 (cold-boot false fire): the RECONNECT is NOT baseline-gated (it must break a
      // from-boot all-silent wedge), but the forge VETO is — with ZERO network deliveries ever, no
      // delivery baseline exists, so the veto must stay DISARMED however long the drought runs.
      assertFalse(
          follower.networkDeliveryBaselineSeen(),
          "no network delivery ever ⇒ no baseline established");
      assertFalse(
          follower.isNetworkPartitionConfirmed(),
          "PROBLEM 1: with no delivery baseline (cold-boot catch-up), the partition must NEVER"
              + " confirm — the veto stays disarmed even as the reconnect escalates");
    } finally {
      running.set(false);
      // Unpark every parked requestNext so the peer threads can observe running=false and exit.
      long joinDeadline = System.currentTimeMillis() + 20_000;
      while (follow.isAlive() && System.currentTimeMillis() < joinDeadline) {
        synchronized (peers) {
          for (SilentPeer p : peers) {
            p.released.countDown();
          }
        }
        follow.join(250);
      }
      assertFalse(follow.isAlive(), "the follow loop must shut down cleanly");
      db.close();
    }
  }

  /**
   * A peer that delivers ONE run (h4,h5 — a genuine network delivery that establishes the veto
   * baseline, PROBLEM 1) then parks silent forever, exactly the live "delivered, then the ChainSync
   * went quiet" shape. Reconnected peers in the confirm test are plain {@link SilentPeer}s (no
   * re-delivery), so the drought persists and the streak accumulates.
   */
  private static final class BaselineThenSilentPeer extends SplitPeerSessionAdapter {
    private final AtomicInteger closes;
    private final CountDownLatch parked = new CountDownLatch(1);
    private final java.util.Deque<ChainSyncMessage> script;
    private final List<byte[]> streamed = new ArrayList<>();
    private final byte[] tip3;

    BaselineThenSilentPeer(AtomicInteger closes, byte[] tip3, byte[] h4, byte[] h5) {
      this.closes = closes;
      this.tip3 = tip3;
      this.script =
          new java.util.ArrayDeque<>(
              List.of(
                  new ChainSyncMessage.RollBackward(Point.at(300, tip3), ANY_TIP),
                  new ChainSyncMessage.RollForward(h4, ANY_TIP),
                  new ChainSyncMessage.RollForward(h5, ANY_TIP),
                  new ChainSyncMessage.AwaitReply()));
    }

    void release() {
      parked.countDown();
    }

    @Override
    public ChainSyncMessage findIntersect(List<Point> points) {
      return new ChainSyncMessage.IntersectFound(Point.at(300, tip3), ANY_TIP);
    }

    @Override
    protected ChainSyncMessage receiveSentRequest() {
      ChainSyncMessage msg = script.pollFirst();
      if (msg == null) {
        try {
          parked.await(); // delivered its run, then the ChainSync goes silent (the partition)
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        throw new ProtocolException("session closed (baseline peer went silent)");
      }
      if (msg instanceof ChainSyncMessage.RollForward rf) {
        streamed.add(rf.header());
      }
      return msg;
    }

    @Override
    public List<byte[]> fetchRange(Point from, Point to) {
      List<byte[]> out = new ArrayList<>();
      for (byte[] ns8 : streamed) {
        BlockHeader h = BlockHeader.decode(ns8);
        if (h.slot() >= from.slotNo() && h.slot() <= to.slotNo()) {
          out.add(
              new CborWriter()
                  .writeArrayHeader(2)
                  .writeUInt(
                      com.zw3rk.bean.network.protocols.blockfetch.BlockView.CONWAY_BLOCK)
                  .writeArrayHeader(5)
                  .writeEncoded(h.rawHeader())
                  .writeArrayHeader(0)
                  .writeArrayHeader(0)
                  .writeMapHeader(0)
                  .writeArrayHeader(0)
                  .toByteArray());
        }
      }
      return out;
    }

    @Override
    public void close() {
      closes.incrementAndGet();
      parked.countDown();
    }
  }

  /**
   * The F1 single-block baseline peer: delivers ONE run (h4 — a genuine network delivery that
   * establishes the veto baseline, PROBLEM 1) then parks silent forever, exactly the live
   * "delivered, then the ChainSync went quiet" shape. A single adopted run bumps the delivery
   * epoch exactly once, so the veto anchor is stamped once and can never move again.
   */
  private static final class SingleBlockBaselinePeer extends SplitPeerSessionAdapter {
    private final AtomicInteger closes;
    private final CountDownLatch parked = new CountDownLatch(1);
    private final java.util.Deque<ChainSyncMessage> script;
    private final List<byte[]> streamed = new ArrayList<>();
    private final byte[] tip3;

    SingleBlockBaselinePeer(AtomicInteger closes, byte[] tip3, byte[] h4) {
      this.closes = closes;
      this.tip3 = tip3;
      this.script =
          new java.util.ArrayDeque<>(
              List.of(
                  new ChainSyncMessage.RollBackward(Point.at(300, tip3), ANY_TIP),
                  new ChainSyncMessage.RollForward(h4, ANY_TIP),
                  new ChainSyncMessage.AwaitReply()));
    }

    void release() {
      parked.countDown();
    }

    @Override
    public ChainSyncMessage findIntersect(List<Point> points) {
      return new ChainSyncMessage.IntersectFound(Point.at(300, tip3), ANY_TIP);
    }

    @Override
    protected ChainSyncMessage receiveSentRequest() {
      ChainSyncMessage msg = script.pollFirst();
      if (msg == null) {
        try {
          parked.await(); // delivered its block, then the ChainSync goes silent (the partition)
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        throw new ProtocolException("session closed (baseline peer went silent)");
      }
      if (msg instanceof ChainSyncMessage.RollForward rf) {
        streamed.add(rf.header());
      }
      return msg;
    }

    @Override
    public List<byte[]> fetchRange(Point from, Point to) {
      List<byte[]> out = new ArrayList<>();
      for (byte[] ns8 : streamed) {
        BlockHeader h = BlockHeader.decode(ns8);
        if (h.slot() >= from.slotNo() && h.slot() <= to.slotNo()) {
          out.add(
              new CborWriter()
                  .writeArrayHeader(2)
                  .writeUInt(
                      com.zw3rk.bean.network.protocols.blockfetch.BlockView.CONWAY_BLOCK)
                  .writeArrayHeader(5)
                  .writeEncoded(h.rawHeader())
                  .writeArrayHeader(0)
                  .writeArrayHeader(0)
                  .writeMapHeader(0)
                  .writeArrayHeader(0)
                  .toByteArray());
        }
      }
      return out;
    }

    @Override
    public void close() {
      closes.incrementAndGet();
      parked.countDown();
    }
  }

  /**
   * feat/partition-forge-veto (end-to-end signal): a producer that FIRST syncs (a genuine network
   * delivery ⇒ the veto baseline, PROBLEM 1) and then partitions — the peer goes silent and the
   * producer keeps self-forging PAST the forced reconnects. With the baseline established, the
   * follow loop must CONFIRM once the drought (delivery-anchored, so it keeps growing across fires)
   * is past the bar and the streak reaches {@code PARTITION_CONFIRM_FIRES_DEFAULT}. The producer
   * reads {@code isNetworkPartitionConfirmed()} at its forge gate to skip solo blocks.
   *
   * <p>Density is set to 1000 blocks/s so each 4 s tick crosses the ~7-expected-block bar — the
   * decision math is identical to the live f=0.05 case, just at test speed.
   */
  @Test
  @Timeout(90)
  void partitionConfirmedOnlyAfterPersistingPastAFailedReconnect(@TempDir java.nio.file.Path dir)
      throws Exception {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    byte[] prev = new byte[0];
    for (int n = 0; n <= 3; n++) {
      byte[] h = hdr(n, 100L * n, prev, 0x40);
      db.addBlock(toBlock(h));
      prev = BlockHeader.decode(h).headerHash();
    }
    byte[] tip3 = db.tip().orElseThrow().hash();
    byte[] h4 = hdr(4, 400, tip3, 0x40);
    byte[] h5 = hdr(5, 500, BlockHeader.decode(h4).headerHash(), 0x40);

    AtomicInteger closes = new AtomicInteger();
    AtomicInteger created = new AtomicInteger();
    // Unpark callbacks for a clean shutdown (the baseline peer + the silent reconnects).
    List<Runnable> releases = java.util.Collections.synchronizedList(new ArrayList<>());
    MultiPeerFollower.PeerSessionFactory factory =
        address -> {
          // The FIRST peer delivers a run (baseline); every reconnected peer is silent.
          if (created.getAndIncrement() == 0) {
            BaselineThenSilentPeer p = new BaselineThenSilentPeer(closes, tip3, h4, h5);
            releases.add(p::release);
            return p;
          }
          SilentPeer p = new SilentPeer(closes);
          releases.add(() -> p.released.countDown());
          return p;
        };
    MultiPeerFollower follower =
        new MultiPeerFollower(
            db,
            new ReorgCoordinator(db, new NoopSink()),
            new MultiPeerSelection(ChainOrder.conway()),
            validatorFactory(),
            8,
            factory,
            Point.ORIGIN,
            0L,
            MultiPeerConfig.builder().activeSlotsPerSecond(1000.0).build());

    assertFalse(
        follower.isNetworkPartitionConfirmed(), "no drought observed yet ⇒ not confirmed at start");

    AtomicBoolean running = new AtomicBoolean(true);
    Thread follow =
        Thread.ofVirtual()
            .name("partition-confirm-follow")
            .start(() -> follower.follow(List.of("baseline-peer"), running::get));

    try {
      // 1) Wait for the baseline delivery to land (epoch bump) BEFORE self-forging past it, so the
      //    delivered run wins the fork choice and establishes the veto baseline (PROBLEM 1).
      long baseDeadline = System.currentTimeMillis() + 30_000;
      while (System.currentTimeMillis() < baseDeadline && !follower.networkDeliveryBaselineSeen()) {
        Thread.sleep(100);
      }
      assertTrue(
          follower.networkDeliveryBaselineSeen(),
          "the first peer's delivered run must establish the network-delivery baseline");

      // 2) Now partition: keep self-forging every second through the silent reconnects so the
      //    delivery-anchored drought persists and — WITH the baseline established — the partition
      //    CONFIRMS.
      long blockNo = db.tip().orElseThrow().blockNo() + 1;
      long slot = db.tip().orElseThrow().slotNo() + 100;
      byte[] selfPrev = db.tip().orElseThrow().hash();
      long deadline = System.currentTimeMillis() + 60_000;
      while (System.currentTimeMillis() < deadline && !follower.isNetworkPartitionConfirmed()) {
        byte[] h = hdr(blockNo, slot, selfPrev, 0x40);
        db.addBlock(toBlock(h));
        selfPrev = BlockHeader.decode(h).headerHash();
        blockNo++;
        slot += 100;
        Thread.sleep(1_000);
      }

      assertTrue(
          follower.isNetworkPartitionConfirmed(),
          "baseline established + the drought persisted through ≥confirmFires fires while"
              + " self-forges advanced the tip ⇒ the partition must CONFIRM so the forge gate can"
              + " veto solo blocks");
      MultiPeerFollower.PartitionState ps = follower.partitionState();
      assertTrue(ps.confirmed(), "the published partition state must be confirmed");
      assertTrue(
          ps.soloBlocks() >= 1, "the confirmed state carries the solo-forge count for the log");
      assertTrue(
          closes.get() >= MultiPeerFollower.PARTITION_CONFIRM_FIRES_DEFAULT,
          "each confirming fire force-closed the silent session (≥ the default confirmation bar)");
    } finally {
      running.set(false);
      long joinDeadline = System.currentTimeMillis() + 20_000;
      while (follow.isAlive() && System.currentTimeMillis() < joinDeadline) {
        synchronized (releases) {
          for (Runnable r : releases) {
            r.run();
          }
        }
        follow.join(250);
      }
      assertFalse(follow.isAlive(), "the follow loop must shut down cleanly");
      db.close();
    }
  }

  // ── the masking mechanism, pinned against the tipVersion-keyed machinery ──────────────────────

  /**
   * Documents THE MASK (unchanged by design — the fix adds a delivery-keyed watchdog instead of
   * touching the proven tipVersion-keyed ones): a self-forge cadence inside the stall window resets
   * {@link FollowStallWatchdog} forever, and the #177 peer-ahead signal is false because the frozen
   * candidates sit BEHIND the growing solo fork — so nothing tipVersion-keyed can ever see a
   * partition while the producer forges. Extended by the F5 decision: the generic #69 gate stays
   * on this tip-keyed feed (a self-forge resets its blunt reconnect — no storm), while the
   * evidence-gated fast paths stay delivery-keyed (the partition class stays de-masked there).
   */
  @Test
  void theMask_selfForgedTipAdvancesResetTheTipVersionWatchdogs() {
    long window = MultiPeerFollower.STALL_RECOVERY_MILLIS; // 150 s
    FollowStallWatchdog generic = new FollowStallWatchdog(window, 0L, 0L);
    // Partition at t=0: a self-forge every 60 s (leios f=0.05, ~30% election share) bumps
    // tipVersion; drive 40 minutes of partition — the generic watchdog NEVER fires.
    long tipVersion = 0;
    for (long t = 4_000; t <= 2_400_000; t += 4_000) {
      if (t % 60_000 == 0) {
        tipVersion++; // ⚒️ forged — our own block advances the tip
      }
      assertFalse(
          generic.stalled(tipVersion, true, t),
          "self-forges inside the window reset the tipVersion watchdog forever (the mask)");
    }
    // And the peer-ahead fast path: candidates froze at the partition-time network height while
    // the solo fork grew past them — no peer ever looks ahead.
    // F5 (the de-masking storm, decided): the generic #69 watchdog stays TIP-keyed while the
    // evidence-gated fast paths stay delivery-keyed. Both feeds through a 40-minute partition
    // with a self-forge every 60 s (leios f=0.05, ~30% election share): the tip-fed gate never
    // fires (self-forges ARE progress for the blunt reconnect — no once-per-window reconnect
    // storm tearing down the diffusion duplexes), while the epoch-fed gate fires (the partition
    // class is still seen — owned by the delivery-anchored partition watch + the #177/#28 fast
    // paths, all fed by MultiPeerFollower.stallProgressVersion). The loop feeds #69 via
    // MultiPeerFollower.genericWatchdogProgress and the fast paths via the delivery-keyed
    // progress.
    assertEquals(
        12_001L,
        MultiPeerFollower.genericWatchdogProgress(12_001L),
        "the generic gate's progress IS the tip version (a self-forge resets it)");
    long gateWindow = MultiPeerFollower.STALL_RECOVERY_MILLIS; // 150 s
    FollowStallWatchdog tipFed = new FollowStallWatchdog(gateWindow, 0L, 0L);
    FollowStallWatchdog epochFed = new FollowStallWatchdog(gateWindow, 0L, 0L);
    long f5TipVersion = 0;
    final long deliveryEpoch = 0; // frozen: zero network deliveries the whole partition
    boolean tipFired = false;
    boolean epochFired = false;
    for (long t = 4_000; t <= 2_400_000; t += 4_000) {
      if (t % 60_000 == 0) {
        f5TipVersion++; // forged — progress for the generic gate, invisible to the epoch
      }
      tipFired |= tipFed.stalled(f5TipVersion, true, t);
      epochFired |= epochFed.stalled(deliveryEpoch, true, t);
    }
    assertFalse(
        tipFired,
        "a self-forge every 60 s resets the tip-keyed #69 forever — no blunt-reconnect storm"
            + " through a forging partition (the d2 24-fires shape)");
    assertTrue(
        epochFired,
        "the delivery-keyed fast paths still fire on the same drought — the partition class"
            + " stays de-masked where the evidence gates own it");
    long soloTip = 3_260_000L; // bean's solo fork, 2,400 blocks past the frozen candidates
    long frozenCandidate = soloTip - 2_400;
    assertFalse(
        MultiPeerFollower.peerAheadByHeight(soloTip, frozenCandidate),
        "the frozen candidates are BEHIND the solo fork — #177 can never fire in a partition");
  }

  // ── the pure delivery-drought predicate (the fix) ─────────────────────────────────────────────

  /** The live leios shape: f=0.05, ~30% election share ⇒ escalation at ~200 s of zero delivery. */
  @Test
  void predicate_firesAtTheLiveLeiosPartitionShape() {
    // 200 s drought, 3 own forges (the ~30% share): expected network = 0.05×200 − 3 = 7 ⇒ e⁻⁷.
    assertTrue(
        MultiPeerFollower.networkPartitionSuspected(200_000, 3, 0.05),
        "zero network blocks over a window expected to carry ~7 (net of our own forges) is a"
            + " partition, not quiet — escalate");
    // Today's multi-hour episode (~2,400 blocks behind): overwhelmingly implausible.
    assertTrue(MultiPeerFollower.networkPartitionSuspected(3_600_000, 54, 0.05));
  }

  /** Below the e⁻⁷ bar the drought is plausible quiet — never blunt-reconnect on it. */
  @Test
  void predicate_neverFiresBelowTheImplausibleWindow() {
    assertFalse(
        MultiPeerFollower.networkPartitionSuspected(60_000, 1, 0.05),
        "a 60 s gap is ordinary at f=0.05 — the #177 anti-thrash lesson");
    assertFalse(
        MultiPeerFollower.networkPartitionSuspected(199_000, 3, 0.05),
        "just under the bar (6.95 expected) still holds off");
  }

  /** Density unconfigured (the 0.0 default) keeps the watch OFF — mirrors #197's gating. */
  @Test
  void predicate_unknownDensityKeepsTheWatchOff() {
    assertFalse(
        MultiPeerFollower.networkPartitionSuspected(86_400_000, 100, 0.0),
        "a sparse/unknown net can never false-fire: the watch is opt-in via the #197 density");
  }

  /**
   * The legitimate majority-producer devnet: bean's own forges ARE (most of) the density, so the
   * self-calibrating share estimate (expected network ≈ f×W − ownForges) keeps the expectation
   * under the bar — no false fire on a tiny devnet where the peers are legitimately quiet.
   */
  @Test
  void predicate_soleOrMajorityProducerDevnetNeverFiresOnLegitimateQuiet() {
    // Sole producer: S ≈ f×W exactly ⇒ expected network ≈ 0, at ANY window length.
    assertFalse(
        MultiPeerFollower.networkPartitionSuspected(10_000_000, 500, 0.05),
        "a sole producer supplies the whole density itself — its quiet peers are legitimate");
    // 90% share over ~17 min: expected network = 50 − 45 = 5 < 7 ⇒ still plausible quiet.
    assertFalse(
        MultiPeerFollower.networkPartitionSuspected(1_000_000, 45, 0.05),
        "a 90% producer's 10%-share network can plausibly be quiet this long");
    // …but even a 90% producer IS partitioned once the minority's silence turns implausible
    // (~23 min at f=0.05: 70 expected − 63 own = 7 ⇒ e⁻⁷) — correct to escalate then.
    assertTrue(MultiPeerFollower.networkPartitionSuspected(1_400_000, 63, 0.05));
  }

  /**
   * No self-forge in the drought ⇒ the tip is genuinely frozen, which the proven tipVersion-keyed
   * #69/#136/#177/#197 machinery already owns — the partition watch covers ONLY the masked regime.
   */
  @Test
  void predicate_noSelfForgesLeavesRecoveryToTheProvenWatchdogs() {
    assertFalse(
        MultiPeerFollower.networkPartitionSuspected(600_000, 0, 0.05),
        "a frozen tip with zero own forges is #197's regime, not the blind spot's");
  }

  // ── the partition forge-veto CONFIRMATION bar (feat/partition-forge-veto) ──────────────────────

  /**
   * The DEFAULT confirmation bar (2) is STRICTER than the watchdog's reconnect bar: the reconnect
   * fires on the FIRST partition-watch fire, but the forge veto waits for {@code
   * PARTITION_CONFIRM_FIRES_DEFAULT} (2) — the drought must have persisted through ≥1
   * forceReconnectAll that failed to restore delivery. A false reconnect is cheap; a false forge
   * veto misses a legitimate block, so the veto bar is higher. Pinned as a pure predicate so the
   * bar is unit-tested independent of the follow loop.
   */
  @Test
  void confirmationBar_default2_requiresPersistingPastAFailedReconnect() {
    int bar = MultiPeerFollower.PARTITION_CONFIRM_FIRES_DEFAULT;
    assertFalse(MultiPeerFollower.networkPartitionConfirmed(0, bar), "no fire ⇒ not confirmed");
    assertFalse(
        MultiPeerFollower.networkPartitionConfirmed(1, bar),
        "fire #1 is FIRST-SUSPICION (one reconnect attempted) — NOT yet confirmed; the veto must"
            + " not fire before the bar (a false forge veto misses a legitimate block)");
    assertTrue(
        MultiPeerFollower.networkPartitionConfirmed(2, bar),
        "fire #2 = the first reconnect FAILED to restore delivery ⇒ CONFIRMED persistent"
            + " partition");
    assertTrue(
        MultiPeerFollower.networkPartitionConfirmed(3, bar), "a deeper partition stays confirmed");
  }

  /**
   * The tunable bar (leios sets 1 to match its short episodes): confirm-fires=1 confirms after ONE
   * fire — the reconnect and the veto arm together. Still never confirms with zero fires.
   */
  @Test
  void confirmationBar_configurable1_confirmsAfterOneFire() {
    assertFalse(MultiPeerFollower.networkPartitionConfirmed(0, 1), "no fire ⇒ still not confirmed");
    assertTrue(
        MultiPeerFollower.networkPartitionConfirmed(1, 1),
        "confirm-fires=1 ⇒ the FIRST failed-reconnect fire confirms (leios short-episode profile)");
    assertTrue(MultiPeerFollower.networkPartitionConfirmed(2, 1), "and stays confirmed after");
  }

  // ── the partition forge-veto ARMING predicate (PROBLEM 1 baseline + PROBLEM 2 first-suspicion)
  // ──

  /**
   * PROBLEM 1 (cold-boot false fire): with NO delivery baseline, the veto can never arm — even when
   * the drought is past the bar and the confirm-fires bar is met. Before the first genuine network
   * delivery (initial catch-up) there is no "we WERE delivering, then it stopped", so a drought is
   * meaningless and must never confirm. This is the fix for the live cold-boot would-veto that
   * fired inside the startup banner before any delivery context existed.
   */
  @Test
  void vetoArm_noDeliveryBaseline_neverArms() {
    assertFalse(
        MultiPeerFollower.partitionVetoArmed(
            /* baselineSeen= */ false, /* droughtPastBar= */ true, /* fires= */ 5, /* bar= */ 1),
        "no baseline ⇒ never arm, even past the bar with fires ≥ confirmFires (cold-boot guard)");
    assertFalse(
        MultiPeerFollower.partitionVetoArmed(false, true, 99, 2),
        "no baseline ⇒ never arm regardless of how deep the (spurious) drought looks");
  }

  /**
   * PROBLEM 2 (under-fires): once a baseline exists and the delivery-anchored drought is past the
   * e⁻⁷ bar, {@code confirmFires=1} arms on the FIRST bar-crossing — during the drought, without
   * waiting for a reconnect to fail. Higher bars are more conservative.
   */
  @Test
  void vetoArm_baselineAndPastBar_confirmFires1_armsAtFirstBarCrossing() {
    assertTrue(
        MultiPeerFollower.partitionVetoArmed(
            /* baselineSeen= */ true, /* droughtPastBar= */ true, /* fires= */ 1, /* bar= */ 1),
        "baseline + past-bar + confirmFires=1 ⇒ arm on the first bar-crossing (the leios profile)");
    // More conservative bars need the drought to persist through more fires.
    assertFalse(
        MultiPeerFollower.partitionVetoArmed(true, true, 1, 2),
        "confirmFires=2 is NOT armed after a single fire (more conservative)");
    assertTrue(
        MultiPeerFollower.partitionVetoArmed(true, true, 2, 2),
        "confirmFires=2 arms once the drought survives a second fire");
  }

  /**
   * The drought must be CURRENTLY past the bar to arm: a baseline + a met fire-bar but a drought
   * that is NOT (yet / any longer) past the e⁻⁷ bar does not arm — so a delivery that shrinks the
   * delivery-anchored drought lifts the veto the same tick, and a plausible-quiet gap never arms.
   */
  @Test
  void vetoArm_droughtNotPastBar_neverArms() {
    assertFalse(
        MultiPeerFollower.partitionVetoArmed(
            /* baselineSeen= */ true, /* droughtPastBar= */ false, /* fires= */ 9, /* bar= */ 1),
        "past the fire bar but the drought is not implausible ⇒ do not arm (plausible quiet)");
  }

  /**
   * The confirm-fires flag grammar ({@code -Dcardano.bean.forge.partitionVetoConfirmFires}): a
   * valid int ≥1 is used; anything else (unset / blank / non-numeric / &lt;1) falls back to the
   * safe default 2 (validate ≥1).
   */
  @Test
  void confirmFiresProp_parseGrammar() {
    int def = MultiPeerFollower.PARTITION_CONFIRM_FIRES_DEFAULT;
    assertEquals(def, MultiPeerFollower.resolvePartitionConfirmFires(null), "unset ⇒ default");
    assertEquals(def, MultiPeerFollower.resolvePartitionConfirmFires("  "), "blank ⇒ default");
    assertEquals(1, MultiPeerFollower.resolvePartitionConfirmFires("1"), "leios: 1");
    assertEquals(3, MultiPeerFollower.resolvePartitionConfirmFires(" 3 "), "trimmed int");
    assertEquals(def, MultiPeerFollower.resolvePartitionConfirmFires("0"), "0 (<1) ⇒ default");
    assertEquals(def, MultiPeerFollower.resolvePartitionConfirmFires("-2"), "negative ⇒ default");
    assertEquals(def, MultiPeerFollower.resolvePartitionConfirmFires("x"), "non-numeric ⇒ default");
  }

  /** The external window restart: a blunt recovery elsewhere defers this watchdog a full window. */
  @Test
  void restartWindow_defersTheNextFireByAFullWindow() {
    FollowStallWatchdog wd = new FollowStallWatchdog(150_000, 1L, 0L);
    assertFalse(wd.stalled(1L, true, 140_000), "frozen 140 s — not yet");
    wd.restartWindow(140_000); // another watchdog on the loop just took the blunt recovery
    assertFalse(
        wd.stalled(1L, true, 290_000),
        "the restart granted a fresh full window (150 s from the recovery) — no stacked fire");
    assertTrue(wd.stalled(1L, true, 290_001), "…after which a still-frozen tip fires normally");
  }

  // ── the delivery stamp: network adoptions stamp it, self-forges never do ──────────────────────

  /**
   * Stamp placement: an adopted peer-fetched run (SWITCHED) stamps the network-delivery clock with
   * the adopted height; a direct {@code ChainDb.addBlock} — exactly the forge loop's append — must
   * NOT move it. This separation is the entire fix.
   */
  @Test
  @Timeout(10)
  void networkDeliveryStampIgnoresSelfForgedAppends(@TempDir java.nio.file.Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    byte[] prev = new byte[0];
    for (int n = 0; n <= 3; n++) {
      byte[] h = hdr(n, 100L * n, prev, 0x40);
      db.addBlock(toBlock(h));
      prev = BlockHeader.decode(h).headerHash();
    }
    byte[] tip = db.tip().orElseThrow().hash();
    byte[] h4 = hdr(4, 400, tip, 0x40);
    byte[] h5 = hdr(5, 500, BlockHeader.decode(h4).headerHash(), 0x40);

    final java.util.Deque<ChainSyncMessage> script =
        new java.util.ArrayDeque<>(
            List.of(
                new ChainSyncMessage.RollBackward(Point.at(300, tip), ANY_TIP),
                new ChainSyncMessage.RollForward(h4, ANY_TIP),
                new ChainSyncMessage.RollForward(h5, ANY_TIP),
                new ChainSyncMessage.AwaitReply()));
    List<byte[]> streamed = new ArrayList<>();
    MultiPeerFollower.PeerSession peer =
        new SplitPeerSessionAdapter() {
          @Override
          public ChainSyncMessage findIntersect(List<Point> points) {
            return new ChainSyncMessage.IntersectFound(Point.at(300, tip), ANY_TIP);
          }

          @Override
          protected ChainSyncMessage receiveSentRequest() {
            ChainSyncMessage msg =
                script.isEmpty() ? new ChainSyncMessage.Done() : script.removeFirst();
            if (msg instanceof ChainSyncMessage.RollForward rf) {
              streamed.add(rf.header());
            }
            return msg;
          }

          @Override
          public List<byte[]> fetchRange(Point from, Point to) {
            List<byte[]> out = new ArrayList<>();
            for (byte[] ns8 : streamed) {
              BlockHeader h = BlockHeader.decode(ns8);
              if (h.slot() >= from.slotNo() && h.slot() <= to.slotNo()) {
                out.add(
                    new CborWriter()
                        .writeArrayHeader(2)
                        .writeUInt(
                            com.zw3rk.bean.network.protocols.blockfetch.BlockView
                                .CONWAY_BLOCK)
                        .writeArrayHeader(5)
                        .writeEncoded(h.rawHeader())
                        .writeArrayHeader(0)
                        .writeArrayHeader(0)
                        .writeMapHeader(0)
                        .writeArrayHeader(0)
                        .toByteArray());
              }
            }
            return out;
          }

          @Override
          public void close() {}
        };
    MultiPeerFollower follower =
        new MultiPeerFollower(
            db,
            new ReorgCoordinator(db, new NoopSink()),
            new MultiPeerSelection(ChainOrder.conway()),
            validatorFactory(),
            8,
            address -> peer,
            Point.ORIGIN,
            0L,
            MultiPeerConfig.builder().activeSlotsPerSecond(0.05).build());

    assertTrue(follower.lastNetworkDeliveryStamp() == null, "no delivery observed yet");
    follower.runPeer("peerA", () -> !script.isEmpty());
    MultiPeerFollower.NetworkDeliveryStamp afterAdopt = follower.lastNetworkDeliveryStamp();
    assertTrue(afterAdopt != null, "the SWITCHED adoption stamped the network-delivery clock");
    assertTrue(afterAdopt.tipBlockNo() == 5, "stamped at the adopted tip height");

    // A self-forged append — exactly ForgeLoop.addBlock's path — must NOT move the stamp.
    byte[] h6 = hdr(6, 600, db.tip().orElseThrow().hash(), 0x40);
    db.addBlock(toBlock(h6));
    assertTrue(
        follower.lastNetworkDeliveryStamp() == afterAdopt,
        "a self-forged tip advance never counts as a network delivery");
    db.close();
  }

  /**
   * F1 (loop-level replay through {@link MultiPeerFollower#follow}): the no-delivery forge veto
   * must be driven from the delivery-ANCHORED clock, never the rebased working stamp. A baseline
   * delivery lands first (the anchor sits at the delivered height); then the peer goes silent and
   * the producer self-forges through PARTITION fire(s) — every fire rebases {@link
   * MultiPeerFollower#lastNetworkDeliveryStamp}, and every reconnect nulls it for the next
   * tick's rebase. After the fire the working stamp is fresh while the anchor still carries the
   * true drought: the veto decision from the ANCHOR (the wiring's input, read through {@link
   * ForgeSyncGate.DeliveryDroughtView#vetoDeliveryAnchor} exactly as the forge gate reads it)
   * suppresses, while the decision from the REBASED stamp forges. On 3dc140429 the gate reads
   * the rebased stamp, so the 300 s veto would never trip through a real partition — this test
   * fails there (the anchor-driven input does not exist on the view) and pins the fix here.
   *
   * <p>The window is 10 s (not 300 s) purely so the replay runs in seconds; the decision math is
   * identical. The density is 1000 blocks/s so the first PARTITION fire lands within ~1 s of the
   * silence, as on the live f=0.05 net within ~150 s.
   */
  @Test
  @Timeout(120)
  void noDeliveryVetoDrivenFromTheAnchorAcrossPartitionFires(@TempDir java.nio.file.Path dir)
      throws Exception {
    final long window = 10_000L;
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    byte[] prev = new byte[0];
    for (int n = 0; n <= 3; n++) {
      byte[] h = hdr(n, 100L * n, prev, 0x40);
      db.addBlock(toBlock(h));
      prev = BlockHeader.decode(h).headerHash();
    }
    byte[] tip3 = db.tip().orElseThrow().hash();
    // A SINGLE-block baseline (h4): exactly one adopted run bumps the delivery epoch, so the
    // anchor is stamped once and can never move again in this test — no second run can race the
    // self-forges and re-stamp it at a self-forged height.
    byte[] h4 = hdr(4, 400, tip3, 0x40);

    AtomicInteger closes = new AtomicInteger();
    AtomicInteger created = new AtomicInteger();
    List<Runnable> releases = java.util.Collections.synchronizedList(new ArrayList<>());
    MultiPeerFollower.PeerSessionFactory factory =
        address -> {
          // The FIRST peer delivers the single-block baseline; every reconnected peer is silent,
          // so the drought persists across the fires and their reconnects.
          if (created.getAndIncrement() == 0) {
            SingleBlockBaselinePeer p = new SingleBlockBaselinePeer(closes, tip3, h4);
            releases.add(p::release);
            return p;
          }
          SilentPeer p = new SilentPeer(closes);
          releases.add(() -> p.released.countDown());
          return p;
        };
    MultiPeerFollower follower =
        new MultiPeerFollower(
            db,
            new ReorgCoordinator(db, new NoopSink()),
            new MultiPeerSelection(ChainOrder.conway()),
            validatorFactory(),
            8,
            factory,
            Point.ORIGIN,
            0L,
            MultiPeerConfig.builder().activeSlotsPerSecond(1000.0).build());

    AtomicBoolean running = new AtomicBoolean(true);
    Thread follow =
        Thread.ofVirtual()
            .name("f1-anchor-follow")
            .start(() -> follower.follow(List.of("baseline-peer"), running::get));
    try {
      // 1) The baseline delivery lands (epoch bump) and the loop stamps the anchor BEFORE
      // self-forging past it.
      long baseDeadline = System.currentTimeMillis() + 30_000;
      while (System.currentTimeMillis() < baseDeadline
          && (!follower.networkDeliveryBaselineSeen()
              || follower.vetoDeliveryAnchorForTest() == null)) {
        Thread.sleep(100);
      }
      assertTrue(
          follower.networkDeliveryBaselineSeen(),
          "the baseline peer's delivered run must establish the network-delivery baseline");
      MultiPeerFollower.NetworkDeliveryStamp anchorAfterBaseline =
          follower.vetoDeliveryAnchorForTest();
      assertTrue(
          anchorAfterBaseline != null, "the baseline delivery stamps the veto anchor once");
      assertEquals(
          4L,
          anchorAfterBaseline.tipBlockNo(),
          "the anchor sits at the delivered height (the single-block baseline)");

      // 2) Partition: self-forge through at least one PARTITION fire (each fire rebases the
      // working stamp and force-reconnects — the post-reconnect rebase case).
      long blockNo = db.tip().orElseThrow().blockNo() + 1;
      long slot = db.tip().orElseThrow().slotNo() + 100;
      long fireDeadline = System.currentTimeMillis() + 60_000;
      while (System.currentTimeMillis() < fireDeadline
          && follower.lastPartitionEvidence() == null) {
        byte[] h = hdr(blockNo, slot, db.tip().orElseThrow().hash(), 0x40);
        db.addBlock(toBlock(h));
        blockNo++;
        slot += 100;
        Thread.sleep(200);
      }
      assertTrue(
          follower.lastPartitionEvidence() != null,
          "a PARTITION fire must have rebased the working stamp (and reconnected)");

      // 3) Let the TRUE drought (anchor age) grow past the test window while self-forges keep
      // flowing — every further fire keeps re-arming the working stamp.
      long anchorDeadline = System.currentTimeMillis() + 60_000;
      MultiPeerFollower.NetworkDeliveryStamp anchor;
      while (true) {
        anchor = follower.vetoDeliveryAnchorForTest();
        if (anchor != null && System.currentTimeMillis() - anchor.atMillis() > window) {
          break;
        }
        if (System.currentTimeMillis() >= anchorDeadline) {
          break;
        }
        byte[] h = hdr(blockNo, slot, db.tip().orElseThrow().hash(), 0x40);
        db.addBlock(toBlock(h));
        blockNo++;
        slot += 100;
        Thread.sleep(200);
      }
      assertTrue(
          anchor != null && System.currentTimeMillis() - anchor.atMillis() > window,
          "the true drought (anchor age) must grow past the window across fires");
      assertEquals(
          anchorAfterBaseline.atMillis(),
          anchor.atMillis(),
          "PARTITION fires and their reconnects never move the anchor");
      assertEquals(
          anchorAfterBaseline.tipBlockNo(),
          anchor.tipBlockNo(),
          "the anchor height never moves either — reset only on a genuine network delivery");

      // 4) The wiring-equivalent decisions at a live peer set (the d2 shape: peers present).
      ForgeSyncGate.DeliveryDroughtView view = follower;
      MultiPeerFollower.NetworkDeliveryStamp viewAnchor = view.vetoDeliveryAnchor();
      assertTrue(viewAnchor != null, "the view exposes the delivery-anchored veto clock (F1)");
      assertEquals(
          anchor.atMillis(),
          viewAnchor.atMillis(),
          "the view's veto clock IS the anchor the loop maintains");
      long now = System.currentTimeMillis();
      MultiPeerFollower.NetworkDeliveryStamp rebased = view.lastNetworkDeliveryStamp();
      assertTrue(
          now - rebased.atMillis() < window,
          "the PARTITION fires re-armed the working stamp inside the window (the F1 silencing)");
      assertEquals(
          ForgeSyncGate.NoDeliveryVetoDecision.VETO,
          ForgeSyncGate.noDeliveryVetoDecision(
              NodeConfig.ForgeVetoMode.ENFORCE, true, 1, now, viewAnchor.atMillis(), now, window),
          "the anchor-driven veto suppresses past the window");
      assertEquals(
          ForgeSyncGate.NoDeliveryVetoDecision.FORGE,
          ForgeSyncGate.noDeliveryVetoDecision(
              NodeConfig.ForgeVetoMode.ENFORCE, true, 1, now, rebased.atMillis(), now, window),
          "the rebased-stamp input (the 3dc140429 wiring) forges through the same drought");
    } finally {
      running.set(false);
      long joinDeadline = System.currentTimeMillis() + 20_000;
      while (follow.isAlive() && System.currentTimeMillis() < joinDeadline) {
        synchronized (releases) {
          for (Runnable r : releases) {
            r.run();
          }
        }
        follow.join(250);
      }
      assertFalse(follow.isAlive(), "the follow loop must shut down cleanly");
      db.close();
    }
  }

  /**
   * NEGATIVE (the healthy case must stay quiet): the same loop, density configured, but the peer
   * DELIVERS a chain we adopt — network deliveries flow, so the partition watch must never fire.
   * Uses the scripted-adoption shape from MultiPeerFollowerTest driven through the full follow
   * loop; the peer session must never be force-closed by a watchdog within the observation window.
   */
  @Test
  @Timeout(90)
  void deliveringPeerIsNeverForceReconnected(@TempDir java.nio.file.Path dir) throws Exception {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    byte[] prev = new byte[0];
    for (int n = 0; n <= 3; n++) {
      byte[] h = hdr(n, 100L * n, prev, 0x40);
      db.addBlock(toBlock(h));
      prev = BlockHeader.decode(h).headerHash();
    }
    byte[] tip = db.tip().orElseThrow().hash();

    // A peer that serves two fresh blocks (an adoption = a network delivery) then idles parked —
    // exactly a healthy low-traffic net between blocks.
    AtomicInteger closes = new AtomicInteger();
    byte[] h4 = hdr(4, 400, tip, 0x40);
    byte[] h5 = hdr(5, 500, BlockHeader.decode(h4).headerHash(), 0x40);
    final class DeliveringPeer extends SplitPeerSessionAdapter {
      final CountDownLatch parked = new CountDownLatch(1);
      private final java.util.Deque<ChainSyncMessage> script =
          new java.util.ArrayDeque<>(
              List.of(
                  new ChainSyncMessage.RollBackward(Point.at(300, tip), ANY_TIP),
                  new ChainSyncMessage.RollForward(h4, ANY_TIP),
                  new ChainSyncMessage.RollForward(h5, ANY_TIP),
                  new ChainSyncMessage.AwaitReply()));
      private final List<byte[]> streamed = new ArrayList<>();

      @Override
      public ChainSyncMessage findIntersect(List<Point> points) {
        return new ChainSyncMessage.IntersectFound(Point.at(300, tip), ANY_TIP);
      }

      @Override
      protected ChainSyncMessage receiveSentRequest() {
        ChainSyncMessage msg = script.pollFirst();
        if (msg == null) {
          try {
            parked.await(); // at tip: a healthy quiet stretch (keepalives fine, nothing new)
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          throw new ProtocolException("session closed (test shutdown)");
        }
        if (msg instanceof ChainSyncMessage.RollForward rf) {
          streamed.add(rf.header());
        }
        return msg;
      }

      @Override
      public List<byte[]> fetchRange(Point from, Point to) {
        List<byte[]> out = new ArrayList<>();
        for (byte[] ns8 : streamed) {
          BlockHeader h = BlockHeader.decode(ns8);
          if (h.slot() >= from.slotNo() && h.slot() <= to.slotNo()) {
            out.add(
                new CborWriter()
                    .writeArrayHeader(2)
                    .writeUInt(
                        com.zw3rk.bean.network.protocols.blockfetch.BlockView.CONWAY_BLOCK)
                    .writeArrayHeader(5)
                    .writeEncoded(h.rawHeader())
                    .writeArrayHeader(0)
                    .writeArrayHeader(0)
                    .writeMapHeader(0)
                    .writeArrayHeader(0)
                    .toByteArray());
          }
        }
        return out;
      }

      @Override
      public void close() {
        closes.incrementAndGet();
        parked.countDown();
      }
    }

    List<DeliveringPeer> peers = java.util.Collections.synchronizedList(new ArrayList<>());
    MultiPeerFollower follower =
        new MultiPeerFollower(
            db,
            new ReorgCoordinator(db, new NoopSink()),
            new MultiPeerSelection(ChainOrder.conway()),
            validatorFactory(),
            8,
            address -> {
              DeliveringPeer p = new DeliveringPeer();
              peers.add(p);
              return p;
            },
            Point.ORIGIN,
            0L,
            MultiPeerConfig.builder().activeSlotsPerSecond(1000.0).build());

    AtomicBoolean running = new AtomicBoolean(true);
    Thread follow =
        Thread.ofVirtual()
            .name("healthy-follow")
            .start(() -> follower.follow(List.of("delivering-peer"), running::get));
    try {
      // Observe two full watchdog ticks past the adoption: a delivery-refreshed follow must never
      // be force-reconnected, no matter how high the configured density.
      long deadline = System.currentTimeMillis() + 12_000;
      while (System.currentTimeMillis() < deadline) {
        Thread.sleep(250);
      }
      assertTrue(db.tip().orElseThrow().blockNo() >= 5, "the delivered chain was adopted");
      assertTrue(
          closes.get() == 0,
          "network deliveries flowed (the drought clock was refreshed by the adoption) — the"
              + " partition watch must NOT force-reconnect a healthy peer");
      // Guardrail 2 (feat/partition-forge-veto): a healthy delivering net must NEVER confirm a
      // partition — the forge veto predicate stays false, so the producer keeps forging.
      assertFalse(
          follower.isNetworkPartitionConfirmed(),
          "a delivering net must never confirm a partition (the forge veto must stay disarmed)");
    } finally {
      running.set(false);
      long joinDeadline = System.currentTimeMillis() + 20_000;
      while (follow.isAlive() && System.currentTimeMillis() < joinDeadline) {
        synchronized (peers) {
          for (DeliveringPeer p : peers) {
            p.parked.countDown();
          }
        }
        follow.join(250);
      }
      assertFalse(follow.isAlive(), "the follow loop must shut down cleanly");
      db.close();
    }
  }
}
