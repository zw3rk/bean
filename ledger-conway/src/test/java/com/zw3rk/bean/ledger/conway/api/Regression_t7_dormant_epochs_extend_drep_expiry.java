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
package com.zw3rk.bean.ledger.conway.api;

import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.bytes;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.credentialed;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.drepRegistration;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.drepVotes;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.rational;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.voteDelegation;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.LedgerState;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * T7: the accounting projection counts the epochs that had nothing to vote on, and the next
 * proposal extends every DRep's expiry by that count, as on the chain. A DRep that was silent
 * through a quiet stretch is not left out of the tally early.
 *
 * <p>cardano-ledger {@code a8202cd7f3}, {@code eras/conway/impl/src/Cardano/Ledger/Conway/} (the
 * relays' {@code cardano-ledger-conway-1.22.1.0} has the same text; its line numbers are in
 * brackets):
 *
 * <ul>
 *   <li>EPOCH adds one to {@code vsNumDormantEpochs} when the proposals it keeps hold none with
 *       {@code eNo <= gasExpiresAfter}: {@code updateNumDormantEpochs}, {@code
 *       Rules/Epoch.hs:199-205}, called at {@code :345} [202-208, 348];
 *   <li>a transaction that tables a proposal while the counter is above 0 adds the counter to every
 *       DRep's expiry, unless the sum is still below the current epoch, and sets it to 0: {@code
 *       updateDormantDRepExpiries} and {@code updateDormantDRepExpiry}, {@code
 *       Rules/Certs.hs:266-277} and {@code :317-338} [262-273, 313-334];
 *   <li>{@code reg_drep} from protocol version 10 on sets {@code epoch + dRepActivity - counter}:
 *       {@code computeDRepExpiryVersioned}, {@code Rules/GovCert.hs:278-292} [281-295];
 *   <li>RATIFY leaves a DRep out when {@code reCurrentEpoch > drepExpiry}: {@code
 *       Rules/Ratify.hs:264-267} [264-267].
 * </ul>
 *
 * <p>Every transaction is a hand-built body ({@link ProjectionGovernanceChain}); the boundaries are
 * the projection's own. The ratio is read through {@code actionTally}, for the completed epoch one
 * behind the epoch of the state.
 */
final class Regression_t7_dormant_epochs_extend_drep_expiry {

  private static final byte[] POOL = bytes(28, 0x61);
  private static final Credential SILENT_STAKER = Credential.keyHash(bytes(28, 0x71));
  private static final Credential YES_STAKER = Credential.keyHash(bytes(28, 0x76));
  private static final Credential LATE_STAKER = Credential.keyHash(bytes(28, 0x79));
  private static final Credential SILENT_DREP = Credential.keyHash(bytes(28, 0x72));
  private static final Credential YES_DREP = Credential.keyHash(bytes(28, 0x78));
  private static final Credential LATE_DREP = Credential.keyHash(bytes(28, 0x7a));

  private static final long SILENT_STAKE = 9L;
  private static final long YES_STAKE = 5L;
  private static final long LATE_STAKE = 3L;

  private static final long CONWAY_FROM = 10L;
  private static final long DREP_ACTIVITY = 5L;

  /** The epoch the first proposal after the quiet stretch is tabled in. */
  private static final long TABLED_IN = 13L;

  /**
   * The failing half. The boundary that enters Conway keeps no proposal, so the counter is 1 when a
   * DRep registers in epoch 10: its expiry is {@code 10 + 5 - 1 = 14}. The boundaries into 11, 12
   * and 13 keep none either, so the counter is 4 when epoch 13 tables a proposal: the expiry
   * becomes 18 and the counter 0. The DRep never votes, and its silence is still a No in the tally
   * for completed epoch 17. Before the fix the expiry was 15, nothing extended it, and the ratio
   * was 1 instead of 5/14.
   */
  @Test
  void aDRepSilentThroughDormantEpochsIsStillCountedAfterTheNextProposal() {
    ProjectionGovernanceChain chain = silentDRepRegistered();
    crossQuietBoundaries(chain, CONWAY_FROM + 1, TABLED_IN);

    // The counter is state: it is in the checkpoint, and the proposal below reads it from there.
    byte[] checkpoint = chain.state().encode();
    chain.state(LedgerAccountingGovernanceState.decode(checkpoint));
    assertArrayEquals(checkpoint, chain.state().encode());

    GovActionId action = tabledWithAYes(chain);
    crossBoundaries(chain, TABLED_IN + 1, 18L);

    assertEquals(
        rational(YES_STAKE, YES_STAKE + SILENT_STAKE),
        chain.drepRatio(action, ledgerAt(18L)),
        "the dormant epochs moved the expiry to 18: counted for completed epoch 17");

    crossBoundaries(chain, 19L, 19L);
    assertEquals(
        rational(YES_STAKE, YES_STAKE + SILENT_STAKE),
        chain.drepRatio(action, ledgerAt(19L)),
        "and for completed epoch 18, the expiry itself");

    chain.tx(19L, drepVotes(action, Map.of(YES_DREP, Vote.YES))); // keeps the Yes DRep past 19
    crossBoundaries(chain, 20L, 20L);
    assertEquals(
        rational(1L, 1L),
        chain.drepRatio(action, ledgerAt(20L)),
        "left out for completed epoch 19: the extension is the counter, no more");
  }

  /**
   * A DRep that registers inside the quiet stretch. In epoch 12 the counter is 3, so its expiry is
   * {@code 12 + 5 - 3 = 14}; the boundary into 13 counts a fourth epoch and the proposal of epoch
   * 13 adds all four: 18. Before the fix the expiry was {@code 12 + 5 = 17} and the DRep was left
   * out of the tally for completed epoch 18.
   */
  @Test
  void aDRepRegisteredDuringDormantEpochsGetsTheEpochsThatFollowItsRegistration() {
    ProjectionGovernanceChain chain = silentDRepRegistered();
    crossQuietBoundaries(chain, CONWAY_FROM + 1, 12L);
    chain.tx(
        12L,
        Governance.TxGovernance.EMPTY,
        drepRegistration(LATE_DREP),
        voteDelegation(LATE_STAKER, credentialed(LATE_DREP)));
    crossQuietBoundaries(chain, TABLED_IN, TABLED_IN);

    GovActionId action = tabledWithAYes(chain);
    crossBoundaries(chain, TABLED_IN + 1, 17L);
    chain.tx(17L, drepVotes(action, Map.of(YES_DREP, Vote.YES))); // keeps the Yes DRep past 18
    crossBoundaries(chain, 18L, 19L);

    assertEquals(
        rational(YES_STAKE, YES_STAKE + SILENT_STAKE + LATE_STAKE),
        chain.drepRatio(action, ledgerAt(19L)),
        "both silent DReps expire after 18 and are counted for completed epoch 18");
  }

  /**
   * The rule of the bootstrap phase, which the provider selects by the protocol major in force: in
   * version 9 a {@code reg_drep} sets {@code epoch + dRepActivity} and leaves the counter out
   * ({@code computeDRepExpiryVersioned}, {@code Rules/GovCert.hs:286-292} [289-295]). Registered in
   * epoch 10 with the counter at 1, the DRep expires after 15, not 14; the four dormant epochs the
   * next proposal adds make it 19, one epoch more than in version 10.
   */
  @Test
  void inProtocolVersionNineARegistrationLeavesTheCounterOut() {
    ProjectionGovernanceChain chain =
        ProjectionGovernanceChain.conwayFrom(CONWAY_FROM, DREP_ACTIVITY);
    crossQuietBoundaries(chain, CONWAY_FROM, CONWAY_FROM);
    chain.txUnder(
        9,
        CONWAY_FROM,
        Governance.TxGovernance.EMPTY,
        drepRegistration(SILENT_DREP),
        voteDelegation(SILENT_STAKER, credentialed(SILENT_DREP)));
    crossQuietBoundaries(chain, CONWAY_FROM + 1, TABLED_IN);

    GovActionId action = tabledWithAYes(chain);
    crossBoundaries(chain, TABLED_IN + 1, 18L);
    chain.tx(18L, drepVotes(action, Map.of(YES_DREP, Vote.YES))); // keeps the Yes DRep past 20
    crossBoundaries(chain, 19L, 20L);
    assertEquals(
        rational(YES_STAKE, YES_STAKE + SILENT_STAKE),
        chain.drepRatio(action, ledgerAt(20L)),
        "15 + 4 = 19: counted for completed epoch 19, where version 10's 18 is left out");

    crossBoundaries(chain, 21L, 21L);
    assertEquals(rational(1L, 1L), chain.drepRatio(action, ledgerAt(21L)), "left out after 19");
  }

  /**
   * The valid neighbour: while a proposal is live no epoch is dormant, so a later proposal extends
   * nothing and the silent DRep is left out after its own expiry, 15.
   */
  @Test
  void anEpochWithALiveProposalIsNotDormant() {
    ProjectionGovernanceChain chain = silentDRepRegistered();
    chain.table(CONWAY_FROM, SILENT_STAKER); // live through every boundary below
    crossBoundaries(chain, CONWAY_FROM + 1, TABLED_IN);

    GovActionId action = tabledWithAYes(chain);
    crossBoundaries(chain, TABLED_IN + 1, 16L);
    assertEquals(
        rational(YES_STAKE, YES_STAKE + SILENT_STAKE),
        chain.drepRatio(action, ledgerAt(16L)),
        "counted for completed epoch 15, its expiry");

    crossBoundaries(chain, 17L, 17L);
    assertEquals(
        rational(1L, 1L),
        chain.drepRatio(action, ledgerAt(17L)),
        "left out for completed epoch 16: nothing was dormant, nothing was added");
  }

  // ---- the chain under test ------------------------------------------------------------------

  /**
   * Conway from epoch 10, entered through its own boundary as the provider enters it (the epoch
   * rule that crosses into a new era is the new era's: the hard-fork combinator translates the
   * state and then ticks it, ouroboros-consensus {@code HardFork/Combinator/Ledger.hs}, {@code
   * applyChainTickLedgerResult}). {@link #SILENT_DREP} registers there with its staker delegated.
   */
  private static ProjectionGovernanceChain silentDRepRegistered() {
    ProjectionGovernanceChain chain =
        ProjectionGovernanceChain.conwayFrom(CONWAY_FROM, DREP_ACTIVITY);
    crossQuietBoundaries(chain, CONWAY_FROM, CONWAY_FROM);
    chain.tx(
        CONWAY_FROM,
        Governance.TxGovernance.EMPTY,
        drepRegistration(SILENT_DREP),
        voteDelegation(SILENT_STAKER, credentialed(SILENT_DREP)));
    return chain;
  }

  /**
   * In epoch 13: an action is tabled, then {@link #YES_DREP} registers with its staker delegated
   * and votes Yes. Registered in 13 with the counter back at 0, it expires after 18.
   */
  private static GovActionId tabledWithAYes(ProjectionGovernanceChain chain) {
    GovActionId action = chain.table(TABLED_IN, SILENT_STAKER);
    chain.tx(
        TABLED_IN,
        drepVotes(action, Map.of(YES_DREP, Vote.YES)),
        drepRegistration(YES_DREP),
        voteDelegation(YES_STAKER, credentialed(YES_DREP)));
    return action;
  }

  /** Cross every boundary from the one into {@code first} to the one into {@code last}. */
  private static void crossBoundaries(ProjectionGovernanceChain chain, long first, long last) {
    for (long entered = first; entered <= last; entered++) {
      // Thresholds of 1: nothing tabled here is ever enacted, whatever the votes.
      chain.boundary(entered, ledgerAt(entered), 1L, 1L);
    }
  }

  /** {@link #crossBoundaries} for boundaries that have no proposal to keep. */
  private static void crossQuietBoundaries(ProjectionGovernanceChain chain, long first, long last) {
    for (long entered = first; entered <= last; entered++) {
      assertEquals(0, chain.state().govState().tabledCount(), "nothing tabled entering " + entered);
      chain.boundary(entered, ledgerAt(entered), 1L, 1L);
    }
  }

  private static LedgerState ledgerAt(long epoch) {
    Map<Credential, Long> stakes = new LinkedHashMap<>();
    stakes.put(SILENT_STAKER, SILENT_STAKE);
    stakes.put(YES_STAKER, YES_STAKE);
    stakes.put(LATE_STAKER, LATE_STAKE);
    return ProjectionGovernanceChain.ledgerAt(
        epoch, stakes, Map.of(SILENT_STAKER, POOL, YES_STAKER, POOL, LATE_STAKER, POOL));
  }
}
