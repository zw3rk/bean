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
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.TxGovernance;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.LongUnaryOperator;
import org.junit.jupiter.api.Test;

/**
 * Task&nbsp;#75 (COV-P) — the production wiring seam {@link RatifyEnactment#fromIndexState}
 * composed with a real {@link LedgerAccountingProjection}, {@link GovernanceStateTracker} and
 * {@link CommitteeStateTracker}, then installed via {@link
 * LedgerAccountingProjection#withRatifyEnactment} (exactly what {@code
 * BeanIndexMain.installRatifyEnactment} does). This proves the RATIFY inputs the index assembles
 * from its own folded state actually ratify a tabled {@code ParameterChange}, and that the
 * monitor/enforce gate behaves as {@code LedgerAccountingProjectionEnactmentTest} pins for the
 * hand-built inputs — here the DRep + SPO stake are DERIVED live from the {@code set} snapshot, not
 * supplied.
 *
 * <p>Synthetic ground truth (no oracle, no network): a single staker with 1000 stake delegates to a
 * registered DRep and to a pool; the same DRep, pool and a committee member vote {@code YES} on a
 * {@code ParameterChange} that sets {@code minFeeA = 99} over a post-bootstrap (PV10) pparams
 * array. Every ratification weight is 100%, so the enacted value is known by construction.
 */
final class RatifyEnactmentWiringTest {

  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;
  private static final long EPOCH = 100; // slots per synthetic epoch
  private static final LongUnaryOperator EPOCH_OF = slot -> slot / EPOCH;

  private static final long SEED_MIN_FEE_A = 44L; // idx 0 in the seed pparams array
  private static final long ENACTED_MIN_FEE_A = 99L; // what the ParameterChange sets it to

  // The unanimous voters: the DRep key hash, the pool key hash and the committee hot credential —
  // reused both as the vote Voter identities (raw 28-byte hashes) and as the derived-stake keys.
  private static final byte[] DREP_HASH = f28(0xD1);
  private static final byte[] POOL_HASH = f28(0xB1);
  private static final byte[] CC_HOT = f28(0xC1);
  private static final Credential STAKER = Credential.keyHash(f28(0x01));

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
   * A PV10 Conway pparams positional array (the {@code LedgerAccountingProjectionEnactmentTest}
   * recipe): idx 0 minFeeA, idx 12 protocol_version, idx 22/23 the ½ pool/drep thresholds.
   */
  private static byte[] pparamsArray(int major) {
    CborWriter w = new CborWriter().writeArrayHeader(24);
    for (int i = 0; i < 24; i++) {
      if (i == 0) {
        w.writeUInt(SEED_MIN_FEE_A);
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

  private static byte[] minFeeAUpdate(long value) {
    return new CborWriter().writeMapHeader(1).writeUInt(0).writeUInt(value).toByteArray();
  }

  /**
   * A GovState with a {@code ParameterChange} tabled by {@code txId}, then a unanimous DRep+SPO+CC
   * YES — the same shape {@code LedgerAccountingProjectionEnactmentTest} uses.
   */
  private static GovState tabledMinFeeAChange(byte[] txId) {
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
                    new Voter(Role.DREP_KEY, DREP_HASH), Map.of(id, Vote.YES),
                    new Voter(Role.POOL_KEY, POOL_HASH), Map.of(id, Vote.YES),
                    new Voter(Role.CC_HOT_KEY, CC_HOT), Map.of(id, Vote.YES))));
  }

  /**
   * A ledger seeded at epoch 300 with the {@code set} snapshot carrying the staker's 1000 stake
   * delegated to {@code POOL_HASH} — and {@code mark == set} so the same non-empty distribution
   * survives one boundary rotation (post-tick {@code set} becomes the old {@code mark}). The pool's
   * VRF is registered so {@code poolDistributionForEpoch} includes it.
   */
  private static LedgerState seededLedger() {
    LedgerState ls = new LedgerState();
    ls.seedPoolVrf(
        new PoolDistribution(
            List.of(new PoolDistribution.PoolStake(POOL_HASH, f32(0x7F), 0L, 0L, 0L)), 0L));
    StakeSnapshot stake = new StakeSnapshot(Map.of(STAKER, 1_000L), Map.of(STAKER, POOL_HASH));
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(stake, stake, empty, 300L); // mark = set = stake; currentEpoch = 300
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

  /**
   * Build the accounting projection with a {@link RatifyEnactment} assembled by the PRODUCTION seam
   * {@link RatifyEnactment#fromIndexState} — the DRep/SPO inputs come live from the folded trackers
   * + the accounting {@code set} snapshot; only the registry/expiry/committee are best-effort.
   */
  private static LedgerAccountingProjection projectionWithFromIndexState(boolean enforce) {
    byte[] seed = pparamsArray(10);
    LedgerAccountingProjection accounting =
        new LedgerAccountingProjection(seededLedger(), EPOCH_OF, MAX_SUPPLY, 8)
            .withProtocolParams(SnapshotLoader.protocolParamsFromArray(seed))
            .withRawProtocolParams(seed);

    // The vote-delegation graph: the staker delegates its vote to the registered DRep.
    Credential drep = Credential.keyHash(DREP_HASH);
    GovernanceStateTracker govTracker = new GovernanceStateTracker();
    govTracker.apply(
        new IngestBlock(
            new IndexPoint(100, f32(0x11)),
            1,
            List.of(
                Fixtures.btx(
                    Fixtures.txCerts(
                        0x11,
                        List.of(
                            new Cert.DelegStaking(
                                STAKER, new Cert.Delegatee.Vote(new Cert.DRep.Cred(drep)))))))));

    // The committee: one authorized member (hot = CC_HOT), term epoch 500, ½ quorum — bridged
    // as-of the seed epoch exactly as installRatifyEnactment does.
    Credential cold = Credential.keyHash(f28(0xCC));
    CommitteeStateTracker committeeTracker =
        new CommitteeStateTracker(Map.of(cold, 500L), Ratio.of(1, 2));
    committeeTracker.apply(
        new IngestBlock(
            new IndexPoint(120, f32(0x12)),
            2,
            List.of(
                Fixtures.btx(
                    Fixtures.txCerts(
                        0x12,
                        List.of(new Cert.AuthHotCommittee(cold, Credential.keyHash(CC_HOT))))))));
    CommitteeState committee =
        BeanRatifyInputs.committeeStateFrom(committeeTracker, accounting.currentEpoch());

    GovState gov = tabledMinFeeAChange(f32(0x03));
    accounting.withRatifyEnactment(
        RatifyEnactment.fromIndexState(
            () -> gov,
            GovRelation.ROOT,
            govTracker,
            accounting,
            Set.of(drep), // the DRep registry (best-effort)
            credential -> false, // no DRep expired (best-effort)
            committee,
            actionId -> Long.MAX_VALUE, // keep the action eligible (best-effort)
            enforce));
    return accounting;
  }

  @Test
  void fromIndexStateInputsRatifyTheTabledParameterChange() {
    // The candidate outcome the DERIVED (live set-snapshot) inputs produce enacts minFeeA = 99,
    // proving fromIndexState assembled a ratifying tally from the folded index state.
    LedgerAccountingProjection p = projectionWithFromIndexState(false);
    byte[] candidate = p.candidateEnactmentForEpoch(301).orElseThrow().pparams();
    assertEquals(
        ENACTED_MIN_FEE_A,
        SnapshotLoader.protocolParamsFromArray(candidate).minFeeA(),
        "the derived inputs ratify the ParameterChange (candidate enacts minFeeA = 99)");
  }

  @Test
  void enforceInstallsTheEnactedParameterAsTheServedValueAfterTheBoundary() {
    LedgerAccountingProjection p = projectionWithFromIndexState(true);
    assertEquals(SEED_MIN_FEE_A, p.protocolParams().orElseThrow().minFeeA(), "served seed minFeeA");

    p.apply(block(30_000, 0xA1, 1)); // within epoch 300, no boundary
    assertEquals(300L, p.currentEpoch());
    assertEquals(SEED_MIN_FEE_A, p.protocolParams().orElseThrow().minFeeA(), "no boundary yet");

    p.apply(block(30_100, 0xB1, 2)); // crosses into epoch 301 → RATIFY/ENACT runs
    assertEquals(301L, p.currentEpoch(), "boundary tick advanced the epoch");
    assertEquals(
        ENACTED_MIN_FEE_A,
        p.protocolParams().orElseThrow().minFeeA(),
        "enforce serves the ENACTED minFeeA after the boundary");
    assertEquals(
        ENACTED_MIN_FEE_A,
        SnapshotLoader.protocolParamsFromArray(p.rawProtocolParams().orElseThrow()).minFeeA(),
        "the retained raw array was replaced with the enacted one");
  }

  @Test
  void monitorOnlyLeavesTheServedParamsByteExactAcrossTheBoundary() {
    LedgerAccountingProjection p = projectionWithFromIndexState(false);
    byte[] rawBefore = p.rawProtocolParams().orElseThrow();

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
    assertTrue(
        p.enactedRelation().isPresent(), "the enacted-action chain is still threaded forward");
  }

  @Test
  void fromGenesisWithoutARawArrayIsACleanNoOp() {
    // The from-genesis path without an alonzo/conway genesis retains NO raw pparams array.
    // Installing
    // a fromIndexState enactment must no-op cleanly at the boundary — no candidate, no crash, no
    // degrade — leaving the (partial) decoded params as-is. Mirrors installRatifyEnactment's guard.
    byte[] seed = pparamsArray(10);
    Credential drep = Credential.keyHash(DREP_HASH);
    GovernanceStateTracker govTracker = new GovernanceStateTracker();
    GovState gov = tabledMinFeeAChange(f32(0x03));
    LedgerAccountingProjection p =
        new LedgerAccountingProjection(seededLedger(), EPOCH_OF, MAX_SUPPLY, 8)
            // A partial from-genesis decoded seed, but NO withRawProtocolParams.
            .withProtocolParams(SnapshotLoader.protocolParamsFromArray(seed), false);
    p.withRatifyEnactment(
        RatifyEnactment.fromIndexState(
            () -> gov,
            GovRelation.ROOT,
            govTracker,
            p,
            Set.of(drep),
            credential -> false,
            BeanRatifyInputs.emptyCommittee(),
            actionId -> Long.MAX_VALUE,
            true)); // even under enforce: no raw array ⇒ nothing to enact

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
