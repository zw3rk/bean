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
package com.zw3rk.bean.index;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance.CommitteeMember;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.TxGovernance;
import com.zw3rk.bean.ledger.conway.Governance.UnitInterval;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.SpoStake;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.VoteTally;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongUnaryOperator;

/**
 * Task&nbsp;#80 (COV-R4) shared synthetic ground truth for the committee-enactment wiring tests: a
 * post-bootstrap (PV10) pparams array with all voting thresholds ½, a tabled committee action with
 * a unanimous DRep+SPO {@code YES}, and a seeded {@link CommitteeStateTracker}. No oracle, no
 * network — the boundary enacts the action by construction, so the resulting committee is
 * hand-computable.
 */
public final class CommitteeEnactmentScenario {

  private CommitteeEnactmentScenario() {}

  public static final long EPOCH = 100; // slots per synthetic epoch
  public static final LongUnaryOperator EPOCH_OF = slot -> slot / EPOCH;
  public static final long MAX_SUPPLY = 45_000_000_000_000_000L;

  public static final byte[] DREP = f28(0xD1);
  public static final byte[] POOL = f28(0xB1);

  /** A committee hot credential whose YES lets a committee-gated action (ParameterChange) enact. */
  public static final byte[] CC_HOT = f28(0xC1);

  /** A member the seed committee holds and the enacted UpdateCommittee removes. */
  public static final Credential COLD_REMOVE = Credential.keyHash(f28(0x0B));

  /** A member the seed committee holds and the enactment leaves untouched. */
  public static final Credential COLD_KEEP = Credential.keyHash(f28(0x0A));

  /** A member the enacted UpdateCommittee adds (term epoch 800). */
  public static final Credential COLD_ADD = Credential.keyHash(f28(0x0C));

  public static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  public static byte[] f32(int b) {
    return filled(32, b);
  }

  public static byte[] f28(int b) {
    return filled(28, b);
  }

  /** PV{@code major} pparams (idx 0 minFeeA, idx 12 protocol_version, idx 22/23 ½ thresholds). */
  public static byte[] pparamsArray(int major) {
    CborWriter w = new CborWriter().writeArrayHeader(24);
    for (int i = 0; i < 24; i++) {
      if (i == 0) {
        w.writeUInt(44L);
      } else if (i == 12) {
        w.writeArrayHeader(2).writeUInt(major).writeUInt(0);
      } else if (i == 22) {
        w.writeArrayHeader(5);
        for (int k = 0; k < 5; k++) {
          w.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(2);
        }
      } else if (i == 23) {
        w.writeArrayHeader(10);
        for (int k = 0; k < 10; k++) {
          w.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(2);
        }
      } else {
        w.writeUInt(i);
      }
    }
    return w.toByteArray();
  }

  /**
   * Table {@code action} by tx {@code txId}, then a unanimous DRep+SPO+committee {@code YES} on it.
   * The committee YES is what lets a committee-gated action (a {@code ParameterChange}) enact; a
   * committee action ({@code UpdateCommittee}/{@code NoConfidence}) ignores it (its committee gate
   * is {@code NoVotingAllowed}), so the same recipe ratifies either kind by construction.
   */
  public static GovState tabled(byte[] txId, GovAction action) {
    GovActionId id = new GovActionId(txId, 0);
    return GovState.EMPTY
        .applyTx(
            txId, new TxGovernance(List.of(new ProposalProcedure(0L, f28(0xE0), action)), Map.of()))
        .applyTx(
            f32(0x04),
            new TxGovernance(
                List.of(),
                Map.of(
                    new Voter(Role.DREP_KEY, DREP), Map.of(id, Vote.YES),
                    new Voter(Role.POOL_KEY, POOL), Map.of(id, Vote.YES),
                    new Voter(Role.CC_HOT_KEY, CC_HOT), Map.of(id, Vote.YES))));
  }

  /** Post-bootstrap tally inputs: the DRep + SPO + committee clear ½ unanimously. */
  public static Inputs unanimousInputs() {
    return new Inputs(
        new DRepStakeDistribution(Map.of(new DRep.Credentialed(Credential.keyHash(DREP)), 1_000L)),
        c -> false,
        List.of(new SpoStake(Credential.keyHash(POOL), 1_000L, VoteTally.DefaultVote.NO)),
        1_000L,
        new CommitteeState(
            List.of(
                new com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeMember(
                    Optional.of(Credential.keyHash(CC_HOT)), true)),
            Ratio.of(1, 2),
            true,
            true),
        actionId -> 1_000L);
  }

  public static LedgerState seededLedgerAt(long epoch) {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, epoch);
    ls.seedPots(new Pots(1_000L, 2_000L, 0L));
    return ls;
  }

  public static IngestBlock block(long slot, int hashByte, long blockNo) {
    return new IngestBlock(
        new IndexPoint(slot, f32(hashByte)),
        blockNo,
        List.<ConwayBlockBody.BlockTransaction>of(),
        10,
        0);
  }

  /** An accounting projection seeded at epoch 300 with the tabled action + enactment source. */
  public static LedgerAccountingProjection projection(GovState gov, boolean enforce) {
    byte[] seed = pparamsArray(10);
    Inputs inputs = unanimousInputs();
    return new LedgerAccountingProjection(seededLedgerAt(300), EPOCH_OF, MAX_SUPPLY, 8)
        .withProtocolParams(SnapshotLoader.protocolParamsFromArray(seed))
        .withRawProtocolParams(seed)
        .withRatifyEnactment(
            new RatifyEnactment(() -> gov, GovRelation.ROOT, e -> inputs, enforce));
  }

  /** An UpdateCommittee that removes {@link #COLD_REMOVE}, adds {@link #COLD_ADD} (term 800). */
  public static GovAction updateCommittee() {
    return new GovAction.UpdateCommittee(
        Optional.empty(),
        List.of(COLD_REMOVE),
        List.of(new CommitteeMember(COLD_ADD, 800L)),
        new UnitInterval(BigInteger.valueOf(3), BigInteger.valueOf(5)));
  }

  /** A seed committee of {@link #COLD_REMOVE} + {@link #COLD_KEEP} (term 500, quorum 2/3). */
  public static CommitteeStateTracker seededTracker() {
    Map<Credential, Long> members = new LinkedHashMap<>();
    members.put(COLD_REMOVE, 500L);
    members.put(COLD_KEEP, 500L);
    return new CommitteeStateTracker(members, Ratio.of(2, 3));
  }
}
