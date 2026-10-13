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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DelegationCerts;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.RationalView;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * T8: a DRep that unregisters takes its votes on every tabled action with it, in the accounting
 * projection as on the chain. Registering again does not bring them back.
 *
 * <p>cardano-ledger {@code a8202cd7f3}, {@code eras/conway/impl/src/Cardano/Ledger/Conway/}: GOV
 * adds the transaction's votes and then runs {@code cleanupProposalVotes} over every proposal
 * ({@code Rules/Gov.hs:610-613}). That function collects the credential of each {@code
 * UnRegDRepTxCert} among the transaction's certificates ({@code :614-618}) and removes those keys
 * from {@code gasDRepVotes} of every action ({@code :619-625}); committee and pool votes are other
 * maps and stay. GOV runs after CERTS, on the certificate state CERTS left ({@code
 * Rules/Ledger.hs:410-433}), so a DRep that votes is registered when the transaction ends. A DRep
 * without a vote is counted as a No by the DRep ratio: its stake is in the total only ({@code
 * Rules/Ratify.hs:269-272}). cardano-ledger-conway-1.22.1.0 has the same text at {@code
 * Rules/Gov.hs:622-637}, {@code Rules/Ledger.hs:424-447} and {@code Rules/Ratify.hs:269-272}.
 *
 * <p>Every transaction here is a hand-built body. Its delegations and its events are read from that
 * one body by the two decoders the provider itself pairs ({@code
 * LedgerAccountingProvider.decodeTransactions}).
 */
final class Regression_t8_unreg_drep_drops_its_votes {

  private static final byte[] POOL = bytes(28, 0x61);
  private static final byte[] VRF = bytes(32, 0x62);
  private static final Credential STAKER = Credential.keyHash(bytes(28, 0x71));
  private static final Credential OTHER_STAKER = Credential.keyHash(bytes(28, 0x76));
  private static final Credential DREP = Credential.keyHash(bytes(28, 0x72));
  private static final Credential OTHER_DREP = Credential.keyHash(bytes(28, 0x78));

  /** The script credential with the hash bytes of {@link #DREP}: another DRep. */
  private static final Credential SCRIPT_DREP = Credential.scriptHash(DREP.hash());

  private static final Voter DREP_VOTER = new Voter(Role.DREP_KEY, DREP.hash());
  private static final Voter OTHER_DREP_VOTER = new Voter(Role.DREP_KEY, OTHER_DREP.hash());

  private static final long STAKE = 9L;
  private static final long OTHER_STAKE = 5L;
  private static final long EPOCH = 0L;
  private static final long DREP_ACTIVITY = 20L;
  private static final long GOV_ACTION_LIFETIME = 7L;
  private static final GovActionId ACTION = new GovActionId(bytes(32, 0x41), 0);

  /**
   * The failing half. A DRep votes Yes with stake behind it, unregisters, registers again and is
   * delegated to again. Before the fix its old Yes was still on the action, so the ratio counted a
   * vote the chain had deleted.
   */
  @Test
  void aDRepThatUnregistersLosesItsVoteAndRegisteringAgainDoesNotBringItBack() {
    LedgerAccountingGovernanceState voted = votedYesWithStake();
    assertEquals(rational(1L, 1L), drepRatio(voted), "a registered DRep's Yes counts");

    LedgerAccountingGovernanceState unregistered =
        apply(voted, 0x43, Governance.TxGovernance.EMPTY, drepUnregistration(DREP));

    assertFalse(
        unregistered.govState().votesFor(ACTION).containsKey(DREP_VOTER),
        "the unregistration removes the DRep's vote from the tabled action");

    LedgerAccountingGovernanceState back =
        apply(
            unregistered,
            0x44,
            Governance.TxGovernance.EMPTY,
            drepRegistration(DREP),
            voteDelegation(STAKER, credentialed(DREP)));

    assertEquals(OptionalLong.of(STAKE), back.drepVotingPower(neutral(DREP), ledger()));
    assertFalse(back.govState().votesFor(ACTION).containsKey(DREP_VOTER));
    assertEquals(
        BigInteger.ZERO,
        drepRatio(back).numerator(),
        "registered again it has not voted: its stake is in the total only");
  }

  /**
   * The same rule inside one transaction. Its certificates unregister the DRep and register it
   * again, and it votes: the vote is added first and the cleanup then removes it, because the
   * transaction carries an unregistration of that credential.
   */
  @Test
  void aVoteCastByTheTransactionThatUnregistersTheDRepIsRemovedToo() {
    LedgerAccountingGovernanceState registered =
        apply(
            tabled(),
            0x42,
            Governance.TxGovernance.EMPTY,
            drepRegistration(DREP),
            voteDelegation(STAKER, credentialed(DREP)));

    LedgerAccountingGovernanceState reregistered =
        apply(
            registered,
            0x43,
            votes(Map.of(DREP_VOTER, Vote.YES)),
            drepUnregistration(DREP),
            drepRegistration(DREP));

    assertTrue(reregistered.voteDelegation().isRegistered(DREP));
    assertFalse(reregistered.govState().votesFor(ACTION).containsKey(DREP_VOTER));
  }

  /** The valid neighbour: a vote cast after the DRep registered again counts. */
  @Test
  void aVoteCastAfterRegisteringAgainCounts() {
    LedgerAccountingGovernanceState unregistered =
        apply(votedYesWithStake(), 0x43, Governance.TxGovernance.EMPTY, drepUnregistration(DREP));
    LedgerAccountingGovernanceState back =
        apply(
            unregistered,
            0x44,
            Governance.TxGovernance.EMPTY,
            drepRegistration(DREP),
            voteDelegation(STAKER, credentialed(DREP)));

    LedgerAccountingGovernanceState votedAgain =
        apply(back, 0x45, votes(Map.of(DREP_VOTER, Vote.YES)));

    assertEquals(Vote.YES, votedAgain.govState().votesFor(ACTION).get(DREP_VOTER));
    assertEquals(rational(1L, 1L), drepRatio(votedAgain));
  }

  /**
   * The bound of the rule: an unregistration removes the votes of the DRep it names and no other. A
   * DRep that stays registered keeps its vote; so do a script DRep, a pool and a committee hot
   * credential that share the unregistered DRep's hash bytes. Before the fix this failed on the
   * first half alone: the named DRep's vote was still there.
   */
  @Test
  void anUnregistrationRemovesTheVotesOfItsOwnDRepAndNoOthers() {
    Voter scriptDRep = new Voter(Role.DREP_SCRIPT, SCRIPT_DREP.hash());
    Voter pool = new Voter(Role.POOL_KEY, DREP.hash());
    Voter committee = new Voter(Role.CC_HOT_KEY, DREP.hash());
    Map<Voter, Vote> cast = new LinkedHashMap<>();
    cast.put(DREP_VOTER, Vote.NO);
    cast.put(OTHER_DREP_VOTER, Vote.YES);
    cast.put(scriptDRep, Vote.ABSTAIN);
    cast.put(pool, Vote.YES);
    cast.put(committee, Vote.NO);
    LedgerAccountingGovernanceState voted =
        apply(
            tabled(),
            0x42,
            votes(cast),
            drepRegistration(DREP),
            drepRegistration(OTHER_DREP),
            drepRegistration(SCRIPT_DREP),
            voteDelegation(STAKER, credentialed(OTHER_DREP)),
            voteDelegation(OTHER_STAKER, credentialed(DREP)));
    assertEquals(cast, voted.govState().votesFor(ACTION));
    assertEquals(rational(STAKE, STAKE + OTHER_STAKE), drepRatio(voted));

    LedgerAccountingGovernanceState after =
        apply(voted, 0x43, Governance.TxGovernance.EMPTY, drepUnregistration(DREP));

    Map<Voter, Vote> left = new LinkedHashMap<>(cast);
    left.remove(DREP_VOTER);
    assertEquals(left, after.govState().votesFor(ACTION));
    assertEquals(
        rational(1L, 1L),
        drepRatio(after),
        "the DRep that stayed registered keeps its Yes; the other's delegator is cleared");
  }

  /**
   * The step on the governance state alone. It returns a new state and leaves the one it was taken
   * from as it was, votes laid over earlier votes included: a fold that keeps earlier states for a
   * rollback relies on that. With nothing to remove it is the receiver itself.
   */
  @Test
  void removingADRepsVotesLeavesTheStateItWasTakenFromUnchanged() {
    GovActionId other = new GovActionId(bytes(32, 0x46), 0);
    ProposalProcedure info =
        new ProposalProcedure(4L, rewardAccount(STAKER), new GovAction.InfoAction());
    GovState tabledTwo =
        GovState.EMPTY
            .applyTx(ACTION.txId(), new Governance.TxGovernance(List.of(info), Map.of()))
            .applyTx(other.txId(), new Governance.TxGovernance(List.of(info), Map.of()));
    GovState first =
        tabledTwo.applyTx(
            bytes(32, 0x47),
            new Governance.TxGovernance(
                List.of(),
                Map.of(
                    DREP_VOTER, Map.of(ACTION, Vote.YES),
                    OTHER_DREP_VOTER, Map.of(other, Vote.NO))));
    GovState second =
        first.applyTx(
            bytes(32, 0x48),
            new Governance.TxGovernance(
                List.of(),
                Map.of(
                    OTHER_DREP_VOTER, Map.of(ACTION, Vote.NO),
                    DREP_VOTER, Map.of(other, Vote.ABSTAIN))));

    GovState without = second.withoutDRepVotes(List.of(DREP));

    assertEquals(Map.of(OTHER_DREP_VOTER, Vote.NO), without.votesFor(ACTION));
    assertEquals(Map.of(OTHER_DREP_VOTER, Vote.NO), without.votesFor(other));
    assertEquals(2, without.tabledCount());
    assertEquals(
        Map.of(DREP_VOTER, Vote.YES, OTHER_DREP_VOTER, Vote.NO),
        second.votesFor(ACTION),
        "the state the votes were removed from still has them");
    assertEquals(
        Map.of(DREP_VOTER, Vote.ABSTAIN, OTHER_DREP_VOTER, Vote.NO), second.votesFor(other));
    assertSame(without, without.withoutDRepVotes(List.of(DREP)), "nothing left to remove");
    assertSame(second, second.withoutDRepVotes(List.of()));
    assertEquals(
        Map.of(),
        without.withoutDRepVotes(List.of(OTHER_DREP)).votes(),
        "an action left with no vote has no vote table");
  }

  // ---- the chain under test ------------------------------------------------------------------

  /** {@link #DREP} registered, {@link #STAKER} delegated to it, and its Yes on {@link #ACTION}. */
  private static LedgerAccountingGovernanceState votedYesWithStake() {
    return apply(
        tabled(),
        0x42,
        votes(Map.of(DREP_VOTER, Vote.YES)),
        drepRegistration(DREP),
        voteDelegation(STAKER, credentialed(DREP)));
  }

  /** A live (unseeded) governance state at {@link #EPOCH} with {@link #ACTION} tabled. */
  private static LedgerAccountingGovernanceState tabled() {
    LedgerAccountingGovernanceState active =
        LedgerAccountingGovernanceState.fromGenesis(
                """
                {
                  "committee": {
                    "members": {
                      "keyHash-73737373737373737373737373737373737373737373737373737373": 20
                    },
                    "threshold": { "numerator": 1, "denominator": 2 }
                  }
                }
                """)
            .activateGenesis(EPOCH);
    return active.apply(
        ACTION.txId(),
        new Governance.TxGovernance(
            List.of(new ProposalProcedure(4L, rewardAccount(STAKER), new GovAction.InfoAction())),
            Map.of()),
        DelegationCerts.TxDelegations.EMPTY,
        LedgerStateEventProjection.fromBody(body(), true),
        EPOCH,
        DREP_ACTIVITY,
        GOV_ACTION_LIFETIME);
  }

  /**
   * Apply one transaction whose certificates are {@code certificates}, in that order. The
   * delegations and the events are both decoded from the one body, as the provider does.
   */
  private static LedgerAccountingGovernanceState apply(
      LedgerAccountingGovernanceState state,
      int txFill,
      Governance.TxGovernance governance,
      byte[]... certificates) {
    byte[] body = body(certificates);
    return state.apply(
        bytes(32, txFill),
        governance,
        DelegationCerts.fromTxBody(body),
        LedgerStateEventProjection.fromBody(body, true),
        EPOCH,
        DREP_ACTIVITY,
        GOV_ACTION_LIFETIME);
  }

  /** Each voter's vote on {@link #ACTION}. */
  private static Governance.TxGovernance votes(Map<Voter, Vote> cast) {
    Map<Voter, Map<GovActionId, Vote>> perVoter = new LinkedHashMap<>();
    cast.forEach((voter, vote) -> perVoter.put(voter, Map.of(ACTION, vote)));
    return new Governance.TxGovernance(List.of(), perVoter);
  }

  private static RationalView drepRatio(LedgerAccountingGovernanceState state) {
    return state
        .actionTally(
            new LedgerGovernanceProjection.ActionId(ACTION.txId(), ACTION.index()),
            ledger(),
            protocol())
        .orElseThrow()
        .drep();
  }

  private static LedgerState ledger() {
    LedgerState ledger = new LedgerState();
    StakeSnapshot snapshot =
        new StakeSnapshot(Map.of(STAKER, STAKE, OTHER_STAKER, OTHER_STAKE), Map.of(STAKER, POOL));
    ledger.seedSnapshots(snapshot, snapshot, snapshot, EPOCH);
    ledger.seedPoolVrf(
        new PoolDistribution(List.of(new PoolDistribution.PoolStake(POOL, VRF, 1L, 1L, 9L)), 9L));
    ledger.seedDelegations(Map.of(STAKER, POOL));
    ledger.seedRewards(Map.of(STAKER, 0L));
    return ledger;
  }

  // ---- hand-built wire -----------------------------------------------------------------------

  /** {@code transaction_body = {0: inputs, 1: outputs, 2: fee, 4: certificates}}. */
  private static byte[] body(byte[]... certificates) {
    CborWriter writer =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeArrayHeader(0)
            .writeUInt(1)
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(0)
            .writeUInt(4)
            .writeArrayHeader(certificates.length);
    for (byte[] certificate : certificates) {
      writer.writeEncoded(certificate);
    }
    return writer.toByteArray();
  }

  /** {@code vote_deleg_cert = (9, stake_credential, drep)}. */
  private static byte[] voteDelegation(Credential staker, byte[] drep) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeUInt(9)
        .writeEncoded(credentialed(staker))
        .writeEncoded(drep)
        .toByteArray();
  }

  /** {@code reg_drep_cert = (16, drep_credential, coin, anchor / nil)}. */
  private static byte[] drepRegistration(Credential drep) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeUInt(16)
        .writeEncoded(credentialed(drep))
        .writeUInt(500_000_000L)
        .writeNull()
        .toByteArray();
  }

  /** {@code unreg_drep_cert = (17, drep_credential, coin)}. */
  private static byte[] drepUnregistration(Credential drep) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeUInt(17)
        .writeEncoded(credentialed(drep))
        .writeUInt(500_000_000L)
        .toByteArray();
  }

  /**
   * {@code credential = [0, addr_keyhash // 1, script_hash]}, also the credentialed {@code drep}.
   */
  private static byte[] credentialed(Credential credential) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(credential.isScript() ? 1 : 0)
        .writeBytes(credential.hash())
        .toByteArray();
  }

  /** A protocol parameter array at protocol version 10.0, committee minimum size 1. */
  private static byte[] protocol() {
    CborWriter writer = new CborWriter().writeArrayHeader(31);
    for (int index = 0; index < 31; index++) {
      if (index == 12) {
        writer.writeArrayHeader(2).writeUInt(10L).writeUInt(0L);
      } else if (index == 22) {
        writeRatios(writer, 5);
      } else if (index == 23) {
        writeRatios(writer, 10);
      } else if (index == 24) {
        writer.writeUInt(1L);
      } else if (index == 25) {
        writer.writeUInt(100L);
      } else {
        writer.writeUInt(0L);
      }
    }
    return writer.toByteArray();
  }

  private static void writeRatios(CborWriter writer, int count) {
    writer.writeArrayHeader(count);
    for (int index = 0; index < count; index++) {
      writer.writeTag(30L).writeArrayHeader(2).writeUInt(0L).writeUInt(1L);
    }
  }

  private static LedgerStateEventProjection.Credential neutral(Credential credential) {
    return new LedgerStateEventProjection.Credential(credential.isScript(), credential.hash());
  }

  private static byte[] rewardAccount(Credential credential) {
    byte[] reward = new byte[29];
    reward[0] = (byte) (credential.isScript() ? 0xf0 : 0xe0);
    System.arraycopy(credential.hash(), 0, reward, 1, 28);
    return reward;
  }

  private static RationalView rational(long numerator, long denominator) {
    return new RationalView(BigInteger.valueOf(numerator), BigInteger.valueOf(denominator));
  }

  private static byte[] bytes(int count, int fill) {
    byte[] value = new byte[count];
    Arrays.fill(value, (byte) fill);
    return value;
  }
}
