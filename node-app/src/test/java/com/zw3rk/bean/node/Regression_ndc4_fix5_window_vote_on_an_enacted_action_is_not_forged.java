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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConstitutionalCommitteeState;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.GovStateChecks;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * NDC-B21: a vote on an action the boundary removes is not forged into the first block of the new
 * epoch. The ledger tracker (SIGMA) crosses the boundary and the mempool publishes forge readiness
 * BEFORE the RATIFY monitor (sink 7) prunes the proposal set; until it has, the governance state
 * the forge reads still tables the action, so the re-check accepts a vote a stock node refuses with
 * {@code GovActionsDoNotExist} (cardano-ledger {@code a8202cd7f3}, {@code Conway/Rules/Gov.hs:605};
 * {@code Epoch.hs:319}). A proposal chained on a removed parent is the same ({@code Gov.hs:592},
 * {@code InvalidPrevGovActionId}).
 *
 * <p>Fixture: a real {@link GovernanceTracker} (it tables the actions and prunes them) and a real
 * {@link FullNodeMain.LiveCommittee} (it publishes the entered epoch), the preview schedule; epoch
 * {@code E} holds the actions, epoch {@code E + 1} starts at the crossing block {@code N}. The
 * mempool is wired as {@link StatefulValidationWiring#wireLedgerStateIntoMempool} wires it: the
 * epoch map, the ledger epoch and the committee seam's entered epoch.
 */
final class Regression_ndc4_fix5_window_vote_on_an_enacted_action_is_not_forged {

  private static final EpochSchedule EPOCHS = EpochSchedule.forNetwork("preview");
  private static final long E = 5L;
  private static final LedgerPoint N =
      new LedgerPoint(EPOCHS.firstSlotOf(E + 1), Ws39SettledFixtures.hashFor(2));
  private static final long FORGE_SLOT = N.slot() + 5;

  private static final byte[] DREP_HASH = filled(28, 0x44);
  private static final Credential RETURN_ACCOUNT = Credential.keyHash(filled(28, 0x60));

  /** The action that expires at the boundary, the one that survives, and a parameter change. */
  private static final byte[] A_TX = filled(32, 0x71);

  private static final byte[] B_TX = filled(32, 0x72);
  private static final byte[] PARENT_TX = filled(32, 0x73);
  private static final GovActionId A = new GovActionId(A_TX, 0);
  private static final GovActionId B = new GovActionId(B_TX, 0);
  private static final GovActionId PARENT = new GovActionId(PARENT_TX, 0);

  private final FullNodeMain.LiveCommittee committee =
      new FullNodeMain.LiveCommittee(Map.of(), Ratio.of(1, 2), true).enteredEpochSeed(E);

  private static byte[] returnAccount() {
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE0;
    System.arraycopy(RETURN_ACCOUNT.hash(), 0, rewardAccount, 1, 28);
    return rewardAccount;
  }

  private static ProposalProcedure proposal(GovAction action) {
    return new ProposalProcedure(0, returnAccount(), action);
  }

  private static GovAction parameterChange(Optional<GovActionId> prev) {
    return new GovAction.ParameterChange(
        prev, new byte[] {(byte) 0xa1, 0x00, 0x18, 0x2c}, Optional.empty());
  }

  /** A, B (info actions) and PARENT (a parameter change), all tabled in epoch E. */
  private static GovState tabledState() {
    GovState gov = GovState.EMPTY;
    gov =
        gov.applyTx(
            A_TX,
            new Governance.TxGovernance(List.of(proposal(new GovAction.InfoAction())), Map.of()));
    gov =
        gov.applyTx(
            B_TX,
            new Governance.TxGovernance(List.of(proposal(new GovAction.InfoAction())), Map.of()));
    gov =
        gov.applyTx(
            PARENT_TX,
            new Governance.TxGovernance(
                List.of(proposal(parameterChange(Optional.empty()))), Map.of()));
    return gov;
  }

  private Mempool mempool(GovernanceTracker tracker, Transaction.Input... inputs) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    for (Transaction.Input in : inputs) {
      utxo.put(in, UtxoEntry.ofCoin(1_000));
    }
    Mempool mempool = new Mempool(utxo, new ProtocolParams(0, 0), -1, 1 << 20);
    mempool.setGovStateSource(tracker::govState);
    mempool.requireGovState();
    CertState certState =
        CertState.EMPTY
            .registerStakeKey(RETURN_ACCOUNT, 0)
            .registerDRep(Credential.keyHash(DREP_HASH), 0)
            .withCommittee(ConstitutionalCommitteeState.EMPTY);
    mempool.setCertStateSource((credentials, pools) -> certState);
    mempool.requireCertState();
    mempool.setProtocolMajor(10);
    mempool.setEnactedGovViewSource(
        () ->
            new LedgerValidator.EnactedGovView(
                new GovStateChecks.PrevRoots(
                    Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()),
                Optional.empty()));
    // As StatefulValidationWiring.wireLedgerStateIntoMempool: the epoch map, the ledger epoch (the
    // ledger crossed into E+1 with the crossing block N) and the committee seam's entered epoch.
    mempool.setEpochOfSlot(EPOCHS::epochOf);
    mempool.setLedgerEpochSource(() -> E + 1);
    mempool.setRatifyEnteredEpochSource(
        CommitteeStateSource.of(tracker, committee, EPOCHS::epochOf).enteredEpochSource());
    return mempool;
  }

  private static Transaction voteOn(int seed, Transaction.Input in, GovActionId action) {
    return tx(
        seed,
        in,
        new Governance.TxGovernance(
            List.of(),
            Map.of(
                new Governance.Voter(Governance.Role.DREP_KEY, DREP_HASH),
                Map.of(action, Governance.Vote.YES))));
  }

  private static Transaction proposalChainedOnParent(int seed, Transaction.Input in) {
    return tx(
        seed,
        in,
        new Governance.TxGovernance(
            List.of(proposal(parameterChange(Optional.of(PARENT)))), Map.of()));
  }

  private static List<byte[]> forged(Mempool mempool) {
    List<Mempool.Tx> held = mempool.forgeSnapshot();
    return Mempool.retainForgeable(held, held, null, mempool.forgeValidationState(FORGE_SLOT))
        .stream()
        .map(t -> t.transaction().txId())
        .toList();
  }

  /**
   * The whole story: the three transactions are valid while the actions are tabled; in the window
   * (ledger at N, RATIFY not entered) none is forged; after RATIFY's prune and publish the vote on
   * the removed action and the proposal chained on the removed parent are refused by the re-check,
   * and the vote on the surviving action is forged.
   */
  @Test
  void aVoteOnAnActionTheBoundaryRemovesIsNotForgedInTheWindowNorAfterThePrune() {
    GovernanceTracker tracker = new GovernanceTracker(tabledState(), VoteDelegationState.EMPTY);
    Transaction.Input inA = input(1);
    Transaction.Input inB = input(2);
    Transaction.Input inChild = input(3);
    Mempool mempool = mempool(tracker, inA, inB, inChild);
    Transaction voteA = voteOn(0x51, inA, A);
    Transaction voteB = voteOn(0x52, inB, B);
    Transaction child = proposalChainedOnParent(0x53, inChild);
    for (Transaction tx : List.of(voteA, voteB, child)) {
      assertTrue(
          mempool.add(new Mempool.Tx(tx, new WitnessSet(List.of()), 100)),
          "fixture: valid against the tabled set");
    }
    assertEquals(3, mempool.forgeSnapshot().size());

    // The window: SIGMA is at N, RATIFY has not entered E+1, the set is not yet pruned.
    assertEquals(
        List.of(),
        forged(mempool),
        "before the prune the stale set accepts all three, and the forge must not sign them");

    // RATIFY's boundary work, in its order: prune the proposal set, then publish the epoch.
    tracker.pruneRatified(N, List.of(), List.of(A, PARENT));
    committee.enteredEpoch(E + 1);

    List<byte[]> kept = forged(mempool);
    assertEquals(1, kept.size(), "only the vote on the surviving action is signed");
    assertTrue(Arrays.equals(voteB.txId(), kept.get(0)));
    assertEquals(
        3,
        mempool.size(),
        "withheld or dropped at the forge only: the mempool still holds all three");
  }

  /** (+) With RATIFY entered and nothing pruned (nothing removed), all three are forged. */
  @Test
  void whenNothingIsRemovedAtTheBoundaryAllThreeAreForgedOnceRatifyHasEntered() {
    GovernanceTracker tracker = new GovernanceTracker(tabledState(), VoteDelegationState.EMPTY);
    Transaction.Input inA = input(1);
    Transaction.Input inB = input(2);
    Transaction.Input inChild = input(3);
    Mempool mempool = mempool(tracker, inA, inB, inChild);
    for (Transaction tx :
        List.of(
            voteOn(0x51, inA, A), voteOn(0x52, inB, B), proposalChainedOnParent(0x53, inChild))) {
      assertTrue(mempool.add(new Mempool.Tx(tx, new WitnessSet(List.of()), 100)));
    }
    committee.enteredEpoch(E + 1);

    assertEquals(3, forged(mempool).size());
  }

  private static Transaction.Input input(int tag) {
    return new Transaction.Input(filled(32, 0x40 + tag), 0);
  }

  private static Transaction tx(
      int seed, Transaction.Input in, Governance.TxGovernance governance) {
    return new Transaction(
        filled(32, seed),
        List.of(in),
        List.of(new Transaction.Output(filled(29, 0x80), Transaction.Value.ada(1_000))),
        0,
        0,
        0,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(),
        -1,
        -1,
        List.of(),
        List.of(),
        List.of(),
        true,
        governance);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
