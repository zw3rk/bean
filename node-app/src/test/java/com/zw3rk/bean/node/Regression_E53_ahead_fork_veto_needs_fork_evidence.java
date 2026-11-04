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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.consensus.SelectView;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * E53 (magic-164, 2026-10-31 .. 11-03): the "ahead on a private fork" forge veto and the PARTITION
 * watch fired on natural gaps — 7 vetoes in 4.5 days, 3 forced reconnects, 0 real forks, 0 leader
 * slots lost. Two defects:
 *
 * <ul>
 *   <li><b>(a) the mid-bracket race.</b> {@code selfForged} was {@code ourTip − stamp.tipBlockNo},
 *       but the tip was read after an adoption committed and before its delivery stamp was written,
 *       so the network's own block counted as a self-forge (2026-11-03 06:46:26Z: the veto line at
 *       .000, the adoption of that very block logged at .163).
 *   <li><b>(b) no positive fork evidence.</b> A ≥160 s Poisson gap after one of our forges crossed
 *       the 7-expected-block bar on time alone.
 * </ul>
 *
 * <p>The fix counts bean's own appends since the stamp ({@link ChainDb#appendCount()}) and keeps
 * the 7-block bar only with a competing peer chain ({@link ForgeSyncGate#competingCandidate}); the
 * blind tail is 12 expected blocks. Covered here: (i) a natural long gap neither vetoes nor
 * reconnects, (ii) the mid-bracket race does not veto, (iii) a real fork vetoes as before, (iv) a
 * true no-delivery partition vetoes and reconnects at the blind tail. The end-to-end reconnect over
 * silent peers is {@link
 * Regression_partition_self_forge_watchdog_blindness#partitionedProducerEscalatesDespiteItsOwnForgesAdvancingTheTip}
 * (no candidates, so it runs on the blind tail).
 */
final class Regression_E53_ahead_fork_veto_needs_fork_evidence {

  private static final double F = 0.05; // magic-164 density
  private static final long T0 = 1_762_152_223_529L; // a fixed stamp instant

  // ── fixture ───────────────────────────────────────────────────────────────────────────────────

  private static byte[] hash(long slot, int variant) {
    byte[] h = new byte[32];
    h[27] = (byte) (slot >> 16);
    h[28] = (byte) (slot >> 8);
    h[29] = (byte) slot;
    h[30] = (byte) variant;
    h[31] = (byte) 0xE5;
    return h;
  }

  private static ChainDb.Block blk(long blockNo, long slot, int variant, byte[] prev) {
    return new ChainDb.Block(
        blockNo,
        slot,
        hash(slot, variant),
        prev,
        new byte[] {(byte) blockNo},
        new byte[] {(byte) 0x82, (byte) slot});
  }

  private static final class NoopSink implements BlockSink {
    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }

  /** A follower that never connects: only its drought view is exercised. */
  private static MultiPeerFollower follower(ChainDb db) {
    return new MultiPeerFollower(
        db,
        new ReorgCoordinator(db, new NoopSink()),
        new MultiPeerSelection(ChainOrder.conway()),
        () -> {
          throw new AssertionError("no peer validator in this test");
        },
        8,
        address -> {
          throw new AssertionError("no peer session in this test");
        },
        Point.ORIGIN,
        0L,
        MultiPeerConfig.builder().activeSlotsPerSecond(F).build());
  }

  /** Our chain 0..n at slots 100*i, appended (as the forge does). Returns the blocks. */
  private static List<ChainDb.Block> chain(ChainDb db, int n) {
    java.util.ArrayList<ChainDb.Block> out = new java.util.ArrayList<>();
    byte[] prev = new byte[0];
    for (int i = 0; i <= n; i++) {
      ChainDb.Block b = blk(i, 100L * i, 0, prev);
      assertTrue(db.addBlock(b), "fixture: block " + i + " links");
      out.add(b);
      prev = b.hash();
    }
    return out;
  }

  private static SelectView view(long blockNo, long slot) {
    return new SelectView(blockNo, slot, new byte[32], 0L, new byte[32]);
  }

  private static ForgeSyncGate.BestCandidateTip tip(long blockNo, long slot, byte[] hash) {
    return new ForgeSyncGate.BestCandidateTip(view(blockNo, slot), hash);
  }

  /** A drought view with fixed answers; counts the evidence lookups. */
  private static final class FakeDrought implements ForgeSyncGate.DeliveryDroughtView {
    final MultiPeerFollower.NetworkDeliveryStamp stamp;
    final long selfForged;
    final ForgeSyncGate.BestCandidateTip competing;
    final AtomicInteger evidenceLookups = new AtomicInteger();

    FakeDrought(long tipBlockNo, long selfForged, ForgeSyncGate.BestCandidateTip competing) {
      this.stamp = new MultiPeerFollower.NetworkDeliveryStamp(T0, tipBlockNo, 0L);
      this.selfForged = selfForged;
      this.competing = competing;
    }

    @Override
    public MultiPeerFollower.NetworkDeliveryStamp lastNetworkDeliveryStamp() {
      return stamp;
    }

    @Override
    public long selfForgedSince(MultiPeerFollower.NetworkDeliveryStamp since) {
      return selfForged;
    }

    @Override
    public Optional<ForgeSyncGate.BestCandidateTip> competingCandidateSince(
        MultiPeerFollower.NetworkDeliveryStamp since) {
      evidenceLookups.incrementAndGet();
      return Optional.ofNullable(competing);
    }
  }

  // ── (i) a natural long gap: no veto, no reconnect ─────────────────────────────────────────────

  @Test
  void naturalLongGapAfterOurOwnForge_neitherVetoesNorReconnects(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      List<ChainDb.Block> ours = chain(db, 3);
      MultiPeerFollower f = follower(db);
      f.primeDeliveryDroughtForTest(T0, 3); // the last network delivery: block 3
      // We forge block 4; every peer then holds it (no peer chain off ours). 163 s pass.
      assertTrue(db.addBlock(blk(4, 400, 0, ours.get(3).hash())));
      MultiPeerFollower.NetworkDeliveryStamp stamp = f.lastNetworkDeliveryStamp();
      assertEquals(1L, f.selfForgedSince(stamp), "one block of our own since the delivery");
      assertEquals(Optional.empty(), f.competingCandidateSince(stamp), "no peer chain off ours");
      long now = T0 + 163_000; // the live 2026-11-01 17:14 shape: 163 s, 1 self-forge
      // Before E53 the time-only bar fired here: 0.05*163 − 1 = 7.15 ≥ 7.
      assertTrue(MultiPeerFollower.networkPartitionSuspected(163_000, 1, F, true));
      assertNull(
          ForgeSyncGate.aheadForkVeto(4, 4, f, now, F),
          "a natural 163 s gap after our own forge must NOT veto the forge");
      assertFalse(
          MultiPeerFollower.networkPartitionSuspected(163_000, 1, F, false),
          "nor force the PARTITION reconnect (the watch's predicate without fork evidence)");
      // The 2026-11-02 16:42 shape: 182 s, 2 self-forges (~7.1 expected) — also below the tail.
      assertFalse(MultiPeerFollower.networkPartitionSuspected(182_000, 2, F, false));
    }
  }

  @Test
  void theCheapBarIsCheckedBeforeTheEvidenceScan() {
    // A healthy drought (40 s) must not scan the registry on the per-slot forge path.
    FakeDrought d = new FakeDrought(10, 1, null);
    assertNull(ForgeSyncGate.aheadForkVeto(11, 11, d, T0 + 40_000, F));
    assertEquals(0, d.evidenceLookups.get(), "no evidence scan below the 7-block bar");
  }

  // ── (ii) the mid-bracket race: the network's block is not a self-forge ────────────────────────

  @Test
  void midBracketRace_theNetworksJustAdoptedBlockIsNotASelfForge(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      List<ChainDb.Block> ours = chain(db, 3);
      MultiPeerFollower f = follower(db);
      f.primeDeliveryDroughtForTest(T0, 3); // last delivery: block 3 at T0
      // 163 s later the network's block 4 is adopted (a fork switch onto our tip). The forge gate
      // reads the tip now, before the follower writes the new delivery stamp.
      ChainDb.Block network = blk(4, 1_630, 7, ours.get(3).hash());
      assertTrue(db.switchToFork(ours.get(3).hash(), List.of(network)), "fixture: adopted");
      MultiPeerFollower.NetworkDeliveryStamp stale = f.lastNetworkDeliveryStamp();
      long tipBlockNo = db.tip().orElseThrow().blockNo();
      assertEquals(1L, tipBlockNo - stale.tipBlockNo(), "the old count: tip − stamp height = 1");
      assertEquals(0L, f.selfForgedSince(stale), "E53: bean appended nothing since the stamp");
      long now = T0 + 163_000;
      // The best peer holds the block we just adopted, so bean is "level", i.e. not behind.
      assertNull(
          ForgeSyncGate.aheadForkVeto(tipBlockNo, tipBlockNo, f, now, F),
          "the network's own block read mid-adoption must NOT veto the forge");
      // Even with a competing chain in view, zero self-forges never vetoes.
      FakeDrought withFork =
          new FakeDrought(3, f.selfForgedSince(stale), tip(4, 1_620, hash(1_620, 9)));
      assertNull(ForgeSyncGate.aheadForkVeto(tipBlockNo, tipBlockNo, withFork, now, F));
      // An own forge on top now counts as exactly one.
      assertTrue(db.addBlock(blk(5, 1_640, 0, network.hash())));
      assertEquals(1L, f.selfForgedSince(stale));
    }
  }

  // ── (iii) a real fork: veto as before ─────────────────────────────────────────────────────────

  @Test
  void competingCandidate_isAPeerChainOffOursForgedDuringTheDrought(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      List<ChainDb.Block> ours = chain(db, 5); // blocks 0..5 at slots 0..500
      long afterSlot = 300; // the stamp sat on block 3
      ForgeSyncGate.BestCandidateTip atOurTip = tip(5, 500, ours.get(5).hash());
      ForgeSyncGate.BestCandidateTip atOurParent = tip(4, 400, ours.get(4).hash());
      ForgeSyncGate.BestCandidateTip sibling = tip(5, 520, hash(520, 3)); // same height, not ours
      ForgeSyncGate.BestCandidateTip lowerFork = tip(4, 450, hash(450, 3)); // forks below our tip
      ForgeSyncGate.BestCandidateTip oldFork = tip(2, 250, hash(250, 3)); // before the drought
      assertEquals(
          Optional.empty(),
          ForgeSyncGate.competingCandidate(
              List.of(atOurTip, atOurParent, oldFork), db::contains, afterSlot),
          "peers on our chain, or parked on a fork older than the drought, are no evidence");
      assertEquals(
          Optional.of(lowerFork),
          ForgeSyncGate.competingCandidate(
              List.of(atOurTip, lowerFork, oldFork), db::contains, afterSlot),
          "a chain forking below our tip, forged during the drought, is evidence");
      assertEquals(
          Optional.of(sibling),
          ForgeSyncGate.competingCandidate(
              List.of(atOurTip, lowerFork, sibling), db::contains, afterSlot),
          "the highest competing peer chain is reported");
    }
  }

  @Test
  void realFork_sameHeightSiblingOrALowerCompetingChain_vetoesAtTheSevenBlockBar() {
    long now = T0 + 165_000; // 0.05*165 − 1 = 7.25: past 7, below the blind tail
    // A validated peer at our height with a different hash (the sibling chain the network builds).
    FakeDrought sibling = new FakeDrought(10, 1, tip(11, 2_000, hash(2_000, 4)));
    ForgeSyncGate.AheadForkVeto v = ForgeSyncGate.aheadForkVeto(11, 11, sibling, now, F);
    assertNotNull(v, "a peer chain off ours + a ≥7-expected-block drought must veto, as before");
    assertEquals(165L, v.droughtSeconds());
    assertEquals(1L, v.selfForged());
    assertEquals(7.25, v.expectedNetworkBlocks(), 1e-9);
    assertTrue(v.evidence().contains("peer chain off ours at block 11"), v.evidence());
    // The leios-512 shape: bean far ahead, the network's chain forks below our tip.
    FakeDrought lower = new FakeDrought(68_484, 15, tip(67_987, 3_000, hash(3_000, 5)));
    assertNotNull(ForgeSyncGate.aheadForkVeto(68_499, 67_987, lower, T0 + 440_000, F));
    // A peer at a GREATER height is not this gate's case: bean is behind, the legacy gate skips.
    FakeDrought higher = new FakeDrought(10, 1, tip(12, 2_000, hash(2_000, 6)));
    assertNull(ForgeSyncGate.aheadForkVeto(11, 12, higher, now, F));
  }

  // ── (iv) a true no-delivery partition: the blind tail ─────────────────────────────────────────

  @Test
  void truePartition_noPeerChainAtAll_vetoesAndReconnectsAtTheBlindTail() {
    FakeDrought silent = new FakeDrought(10, 1, null); // peers connected, deliver nothing
    // 0.05*259 − 1 = 11.95 < 12: not yet.
    assertNull(ForgeSyncGate.aheadForkVeto(11, 10, silent, T0 + 259_000, F));
    assertFalse(MultiPeerFollower.networkPartitionSuspected(259_000, 1, F, false));
    // 0.05*260 − 1 = 12: the blind tail — veto the forge and force the reconnect.
    ForgeSyncGate.AheadForkVeto v = ForgeSyncGate.aheadForkVeto(11, 10, silent, T0 + 260_000, F);
    assertNotNull(v, "a true partition must still veto, one tail later");
    assertNull(v.competing());
    assertTrue(v.evidence().contains("blind tail"), v.evidence());
    assertTrue(
        MultiPeerFollower.networkPartitionSuspected(260_000, 1, F, false),
        "and the PARTITION watch must force its reconnect");
  }
}
