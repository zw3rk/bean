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

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.node.sync.SyntheticConwayChain;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * WS25 Medium 1. Conway SNAP is before the deposit return ({@code Epoch.hs:289} then {@code
 * :331-333} at cardano-ledger {@code a8202cd7f3}), and {@code setFreshDRepPulsingState} is after
 * the return ({@code :376}). The pulser stored for the entering epoch must therefore include a
 * deposit credited to a DRep-delegated reward account at that boundary. The governance snapshot
 * itself does not change.
 */
final class Regression_ws30_conway_freeze_stake {

  private static final long DEPOSIT = 1_000_000L;
  private static final long EXPIRES_AFTER = 100L;
  private static final EpochSchedule EPOCHS = new EpochSchedule(100, 0, 0, 100);
  private static final byte[] PPARAMS = HexFormat.of().parseHex("8d000000000000000000000000820a00");

  @Test
  void depositReturnedAtTheBoundaryIsInTheFreezeDRepStake() {
    Credential staker = key((byte) 0x11);
    Credential drepCred = key((byte) 0x22);
    DRep drep = new DRep.Credentialed(drepCred);
    byte[] pool = filled(28, 0x33);
    GovActionId id = new GovActionId(filled(32, 0x44), 0);

    LedgerState ledger = new LedgerState();
    ledger.setLeiosPrototype(LeiosPrototype.NONE);
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ledger.seedSnapshots(empty, empty, empty, 0L);
    ledger.seedPots(new Pots(0L, 0L, 0L));
    ledger.seedDelegations(Map.of(staker, pool));
    ledger.seedProposalDeposits(
        Map.of(
            id,
            new Governance.ProposalProcedure(
                DEPOSIT, rewardAccount(staker), new Governance.GovAction.InfoAction())),
        Map.of(id, EXPIRES_AFTER));

    VoteDelegationState delegation =
        VoteDelegationState.restore(Map.of(staker, drep), Set.of(drepCred));
    RatifyMonitor monitor =
        new RatifyMonitor(
            EPOCHS,
            0L,
            GovRelation.ROOT,
            () -> GovState.EMPTY,
            () -> delegation,
            c -> ledger.utxoStakeOf(c) + ledger.rewardBalanceOf(c),
            Map::of,
            () -> PPARAMS,
            epoch ->
                new Inputs(
                    new DRepStakeDistribution(Map.of()),
                    cred -> false,
                    List.of(),
                    0L,
                    new CommitteeState(List.of(), Ratio.ZERO, false, false),
                    ignored -> EXPIRES_AFTER,
                    GovernanceEnactment.UNBOUNDED_TREASURY));

    LedgerStateTracker tracker = new LedgerStateTracker(ledger, EPOCHS);
    // Production wires the monitor as the id source and as the post-tick stake refresh.
    // The id is forced so this test isolates the stake read from the tally. Calling
    // enactedIdsForEpoch still stores the pre-return freeze, which is what the refresh rewrites.
    tracker.setEnactedIdsForEpoch(
        epoch -> {
          monitor.enactedIdsForEpoch(epoch);
          return List.of(id);
        });
    tracker.setRemovedDueToEnactmentForEpoch(epoch -> List.of());
    tracker.setAfterEpochTick(monitor::refreshFreezeStake);

    // The follow sink captures governance before the block is folded.
    monitor.captureGovernanceBeforeCrossingBlock(1L);
    byte[] block =
        SyntheticConwayChain.block(1, EPOCHS.firstSlotOf(1), filled(32, 1), 1, filled(32, 2), 0);
    tracker.applyBlock(new LedgerPoint(EPOCHS.firstSlotOf(1), SyntheticConwayChain.hashOf(block)), block);

    assertEquals(
        DEPOSIT,
        ledger.rewardBalanceOf(staker),
        "precondition: Conway returns the enacted deposit into the reward account");
    assertEquals(
        DEPOSIT,
        monitor.frozenDRepStake(1L, drep),
        "the pulser stored for the entering epoch includes that deposit; stake was "
            + monitor.frozenDRepStake(1L, drep));
  }

  private static byte[] rewardAccount(Credential staker) {
    byte[] account = new byte[29];
    account[0] = (byte) 0xE0;
    System.arraycopy(staker.hash(), 0, account, 1, 28);
    return account;
  }

  private static Credential key(byte b) {
    return Credential.keyHash(filled(28, b));
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
