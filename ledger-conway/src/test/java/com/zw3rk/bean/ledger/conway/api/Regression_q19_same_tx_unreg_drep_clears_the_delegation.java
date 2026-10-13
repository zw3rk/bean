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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DelegationCerts;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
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
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * Q19: a vote delegation to a DRep that the same transaction then unregisters is gone after that
 * transaction, in the accounting projection as on the chain.
 *
 * <p>cardano-ledger {@code a8202cd7f3}, under {@code eras/conway/impl/src/Cardano/Ledger/Conway/}:
 * CERTS applies a transaction's certificates left to right ({@code Rules/Certs.hs:251-255}). A
 * delegation puts the staker into the target DRep's {@code drepDelegs} ({@code
 * Rules/Deleg.hs:335-380}, the insert at {@code :366-368}). {@code ConwayUnRegDRep} then deletes
 * the DRep and sets {@code dRepDelegationAccountStateL} to {@code Nothing} for every member of that
 * set ({@code Rules/GovCert.hs:234-254}), so the delegation made one certificate earlier is cleared
 * with the older ones. A later {@code ConwayRegDRep} starts from {@code drepDelegs = mempty}
 * ({@code Rules/GovCert.hs:210-233}). cardano-ledger-conway-1.22.1.0 has the same text at {@code
 * Rules/Certs.hs:247-251}, {@code Rules/Deleg.hs:335-380} and {@code Rules/GovCert.hs:237-257},
 * {@code :213-236}.
 *
 * <p>Every transaction here is a hand-built body. Its delegations and its events are read from that
 * one body by the two decoders the provider itself pairs ({@code
 * LedgerAccountingProvider.decodeTransactions}).
 */
final class Regression_q19_same_tx_unreg_drep_clears_the_delegation {

  private static final byte[] POOL = bytes(28, 0x61);
  private static final byte[] VRF = bytes(32, 0x62);
  private static final Credential STAKER = Credential.keyHash(bytes(28, 0x71));
  private static final Credential OTHER_STAKER = Credential.keyHash(bytes(28, 0x76));
  private static final Credential THIRD_STAKER = Credential.keyHash(bytes(28, 0x77));
  private static final Credential DREP = Credential.keyHash(bytes(28, 0x72));
  private static final Credential OTHER_DREP = Credential.keyHash(bytes(28, 0x78));

  private static final long STAKE = 9L;
  private static final long OTHER_STAKE = 5L;
  private static final long THIRD_STAKE = 3L;
  private static final long EPOCH = 0L;
  private static final long DREP_ACTIVITY = 20L;
  private static final long GOV_ACTION_LIFETIME = 7L;
  private static final GovActionId ACTION = new GovActionId(bytes(32, 0x41), 0);

  /**
   * The failing half. One transaction delegates a staker to a DRep and then unregisters that DRep.
   * Before the fix the staker still pointed at the DRep afterwards, so once the DRep registered
   * again it voted with stake the chain had taken from it.
   */
  @Test
  void aDelegationToADRepTheSameTransactionUnregistersIsGoneAfterIt() {
    LedgerAccountingGovernanceState registered =
        apply(tabled(), 0x42, Governance.TxGovernance.EMPTY, drepRegistration(DREP));

    LedgerAccountingGovernanceState unregistered =
        apply(
            registered,
            0x43,
            Governance.TxGovernance.EMPTY,
            voteDelegation(STAKER, credentialed(DREP)),
            drepUnregistration(DREP));

    assertFalse(
        unregistered.voteDelegation().delegations().containsKey(STAKER),
        "the unregistration clears the delegation the same transaction made");
    assertFalse(unregistered.voteDelegation().isRegistered(DREP));

    LedgerAccountingGovernanceState back =
        apply(unregistered, 0x44, yesFrom(DREP), drepRegistration(DREP));

    assertTrue(back.voteDelegation().isRegistered(DREP));
    assertEquals(
        OptionalLong.of(0L),
        back.drepVotingPower(neutral(DREP), ledger()),
        "the DRep registers again with no delegator");
    assertEquals(
        rational(0L, 1L), drepRatio(back), "a Yes with no stake behind it accepts nothing");
  }

  /** The valid neighbour: a delegation no unregistration follows still counts. */
  @Test
  void aDelegationNoUnregistrationFollowsStillCounts() {
    LedgerAccountingGovernanceState delegated =
        apply(
            tabled(),
            0x42,
            yesFrom(DREP),
            drepRegistration(DREP),
            voteDelegation(STAKER, credentialed(DREP)));

    assertEquals(new DRep.Credentialed(DREP), delegated.voteDelegation().delegations().get(STAKER));
    assertEquals(OptionalLong.of(STAKE), delegated.drepVotingPower(neutral(DREP), ledger()));
    assertEquals(rational(1L, 1L), drepRatio(delegated));
  }

  /**
   * The valid neighbour in the other order. The DRep is unregistered and registered again before
   * the delegation, all in one transaction: the delegation is to the new registration and stands.
   * Only the certificate order tells this transaction from the failing one.
   *
   * <p>The DRep's Yes is cast by the next transaction. A vote of the transaction that unregisters
   * the DRep is removed with its older ones, whatever the certificates after the unregistration do
   * ({@code Rules/Gov.hs:610-625} at {@code a8202cd7f3}), so it could not show the stake counting.
   */
  @Test
  void aDelegationMadeAfterTheDRepRegistersAgainInTheSameTransactionStands() {
    LedgerAccountingGovernanceState registered =
        apply(tabled(), 0x42, Governance.TxGovernance.EMPTY, drepRegistration(DREP));

    LedgerAccountingGovernanceState redelegated =
        apply(
            registered,
            0x43,
            Governance.TxGovernance.EMPTY,
            drepUnregistration(DREP),
            drepRegistration(DREP),
            voteDelegation(STAKER, credentialed(DREP)));

    assertEquals(
        new DRep.Credentialed(DREP), redelegated.voteDelegation().delegations().get(STAKER));
    assertEquals(OptionalLong.of(STAKE), redelegated.drepVotingPower(neutral(DREP), ledger()));
    assertEquals(rational(1L, 1L), drepRatio(apply(redelegated, 0x44, yesFrom(DREP))));
  }

  /**
   * The valid neighbours around the unregistration itself. It clears the stakers an earlier
   * transaction delegated to that DRep, as before, and leaves alone what the same transaction
   * delegates elsewhere: to a predefined DRep, and to another registered DRep.
   */
  @Test
  void anUnregistrationClearsItsOwnDelegatorsAndNoOthers() {
    LedgerAccountingGovernanceState before =
        apply(
            tabled(),
            0x42,
            Governance.TxGovernance.EMPTY,
            drepRegistration(DREP),
            drepRegistration(OTHER_DREP),
            voteDelegation(STAKER, credentialed(DREP)));

    LedgerAccountingGovernanceState after =
        apply(
            before,
            0x43,
            yesFrom(OTHER_DREP),
            voteDelegation(OTHER_STAKER, alwaysAbstain()),
            voteDelegation(THIRD_STAKER, credentialed(OTHER_DREP)),
            drepUnregistration(DREP));

    Map<Credential, DRep> delegations = after.voteDelegation().delegations();
    assertFalse(delegations.containsKey(STAKER), "delegated to the DRep by an earlier transaction");
    assertEquals(new DRep.Abstain(), delegations.get(OTHER_STAKER));
    assertEquals(new DRep.Credentialed(OTHER_DREP), delegations.get(THIRD_STAKER));
    assertEquals(
        OptionalLong.of(THIRD_STAKE), after.drepVotingPower(neutral(OTHER_DREP), ledger()));
    assertEquals(rational(1L, 1L), drepRatio(after));
  }

  // ---- the chain under test ------------------------------------------------------------------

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

  private static Governance.TxGovernance yesFrom(Credential drep) {
    return new Governance.TxGovernance(
        List.of(), Map.of(new Voter(Role.DREP_KEY, drep.hash()), Map.of(ACTION, Vote.YES)));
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
        new StakeSnapshot(
            Map.of(STAKER, STAKE, OTHER_STAKER, OTHER_STAKE, THIRD_STAKER, THIRD_STAKE),
            Map.of(STAKER, POOL));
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

  /** {@code drep = [2]}, always abstain. */
  private static byte[] alwaysAbstain() {
    return new CborWriter().writeArrayHeader(1).writeUInt(2).toByteArray();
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
