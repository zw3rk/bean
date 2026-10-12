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
import com.zw3rk.bean.ledger.conway.FutureStakePool;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Relay;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.TickedLedgerView;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * FS-J2: {@link LedgerStateTracker#tickedView} shows the state after an epoch transition by running
 * the fold's own transition ({@code advanceEpochTo}) and undoing it. Two things are pinned here:
 * the view holds what the real transition leaves (reward payout, pool reaping with its deposit
 * refund, expired proposal deposits, treasury), and taking the view leaves the tracker exactly as
 * it was (checkpoint bytes, relay hints, and the result of the fold that follows).
 *
 * <p>The state: epoch 3, 100-slot epochs. Pool A made every block of the previous epoch and pays
 * its leader reward to {@code K}. Pool B retires at the boundary into epoch 4 and its deposit goes
 * back to {@code R}. {@code U} is pool A's delegator but not a registered account. A proposal whose
 * deposit returns to {@code P} expires at the same boundary.
 */
final class Regression_fs_j2_ticked_view_is_the_folds_own_transition {

  private static final HexFormat HEX = HexFormat.of();
  private static final long EPOCH = 100;
  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;
  private static final long POOL_DEPOSIT = 500_000_000L;
  private static final long PROPOSAL_DEPOSIT = 100_000_000_000L;

  private static final byte[] POOL_A = filled(28, 0xA1);
  private static final byte[] POOL_B = filled(28, 0xB2);
  private static final byte[] POOL_C = filled(28, 0xC3);
  private static final String A = HEX.formatHex(POOL_A);
  private static final String B = HEX.formatHex(POOL_B);
  private static final String C = HEX.formatHex(POOL_C);
  private static final byte[] VRF_A = filled(32, 0x0A);
  private static final byte[] VRF_B = filled(32, 0x0B);
  private static final byte[] VRF_C = filled(32, 0x0C);
  private static final byte[] VRF_C_NEXT = filled(32, 0x1C);

  private static final Credential K = key(0x4B);
  private static final Credential R = key(0x52);
  private static final Credential U = key(0x55);
  private static final Credential P = key(0x50);
  private static final Credential NOBODY = key(0x4E);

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

  private static PoolParameters params(Credential rewardAccount, List<Relay> relays) {
    return new PoolParameters(
        0L,
        170_000_000L,
        Ratio.ZERO,
        rewardAccount,
        List.of(),
        relays,
        Optional.empty(),
        Optional.empty(),
        Optional.empty());
  }

  private static List<Relay> relay(int port) {
    return List.of(new Relay.Address(new byte[] {10, 0, 0, 1}, port));
  }

  private static LedgerState state() {
    LedgerState s = new LedgerState();
    Map<Credential, Long> stake = Map.of(K, 1_000_000_000_000L, U, 1_000_000_000_000L);
    Map<Credential, byte[]> delegations = Map.of(K, POOL_A, U, POOL_A);
    StakeSnapshot snap = new StakeSnapshot(stake, delegations);
    s.seedSnapshots(snap, snap, snap, 3L);
    s.seedPots(new Pots(7_000_000_000L, 14_999_999_099_000_000L, 0L));
    s.seedRewardParams(new RewardParams(Ratio.of(3, 1000), Ratio.of(1, 5), Ratio.of(3, 10), 150));
    s.seedPoolVrfKeys(Map.of(A, VRF_A, B, VRF_B, C, VRF_C));
    s.seedPoolParams(
        Map.of(A, params(K, relay(3001)), B, params(R, relay(3002)), C, params(K, relay(3003))));
    s.seedCurrentPoolParams(
        Map.of(A, params(K, relay(3001)), B, params(R, relay(3002)), C, params(K, relay(3003))));
    s.seedPoolRelays(Map.of(A, relay(3001), B, relay(3002), C, relay(3003)));
    s.seedBlocksPrevEpoch(Map.of(A, 30L));
    s.seedRegisteredStake(List.of(K, R, P));
    // U delegated when the go snapshot was taken and has no account now: not registered.
    s.seedDelegations(Map.of(K, POOL_A));
    s.seedRewards(Map.of(K, 5_000_000L, R, 1_000_000L));
    s.seedPoolDeposit(POOL_DEPOSIT);
    s.seedPendingRetirements(Map.of(B, 4L));
    // Pool C re-registered with a new VRF key and new relays; the boundary activates them.
    s.seedFutureStakePools(Map.of(C, new FutureStakePool(VRF_C_NEXT, params(K, relay(4003)))));
    Governance.GovActionId proposal = new Governance.GovActionId(filled(32, 0x77), 0);
    s.seedProposalDeposits(
        Map.of(
            proposal,
            new Governance.ProposalProcedure(
                PROPOSAL_DEPOSIT,
                rewardAccount(P),
                new Governance.GovAction.InfoAction(),
                Optional.empty())),
        Map.of(proposal, 2L)); // removed entering epoch 2 + 2 = 4
    return s;
  }

  private static LedgerStateTracker tracker(LedgerState s) {
    return new LedgerStateTracker(s, EpochSchedule.fromGenesis(EPOCH), 20, EPOCH, MAX_SUPPLY);
  }

  private static TickedLedgerView.Request request(long slot) {
    return new TickedLedgerView.Request(
        slot,
        false,
        List.of(K, R, U, P, NOBODY),
        List.of(K, R, U, P),
        List.of(A, B, C),
        List.of(
            new TickedLedgerView.VrfQuery(HEX.formatHex(VRF_B), A),
            new TickedLedgerView.VrfQuery(HEX.formatHex(VRF_C), A),
            new TickedLedgerView.VrfQuery(HEX.formatHex(VRF_C_NEXT), A)));
  }

  private static byte[] checkpoint(LedgerStateTracker t) {
    return LedgerStateCheckpointCodec.encode(t.ledgerState().snapshot());
  }

  @Test
  void theViewHoldsWhatTheFoldsOwnTransitionLeaves() {
    LedgerStateTracker viewed = tracker(state());
    LedgerStateTracker folded = tracker(state());

    TickedLedgerView view = viewed.tickedView(request(400)).orElseThrow();
    folded.advanceEpochTo(400); // the transition the fold of the block at slot 400 runs

    assertEquals(3, view.fromEpoch());
    assertEquals(4, view.epoch());
    assertEquals(4, folded.currentEpoch());
    LedgerState after = folded.ledgerState();

    // The reward of the boundary is in K's balance, on top of what it held.
    long paid = after.rewardBalanceOf(K) - 5_000_000L;
    assertTrue(paid > 0, "the fixture pays K a reward at the boundary");
    for (Credential c : List.of(K, R, U, P, NOBODY)) {
      assertEquals(after.isRegistered(c), view.accounts().isRegistered(c), "registered " + c);
      assertEquals(after.rewardBalanceOf(c), view.accounts().balanceOf(c), "balance of " + c);
    }
    // Pool B's deposit went back to R, and the expired proposal's deposit to P.
    assertEquals(1_000_000L + POOL_DEPOSIT, view.accounts().balanceOf(R));
    assertEquals(PROPOSAL_DEPOSIT, view.accounts().balanceOf(P));
    // U is in the go snapshot but has no account: nothing to credit.
    assertFalse(view.accounts().isRegistered(U));

    // Pool B is reaped; A and C stay. The staged VRF key of C is the active one now.
    assertTrue(view.certState().isPoolRegistered(A));
    assertFalse(view.certState().isPoolRegistered(B), "the boundary retires pool B");
    assertTrue(view.certState().isPoolRegistered(C));
    assertEquals(
        HEX.formatHex(VRF_C_NEXT),
        view.certState().poolVrfKeyHashes().get(C),
        "the boundary activates C's staged VRF key");
    assertEquals(
        Optional.empty(),
        view.vrfOwners().get(new TickedLedgerView.VrfQuery(HEX.formatHex(VRF_B), A)),
        "B's VRF key is free once B is reaped");
    assertEquals(
        Optional.of(C),
        view.vrfOwners().get(new TickedLedgerView.VrfQuery(HEX.formatHex(VRF_C_NEXT), A)));
    assertEquals(
        after.poolVrfKeyHashOwner(HEX.formatHex(VRF_C), A),
        view.vrfOwners().get(new TickedLedgerView.VrfQuery(HEX.formatHex(VRF_C), A)));

    assertEquals(after.pots().orElseThrow().treasury(), view.treasury().getAsLong());
    assertTrue(view.treasury().getAsLong() > 7_000_000_000L, "the reward update fed the treasury");
    assertFalse(view.governanceInputs(), "no governance source is wired on this tracker");
    assertEquals(java.util.Set.of(P), view.governancePendingAccounts());
  }

  @Test
  void takingTheViewLeavesTheTrackerAsItWas() {
    LedgerStateTracker t = tracker(state());
    LedgerState s = t.ledgerState();
    byte[] before = checkpoint(t);

    assertTrue(t.tickedView(request(400)).isPresent());

    assertArrayEquals(before, checkpoint(t), "the checkpoint bytes are the ones from before");
    assertEquals(3, t.currentEpoch());
    assertEquals(5_000_000L, s.rewardBalanceOf(K));
    assertEquals(1_000_000L, s.rewardBalanceOf(R));
    assertEquals(0L, s.rewardBalanceOf(P));
    assertTrue(s.isPoolRegistered(B), "pool B is still registered: the reaping was undone");
    assertEquals(Map.of(B, 4L), s.pendingRetirements());
    assertEquals(1, s.futureStakePools().size(), "the staged re-registration is still staged");
    assertArrayEquals(VRF_C, s.poolVrfKeyHash(C).orElseThrow());
    assertEquals(1, s.proposalDeposits().size());
    assertEquals(7_000_000_000L, s.pots().orElseThrow().treasury());
    // The relay hints are written outside the journal; the dry run puts them back itself.
    assertEquals(relay(3003), s.relaysOf(C), "C's relays are the ones before the activation");
    // The boundary into epoch 4 retires B and activates C's staged re-registration. B's retirement
    // is not due at an earlier boundary; a staged re-registration is activated by the next
    // boundary whatever its epoch.
    assertEquals(java.util.Set.of(B, C), t.poolsChangedAtBoundary(4));
    assertEquals(java.util.Set.of(C), t.poolsChangedAtBoundary(3));
  }

  @Test
  void theFoldGivesTheSameStateWhetherOrNotAViewWasTakenBefore() {
    LedgerStateTracker judged = tracker(state());
    LedgerStateTracker plain = tracker(state());

    judged.tickedView(request(400)).orElseThrow();
    judged.tickedView(request(401)).orElseThrow(); // a second view changes nothing either
    judged.advanceEpochTo(400);
    plain.advanceEpochTo(400);

    assertArrayEquals(checkpoint(plain), checkpoint(judged));
    assertEquals(plain.ledgerState().relaysOf(C), judged.ledgerState().relaysOf(C));
    assertEquals(relay(4003), judged.ledgerState().relaysOf(C));
  }

  @Test
  void theViewAsksNoGovernanceSourceAndRunsNoBoundaryHook() {
    LedgerStateTracker t = tracker(state());
    AtomicInteger asked = new AtomicInteger();
    AtomicInteger hooks = new AtomicInteger();
    t.setEnactedIdsForEpoch(
        e -> {
          asked.incrementAndGet();
          return List.of();
        });
    t.setRemovedDueToEnactmentForEpoch(
        e -> {
          asked.incrementAndGet();
          return List.of();
        });
    t.setEnactedParameterUpdatesForEpoch(
        e -> {
          asked.incrementAndGet();
          return List.of();
        });
    t.setEnactedTreasuryWithdrawalsForEpoch(
        e -> {
          asked.incrementAndGet();
          return Map.of();
        });
    t.setAfterEpochTick(e -> hooks.incrementAndGet());
    t.setEpochBoundaryObserver((epoch, slot, update) -> hooks.incrementAndGet());

    TickedLedgerView view = t.tickedView(request(400)).orElseThrow();

    assertEquals(0, asked.get(), "the RATIFY monitor stores a freeze when it is asked: not asked");
    assertEquals(0, hooks.get());
    assertTrue(view.governanceInputs(), "the view says the fold takes inputs it left out");

    t.advanceEpochTo(400);
    assertEquals(4, asked.get(), "the fold asks each source once, as before");
    assertEquals(2, hooks.get(), "and runs both hooks");
  }

  @Test
  void thereIsNoViewWithoutABoundaryToCrossOrWithoutASchedule() {
    LedgerStateTracker t = tracker(state());
    assertEquals(Optional.empty(), t.tickedView(request(399)), "slot 399 is in epoch 3");
    assertEquals(Optional.empty(), t.tickedView(request(250)), "an earlier epoch");

    LedgerState unscheduled = state();
    byte[] before = LedgerStateCheckpointCodec.encode(unscheduled.snapshot());
    LedgerStateTracker none = new LedgerStateTracker(unscheduled, null);
    assertEquals(Optional.empty(), none.tickedView(request(400)));
    assertArrayEquals(before, LedgerStateCheckpointCodec.encode(unscheduled.snapshot()));
  }
}
