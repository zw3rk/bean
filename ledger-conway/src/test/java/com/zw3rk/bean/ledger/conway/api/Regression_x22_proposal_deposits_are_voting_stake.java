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
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.ledgerAt;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.poolVotes;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.proposals;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.voteDelegation;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.LedgerState;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * X22: the accounting projection decides a boundary through the node's own assembly of the DRep
 * pulser's inputs ({@code LiveRatifyInputs.assemble} with its pulser ledger, the call {@code
 * RatifyMonitor.assemble} makes), so the deposit of a tabled proposal is voting stake there as it
 * is on the node: in the DRep stake of the return account's DRep and in the stake of the pool the
 * return account delegates to. The projection built its inputs with an overload that counts no
 * deposit, so the coin a proposer locked stopped voting while its proposal was tabled (E11, T17,
 * fixed on the node path only).
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}, {@code eras/conway/impl/src/Cardano/Ledger/
 * Conway/}: the pulser freezes {@code dpProposalDeposits = proposalsDeposits props} ({@code
 * Governance.hs:511}), the deposits of its proposals summed per return credential ({@code
 * Governance/Proposals.hs:566-577}); {@code computeDRepDistr} adds an account's deposits to the
 * stake of its DRep ({@code Governance/DRepPulser.hs:215-216}, {@code :228-232}) and to the stake
 * of its pool when that pool is in the distribution ({@code addToPoolDistr}, {@code :220-227}).
 * {@code cardano-ledger-conway-1.22.1.0} has the same bodies ({@code Governance.hs:513}; {@code
 * Proposals.hs:566-577}; {@code DRepPulser.hs:223-224, :228-235, :236-240}).
 *
 * <p>Each case tables one motion of no confidence in epoch 10 and votes on it in epoch 10. The
 * boundary into 11 freezes it (T5); the boundary into 12 decides it. Thresholds are 1/2.
 */
final class Regression_x22_proposal_deposits_are_voting_stake {

  private static final long CONWAY_EPOCH = 10L;
  private static final long DREP_ACTIVITY = 100L;

  private static final Credential YES_DREP = Credential.keyHash(bytes(28, 0xA1));
  private static final Credential NO_DREP = Credential.keyHash(bytes(28, 0xA2));
  private static final Credential STAKER_A = Credential.keyHash(bytes(28, 0xB1));
  private static final Credential STAKER_B = Credential.keyHash(bytes(28, 0xB2));
  private static final Credential RETURN = Credential.keyHash(bytes(28, 0xB3));
  private static final byte[] POOL_1 = bytes(28, 0x51);
  private static final byte[] POOL_2 = bytes(28, 0x52);

  // ---- fail before the fix -------------------------------------------------------------------

  /**
   * The return account delegates its vote to the Yes DRep and holds no stake of its own. The Yes
   * DRep has 5 and the No DRep 8: 5/13 without the deposit, 9/17 with it. The pool is unanimous.
   */
  @Test
  void theDepositIsStakeOfTheDRepItsReturnAccountDelegatesTo() {
    ProjectionGovernanceChain chain =
        ProjectionGovernanceChain.conwayFrom(CONWAY_EPOCH, DREP_ACTIVITY);
    GovActionId motion = motion(chain, YES_DREP);
    chain.tx(CONWAY_EPOCH, drepVotes(motion, ordered(YES_DREP, Vote.YES, NO_DREP, Vote.NO)));
    chain.tx(CONWAY_EPOCH, poolVotes(motion, Map.of(POOL_1, Vote.YES)));
    Map<Credential, byte[]> pools = Map.of(STAKER_A, POOL_1, STAKER_B, POOL_1, RETURN, POOL_1);

    assertEquals(List.of(), chain.boundary(CONWAY_EPOCH + 1, ledger(11L, pools), 1, 2).enacted());
    assertEquals(
        List.of(motion),
        chain.boundary(CONWAY_EPOCH + 2, ledger(12L, pools), 1, 2).enacted(),
        "the deposit of 4 is the Yes DRep's stake: 9/17 clears 1/2");
  }

  /**
   * The return account delegates its stake to the pool that votes Yes and holds none of its own.
   * That pool has 5 and the No pool 8: 5/13 without the deposit, 9/17 with it. The DReps are
   * unanimous.
   */
  @Test
  void theDepositIsStakeOfThePoolItsReturnAccountDelegatesTo() {
    ProjectionGovernanceChain chain =
        ProjectionGovernanceChain.conwayFrom(CONWAY_EPOCH, DREP_ACTIVITY);
    GovActionId motion = motion(chain, YES_DREP);
    chain.tx(CONWAY_EPOCH, drepVotes(motion, Map.of(YES_DREP, Vote.YES)));
    chain.tx(CONWAY_EPOCH, poolVotes(motion, ordered(POOL_1, Vote.YES, POOL_2, Vote.NO)));
    Map<Credential, byte[]> pools = Map.of(STAKER_A, POOL_1, STAKER_B, POOL_2, RETURN, POOL_1);

    assertEquals(List.of(), chain.boundary(CONWAY_EPOCH + 1, ledger(11L, pools), 1, 2).enacted());
    assertEquals(
        List.of(motion),
        chain.boundary(CONWAY_EPOCH + 2, ledger(12L, pools), 1, 2).enacted(),
        "the deposit of 4 is the Yes pool's stake: 9/17 clears 1/2");
  }

  // ---- the neighbour -------------------------------------------------------------------------

  /**
   * The same motion and votes as the first case, but the return account delegates its vote to the
   * No DRep: 5/13 without the deposit, 5/17 with it. Not enacted either way.
   */
  @Test
  void aDepositBehindTheNoDRepDoesNotCarryTheMotion() {
    ProjectionGovernanceChain chain =
        ProjectionGovernanceChain.conwayFrom(CONWAY_EPOCH, DREP_ACTIVITY);
    GovActionId motion = motion(chain, NO_DREP);
    chain.tx(CONWAY_EPOCH, drepVotes(motion, ordered(YES_DREP, Vote.YES, NO_DREP, Vote.NO)));
    chain.tx(CONWAY_EPOCH, poolVotes(motion, Map.of(POOL_1, Vote.YES)));
    Map<Credential, byte[]> pools = Map.of(STAKER_A, POOL_1, STAKER_B, POOL_1, RETURN, POOL_1);

    assertEquals(List.of(), chain.boundary(CONWAY_EPOCH + 1, ledger(11L, pools), 1, 2).enacted());
    assertEquals(List.of(), chain.boundary(CONWAY_EPOCH + 2, ledger(12L, pools), 1, 2).enacted());
  }

  // ---- fixture -------------------------------------------------------------------------------

  /**
   * Register both DReps, delegate staker A to the Yes DRep, staker B to the No DRep and the return
   * account to {@code returnDRep}, and table one motion of no confidence returning to that account,
   * all in epoch 10.
   */
  private static GovActionId motion(ProjectionGovernanceChain chain, Credential returnDRep) {
    chain.tx(
        CONWAY_EPOCH,
        Governance.TxGovernance.EMPTY,
        drepRegistration(YES_DREP),
        drepRegistration(NO_DREP),
        voteDelegation(STAKER_A, credentialed(YES_DREP)),
        voteDelegation(STAKER_B, credentialed(NO_DREP)),
        voteDelegation(RETURN, credentialed(returnDRep)));
    byte[] tabling =
        chain.tx(CONWAY_EPOCH, proposals(new GovAction.NoConfidence(Optional.empty()), RETURN));
    return new GovActionId(tabling, 0);
  }

  /**
   * A ledger at {@code epoch}: staker A holds 5, staker B 8, the return account nothing, each with
   * the pool {@code pools} names, both as snapshot stake and as live stake.
   */
  private static LedgerState ledger(long epoch, Map<Credential, byte[]> pools) {
    Map<Credential, Long> stakes = new LinkedHashMap<>();
    stakes.put(STAKER_A, 5L);
    stakes.put(STAKER_B, 8L);
    stakes.put(RETURN, 0L);
    LedgerState ledger = ledgerAt(epoch, stakes, pools);
    ledger.seedRewards(stakes);
    return ledger;
  }

  private static <K> Map<K, Vote> ordered(K first, Vote firstVote, K second, Vote secondVote) {
    Map<K, Vote> votes = new LinkedHashMap<>();
    votes.put(first, firstVote);
    votes.put(second, secondVote);
    return votes;
  }
}
