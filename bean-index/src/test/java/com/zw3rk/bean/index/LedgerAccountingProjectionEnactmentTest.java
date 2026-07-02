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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.TxGovernance;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeMember;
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
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongUnaryOperator;
import org.junit.jupiter.api.Test;

/**
 * Task&nbsp;#71 — the ledger-accounting projection runs Conway RATIFY/ENACT at each epoch boundary
 * over the retained raw pparams array (#68) and, <b>under enforce only</b>, installs the enacted
 * pparams as the served value so {@code ScanNetworkApi.protocolParameters()} reflects the CURRENT
 * enacted parameters. The engine itself ({@link GovernanceEnactment#enactForEpoch}) is pinned
 * byte-for-byte by ledger-conway's {@code GovernanceEnactmentTest}; here we prove the projection's
 * <em>wiring</em>: the boundary trigger, the monitor→enforce gate, the re-decode, and rollback.
 *
 * <p>Synthetic ground truth (no oracle, no network): the tabled {@code ParameterChange} sets {@code
 * minFeeA} to a hand-chosen value; a unanimous DRep+SPO+committee Yes over a post-bootstrap (PV10)
 * pparams array ratifies it (the {@code GovernanceEnactmentTest} recipe), so the enacted value is
 * known by construction.
 */
final class LedgerAccountingProjectionEnactmentTest {

  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;
  private static final long EPOCH = 100; // slots per synthetic epoch
  private static final LongUnaryOperator EPOCH_OF = slot -> slot / EPOCH;

  private static final long SEED_MIN_FEE_A = 44L; // idx 0 in the seed pparams array
  private static final long ENACTED_MIN_FEE_A = 99L; // what the ParameterChange sets it to

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] f32(int b) {
    return filled(32, b);
  }

  private static byte[] f28(int b) {
    return filled(28, b);
  }

  /**
   * A 24-field Conway PParams positional array decodable by BOTH {@link
   * SnapshotLoader#protocolParamsFromArray} (fieldCount ≤ 30 ⇒ it reads idx 0/1/3/5/6/14 and stops)
   * and {@code Enact}/{@code RatifyThresholds} (idx 12 protocol version, idx 22/23 = the ½
   * pool/drep thresholds). idx 0 = {@code minFeeA} (the field the ParameterChange changes).
   */
  private static byte[] pparamsArray(int major) {
    CborWriter w = new CborWriter().writeArrayHeader(24);
    for (int i = 0; i < 24; i++) {
      if (i == 0) {
        w.writeUInt(SEED_MIN_FEE_A); // idx 0 minFeeA
      } else if (i == 12) {
        w.writeArrayHeader(2).writeUInt(major).writeUInt(0); // idx 12 protocol_version
      } else if (i == 22) {
        w.writeArrayHeader(5); // idx 22 pool_voting_thresholds (5 unit-intervals, ½)
        for (int k = 0; k < 5; k++) {
          w.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(2);
        }
      } else if (i == 23) {
        w.writeArrayHeader(10); // idx 23 drep_voting_thresholds (10 unit-intervals, ½)
        for (int k = 0; k < 10; k++) {
          w.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(2);
        }
      } else {
        w.writeUInt(i);
      }
    }
    return w.toByteArray();
  }

  /** The update-map CBOR for a ParameterChange that sets {@code minFeeA} (key 0). */
  private static byte[] minFeeAUpdate(long value) {
    return new CborWriter().writeMapHeader(1).writeUInt(0).writeUInt(value).toByteArray();
  }

  /**
   * A GovState with a {@code ParameterChange} (minFeeA → {@link #ENACTED_MIN_FEE_A}) tabled by tx
   * {@code txId}, then a unanimous Yes from a DRep, an SPO and a committee member.
   */
  private static GovState tabledMinFeeAChange(byte[] txId, byte[] drep, byte[] pool, byte[] ccHot) {
    GovActionId id = new GovActionId(txId, 0);
    GovAction change =
        new GovAction.ParameterChange(
            Optional.empty(), minFeeAUpdate(ENACTED_MIN_FEE_A), Optional.empty());
    return GovState.EMPTY
        .applyTx(
            txId, new TxGovernance(List.of(new ProposalProcedure(0L, f28(0xE0), change)), Map.of()))
        .applyTx(
            f32(0x04),
            new TxGovernance(
                List.of(),
                Map.of(
                    new Voter(Role.DREP_KEY, drep), Map.of(id, Vote.YES),
                    new Voter(Role.POOL_KEY, pool), Map.of(id, Vote.YES),
                    new Voter(Role.CC_HOT_KEY, ccHot), Map.of(id, Vote.YES))));
  }

  /** The post-bootstrap (PV10) tally inputs: DRep+SPO+committee all clear ½ unanimously. */
  private static Inputs unanimousInputs(byte[] drep, byte[] pool, byte[] ccHot) {
    return new Inputs(
        new DRepStakeDistribution(Map.of(new DRep.Credentialed(Credential.keyHash(drep)), 1_000L)),
        c -> false,
        List.of(new SpoStake(Credential.keyHash(pool), 1_000L, VoteTally.DefaultVote.NO)),
        1_000L,
        new CommitteeState(
            List.of(new CommitteeMember(Optional.of(Credential.keyHash(ccHot)), true)),
            Ratio.of(1, 2),
            true,
            true),
        actionId -> 1_000L);
  }

  /** A ledger seeded at {@code epoch} with empty σ snapshots + pots (enough to tick a boundary). */
  private static LedgerState seededLedgerAt(long epoch) {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, epoch);
    ls.seedPots(new Pots(1_000L, 2_000L, 0L));
    return ls;
  }

  private static IngestBlock block(long slot, int hashByte, long blockNo) {
    return new IngestBlock(
        new IndexPoint(slot, f32(hashByte)),
        blockNo,
        List.<ConwayBlockBody.BlockTransaction>of(),
        10,
        0);
  }

  /** Seed a PV10 projection with an installed enactment source at the given enforce mode. */
  private static LedgerAccountingProjection projectionWithEnactment(boolean enforce) {
    byte[] seed = pparamsArray(10);
    GovState gov = tabledMinFeeAChange(f32(0x03), f28(0xD1), f28(0xB1), f28(0xC1));
    Inputs inputs = unanimousInputs(f28(0xD1), f28(0xB1), f28(0xC1));
    return new LedgerAccountingProjection(seededLedgerAt(300), EPOCH_OF, MAX_SUPPLY, 8)
        .withProtocolParams(SnapshotLoader.protocolParamsFromArray(seed))
        .withRawProtocolParams(seed)
        .withRatifyEnactment(
            new RatifyEnactment(() -> gov, GovRelation.ROOT, e -> inputs, enforce));
  }

  @Test
  void enforceInstallsTheEnactedParameterAsTheServedValueAfterTheBoundary() {
    LedgerAccountingProjection p = projectionWithEnactment(true);
    assertEquals(SEED_MIN_FEE_A, p.protocolParams().orElseThrow().minFeeA(), "served seed minFeeA");

    // A block within epoch 300 (no boundary yet): the served value is unchanged.
    p.apply(block(30_000, 0xA1, 1));
    assertEquals(300L, p.currentEpoch());
    assertEquals(
        SEED_MIN_FEE_A, p.protocolParams().orElseThrow().minFeeA(), "no boundary, no enact");

    // A block in epoch 301 crosses the boundary → RATIFY/ENACT runs and, under enforce, installs
    // the
    // enacted minFeeA = 99 into the served pparams.
    p.apply(block(30_100, 0xB1, 2));
    assertEquals(301L, p.currentEpoch(), "boundary tick advanced the epoch");
    assertEquals(
        ENACTED_MIN_FEE_A,
        p.protocolParams().orElseThrow().minFeeA(),
        "enforce serves the ENACTED minFeeA after the boundary");
    // The retained raw array now decodes to the same enacted value (round-trips through the array).
    assertEquals(
        ENACTED_MIN_FEE_A,
        SnapshotLoader.protocolParamsFromArray(p.rawProtocolParams().orElseThrow()).minFeeA(),
        "the raw pparams array was replaced with the enacted one");
    assertTrue(p.enactedRelation().isPresent(), "the enacted-action chain is threaded forward");
  }

  @Test
  void monitorOnlyLeavesTheServedParamsByteExactThoughTheCandidateEnacts() {
    LedgerAccountingProjection p = projectionWithEnactment(false);
    byte[] rawBefore = p.rawProtocolParams().orElseThrow();

    // The candidate WOULD enact minFeeA = 99 (proving it ratifies) — but monitor-only must not
    // change the served value.
    byte[] candidatePparams = p.candidateEnactmentForEpoch(301).orElseThrow().pparams();
    assertEquals(
        ENACTED_MIN_FEE_A,
        SnapshotLoader.protocolParamsFromArray(candidatePparams).minFeeA(),
        "the candidate outcome enacts minFeeA = 99");

    p.apply(block(30_000, 0xA1, 1));
    p.apply(block(30_100, 0xB1, 2)); // cross the boundary in monitor-only mode

    assertEquals(
        301L, p.currentEpoch(), "the boundary still ticks (monitor does not block the fold)");
    assertEquals(
        SEED_MIN_FEE_A,
        p.protocolParams().orElseThrow().minFeeA(),
        "monitor-only leaves the served minFeeA at the seed value");
    assertArrayEquals(
        rawBefore, p.rawProtocolParams().orElseThrow(), "the raw pparams array is byte-exact");
  }

  @Test
  void aReorgAcrossTheEnactingBoundaryRestoresTheServedParams() {
    LedgerAccountingProjection p = projectionWithEnactment(true);
    IngestBlock b1 = block(30_000, 0xA1, 1);
    p.apply(b1);
    p.apply(block(30_100, 0xB1, 2)); // crosses the boundary → enacts minFeeA = 99
    assertEquals(ENACTED_MIN_FEE_A, p.protocolParams().orElseThrow().minFeeA(), "enacted");

    // Roll back the boundary-crossing block: the enacted pparams change is undone with it.
    p.rollbackTo(b1.point());
    assertEquals(300L, p.currentEpoch(), "the boundary tick was reverted");
    assertEquals(
        SEED_MIN_FEE_A,
        p.protocolParams().orElseThrow().minFeeA(),
        "the reorg restored the pre-enactment served minFeeA");
  }

  @Test
  void emptyRawPparamsFromGenesisIsANoOpAndDoesNotCrash() {
    // The from-genesis / checkpoint path retains NO raw pparams array (#68 installs it only on the
    // snapshot seed). Installing an enactment source without a raw array must no-op cleanly at the
    // boundary, leaving the decoded params (if any) as-is.
    GovState gov = tabledMinFeeAChange(f32(0x03), f28(0xD1), f28(0xB1), f28(0xC1));
    Inputs inputs = unanimousInputs(f28(0xD1), f28(0xB1), f28(0xC1));
    LedgerAccountingProjection p =
        new LedgerAccountingProjection(seededLedgerAt(300), EPOCH_OF, MAX_SUPPLY, 8)
            // A partial from-genesis decoded seed, but NO withRawProtocolParams.
            .withProtocolParams(SnapshotLoader.protocolParamsFromArray(pparamsArray(10)), false)
            .withRatifyEnactment(
                new RatifyEnactment(() -> gov, GovRelation.ROOT, e -> inputs, true));
    assertTrue(p.rawProtocolParams().isEmpty(), "no raw array retained (from-genesis)");
    assertFalse(p.candidateEnactmentForEpoch(301).isPresent(), "no candidate without a raw array");

    long before = p.protocolParams().orElseThrow().minFeeA();
    assertDoesNotThrow(
        () -> {
          p.apply(block(30_000, 0xA1, 1));
          p.apply(block(30_100, 0xB1, 2)); // cross the boundary — must no-op cleanly
        });
    assertEquals(301L, p.currentEpoch(), "the boundary still ticks");
    assertEquals(
        before,
        p.protocolParams().orElseThrow().minFeeA(),
        "no raw array ⇒ enactment is a no-op; the decoded params are left as-is");
    assertFalse(p.isDegraded(), "the no-op did not degrade the projection");
  }
}
