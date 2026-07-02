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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolDelegation;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.function.LongUnaryOperator;
import org.junit.jupiter.api.Test;

/**
 * The ledger-accounting projection drives the reused {@link LedgerState} engine correctly across
 * the fold: it applies UTxO stake, freezes σ at the epoch boundary, exposes pots/circulation, and
 * rolls back (tick included) via the engine's native journal. σ *value* exactness is pinned by
 * ledger-conway's {@code SyntheticSigmaExactnessTest}; here we prove the projection's driving.
 */
final class LedgerAccountingProjectionTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final long EPOCH = 100; // small synthetic epoch length (slots)
  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;
  private static final LongUnaryOperator EPOCH_OF = slot -> slot / EPOCH;

  private static final byte[] POOL_A = filled(28, 0xAA);
  private static final byte[] POOL_B = filled(28, 0xBB);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
  }

  private static byte[] baseAddress(int stakeByte) {
    byte[] a = new byte[57];
    a[0] = 0x00;
    Arrays.fill(a, 1, 29, (byte) 0x11);
    Arrays.fill(a, 29, 57, (byte) stakeByte);
    return a;
  }

  private static Transaction produce(int txByte, int stakeByte, long coin) {
    return new Transaction(
        filled(32, txByte),
        List.of(),
        List.of(new Transaction.Output(baseAddress(stakeByte), Transaction.Value.ada(coin))),
        0L);
  }

  private static Transaction spend(int spendTxByte, int srcTxByte, int toStakeByte, long coin) {
    return new Transaction(
        filled(32, spendTxByte),
        List.of(new Transaction.Input(filled(32, srcTxByte), 0)),
        List.of(new Transaction.Output(baseAddress(toStakeByte), Transaction.Value.ada(coin))),
        0L);
  }

  private static PoolParameters pp(int rewardAcctByte) {
    return new PoolParameters(
        1_000L, 340L, Ratio.of(1, 50), key(rewardAcctByte), List.of(key(0x77)));
  }

  /** A block transaction with no raw body bytes (⇒ the fold applies no stake certs from it). */
  private static ConwayBlockBody.BlockTransaction btx(Transaction tx) {
    return new ConwayBlockBody.BlockTransaction(
        tx, new byte[0], new WitnessSet(List.of()), new byte[0], null, true);
  }

  private static IngestBlock block(long slot, int hashByte, long blockNo, Transaction... txs) {
    List<ConwayBlockBody.BlockTransaction> bts =
        Arrays.stream(txs).map(LedgerAccountingProjectionTest::btx).toList();
    return new IngestBlock(new IndexPoint(slot, filled(32, hashByte)), blockNo, bts, 9, 0);
  }

  /** As {@link #block} but with a captured block-producer pool id (the reward-calc input). */
  private static IngestBlock blockWithIssuer(
      long slot, int hashByte, long blockNo, byte[] issuer, Transaction... txs) {
    List<ConwayBlockBody.BlockTransaction> bts =
        Arrays.stream(txs).map(LedgerAccountingProjectionTest::btx).toList();
    return new IngestBlock(new IndexPoint(slot, filled(32, hashByte)), blockNo, bts, 9, 0, issuer);
  }

  /**
   * Register pools A/B + stake keys, delegate D1,D2→A and D3→B, seed rewards + pots + epoch 300.
   */
  private static LedgerState seededLedger() {
    LedgerState ls = new LedgerState();
    ls.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(key(0x11), key(0x22), key(0x33)),
            List.of(),
            List.of(
                new PoolRegistration(POOL_A, filled(32, 0xBA), pp(0x91)),
                new PoolRegistration(POOL_B, filled(32, 0xBC), pp(0x92))),
            List.of()));
    ls.applyStakeCerts(
        new TxStakeCerts(
            List.of(
                new PoolDelegation(key(0x11), POOL_A),
                new PoolDelegation(key(0x22), POOL_A),
                new PoolDelegation(key(0x33), POOL_B)),
            List.of(),
            List.of(),
            List.of(),
            List.of()));
    ls.seedRewards(Map.of(key(0x11), 5L)); // D1 has a 5-lovelace reward balance
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 300L); // currentEpoch = 300
    ls.seedPots(new Pots(1_000L, 2_000L, 0L)); // treasury, reserves, fees
    return ls;
  }

  /** σ (absolute frozen stake) bean assigns {@code poolId} in the next-epoch mark. */
  private static long sigmaOf(LedgerAccountingProjection p, byte[] poolId) {
    return p.poolDistributionForEpoch(p.currentEpoch() + 1).orElseThrow().pools().stream()
        .filter(ps -> Arrays.equals(ps.poolId(), poolId))
        .mapToLong(PoolDistribution.PoolStake::stakeNumerator)
        .findFirst()
        .orElse(0L);
  }

  @Test
  void foldsUtxoStakeAndRollsBackTheFold() {
    LedgerAccountingProjection p =
        new LedgerAccountingProjection(seededLedger(), EPOCH_OF, MAX_SUPPLY, 8);

    IngestBlock b1 = block(30_000, 0xA1, 1, produce(0xA1, 0x11, 100L)); // D1 gets 100 (epoch 300)
    p.apply(b1);
    assertEquals(100L, p.utxoStakeOf(key(0x11)), "D1 UTxO stake after produce");

    p.apply(block(30_001, 0xA2, 2, spend(0xC1, 0xA1, 0x55, 70L))); // D1 spends its output
    assertEquals(0L, p.utxoStakeOf(key(0x11)), "D1 UTxO stake after spend");

    // Roll back the spend: D1's stake and the tip are restored via the engine's native journal.
    p.rollbackTo(b1.point());
    assertEquals(100L, p.utxoStakeOf(key(0x11)), "D1 UTxO stake restored by rollback");
    assertEquals(300L, p.currentEpoch(), "epoch unchanged");
    assertEquals(b1.point(), p.tip().orElseThrow(), "tip restored to b1");
  }

  @Test
  void crossingAnEpochBoundaryTicksAndFreezesSigma() {
    LedgerAccountingProjection p =
        new LedgerAccountingProjection(seededLedger(), EPOCH_OF, MAX_SUPPLY, 8);

    // Epoch 300: produce D1=100, D2=200 (→ pool A), D3=50 (→ pool B).
    p.apply(
        block(
            30_000,
            0xA1,
            1,
            produce(0xA1, 0x11, 100L),
            produce(0xA2, 0x22, 200L),
            produce(0xA3, 0x33, 50L)));
    assertEquals(300L, p.currentEpoch());

    // A block in epoch 301 crosses the boundary → tickEpoch freezes the live σ.
    p.apply(block(30_100, 0xB1, 2));
    assertEquals(301L, p.currentEpoch(), "epoch advanced by the boundary tick");

    // A = D1(100 + reward 5) + D2(200) = 305; B = D3(50) = 50.
    assertEquals(305L, sigmaOf(p, POOL_A), "pool A σ = Σ delegators (utxo + reward)");
    assertEquals(50L, sigmaOf(p, POOL_B), "pool B σ");

    // Network state (pots) is available from the seed for the network-state route.
    assertTrue(p.pots().isPresent(), "pots seeded");
    assertEquals(2_000L, p.pots().orElseThrow().reserves());
    assertEquals(
        MAX_SUPPLY - 2_000L, p.circulation().orElseThrow(), "circulation = maxSupply − reserves");
    assertEquals(5L, p.rewardBalanceOf(key(0x11)), "seeded reward balance");
  }

  @Test
  void recordsTheBlockIssuerAndRotatesBlockCountsAtTheBoundary() {
    // Reward-evolution mode (1/f = 20, epoch length = EPOCH): the block issuer is counted per pool
    // and the counts rotate at the boundary (the reward-calc input). The exact reward math is
    // pinned
    // by ledger-conway's SyntheticSigmaExactnessTest / LedgerStateCrossCheckIT; here we prove the
    // projection drives recordBlock + the reward tick.
    LedgerState ls = seededLedger();
    LedgerAccountingProjection p =
        new LedgerAccountingProjection(ls, EPOCH_OF, MAX_SUPPLY, 8, 20L, EPOCH);
    String poolAHex = HEX.formatHex(POOL_A);
    String poolBHex = HEX.formatHex(POOL_B);

    // Two epoch-300 blocks produced by pool A.
    p.apply(blockWithIssuer(30_000, 0xA1, 1, POOL_A));
    p.apply(blockWithIssuer(30_001, 0xA2, 2, POOL_A));
    assertEquals(2L, ls.blocksThisEpochOf(poolAHex), "both blocks counted for pool A");

    // A pool-B block in epoch 301 crosses the boundary: the epoch-300 counts rotate to "prev".
    p.apply(blockWithIssuer(30_100, 0xB1, 3, POOL_B));
    assertEquals(2L, ls.blocksPrevEpochOf(poolAHex), "epoch-300 pool-A blocks rotated to prev");
    assertEquals(1L, ls.blocksThisEpochOf(poolBHex), "the epoch-301 block counted for pool B");
    assertEquals(0L, ls.blocksThisEpochOf(poolAHex), "pool A's current-epoch count reset");

    // A block whose issuer was not captured (empty) is not counted.
    p.apply(block(30_101, 0xC1, 4));
    assertEquals(1L, ls.blocksThisEpochOf(poolBHex), "a no-issuer block is not counted");
  }

  // ---- BUG-1: contiguity guard + degraded (frozen) state -------------------------------------

  @Test
  void aContiguousForwardFoldStillWorksAndIsNotDegraded() {
    LedgerAccountingProjection p =
        new LedgerAccountingProjection(seededLedger(), EPOCH_OF, MAX_SUPPLY, 8);
    p.apply(block(30_000, 0xA1, 1, produce(0xA1, 0x11, 100L)));
    p.apply(block(30_001, 0xA2, 2, produce(0xA2, 0x22, 200L)));
    p.apply(block(30_002, 0xA3, 3));
    assertFalse(p.isDegraded(), "a contiguous fold never degrades");
    assertEquals(300L, p.utxoStakeOf(key(0x11)) + p.utxoStakeOf(key(0x22)), "both produces folded");
    assertEquals(block(30_002, 0xA3, 3).point(), p.tip().orElseThrow(), "tip advanced normally");
  }

  @Test
  void aNonContiguousForwardBlockDegradesAndIsNotFolded() {
    LedgerAccountingProjection p =
        new LedgerAccountingProjection(seededLedger(), EPOCH_OF, MAX_SUPPLY, 8);
    IngestBlock b1 = block(30_000, 0xA1, 1, produce(0xA1, 0x11, 100L));
    p.apply(b1);
    assertEquals(100L, p.utxoStakeOf(key(0x11)), "b1 folded");

    // A live follow that resumed from a HIGHER index tip (after a short catch-up) delivers block 5
    // at tip block 1 — a gap of (1, 5]. Folding it would silently skip blocks 2..4.
    IngestBlock gap = block(30_050, 0xB9, 5, produce(0xB9, 0x22, 999L));
    p.apply(gap);

    assertTrue(p.isDegraded(), "the gap froze the projection");
    assertTrue(p.degradedReason().isPresent(), "a reason is recorded");
    assertEquals(b1.point(), p.tip().orElseThrow(), "the gap block was NOT folded (tip unchanged)");
    assertEquals(0L, p.utxoStakeOf(key(0x22)), "the gap block's UTxO was NOT applied");
  }

  @Test
  void aDegradedProjectionDropsAllSubsequentForwardBlocksAndRollbacks() {
    LedgerAccountingProjection p =
        new LedgerAccountingProjection(seededLedger(), EPOCH_OF, MAX_SUPPLY, 8);
    IngestBlock b1 = block(30_000, 0xA1, 1, produce(0xA1, 0x11, 100L));
    p.apply(b1);
    p.apply(block(30_050, 0xB9, 5)); // gap ⇒ degraded
    assertTrue(p.isDegraded());

    // Even a would-be-contiguous block (2) is now dropped — the projection stays frozen at b1.
    p.apply(block(30_001, 0xA2, 2, produce(0xA2, 0x22, 200L)));
    assertEquals(b1.point(), p.tip().orElseThrow(), "still frozen at b1 after a further apply");
    assertEquals(0L, p.utxoStakeOf(key(0x22)), "the further block was not folded either");

    // A rollback is also dropped (frozen): the tip does not move.
    p.rollbackTo(b1.point());
    assertEquals(b1.point(), p.tip().orElseThrow(), "a degraded projection does not roll back");
    assertEquals(100L, p.utxoStakeOf(key(0x11)), "b1's state is intact");
  }

  // ---- #60: hand off to the live follow (unfreeze the contiguity guard, keep the tip) -----------

  @Test
  void handOffToLiveFollowReEstablishesContiguitySoTheLiveFollowCanAdvanceTheTip() {
    // A relay catch-up landed the projection one block short of the index tip (a near-tip reorg).
    // Instead of degrading, the wiring hands off: the tip stays put but the contiguity guard is
    // re-armed afresh, so the live follow's next block advances the projection instead of freezing
    // it (task #60 — the bug was a projection frozen ~1 block back forever).
    LedgerAccountingProjection p =
        new LedgerAccountingProjection(seededLedger(), EPOCH_OF, MAX_SUPPLY, 8);
    IngestBlock b1 = block(30_000, 0xA1, 1, produce(0xA1, 0x11, 100L));
    p.apply(b1);
    IngestBlock b2 = block(30_001, 0xA2, 2, produce(0xA2, 0x22, 200L));
    p.apply(b2); // T' = block 2, the last folded point

    p.handOffToLiveFollow();
    assertFalse(p.isDegraded(), "a hand-off does NOT degrade the projection");
    assertEquals(b2.point(), p.tip().orElseThrow(), "the tip is left in place for the live follow");

    // The live follow resumes and delivers the index's own next block; it folds and the tip
    // advances (stale:false) — the projection is not frozen.
    IngestBlock b3 = block(30_002, 0xA3, 3, produce(0xA3, 0x33, 300L));
    p.apply(b3);
    assertFalse(p.isDegraded(), "the live follow advanced the handed-off projection");
    assertEquals(b3.point(), p.tip().orElseThrow(), "the tip reached the live block");
    assertEquals(300L, p.utxoStakeOf(key(0x33)), "the live-follow block folded");
  }

  @Test
  void handOffIsRejectedOnADegradedOrUnfoldedProjection() {
    // A genuine degrade (a fold exception — #55 — or a divergence far below the tip) must NEVER be
    // silently un-degraded via a hand-off.
    LedgerAccountingProjection degraded =
        new LedgerAccountingProjection(seededLedger(), EPOCH_OF, MAX_SUPPLY, 8);
    degraded.apply(block(30_000, 0xA1, 1, produce(0xA1, 0x11, 100L)));
    degraded.markDegraded("unrecoverable");
    assertThrows(
        IllegalStateException.class,
        degraded::handOffToLiveFollow,
        "cannot hand a degraded projection off to the live follow");

    // Nor an unfolded projection (no tip to hand off from).
    LedgerAccountingProjection unfolded =
        new LedgerAccountingProjection(seededLedger(), EPOCH_OF, MAX_SUPPLY, 8);
    assertThrows(
        IllegalStateException.class,
        unfolded::handOffToLiveFollow,
        "cannot hand off an unfolded projection");
  }

  // ---- #58: a re-delivered relay overlap (blockNo <= lastBlockNo) is skipped, not degraded
  // -------

  @Test
  void aReDeliveredOverlapBlockIsSkippedAndNeitherDegradesNorRefolds() {
    // A relay catch-up whose intersect landed behind the projection tip re-streams already-folded
    // blocks (blockNo <= lastBlockNo). Each is an immutable, already-applied block in the settled
    // range, so it must be SKIPPED (not degrade the projection, not re-fold its txs).
    LedgerAccountingProjection p =
        new LedgerAccountingProjection(seededLedger(), EPOCH_OF, MAX_SUPPLY, 8);
    p.apply(block(30_000, 0xA1, 1, produce(0xA1, 0x11, 100L)));
    IngestBlock b2 = block(30_001, 0xA2, 2, produce(0xA2, 0x22, 200L));
    p.apply(b2);

    // Re-deliver blocks 1 and 2 (the overlap) carrying a poison produce to key(0x55) — if wrongly
    // re-folded, that credential's UTxO stake would appear; skipped, it stays zero.
    p.apply(block(30_000, 0xA1, 1, produce(0xA1, 0x11, 100L), produce(0xC0, 0x55, 999L)));
    p.apply(block(30_001, 0xA2, 2, produce(0xA2, 0x22, 200L), produce(0xC1, 0x55, 999L)));

    assertFalse(p.isDegraded(), "a re-delivered overlap does NOT degrade the projection");
    assertEquals(b2.point(), p.tip().orElseThrow(), "the tip stayed at the frontier (block 2)");
    assertEquals(0L, p.utxoStakeOf(key(0x55)), "no overlap block was re-folded");
    assertEquals(
        200L, p.utxoStakeOf(key(0x22)), "block 2's original produce is intact (not doubled)");

    // Contiguity resumes at block 3 (== lastBlockNo+1): folding continues to the live tip.
    IngestBlock b3 = block(30_002, 0xA3, 3, produce(0xA3, 0x33, 50L));
    p.apply(b3);
    assertFalse(p.isDegraded(), "folding resumes past the overlap");
    assertEquals(b3.point(), p.tip().orElseThrow(), "block 3 folded — reached the live tip");
    assertEquals(50L, p.utxoStakeOf(key(0x33)), "block 3's produce folded");
  }

  // ---- #53: the dropped Byron-EBB gap is tolerated, a real mid-chain gap still degrades ---------

  @Test
  void aByronEbbBoundaryGapIsToleratedAndKeepsFolding() {
    // A Byron EBB (dropped by MultiEraBlockDecoder) makes the fold see block N then N+2 across a
    // Byron epoch boundary. With EPOCH_OF = slot/100 and the seed at epoch 300: b1/b2 are in epoch
    // 300 (blockNo 1,2), the EBB would be blockNo 3 at slot 30_100 (the first slot of epoch 301)
    // and
    // is dropped, so b3 arrives as blockNo 4 in epoch 301 — a +2 gap crossing exactly one epoch.
    LedgerAccountingProjection p =
        new LedgerAccountingProjection(seededLedger(), EPOCH_OF, MAX_SUPPLY, 8);
    p.apply(block(30_000, 0xA1, 1, produce(0xA1, 0x11, 100L)));
    p.apply(block(30_050, 0xA2, 2, produce(0xA2, 0x22, 200L)));

    IngestBlock afterEbb = block(30_100, 0xB1, 4); // blockNo 3 (the EBB) dropped; crosses to ep 301
    p.apply(afterEbb);

    assertFalse(p.isDegraded(), "the dropped-EBB +2 gap at a Byron boundary must NOT degrade");
    assertEquals(afterEbb.point(), p.tip().orElseThrow(), "the post-EBB block folded");
    assertEquals(301L, p.currentEpoch(), "the boundary tick advanced the epoch across the gap");
    assertEquals(
        300L, p.utxoStakeOf(key(0x11)) + p.utxoStakeOf(key(0x22)), "both pre-EBB produces folded");
    // Contiguity resumes from the post-EBB block: N+2 → N+3 folds cleanly.
    p.apply(block(30_101, 0xB2, 5));
    assertFalse(p.isDegraded(), "contiguity resumes at +1 after the tolerated EBB gap");
  }

  @Test
  void aMidChainGapNotAtAByronBoundaryStillDegrades() {
    // A genuine dropped block WITHIN an epoch (no boundary crossing) is a real short-catch-up gap,
    // not an EBB — it must still freeze the projection. Same +2 gap size as the EBB case, but the
    // block stays in epoch 300 (30_000 and 30_002 both → epoch 300), so the EBB signature (a +1
    // epoch advance) does not hold.
    LedgerAccountingProjection p =
        new LedgerAccountingProjection(seededLedger(), EPOCH_OF, MAX_SUPPLY, 8);
    IngestBlock b1 = block(30_000, 0xA1, 1, produce(0xA1, 0x11, 100L));
    p.apply(b1);

    p.apply(block(30_002, 0xB9, 3, produce(0xB9, 0x22, 999L))); // +2 gap, SAME epoch (mid-chain)

    assertTrue(p.isDegraded(), "a mid-chain +2 gap (no epoch crossing) still degrades");
    assertEquals(b1.point(), p.tip().orElseThrow(), "the gap block was NOT folded");
    assertEquals(0L, p.utxoStakeOf(key(0x22)), "the gap block's UTxO was NOT applied");
  }

  @Test
  void isByronEbbGapRecognisesOnlyTheExactEbbSignature() {
    // +2 gap crossing exactly one epoch — the EBB signature (accept).
    assertTrue(
        LedgerAccountingProjection.isByronEbbGap(2, 30_050, 4, 30_100, EPOCH_OF),
        "+2 gap crossing one epoch is the Byron-EBB gap");
    // +2 gap WITHIN one epoch — a real mid-chain dropped block (reject).
    assertFalse(
        LedgerAccountingProjection.isByronEbbGap(2, 30_050, 4, 30_051, EPOCH_OF),
        "+2 gap within one epoch is not an EBB gap");
    // +3 gap crossing one epoch — more than the single EBB is missing (reject).
    assertFalse(
        LedgerAccountingProjection.isByronEbbGap(2, 30_050, 5, 30_100, EPOCH_OF),
        "a larger-than-EBB gap is not tolerated even at a boundary");
    // Contiguous (+1) — not a gap at all (the helper only speaks to the gap branch).
    assertFalse(
        LedgerAccountingProjection.isByronEbbGap(2, 30_050, 3, 30_100, EPOCH_OF),
        "a contiguous +1 block is not an EBB gap");
  }

  @Test
  void aReorgReEstablishesContiguityAfreshSoTheReplacementFrontierFoldsCleanly() {
    // A reorg re-numbers the frontier: after rolling back, the replacement block need not be
    // target.blockNo+1. The guard is re-established afresh from that block, so a legit reorg with a
    // differently-numbered replacement frontier is NOT mistaken for a gap (mirrors the synthetic
    // numbering in Regression_task2122_AccountingAggregateRollback).
    LedgerAccountingProjection p =
        new LedgerAccountingProjection(seededLedger(), EPOCH_OF, MAX_SUPPLY, 8);
    p.apply(block(30_000, 0xA1, 1, produce(0xA1, 0x11, 100L)));
    IngestBlock b2 = block(30_001, 0xA2, 2, produce(0xA2, 0x22, 200L));
    p.apply(b2);
    p.apply(block(30_002, 0xA3, 3));

    p.rollbackTo(b2.point()); // undo block 3; frontier re-numbers
    IngestBlock replacement = block(30_003, 0xC7, 7, produce(0xC7, 0x33, 50L)); // number 7, not 3
    p.apply(replacement);

    assertFalse(p.isDegraded(), "a reorg replacement frontier is not a gap");
    assertEquals(replacement.point(), p.tip().orElseThrow(), "the replacement block folded");
    assertEquals(50L, p.utxoStakeOf(key(0x33)), "its UTxO applied");
    // Contiguity resumes from the replacement: 8 == 7+1 folds, 99 would degrade.
    p.apply(block(30_004, 0xC8, 8));
    assertFalse(p.isDegraded(), "contiguity resumed from the replacement frontier");
  }
}
