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
package com.zw3rk.bean.consensus.runtime;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.TickedLedgerView;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * A14: the view of the state after an epoch transition ({@link LedgerStateTracker#tickedView}) is
 * run with the governance outcome the fold of that boundary takes, answered by a question that
 * changes nothing, so its treasury is the one the boundary leaves even while proposals are pending.
 *
 * <p>The rule the treasury serves: {@code validateTreasuryValue} compares a declared {@code
 * current_treasury_value} with {@code casTreasury} of the ticked ledger (cardano-ledger {@code
 * a8202cd7f3} {@code eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:380, :458-470};
 * relays {@code cardano-ledger-conway-1.22.1.0} {@code :394, :472-484}). EPOCH moves it twice for
 * governance: {@code applyEnactedWithdrawals} pays each enacted withdrawal whose account is
 * registered out of it ({@code Conway/Rules/Epoch.hs:213-246, :303-304}; relays {@code :216-249,
 * :307}), and the deposits of removed proposals whose return account is not registered go into it
 * ({@code returnProposalDeposits}, {@code :183-205, :331-354}; relays {@code :186-208, :334-357}).
 *
 * <p>The state: epoch 3, 100-slot epochs; pool A made every block of epoch 2 and pays its leader
 * reward to {@code K}. Two proposals are pending: {@code X} returns its deposit to {@code P}, which
 * is registered, and {@code Y} to {@code Q}, which is not. The boundary into epoch 4 enacts {@code
 * X} (with {@code Y} removed beside it) and a treasury withdrawal of {@link #PAID} to {@code K}.
 */
final class Regression_a14_ticked_view_takes_the_boundarys_governance_outcome {

  private static final long EPOCH = 100;
  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;
  private static final long DEPOSIT_X = 100_000_000_000L;
  private static final long DEPOSIT_Y = 30_000_000_000L;
  private static final long PAID = 1_000_000_000L;

  private static final byte[] POOL_A = filled(28, 0xA1);
  private static final Credential K = key(0x4B);
  private static final Credential P = key(0x50);
  private static final Credential Q = key(0x51);
  private static final Governance.GovActionId X = new Governance.GovActionId(filled(32, 0x77), 0);
  private static final Governance.GovActionId Y = new Governance.GovActionId(filled(32, 0x78), 0);

  /** What the boundary into epoch 4 takes from governance. */
  private static final LedgerStateTracker.BoundaryGovernance OUTCOME =
      new LedgerStateTracker.BoundaryGovernance(List.of(X), List.of(Y), Map.of(K, PAID), List.of());

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
  }

  private static byte[] rewardAccount(Credential c) {
    byte[] account = new byte[29];
    account[0] = (byte) 0xE0;
    System.arraycopy(c.hash(), 0, account, 1, 28);
    return account;
  }

  private static Governance.ProposalProcedure info(long deposit, Credential returnTo) {
    return new Governance.ProposalProcedure(
        deposit, rewardAccount(returnTo), new Governance.GovAction.InfoAction(), Optional.empty());
  }

  private static LedgerState state() {
    LedgerState s = new LedgerState();
    StakeSnapshot snap = new StakeSnapshot(Map.of(K, 1_000_000_000_000L), Map.of(K, POOL_A));
    s.seedSnapshots(snap, snap, snap, 3L);
    s.seedPots(new Pots(7_000_000_000L, 14_999_999_099_000_000L, 0L));
    s.seedRewardParams(new RewardParams(Ratio.of(3, 1000), Ratio.of(1, 5), Ratio.of(3, 10), 150));
    String a = java.util.HexFormat.of().formatHex(POOL_A);
    PoolParameters params =
        new PoolParameters(
            0L,
            170_000_000L,
            Ratio.ZERO,
            K,
            List.of(),
            List.of(),
            Optional.empty(),
            Optional.empty(),
            Optional.empty());
    s.seedPoolParams(Map.of(a, params));
    s.seedCurrentPoolParams(Map.of(a, params));
    s.seedBlocksPrevEpoch(Map.of(a, 30L));
    s.seedRegisteredStake(List.of(K, P)); // Q has no account
    s.seedDelegations(Map.of(K, POOL_A));
    s.seedRewards(Map.of(K, 5_000_000L));
    // Far from expiring: only the enactment returns these deposits at this boundary.
    s.seedProposalDeposits(
        Map.of(X, info(DEPOSIT_X, P), Y, info(DEPOSIT_Y, Q)), Map.of(X, 50L, Y, 50L));
    return s;
  }

  private static LedgerStateTracker tracker() {
    return new LedgerStateTracker(state(), EpochSchedule.fromGenesis(EPOCH), 20, EPOCH, MAX_SUPPLY);
  }

  /** A tracker whose fold takes {@link #OUTCOME}, as the RATIFY monitor's four answers. */
  private static LedgerStateTracker governed(AtomicInteger asked) {
    LedgerStateTracker t = tracker();
    t.setEnactedIdsForEpoch(
        e -> {
          asked.incrementAndGet();
          return OUTCOME.enactedIds();
        });
    t.setRemovedDueToEnactmentForEpoch(
        e -> {
          asked.incrementAndGet();
          return OUTCOME.removedDueToEnactment();
        });
    t.setEnactedTreasuryWithdrawalsForEpoch(
        e -> {
          asked.incrementAndGet();
          return OUTCOME.treasuryWithdrawals();
        });
    t.setEnactedParameterUpdatesForEpoch(
        e -> {
          asked.incrementAndGet();
          return OUTCOME.parameterUpdates();
        });
    return t;
  }

  private static TickedLedgerView.Request request(long slot) {
    return new TickedLedgerView.Request(
        slot, false, List.of(K, P, Q), List.of(K, P, Q), List.of(), List.of());
  }

  private static long treasury(LedgerStateTracker t) {
    return t.ledgerState().pots().orElseThrow().treasury();
  }

  @Test
  void theViewHoldsTheTreasuryTheFoldLeavesWithTheGovernanceOutcome() {
    AtomicInteger viewAsked = new AtomicInteger();
    LedgerStateTracker viewed = governed(viewAsked);
    AtomicInteger queried = new AtomicInteger();
    viewed.setBoundaryGovernance(
        e -> {
          queried.incrementAndGet();
          assertEquals(4, e, "asked for the boundary the view crosses");
          return Optional.of(OUTCOME);
        });
    byte[] before = LedgerStateCheckpointCodec.encode(viewed.ledgerState().snapshot());

    TickedLedgerView view = viewed.tickedView(request(400)).orElseThrow();

    // The fold of the same boundary, taking the same four answers from the live sources.
    LedgerStateTracker folded = governed(new AtomicInteger());
    folded.advanceEpochTo(400);
    // The same boundary with no governance outcome at all.
    LedgerStateTracker bare = tracker();
    bare.advanceEpochTo(400);

    assertTrue(view.governanceInputs());
    assertTrue(view.governanceOutcome(), "the view was run with the boundary's outcome");
    assertEquals(treasury(folded), view.treasury().getAsLong(), "the treasury the fold leaves");
    assertEquals(
        treasury(bare) - PAID + DEPOSIT_Y,
        treasury(folded),
        "the withdrawal left the treasury and Q's unclaimed deposit entered it");
    for (Credential c : List.of(K, P, Q)) {
      assertEquals(
          folded.ledgerState().rewardBalanceOf(c), view.accounts().balanceOf(c), "balance " + c);
    }
    assertEquals(bare.ledgerState().rewardBalanceOf(K) + PAID, view.accounts().balanceOf(K));
    assertEquals(DEPOSIT_X, view.accounts().balanceOf(P), "X's deposit is back with P");

    assertEquals(1, queried.get(), "the side-effect-free question was asked once");
    assertEquals(0, viewAsked.get(), "the fold's own sources were not asked");
    assertEquals(3, viewed.currentEpoch());
    assertArrayEquals(
        before,
        LedgerStateCheckpointCodec.encode(viewed.ledgerState().snapshot()),
        "the view left the state as it was");
  }

  @Test
  void withoutAnAnswerTheViewIsRunWithoutTheOutcomeAndSaysSo() {
    LedgerStateTracker bare = tracker();
    bare.advanceEpochTo(400);

    LedgerStateTracker unanswered = governed(new AtomicInteger());
    unanswered.setBoundaryGovernance(e -> Optional.empty());
    TickedLedgerView view = unanswered.tickedView(request(400)).orElseThrow();
    assertTrue(view.governanceInputs());
    assertFalse(view.governanceOutcome());
    assertEquals(treasury(bare), view.treasury().getAsLong(), "as before A14");

    LedgerStateTracker throwing = governed(new AtomicInteger());
    throwing.setBoundaryGovernance(
        e -> {
          throw new IllegalStateException("no tally");
        });
    view = throwing.tickedView(request(400)).orElseThrow();
    assertFalse(view.governanceOutcome(), "a question that throws leaves the view without it");
    assertEquals(treasury(bare), view.treasury().getAsLong());

    LedgerStateTracker unwired = governed(new AtomicInteger());
    assertFalse(unwired.tickedView(request(400)).orElseThrow().governanceOutcome());
  }

  @Test
  void theOutcomeIsAskedForOneBoundaryOnly() {
    // Two boundaries: the outcome of the second depends on the pulser the first stores.
    AtomicInteger queried = new AtomicInteger();
    LedgerStateTracker t = governed(new AtomicInteger());
    t.setBoundaryGovernance(
        e -> {
          queried.incrementAndGet();
          return Optional.of(OUTCOME);
        });
    TickedLedgerView view = t.tickedView(request(500)).orElseThrow();
    assertEquals(5, view.epoch());
    assertFalse(view.governanceOutcome());
    assertEquals(0, queried.get());
  }

  @Test
  void aTrackerWithoutGovernanceSourcesNeedsNoOutcome() {
    // Nothing governs the fold, so the view without an outcome is already the fold's transition.
    AtomicInteger queried = new AtomicInteger();
    LedgerStateTracker t = tracker();
    t.setBoundaryGovernance(
        e -> {
          queried.incrementAndGet();
          return Optional.of(OUTCOME);
        });
    TickedLedgerView view = t.tickedView(request(400)).orElseThrow();
    assertFalse(view.governanceInputs());
    assertFalse(view.governanceOutcome());
    assertEquals(0, queried.get());
  }
}
