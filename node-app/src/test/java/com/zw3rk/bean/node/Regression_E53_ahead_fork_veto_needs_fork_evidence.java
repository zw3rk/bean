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
 * <p>The fix counts bean's own appends since the stamp ({@link ChainDb#appendCount()}) and sets the
 * bar from what the peers show ({@link ForgeSyncGate#classifyDrought}): a competing chain that
 * advanced during the drought, or peers frozen at or below the stamp height (the leios-512
 * trigger), keep 7 expected blocks; peers that hold our blocks with no competing chain (the natural
 * gap) need the blind tail of 12. Covered here, pure and against a chain store: (i) a natural gap
 * neither vetoes nor reconnects, (ii) the mid-bracket race does not veto, (iii) a real fork vetoes
 * as before, at 7, including a frozen follow, (iv) the blind tail, and the review follow-ups F1
 * (the loser of a height race is not a competing chain) and F3 (held anchor evidence). The
 * follow-loop runs with populated peer fragments are in {@link
 * Regression_E53_partition_watch_with_peer_evidence}.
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

  private static ForgeSyncGate.PeerChain chainOf(ForgeSyncGate.BestCandidateTip t, int after) {
    return new ForgeSyncGate.PeerChain(t, after);
  }

  private static ForgeSyncGate.ForkEvidence evidence(ForgeSyncGate.DroughtEvidence kind) {
    return new ForgeSyncGate.ForkEvidence(kind, null);
  }

  /** A drought view with fixed answers; counts the evidence lookups. */
  private static final class FakeDrought implements ForgeSyncGate.DeliveryDroughtView {
    final MultiPeerFollower.NetworkDeliveryStamp stamp;
    final long selfForged;
    final ForgeSyncGate.ForkEvidence evidence;
    final AtomicInteger evidenceLookups = new AtomicInteger();

    FakeDrought(long tipBlockNo, long selfForged, ForgeSyncGate.ForkEvidence evidence) {
      this.stamp = new MultiPeerFollower.NetworkDeliveryStamp(T0, tipBlockNo, 0L);
      this.selfForged = selfForged;
      this.evidence = evidence;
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
    public ForgeSyncGate.ForkEvidence forkEvidenceSince(
        MultiPeerFollower.NetworkDeliveryStamp since) {
      evidenceLookups.incrementAndGet();
      return evidence;
    }
  }

  // ── classification ────────────────────────────────────────────────────────────────────────────

  @Test
  void classifyDrought_separatesCompetingFrozenAndPeersHoldingOurBlocks(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      List<ChainDb.Block> ours = chain(db, 5); // blocks 0..5 at slots 0..500; stamp on block 3
      long stampHeight = 3;
      long afterSlot = 300;
      ForgeSyncGate.PeerChain atOurTip = chainOf(tip(5, 500, ours.get(5).hash()), 2);
      ForgeSyncGate.PeerChain atStamp = chainOf(tip(3, 300, ours.get(3).hash()), 0);
      ForgeSyncGate.PeerChain advancedFork = chainOf(tip(4, 450, hash(450, 3)), 2); // 410, 450
      ForgeSyncGate.PeerChain heightRaceLoser = chainOf(tip(5, 520, hash(520, 3)), 1); // F1
      ForgeSyncGate.PeerChain oldFork = chainOf(tip(2, 250, hash(250, 3)), 0);
      ForgeSyncGate.PeerChain oldForkLong = chainOf(tip(2, 250, hash(250, 4)), 5); // all <= floor
      // A competing chain that advanced in the drought: strong, and named.
      ForgeSyncGate.ForkEvidence c =
          ForgeSyncGate.classifyDrought(
              List.of(atOurTip, advancedFork, oldFork), db::contains, stampHeight, afterSlot);
      assertEquals(ForgeSyncGate.DroughtEvidence.COMPETING_CHAIN, c.kind());
      assertEquals(4L, c.competing().view().blockNo());
      assertTrue(c.describe().contains("advanced to block 4"), c.describe());
      // (a) F2: a peer holds our blocks above the stamp, no competing chain: the natural gap.
      ForgeSyncGate.ForkEvidence held =
          ForgeSyncGate.classifyDrought(
              List.of(atOurTip, oldFork), db::contains, stampHeight, afterSlot);
      assertEquals(ForgeSyncGate.DroughtEvidence.PEERS_HOLD_OUR_BLOCKS, held.kind());
      assertFalse(held.kind().strong());
      // F1: the loser of a height race (one sibling block a peer keeps) is not a competing chain.
      assertEquals(
          ForgeSyncGate.DroughtEvidence.PEERS_HOLD_OUR_BLOCKS,
          ForgeSyncGate.classifyDrought(
                  List.of(atOurTip, heightRaceLoser), db::contains, stampHeight, afterSlot)
              .kind(),
          "a single sibling at our height is a stale race loser, not a chain that advanced");
      // (b) F2: every peer tip at or below the stamp height while we forged: frozen, strong.
      ForgeSyncGate.ForkEvidence frozen =
          ForgeSyncGate.classifyDrought(
              List.of(atStamp, oldFork, oldForkLong), db::contains, stampHeight, afterSlot);
      assertEquals(ForgeSyncGate.DroughtEvidence.PEERS_FROZEN, frozen.kind());
      assertTrue(frozen.kind().strong());
      assertEquals(
          ForgeSyncGate.DroughtEvidence.PEERS_FROZEN,
          ForgeSyncGate.classifyDrought(List.of(), db::contains, stampHeight, afterSlot).kind(),
          "no peer at all (a reconnect just dropped every fragment) is frozen, not a natural gap");
    }
  }

  // ── (i) a natural long gap: no veto, no reconnect ─────────────────────────────────────────────

  @Test
  void naturalLongGapWhilePeersHoldOurBlock_neitherVetoesNorReconnects() {
    long now = T0 + 163_000; // the live 2026-11-01 17:14 shape: 163 s, 1 self-forge
    // Before E53 the time-only bar fired here: 0.05*163 − 1 = 7.15 ≥ 7.
    assertTrue(MultiPeerFollower.networkPartitionSuspected(163_000, 1, F, true));
    FakeDrought d =
        new FakeDrought(10, 1, evidence(ForgeSyncGate.DroughtEvidence.PEERS_HOLD_OUR_BLOCKS));
    assertNull(
        ForgeSyncGate.aheadForkVeto(11, 11, d, now, F),
        "a natural 163 s gap while the peers hold our block must NOT veto the forge");
    assertFalse(
        MultiPeerFollower.networkPartitionSuspected(163_000, 1, F, false),
        "nor force the PARTITION reconnect (the watch's predicate on that evidence)");
    // The 2026-11-02 16:42 shape: 182 s, 2 self-forges (~7.1 expected) — also below the tail.
    assertFalse(MultiPeerFollower.networkPartitionSuspected(182_000, 2, F, false));
  }

  @Test
  void theCheapBarIsCheckedBeforeTheEvidenceScan() {
    // A healthy drought (40 s) must not scan the registry on the per-slot forge path.
    FakeDrought d = new FakeDrought(10, 1, evidence(ForgeSyncGate.DroughtEvidence.PEERS_FROZEN));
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
      // No peer is registered, so the evidence is PEERS_FROZEN (strong): only selfForged = 0
      // keeps this from vetoing — exactly the defect.
      assertEquals(ForgeSyncGate.DroughtEvidence.PEERS_FROZEN, f.forkEvidenceSince(stale).kind());
      assertNull(
          ForgeSyncGate.aheadForkVeto(tipBlockNo, tipBlockNo, f, now, F),
          "the network's own block read mid-adoption must NOT veto the forge");
      // An own forge on top now counts as exactly one, and then the frozen evidence vetoes.
      assertTrue(db.addBlock(blk(5, 1_640, 0, network.hash())));
      assertEquals(1L, f.selfForgedSince(stale));
      assertNotNull(ForgeSyncGate.aheadForkVeto(5, 4, f, now, F));
    }
  }

  // ── (iii) a real fork: veto as before ─────────────────────────────────────────────────────────

  @Test
  void realFork_competingOrFrozen_vetoesAtTheSevenBlockBar() {
    long now = T0 + 165_000; // 0.05*165 − 1 = 7.25: past 7, below the blind tail
    ForgeSyncGate.ForkEvidence competing =
        new ForgeSyncGate.ForkEvidence(
            ForgeSyncGate.DroughtEvidence.COMPETING_CHAIN, tip(11, 2_000, hash(2_000, 4)));
    ForgeSyncGate.AheadForkVeto v =
        ForgeSyncGate.aheadForkVeto(11, 11, new FakeDrought(10, 1, competing), now, F);
    assertNotNull(v, "a competing chain + a ≥7-expected-block drought must veto, as before");
    assertEquals(165L, v.droughtSeconds());
    assertEquals(1L, v.selfForged());
    assertEquals(7.25, v.expectedNetworkBlocks(), 1e-9);
    assertTrue(v.evidence().describe().contains("advanced to block 11"), v.evidence().describe());
    // F2 (b): the leios-512 trigger — every peer froze at or below the stamp while bean forged.
    // σ≈0.68 there: the 7-block bar vetoes at 440 s / 15 blocks, not ~750 s / ~25.
    FakeDrought frozen =
        new FakeDrought(68_484, 15, evidence(ForgeSyncGate.DroughtEvidence.PEERS_FROZEN));
    assertNotNull(ForgeSyncGate.aheadForkVeto(68_499, 67_987, frozen, T0 + 440_000, F));
    assertNull(ForgeSyncGate.aheadForkVeto(68_499, 67_987, frozen, T0 + 439_000, F));
    // A peer at a GREATER height is not this gate's case: bean is behind, the legacy gate skips.
    assertNull(ForgeSyncGate.aheadForkVeto(11, 12, new FakeDrought(10, 1, competing), now, F));
  }

  // ── (iv) the blind tail ───────────────────────────────────────────────────────────────────────

  @Test
  void peersHoldOurBlocks_vetoesAndReconnectsOnlyAtTheBlindTail() {
    FakeDrought d =
        new FakeDrought(10, 1, evidence(ForgeSyncGate.DroughtEvidence.PEERS_HOLD_OUR_BLOCKS));
    // 0.05*259 − 1 = 11.95 < 12: not yet.
    assertNull(ForgeSyncGate.aheadForkVeto(11, 10, d, T0 + 259_000, F));
    assertFalse(MultiPeerFollower.networkPartitionSuspected(259_000, 1, F, false));
    // 0.05*260 − 1 = 12: the blind tail — veto the forge and force the reconnect.
    ForgeSyncGate.AheadForkVeto v = ForgeSyncGate.aheadForkVeto(11, 10, d, T0 + 260_000, F);
    assertNotNull(v, "a drought this long vetoes whatever the peers show");
    assertTrue(v.evidence().describe().contains("blind tail"), v.evidence().describe());
    assertTrue(MultiPeerFollower.networkPartitionSuspected(260_000, 1, F, false));
  }

  // ── F3: the partition-veto anchor holds strong evidence until a new delivery ─────────────────

  @Test
  void anchorEvidence_onceStrongIsHeldUntilTheCallerClearsItOnADelivery() {
    ForgeSyncGate.ForkEvidence weak = evidence(ForgeSyncGate.DroughtEvidence.PEERS_HOLD_OUR_BLOCKS);
    ForgeSyncGate.ForkEvidence strong = evidence(ForgeSyncGate.DroughtEvidence.COMPETING_CHAIN);
    assertFalse(MultiPeerFollower.holdStrongEvidence(false, weak));
    assertTrue(MultiPeerFollower.holdStrongEvidence(false, strong));
    assertTrue(
        MultiPeerFollower.holdStrongEvidence(true, weak),
        "after a reconnect the peers may show only our chain; the held evidence stays strong");
  }

  // ── re-review: own relays, and a one-block competing tip above the stamp ─────────────────────

  @Test
  void ownRelayAndOneBlockSiblings_neverCountAsPeersHoldingOurBlocks(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      List<ChainDb.Block> ours = chain(db, 5); // our private chain 0..5; stamp on block 3
      long stampHeight = 3;
      long afterSlot = 300;
      ForgeSyncGate.PeerChain relayEcho =
          new ForgeSyncGate.PeerChain(tip(5, 500, ours.get(5).hash()), 2, true);
      ForgeSyncGate.PeerChain upstreamFrozen = chainOf(tip(3, 300, ours.get(3).hash()), 0);
      ForgeSyncGate.PeerChain upstreamHolds = chainOf(tip(4, 400, ours.get(4).hash()), 1);
      ForgeSyncGate.PeerChain oneBlockSibling = chainOf(tip(4, 410, hash(410, 6)), 1);
      // (1) mirror relay + frozen upstream → frozen (the 7-block bar).
      assertEquals(
          ForgeSyncGate.DroughtEvidence.PEERS_FROZEN,
          ForgeSyncGate.classifyDrought(
                  List.of(relayEcho, upstreamFrozen), db::contains, stampHeight, afterSlot)
              .kind(),
          "our own relay echoing our private chain must not mask a frozen upstream");
      // (1) mirror relay + an upstream holding our block → the natural gap.
      assertEquals(
          ForgeSyncGate.DroughtEvidence.PEERS_HOLD_OUR_BLOCKS,
          ForgeSyncGate.classifyDrought(
                  List.of(relayEcho, upstreamHolds), db::contains, stampHeight, afterSlot)
              .kind());
      // (2) a one-block competing tip above the stamp holds none of our blocks.
      assertEquals(
          ForgeSyncGate.DroughtEvidence.PEERS_FROZEN,
          ForgeSyncGate.classifyDrought(
                  List.of(upstreamFrozen, oneBlockSibling), db::contains, stampHeight, afterSlot)
              .kind(),
          "a one-block sibling above the stamp is neither competing nor holding our blocks");
    }
  }

  @Test
  void ownRelayPeers_configuredPlusOurPoolsRegisteredRelays() {
    java.util.Set<String> own =
        OwnRelayPeers.supplier(
                List.of("relay.example:4003"),
                java.util.Set.of("pool1"),
                pool ->
                    pool.equals("pool1")
                        ? List.of(
                            new com.zw3rk.bean.ledger.conway.Relay.Host(
                                "x.relay.example", 3003),
                            new com.zw3rk.bean.ledger.conway.Relay.Address(
                                new byte[] {(byte) 203, 0, 113, 7}, 3003),
                            new com.zw3rk.bean.ledger.conway.Relay.Srv("srv.relay.example"))
                        : List.of())
            .get();
    assertEquals(
        java.util.Set.of("relay.example:4003", "x.relay.example:3003", "203.0.113.7:3003"), own);
    assertEquals(
        java.util.Set.of("relay.example:4003"),
        OwnRelayPeers.supplier(List.of("relay.example:4003"), java.util.Set.of(), null).get());
  }
}
