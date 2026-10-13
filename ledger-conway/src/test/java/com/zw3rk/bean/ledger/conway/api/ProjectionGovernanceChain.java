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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DelegationCerts;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Test fixture: the accounting projection's governance state driven one hand-built transaction body
 * at a time, each in the epoch the test names.
 *
 * <p>Every body is read by the two decoders the provider itself pairs ({@code
 * LedgerAccountingProvider.decodeTransactions}): {@link DelegationCerts#fromTxBody} and {@link
 * LedgerStateEventProjection#fromBody}. The protocol parameters are a hand-built array at protocol
 * version 10.0, after the Conway bootstrap phase, so the DRep ratio decides and a pool that did not
 * vote counts by its default vote. A transaction is applied without naming a protocol version,
 * which is version 10 too.
 */
final class ProjectionGovernanceChain {

  static final long GOV_ACTION_LIFETIME = 100L;
  static final int PROTOCOL_MAJOR = 10;

  private static final String GENESIS_COMMITTEE =
      """
      {
        "committee": {
          "members": {
            "keyHash-73737373737373737373737373737373737373737373737373737373": 1000
          },
          "threshold": { "numerator": 1, "denominator": 2 }
        }
      }
      """;

  private final long drepActivity;
  private LedgerAccountingGovernanceState state;
  private int nextTx = 0x30;

  private ProjectionGovernanceChain(LedgerAccountingGovernanceState state, long drepActivity) {
    this.state = state;
    this.drepActivity = drepActivity;
  }

  /** The state the Conway translation installs, entered at {@code epoch}: nothing registered. */
  static ProjectionGovernanceChain conwayFrom(long epoch, long drepActivity) {
    return new ProjectionGovernanceChain(
        LedgerAccountingGovernanceState.fromGenesis(GENESIS_COMMITTEE).activateGenesis(epoch),
        drepActivity);
  }

  /** A state a ledger-snapshot seed built, continued from the snapshot's point. */
  static ProjectionGovernanceChain from(LedgerAccountingGovernanceState seeded, long drepActivity) {
    return new ProjectionGovernanceChain(seeded, drepActivity);
  }

  LedgerAccountingGovernanceState state() {
    return state;
  }

  /** Replace the state, for a test that takes it through a checkpoint. */
  void state(LedgerAccountingGovernanceState replaced) {
    state = replaced;
  }

  /** Apply one valid transaction in {@code epoch}; returns the id it was applied under. */
  byte[] tx(long epoch, Governance.TxGovernance governance, byte[]... certificates) {
    byte[] txId = bytes(32, nextTx++);
    byte[] body = body(certificates);
    state =
        state.apply(
            txId,
            governance,
            DelegationCerts.fromTxBody(body),
            LedgerStateEventProjection.fromBody(body, true),
            epoch,
            drepActivity,
            GOV_ACTION_LIFETIME);
    return txId;
  }

  /** {@link #tx(long, Governance.TxGovernance, byte[]...)} under protocol major {@code major}. */
  byte[] txUnder(
      int major, long epoch, Governance.TxGovernance governance, byte[]... certificates) {
    byte[] txId = bytes(32, nextTx++);
    byte[] body = body(certificates);
    state =
        state.apply(
            txId,
            governance,
            DelegationCerts.fromTxBody(body),
            LedgerStateEventProjection.fromBody(body, true),
            epoch,
            drepActivity,
            GOV_ACTION_LIFETIME,
            major);
    return txId;
  }

  /** Table one info action in {@code epoch}; returns its id. */
  GovActionId table(long epoch, Credential returnAccount) {
    return new GovActionId(tx(epoch, proposals(new GovAction.InfoAction(), returnAccount)), 0);
  }

  /** A transaction of {@code epoch} that changes nothing: it only moves the state's epoch. */
  void emptyTx(long epoch) {
    tx(epoch, Governance.TxGovernance.EMPTY);
  }

  /**
   * Cross the epoch boundary into {@code enteredEpoch} over {@code ledger}, under parameters whose
   * voting thresholds are all {@code numerator / denominator}.
   */
  LedgerAccountingGovernanceState.Boundary boundary(
      long enteredEpoch, LedgerState ledger, long numerator, long denominator) {
    LedgerAccountingGovernanceState.Boundary crossed =
        state.enact(ledger, protocol(numerator, denominator), enteredEpoch, false);
    state = crossed.state();
    return crossed;
  }

  /** The DRep ratio the projection computes for {@code action} over {@code ledger}. */
  RationalView drepRatio(GovActionId action, LedgerState ledger) {
    return tally(action, ledger).drep();
  }

  /** The stake-pool ratio the projection computes for {@code action} over {@code ledger}. */
  RationalView spoRatio(GovActionId action, LedgerState ledger) {
    return tally(action, ledger).spo();
  }

  private LedgerAccountingProvider.ActionTallyView tally(GovActionId action, LedgerState ledger) {
    return state
        .actionTally(
            new LedgerGovernanceProjection.ActionId(action.txId(), action.index()),
            ledger,
            protocol(0L, 1L))
        .orElseThrow();
  }

  // ---- governance of one transaction ---------------------------------------------------------

  static Governance.TxGovernance proposals(GovAction action, Credential returnAccount) {
    return new Governance.TxGovernance(
        List.of(new ProposalProcedure(4L, rewardAccount(returnAccount), action)), Map.of());
  }

  /** Each DRep's vote on {@code action}. */
  static Governance.TxGovernance drepVotes(GovActionId action, Map<Credential, Vote> cast) {
    Map<Voter, Map<GovActionId, Vote>> perVoter = new LinkedHashMap<>();
    cast.forEach((drep, vote) -> perVoter.put(drepVoter(drep), Map.of(action, vote)));
    return new Governance.TxGovernance(List.of(), perVoter);
  }

  /** Each pool's vote on {@code action}. */
  static Governance.TxGovernance poolVotes(GovActionId action, Map<byte[], Vote> cast) {
    Map<Voter, Map<GovActionId, Vote>> perVoter = new LinkedHashMap<>();
    cast.forEach(
        (pool, vote) -> perVoter.put(new Voter(Role.POOL_KEY, pool), Map.of(action, vote)));
    return new Governance.TxGovernance(List.of(), perVoter);
  }

  static Voter drepVoter(Credential drep) {
    return new Voter(drep.isScript() ? Role.DREP_SCRIPT : Role.DREP_KEY, drep.hash());
  }

  // ---- a ledger to tally over ----------------------------------------------------------------

  /**
   * A ledger whose current epoch is {@code epoch} and whose three stake snapshots hold {@code
   * stakes}, each staker delegated to its pool of {@code poolOf}. The pool distribution is the one
   * the ledger derives from that: every pool's stake is the sum of its delegators'.
   */
  static LedgerState ledgerAt(
      long epoch, Map<Credential, Long> stakes, Map<Credential, byte[]> poolOf) {
    Map<Credential, Long> rewards = new LinkedHashMap<>();
    stakes.keySet().forEach(staker -> rewards.put(staker, 0L));
    LedgerState ledger = new LedgerState();
    StakeSnapshot snapshot = new StakeSnapshot(stakes, poolOf);
    ledger.seedSnapshots(snapshot, snapshot, snapshot, epoch);
    List<PoolDistribution.PoolStake> pools = new ArrayList<>();
    List<String> seen = new ArrayList<>();
    for (byte[] pool : poolOf.values()) {
      String hex = java.util.HexFormat.of().formatHex(pool);
      if (!seen.contains(hex)) {
        seen.add(hex);
        // Only the VRF key is read from this entry: it is what makes the pool a registered one.
        pools.add(new PoolDistribution.PoolStake(pool, bytes(32, pool[0] + 1), 0L, 1L, 0L));
      }
    }
    ledger.seedPoolVrf(new PoolDistribution(pools, 0L));
    ledger.seedDelegations(poolOf);
    ledger.seedRewards(rewards);
    return ledger;
  }

  // ---- hand-built wire -----------------------------------------------------------------------

  /** {@code transaction_body = {0: inputs, 1: outputs, 2: fee, 4: certificates}}. */
  static byte[] body(byte[]... certificates) {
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
  static byte[] voteDelegation(Credential staker, byte[] drep) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeUInt(9)
        .writeEncoded(credentialed(staker))
        .writeEncoded(drep)
        .toByteArray();
  }

  /** {@code reg_drep_cert = (16, drep_credential, coin, anchor / nil)}. */
  static byte[] drepRegistration(Credential drep) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeUInt(16)
        .writeEncoded(credentialed(drep))
        .writeUInt(500_000_000L)
        .writeNull()
        .toByteArray();
  }

  /** {@code unreg_drep_cert = (17, drep_credential, coin)}. */
  static byte[] drepUnregistration(Credential drep) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeUInt(17)
        .writeEncoded(credentialed(drep))
        .writeUInt(500_000_000L)
        .toByteArray();
  }

  /** {@code update_drep_cert = (18, drep_credential, anchor / nil)}. */
  static byte[] drepUpdate(Credential drep) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeUInt(18)
        .writeEncoded(credentialed(drep))
        .writeNull()
        .toByteArray();
  }

  /**
   * {@code credential = [0, addr_keyhash // 1, script_hash]}, also the credentialed {@code drep}.
   */
  static byte[] credentialed(Credential credential) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(credential.isScript() ? 1 : 0)
        .writeBytes(credential.hash())
        .toByteArray();
  }

  /** {@code drep = [2]}: always abstain. */
  static byte[] alwaysAbstain() {
    return new CborWriter().writeArrayHeader(1).writeUInt(2).toByteArray();
  }

  /** {@code drep = [3]}: always no confidence. */
  static byte[] alwaysNoConfidence() {
    return new CborWriter().writeArrayHeader(1).writeUInt(3).toByteArray();
  }

  /**
   * A protocol parameter array at protocol version 10.0 with committee minimum size 1, whose pool
   * and DRep voting thresholds are all {@code numerator / denominator}.
   */
  static byte[] protocol(long numerator, long denominator) {
    CborWriter writer = new CborWriter().writeArrayHeader(31);
    for (int index = 0; index < 31; index++) {
      if (index == 12) {
        writer.writeArrayHeader(2).writeUInt(PROTOCOL_MAJOR).writeUInt(0L);
      } else if (index == 22) {
        writeRatios(writer, 5, numerator, denominator);
      } else if (index == 23) {
        writeRatios(writer, 10, numerator, denominator);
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

  private static void writeRatios(CborWriter writer, int count, long numerator, long denominator) {
    writer.writeArrayHeader(count);
    for (int index = 0; index < count; index++) {
      writer.writeTag(30L).writeArrayHeader(2).writeUInt(numerator).writeUInt(denominator);
    }
  }

  static LedgerStateEventProjection.Credential neutral(Credential credential) {
    return new LedgerStateEventProjection.Credential(credential.isScript(), credential.hash());
  }

  static byte[] rewardAccount(Credential credential) {
    byte[] reward = new byte[29];
    reward[0] = (byte) (credential.isScript() ? 0xf0 : 0xe0);
    System.arraycopy(credential.hash(), 0, reward, 1, 28);
    return reward;
  }

  static RationalView rational(long numerator, long denominator) {
    return new RationalView(BigInteger.valueOf(numerator), BigInteger.valueOf(denominator));
  }

  static byte[] bytes(int count, int fill) {
    byte[] value = new byte[count];
    Arrays.fill(value, (byte) fill);
    return value;
  }
}
