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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolDelegation;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression for <b>#158</b> — the σ false-reject root cause. A governance action's <b>deposit is
 * refunded to its return account</b> when the action is removed at an epoch boundary
 * (enacted/expired/dropped); that credits the return credential's reward balance and so raises its
 * pool's σ. bean tracked proposals for RATIFY but <em>never returned the deposit</em>, so a
 * delegator who tabled a gov action and let it expire was under-counted by the deposit ({@code
 * govActionDeposit} = 100,000 ADA on early Preview). pool1397kpa7's σ fell ~100k short of canonical
 * at epoch 1337 and bean false-rejected the leader's block 4,411,744.
 *
 * <p><b>When a deposit comes back</b> (BEAN-AR2-20260818-10, cardano-ledger {@code 9edd1c66}). The
 * removal test is {@code gasExpiresAfter < reCurrentEpoch} ({@code Conway/Rules/Ratify.hs:357}),
 * and {@code reCurrentEpoch} is the epoch that just <b>completed</b> — one behind the boundary being
 * entered: the RATIFY inputs come from a pulser that {@code setFreshDRepPulsingState eNo} creates at
 * the boundary <em>into</em> {@code eNo} with {@code dpCurrentEpoch = epochNo} ({@code
 * Conway/Rules/Epoch.hs:372}, {@code Conway/Governance.hs}) and that is consumed one boundary later,
 * supplying {@code reCurrentEpoch = dpCurrentEpoch} ({@code Governance/DRepPulser.hs:404}). With
 * {@code gasExpiresAfter = submittedEpoch + govActionLifetime} ({@code Conway/Rules/Gov.hs:417}),
 * <b>an action is removed — and its deposit returned — at the boundary entering {@code
 * expiresAfter + 2}</b>, and is still tabled at {@code expiresAfter + 1}. Upstream pins both
 * directions end to end in {@code Test/Cardano/Ledger/Conway/Imp/EpochSpec.hs}, "Proposals survive
 * multiple epochs without any activity": with {@code ppGovActionLifetime = 4} the proposal survives
 * {@code passNEpochs 5} and is gone only after one more, over the comment {@code -- + 2 epochs to
 * pass to get the desired effect}. bean previously removed at {@code expiresAfter + 1} — one
 * boundary early — which is what the tests below now pin.
 *
 * <p><b>On-chain witness</b> (Preview, Koios): credential {@code 104b7df2…}'s {@code
 * TreasuryWithdrawals} action (deposit {@code 100,000,000,000}, proposed epoch 1303; {@code
 * gasExpiresAfter = 1303 + govActionLifetime(30) = 1333}) is therefore removed — and its deposit
 * returned — <b>entering epoch 1335</b> ({@code 1333 < reCurrentEpoch 1334}). It is the single
 * post-snapshot return bean missed, exactly accounting for the σ gap {@code 100,000,271,293 ≈
 * 100,000,000,000}: the return is applied after SNAP, so it first reaches a <em>frozen</em> σ at
 * epoch 1337 — the epoch of the false-reject. (Koios's {@code dropped_epoch=1335} is the ledger
 * removal; its {@code expired_epoch=1334} is the epoch after {@code gasExpiresAfter}, one before the
 * removal boundary. An earlier reading here had those two the other way round.) The {@code
 * …RealSnapshotIT} (integrationTest) reproduces this on the actual snapshot.
 *
 * <p><b>Synthetic ground truth</b> (no oracle): one delegator D1→pool A with a known
 * UTxO + reward and a known proposal deposit makes the per-pool σ hand-computable. cardano-ledger's
 * EPOCH order is SNAP (freeze the mark) <em>then</em> the gov deposit return ({@code Epoch.hs}), so
 * a return processed entering epoch E is reflected in the <em>next</em> mark, not the one frozen at
 * the same boundary — asserted below (the deposit lands in σ only after the boundary it is returned
 * at).
 */
final class Regression_158_gov_deposit_refund_sigma {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
  }

  private static final byte[] POOL_A = filled(28, 0xAA);
  private static final String POOL_A_HEX = HexFormat.of().formatHex(POOL_A);

  /**
   * The epoch {@link #scenario} seeds as current, and the {@code expiresAfter} the seeded proposals
   * below carry. Their deposits therefore come back at the boundary entering {@code EPOCH_0 + 2}
   * (class javadoc: the removal test runs against the epoch that just <em>completed</em>, so the
   * boundary entering {@code EPOCH_0 + 1} is one too early).
   */
  private static final long EPOCH_0 = 100L;

  /** A CIP-19 base address whose staking credential is {@code key(stakeByte)}. */
  private static byte[] baseAddress(int stakeByte) {
    byte[] a = new byte[57];
    a[0] = 0x00;
    Arrays.fill(a, 1, 29, (byte) 0x11); // payment (irrelevant to stake)
    Arrays.fill(a, 29, 57, (byte) stakeByte);
    return a;
  }

  /** The testnet stake-key reward account (CIP-19 type 14) of {@code key(stakeByte)}. */
  private static byte[] rewardAccount(int stakeByte) {
    byte[] a = new byte[29];
    a[0] = (byte) 0xE0; // type 14 (stake key), network 0 (testnet)
    Arrays.fill(a, 1, 29, (byte) stakeByte);
    return a;
  }

  private static Transaction produce(int txByte, int stakeByte, long coin) {
    return new Transaction(
        filled(32, txByte),
        List.of(),
        List.of(new Transaction.Output(baseAddress(stakeByte), Transaction.Value.ada(coin))),
        0L);
  }

  /** A tx whose only effect is tabling one gov action with {@code deposit}, returning to D1. */
  private static Transaction tableProposal(int txByte, int returnAcctByte, long deposit) {
    return new Transaction(
        filled(32, txByte),
        List.of(),
        List.of(),
        0L,
        0L,
        0L,
        com.zw3rk.bean.ledger.conway.Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(),
        -1,
        0L,
        List.of(),
        List.of(),
        List.of(),
        true,
        new Governance.TxGovernance(
            List.of(
                new Governance.ProposalProcedure(
                    deposit, rewardAccount(returnAcctByte), new Governance.GovAction.InfoAction())),
            Map.of()));
  }

  private static PoolParameters pp(int rewardAcctByte) {
    return new PoolParameters(
        1_000L, 340L, Ratio.of(1, 50), key(rewardAcctByte), List.of(key(0x77)));
  }

  /**
   * D1=key(0x11) registered + delegated to pool A; UTxO 100, reward 5; currentEpoch seeded {@link
   * #EPOCH_0}.
   */
  private static LedgerState scenario() {
    LedgerState s = new LedgerState();
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(key(0x11)),
            List.of(),
            List.of(new PoolRegistration(POOL_A, filled(32, 0xBA), pp(0x91))),
            List.of()));
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(new PoolDelegation(key(0x11), POOL_A)),
            List.of(),
            List.of(),
            List.of(),
            List.of()));
    s.applyTransaction(produce(0xA1, 0x11, 100L));
    s.seedRewards(Map.of(key(0x11), 5L));
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    s.seedSnapshots(empty, empty, empty, EPOCH_0);
    return s;
  }

  private static long sigmaOf(LedgerState s, byte[] poolId) {
    return s.poolDistributionForEpoch(s.currentEpoch() + 1).orElseThrow().pools().stream()
        .filter(p -> Arrays.equals(p.poolId(), poolId))
        .mapToLong(PoolDistribution.PoolStake::stakeNumerator)
        .findFirst()
        .orElse(0L);
  }

  @Test
  void expiredSeededProposalDepositIsRefundedToTheReturnAccountSigma() {
    LedgerState s = scenario();
    // D1 tabled a gov action with a 1000 deposit; expiresAfter = EPOCH_0, so it is removed — and
    // the deposit returned — at the boundary entering EPOCH_0 + 2.
    var id = new Governance.GovActionId(filled(32, 0x01), 0);
    s.seedProposalDeposits(
        Map.of(
            id,
            new Governance.ProposalProcedure(
                1000L, rewardAccount(0x11), new Governance.GovAction.InfoAction())),
        Map.of(id, EPOCH_0));

    // Before any boundary: σ has only D1's UTxO + reward = 105 (no refund yet).
    assertEquals(105L, s.liveDelegatedStake(POOL_A_HEX), "pre-boundary: utxo 100 + reward 5");

    // Enter EPOCH_0 + 1: the completed epoch is EPOCH_0, which is not > expiresAfter — the action
    // is still tabled and the deposit is still locked.
    s.tickEpoch();
    assertEquals(
        105L, s.liveDelegatedStake(POOL_A_HEX), "not refunded one boundary early (expiresAfter+1)");

    // Enter EPOCH_0 + 2: SNAP freezes the mark (still 105), THEN the deposit returns (the completed
    // epoch EPOCH_0 + 1 is > expiresAfter).
    s.tickEpoch();
    assertEquals(
        1105L,
        s.liveDelegatedStake(POOL_A_HEX),
        "expired proposal's deposit refunded to D1's reward (5 + 1000)");

    // The refund propagates into the NEXT frozen mark (SNAP-before-return ordering).
    s.tickEpoch();
    assertEquals(1105L, sigmaOf(s, POOL_A), "refunded deposit is in the frozen σ");
  }

  @Test
  void aProposalNotYetExpiredIsNotRefunded() {
    LedgerState s = scenario();
    var id = new Governance.GovActionId(filled(32, 0x02), 0);
    s.seedProposalDeposits(
        Map.of(
            id,
            new Governance.ProposalProcedure(
                1000L, rewardAccount(0x11), new Governance.GovAction.InfoAction())),
        Map.of(id, 200L)); // expires after epoch 200
    s.tickEpoch(); // enter EPOCH_0 + 1 — the completed epoch (100) is not > 200, no refund
    assertEquals(105L, s.liveDelegatedStake(POOL_A_HEX), "unexpired proposal: no refund");
  }

  @Test
  void aProposalTabledLiveIsRefundedWhenItExpires() {
    LedgerState s = scenario();
    s.seedGovActionLifetime(1); // a gov action expires after proposedEpoch + 1
    // currentEpoch is EPOCH_0 (seeded). Table a proposal returning to D1 with deposit 1000.
    s.applyTransaction(tableProposal(0x03, 0x11, 1000L)); // expiresAfter = 100 + 1 = 101
    s.tickEpoch(); // enter 101 — completed epoch 100, not > 101: no refund
    assertEquals(105L, s.liveDelegatedStake(POOL_A_HEX), "live-tabled proposal not yet expired");
    s.tickEpoch(); // enter 102 (= expiresAfter + 1) — completed 101, not > 101: still no refund
    assertEquals(
        105L, s.liveDelegatedStake(POOL_A_HEX), "not refunded one boundary early (expiresAfter+1)");
    s.tickEpoch(); // enter 103 (= expiresAfter + 2) — completed 102 > 101: refund
    assertEquals(
        1105L, s.liveDelegatedStake(POOL_A_HEX), "live-tabled proposal refunded after expiry");
  }

  @Test
  void aRefundedDepositIsNotRefundedTwice() {
    LedgerState s = scenario();
    var id = new Governance.GovActionId(filled(32, 0x04), 0);
    s.seedProposalDeposits(
        Map.of(
            id,
            new Governance.ProposalProcedure(
                1000L, rewardAccount(0x11), new Governance.GovAction.InfoAction())),
        Map.of(id, EPOCH_0));
    s.tickEpoch(); // enter EPOCH_0 + 1 — not yet expired
    s.tickEpoch(); // enter EPOCH_0 + 2 — refund once
    s.tickEpoch(); // enter EPOCH_0 + 3 — must NOT refund again (already removed)
    s.tickEpoch(); // enter EPOCH_0 + 4 — still no double refund
    assertEquals(1105L, s.liveDelegatedStake(POOL_A_HEX), "deposit refunded exactly once");
  }

  // ---- negative / edge / reversibility coverage (rules 4, 8) -----------------------------------

  /**
   * A proposal whose return account is not a valid reward account is skipped (no return, no crash).
   */
  @Test
  void aMalformedReturnAccountIsSkipped() {
    LedgerState s = scenario();
    var id = new Governance.GovActionId(filled(32, 0x05), 0);
    byte[] notARewardAccount =
        filled(29, 0x11); // type nibble 1, not 14/15 ⇒ rewardAccountCredential null
    s.seedProposalDeposits(
        Map.of(
            id,
            new Governance.ProposalProcedure(
                1000L, notARewardAccount, new Governance.GovAction.InfoAction())),
        Map.of(id, EPOCH_0));
    s.tickEpoch(); // enter EPOCH_0 + 1 — not yet the removal boundary
    s.tickEpoch(); // enter EPOCH_0 + 2 — expires here, but the return account is unusable
    assertEquals(105L, s.liveDelegatedStake(POOL_A_HEX), "malformed return account: no return");
  }

  /** A seeded proposal with no recorded expiry is not scheduled for a return (defensive). */
  @Test
  void aSeededProposalWithoutExpiryIsSkipped() {
    LedgerState s = scenario();
    var id = new Governance.GovActionId(filled(32, 0x06), 0);
    s.seedProposalDeposits(
        Map.of(
            id,
            new Governance.ProposalProcedure(
                1000L, rewardAccount(0x11), new Governance.GovAction.InfoAction())),
        Map.of()); // no expiresAfter entry for this id
    for (int i = 0; i < 5; i++) {
      s.tickEpoch();
    }
    assertEquals(105L, s.liveDelegatedStake(POOL_A_HEX), "no expiry ⇒ no return");
  }

  /**
   * A live-tabled proposal is not tracked when govActionLifetime is unseeded (cannot date its
   * expiry).
   */
  @Test
  void aLiveTabledProposalIsNotTrackedWhenLifetimeUnseeded() {
    LedgerState s = scenario(); // seedGovActionLifetime NOT called ⇒ lifetime = -1 (unseeded)
    s.applyTransaction(tableProposal(0x07, 0x11, 1000L));
    for (int i = 0; i < 5; i++) {
      s.tickEpoch();
    }
    assertEquals(
        105L, s.liveDelegatedStake(POOL_A_HEX), "unseeded lifetime ⇒ live proposal untracked");
  }

  /** Two actions tabled in one tx are each tracked and each returned at expiry. */
  @Test
  void multipleProposalsInOneTxAreEachReturned() {
    LedgerState s = scenario();
    s.seedGovActionLifetime(1);
    s.applyTransaction(tableTwoProposals(0x08, 1000L)); // two InfoActions, both returning to D1
    s.tickEpoch(); // enter 101 — completed 100, not > expiresAfter 101
    s.tickEpoch(); // enter 102 (= expiresAfter + 1) — completed 101, still not > 101
    s.tickEpoch(); // enter 103 (= expiresAfter + 2) — both expire, both return
    assertEquals(
        105L + 2000L,
        s.liveDelegatedStake(POOL_A_HEX),
        "both deposits in the tx are returned (5 + 2×1000)");
  }

  /** A script-credential return account (CIP-19 type 15) is credited like a key credential. */
  @Test
  void aScriptCredentialReturnAccountIsCredited() {
    LedgerState s = scenario();
    Credential scriptCred = Credential.scriptHash(filled(28, 0x22));
    // A return credential must be a REGISTERED stake account to be credited — a return to a
    // deregistered account now routes to the treasury (LED-6/B7). Register the script credential so
    // this test still exercises that a type-15 (script) reward account is credited like a key one.
    s.applyStakeCerts(
        new TxStakeCerts(List.of(), List.of(scriptCred), List.of(), List.of(), List.of()));
    var id = new Governance.GovActionId(filled(32, 0x09), 0);
    s.seedProposalDeposits(
        Map.of(
            id,
            new Governance.ProposalProcedure(
                7000L, rewardAccountScript(0x22), new Governance.GovAction.InfoAction())),
        Map.of(id, EPOCH_0));
    assertEquals(0L, s.rewardBalanceOf(scriptCred), "script cred starts with no reward");
    s.tickEpoch(); // enter EPOCH_0 + 1 — not yet the removal boundary
    assertEquals(0L, s.rewardBalanceOf(scriptCred), "not returned one boundary early");
    s.tickEpoch(); // enter EPOCH_0 + 2 — return to the script credential
    assertEquals(
        7000L, s.rewardBalanceOf(scriptCred), "deposit returned to the script return credential");
  }

  /** A boundary deposit return is reversible: a rollback across the boundary undoes it. */
  @Test
  void aDepositReturnIsReversibleOnRollback() {
    LedgerState s = scenario();
    s.enableJournal(10);
    var id = new Governance.GovActionId(filled(32, 0x0A), 0);
    s.seedProposalDeposits(
        Map.of(
            id,
            new Governance.ProposalProcedure(
                1000L, rewardAccount(0x11), new Governance.GovAction.InfoAction())),
        Map.of(id, EPOCH_0));

    // Block A crosses into EPOCH_0 + 1 — the completed epoch is still EPOCH_0, so nothing returns.
    s.beginBlock(new LedgerPoint(101L, filled(32, 0x65)));
    s.tickEpoch();
    s.commitBlock();
    assertEquals(105L, s.liveDelegatedStake(POOL_A_HEX), "nothing returned at expiresAfter + 1");

    // Block B crosses into EPOCH_0 + 2 — the return fires inside this block.
    s.beginBlock(new LedgerPoint(102L, filled(32, 0x66)));
    s.tickEpoch();
    s.commitBlock();
    assertEquals(1105L, s.liveDelegatedStake(POOL_A_HEX), "returned within the block");

    s.rollbackTo(new LedgerPoint(101L, filled(32, 0x65))); // undo block B, keep block A
    assertEquals(
        105L,
        s.liveDelegatedStake(POOL_A_HEX),
        "rollback undoes the deposit return (reward + tracking)");

    // …and re-applying the same boundary returns it again (the proposal was re-tabled by the undo).
    s.beginBlock(new LedgerPoint(102L, filled(32, 0x66)));
    s.tickEpoch();
    s.commitBlock();
    assertEquals(
        1105L, s.liveDelegatedStake(POOL_A_HEX), "re-applied boundary returns the deposit again");
  }

  /** Two InfoAction proposals in one tx, both returning to D1's reward account. */
  private static Transaction tableTwoProposals(int txByte, long deposit) {
    var proposal =
        new Governance.ProposalProcedure(
            deposit, rewardAccount(0x11), new Governance.GovAction.InfoAction());
    return new Transaction(
        filled(32, txByte),
        List.of(),
        List.of(),
        0L,
        0L,
        0L,
        com.zw3rk.bean.ledger.conway.Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(),
        -1,
        0L,
        List.of(),
        List.of(),
        List.of(),
        true,
        new Governance.TxGovernance(List.of(proposal, proposal), Map.of()));
  }

  /**
   * The testnet <em>script</em> reward account (CIP-19 type 15) of {@code scriptHash(stakeByte)}.
   */
  private static byte[] rewardAccountScript(int stakeByte) {
    byte[] a = new byte[29];
    a[0] = (byte) 0xF0; // type 15 (stake script), network 0 (testnet)
    Arrays.fill(a, 1, 29, (byte) stakeByte);
    return a;
  }

  // ---- #31: enacted-action return timing (return at enactment, not late at expiry) -------------

  @Test
  void anEnactedActionDepositReturnsImmediatelyNotAgainAtExpiry() {
    LedgerState s = scenario();
    var id = new Governance.GovActionId(filled(32, 0x0B), 0);
    s.seedProposalDeposits(
        Map.of(
            id,
            new Governance.ProposalProcedure(
                1000L, rewardAccount(0x11), new Governance.GovAction.InfoAction())),
        Map.of(id, EPOCH_0)); // would otherwise expire entering EPOCH_0 + 2
    // Enacted now — cardano-ledger returns the deposit at enactment, not at the expiry epoch.
    s.returnEnactedProposalDeposits(List.of(id));
    assertEquals(
        1105L, s.liveDelegatedStake(POOL_A_HEX), "enacted deposit returned immediately (5 + 1000)");
    // Past its expiresAfter the expiry path must NOT return it again — it was removed at enactment.
    s.tickEpoch(); // enter EPOCH_0 + 1
    s.tickEpoch(); // enter EPOCH_0 + 2 — the boundary the expiry path would have returned at
    s.tickEpoch(); // enter EPOCH_0 + 3
    assertEquals(
        1105L, s.liveDelegatedStake(POOL_A_HEX), "no double-return at the expiry boundary");
  }

  @Test
  void returningANonTrackedEnactedActionIsANoOp() {
    LedgerState s = scenario();
    s.returnEnactedProposalDeposits(List.of(new Governance.GovActionId(filled(32, 0x0C), 0)));
    assertEquals(105L, s.liveDelegatedStake(POOL_A_HEX), "unknown action id: nothing returned");
  }

  /**
   * The enacted return is <b>journaled</b> too — a rollback across the enact boundary undoes it.
   * This is precisely what makes the {@code LedgerStateTracker} wiring correct: the return runs
   * inside {@code advanceEpochTo}'s {@code beginBlock}/{@code commitBlock} frame, so a reorg
   * reverts it. A naive post-commit callback would credit the reward <em>outside</em> the frame
   * (its {@code recordUndo} a no-op), leaving the deposit returned after a reorg — asymmetric with
   * the expiry return and a σ corruption across the boundary.
   */
  @Test
  void anEnactedReturnIsReversibleOnRollback() {
    LedgerState s = scenario();
    s.enableJournal(10);
    var id = new Governance.GovActionId(filled(32, 0x0D), 0);
    s.seedProposalDeposits(
        Map.of(
            id,
            new Governance.ProposalProcedure(
                1000L, rewardAccount(0x11), new Governance.GovAction.InfoAction())),
        Map.of(id, EPOCH_0));

    s.beginBlock(new LedgerPoint(101L, filled(32, 0x65)));
    s.returnEnactedProposalDeposits(List.of(id)); // enacted within this block
    s.commitBlock();
    assertEquals(
        1105L, s.liveDelegatedStake(POOL_A_HEX), "enacted return within the block (5 + 1000)");

    s.rollbackTo(new LedgerPoint(0L, filled(32, 0x00))); // reorg the enact block away
    assertEquals(
        105L,
        s.liveDelegatedStake(POOL_A_HEX),
        "rollback undoes the enacted return (reward un-credited + action re-tabled)");

    // Re-tabled by the undo ⇒ re-enacting returns it again (not a stale no-op).
    s.beginBlock(new LedgerPoint(101L, filled(32, 0x65)));
    s.returnEnactedProposalDeposits(List.of(id));
    s.commitBlock();
    assertEquals(
        1105L,
        s.liveDelegatedStake(POOL_A_HEX),
        "re-enacted after rollback returns the deposit again");
  }
}
