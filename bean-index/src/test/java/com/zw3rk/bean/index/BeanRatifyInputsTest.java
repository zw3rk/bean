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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DelegationCerts;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeMember;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.SpoStake;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.VoteTally;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.LongUnaryOperator;
import java.util.function.ToLongFunction;
import org.junit.jupiter.api.Test;

/**
 * The bean-index RATIFY-input adapter ({@link BeanRatifyInputs}). Synthetic ground truth
 * throughout: each staker's stake and each vote-delegation edge is fixed by construction, so the
 * expected DRep stake distribution + SPO stakes are hand-computable and asserted without any
 * oracle. Covers the {@code Cert.DRep} ↔ {@code DelegationCerts.DRep} bridge, the
 * synthetic-function assembly, the projection-backed assembly, and the retained raw-pparams
 * accessor.
 */
final class BeanRatifyInputsTest {

  private static final long EPOCH = 100;
  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;
  private static final LongUnaryOperator EPOCH_OF = slot -> slot / EPOCH;

  private final Credential drepA = Credential.keyHash(Fixtures.hash28(0xA0));
  private final Credential drepUnreg = Credential.keyHash(Fixtures.hash28(0xC0));
  private final Credential s1 = Credential.keyHash(Fixtures.hash28(0x01));
  private final Credential s2 = Credential.keyHash(Fixtures.hash28(0x02));
  private final Credential s3 = Credential.keyHash(Fixtures.hash28(0x03));
  private final Credential s4 = Credential.keyHash(Fixtures.hash28(0x04));
  private final Credential poolP = Credential.keyHash(Fixtures.hash28(0x70));
  private final Credential poolQ = Credential.keyHash(Fixtures.hash28(0x71));

  // ---- helpers ---------------------------------------------------------------------------------

  private static Cert vote(Credential staker, Cert.DRep drep) {
    return new Cert.DelegStaking(staker, new Cert.Delegatee.Vote(drep));
  }

  private static IngestBlock block(long slot, int hash, long blockNo, Cert... certs) {
    return new IngestBlock(
        Fixtures.point(slot, hash),
        blockNo,
        List.of(Fixtures.btx(Fixtures.txCerts(hash, List.of(certs)))));
  }

  private static ToLongFunction<Credential> forMap(Map<Credential, Long> m) {
    return c -> m.getOrDefault(c, 0L);
  }

  private static DelegationCerts.DRep credDrep(Credential c) {
    return new DelegationCerts.DRep.Credentialed(c);
  }

  // ================================ assembly (synthetic functions) ==============================

  @Test
  void assemblesDRepDistributionAndSpoStakesFromSyntheticState() {
    // s1,s2 → registered DRep A ; s3 → always-abstain (needs no registration) ; s4 → an
    // UNregistered DRep credential (its stake must be dropped, upstream computeDRepDistr).
    GovernanceStateTracker t = new GovernanceStateTracker();
    t.apply(
        block(
            100,
            0x11,
            1,
            vote(s1, new Cert.DRep.Cred(drepA)),
            vote(s2, new Cert.DRep.Cred(drepA)),
            vote(s3, new Cert.DRep.AlwaysAbstain()),
            vote(s4, new Cert.DRep.Cred(drepUnreg))));

    Map<Credential, Long> stake = Map.of(s1, 100L, s2, 250L, s3, 50L, s4, 999L);
    Map<Credential, Long> poolStakes = Map.of(poolP, 4_000L, poolQ, 6_000L);
    CommitteeState committee = BeanRatifyInputs.emptyCommittee();

    Inputs inputs =
        BeanRatifyInputs.assemble(
            t,
            Set.of(drepA), // the DRep registry: only A is registered
            forMap(stake),
            poolStakes,
            cred -> false, // best-effort: no DRep expired
            committee,
            id -> 1_000_000L); // best-effort: far-future expiry

    // DRep distribution: A = s1(100)+s2(250) = 350 ; always-abstain = s3(50) ; the unregistered
    // credentialed DRep's stake (s4=999) is dropped.
    assertEquals(350L, inputs.dRepDistribution().stakeOf(credDrep(drepA)));
    assertEquals(50L, inputs.dRepDistribution().stakeOf(new DelegationCerts.DRep.Abstain()));
    assertEquals(0L, inputs.dRepDistribution().stakeOf(credDrep(drepUnreg)));
    assertEquals(2, inputs.dRepDistribution().perDRep().size(), "A + abstain only");

    // SPO stakes + total are the passed pool distribution; each pool defaults to NO.
    assertEquals(10_000L, inputs.totalActiveStake());
    assertEquals(2, inputs.spoStakes().size());
    for (SpoStake spo : inputs.spoStakes()) {
      assertEquals(VoteTally.DefaultVote.NO, spo.defaultVote());
    }
    assertEquals(committee, inputs.committee());
    assertTrue(inputs.expiresAfter().applyAsLong(new GovActionId(new byte[32], 0)) > 0);
  }

  @Test
  void emptyRegistryDropsAllCredentialedDRepStakeButKeepsPseudo() {
    // Negative: with an empty registry EVERY credentialed DRep is "unregistered", so only the
    // pseudo-DReps (abstain / no-confidence) — which need no registration — survive.
    GovernanceStateTracker t = new GovernanceStateTracker();
    t.apply(
        block(
            100,
            0x11,
            1,
            vote(s1, new Cert.DRep.Cred(drepA)),
            vote(s2, new Cert.DRep.AlwaysNoConfidence())));

    Inputs inputs =
        BeanRatifyInputs.assemble(
            t,
            Set.of(), // empty registry
            forMap(Map.of(s1, 100L, s2, 250L)),
            Map.of(),
            cred -> false,
            null, // null committee ⇒ emptyCommittee()
            id -> 1_000_000L);

    assertEquals(0L, inputs.dRepDistribution().stakeOf(credDrep(drepA)), "credentialed A dropped");
    assertEquals(250L, inputs.dRepDistribution().stakeOf(new DelegationCerts.DRep.NoConfidence()));
    assertEquals(1, inputs.dRepDistribution().perDRep().size());
    assertEquals(0L, inputs.totalActiveStake());
    assertEquals(BeanRatifyInputs.emptyCommittee(), inputs.committee(), "null ⇒ empty committee");
  }

  // ================================ Cert.DRep ↔ ledger DRep bridge ==============================

  @Test
  void dRepTypeBridgeRoundTripsAndBuildsVoteDelegationState() {
    // Every Cert.DRep variant maps to its ledger-conway counterpart and back, value-for-value.
    Cert.DRep cred = new Cert.DRep.Cred(drepA);
    Cert.DRep abstain = new Cert.DRep.AlwaysAbstain();
    Cert.DRep noConf = new Cert.DRep.AlwaysNoConfidence();
    for (Cert.DRep d : List.of(cred, abstain, noConf)) {
      assertEquals(d, BeanRatifyInputs.fromLedgerDRep(BeanRatifyInputs.toLedgerDRep(d)));
    }
    assertEquals(credDrep(drepA), BeanRatifyInputs.toLedgerDRep(cred));
    assertEquals(new DelegationCerts.DRep.Abstain(), BeanRatifyInputs.toLedgerDRep(abstain));
    assertEquals(new DelegationCerts.DRep.NoConfidence(), BeanRatifyInputs.toLedgerDRep(noConf));

    // The whole graph bridges into a VoteDelegationState: each staker's target is the mapped DRep,
    // and the injected registry becomes the state's registered-DRep set.
    GovernanceStateTracker t = new GovernanceStateTracker();
    t.apply(block(100, 0x11, 1, vote(s1, cred), vote(s2, abstain), vote(s3, noConf)));

    VoteDelegationState vds = BeanRatifyInputs.voteDelegationState(t, Set.of(drepA));
    assertEquals(credDrep(drepA), vds.delegationOf(s1).orElseThrow());
    assertEquals(new DelegationCerts.DRep.Abstain(), vds.delegationOf(s2).orElseThrow());
    assertEquals(new DelegationCerts.DRep.NoConfidence(), vds.delegationOf(s3).orElseThrow());
    assertTrue(vds.isRegistered(drepA), "injected registry ⇒ registered");
    assertFalse(vds.isRegistered(drepUnreg));
    // Mapping each target back recovers the tracker's original Cert.DRep.
    assertEquals(cred, BeanRatifyInputs.fromLedgerDRep(vds.delegationOf(s1).orElseThrow()));
  }

  // ================================ projection-backed convenience ===============================

  @Test
  void assembleFromProjectionUsesSetSnapshotStakeAndPoolDistribution() {
    byte[] poolA = Fixtures.hash28(0x70);
    byte[] vrfA = filled(32, 0x7F);
    LedgerState ls = new LedgerState();
    // Register pool A's VRF key so the set-snapshot distribution includes it.
    ls.seedPoolVrf(
        new PoolDistribution(List.of(new PoolDistribution.PoolStake(poolA, vrfA, 0L, 0L, 0L)), 0L));
    // The `set` snapshot (2nd arg) is the ratification weight: s1=100, s2=250, both delegate to A.
    StakeSnapshot set = new StakeSnapshot(Map.of(s1, 100L, s2, 250L), Map.of(s1, poolA, s2, poolA));
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, set, empty, 300L); // currentEpoch = 300
    LedgerAccountingProjection accounting =
        new LedgerAccountingProjection(ls, EPOCH_OF, MAX_SUPPLY, 8);

    // s1,s2 vote-delegate to registered DRep A.
    GovernanceStateTracker t = new GovernanceStateTracker();
    t.apply(
        block(
            100,
            0x11,
            1,
            vote(s1, new Cert.DRep.Cred(drepA)),
            vote(s2, new Cert.DRep.Cred(drepA))));

    Inputs inputs =
        BeanRatifyInputs.assemble(
            t, accounting, Set.of(drepA), cred -> false, null, id -> 1_000_000L);

    // DRep distribution weighted by the `set` snapshot stake: A = 100 + 250 = 350.
    assertEquals(350L, inputs.dRepDistribution().stakeOf(credDrep(drepA)));
    // SPO stake from poolDistributionForEpoch(currentEpoch): pool A = 350, total = 350.
    assertEquals(350L, inputs.totalActiveStake());
    assertEquals(1, inputs.spoStakes().size());
    assertEquals(350L, inputs.spoStakes().get(0).stake());
    assertEquals(Credential.keyHash(poolA), inputs.spoStakes().get(0).poolId());
    // The exposed per-pool set-stake accessor #70/#71 consume.
    Map<Credential, Long> byCred = BeanRatifyInputs.poolSetStakeByCredential(accounting, 300L);
    assertEquals(Map.of(Credential.keyHash(poolA), 350L), byCred);
  }

  // ================================ committee state bridge (#77) =================================

  @Test
  void committeeStateFromBridgesTrackerToCommitteeStateAsOfEpoch() {
    // A committee of three, term epoch 500, quorum 2/3: cold1/cold2 authorize a hot credential,
    // cold3 authorizes then resigns (stops counting). Bridged as-of epoch 400 (before term expiry).
    Credential cold1 = Credential.keyHash(Fixtures.hash28(0xC1));
    Credential cold2 = Credential.keyHash(Fixtures.hash28(0xC2));
    Credential cold3 = Credential.keyHash(Fixtures.hash28(0xC3));
    Credential hot1 = Credential.keyHash(Fixtures.hash28(0xD1));
    Credential hot2 = Credential.keyHash(Fixtures.hash28(0xD2));
    Credential hot3 = Credential.keyHash(Fixtures.hash28(0xD3));

    LinkedHashMap<Credential, Long> seed = new LinkedHashMap<>();
    seed.put(cold1, 500L);
    seed.put(cold2, 500L);
    seed.put(cold3, 500L);
    CommitteeStateTracker tracker = new CommitteeStateTracker(seed, Ratio.of(2, 3));
    tracker.apply(
        block(
            100,
            0x21,
            1,
            new Cert.AuthHotCommittee(cold1, hot1),
            new Cert.AuthHotCommittee(cold2, hot2),
            new Cert.AuthHotCommittee(cold3, hot3)));
    tracker.apply(block(200, 0x22, 2, new Cert.ResignColdCommittee(cold3)));

    CommitteeState cs = BeanRatifyInputs.committeeStateFrom(tracker, 400L);

    // Quorum + standing mirror the tracker; members are insertion-ordered (cold1, cold2, cold3).
    assertEquals(Ratio.of(2, 3), cs.quorum());
    assertTrue(cs.elected());
    assertTrue(cs.healthy());
    assertEquals(3, cs.members().size());
    CommitteeMember m1 = cs.members().get(0);
    CommitteeMember m2 = cs.members().get(1);
    CommitteeMember m3 = cs.members().get(2);
    assertEquals(Optional.of(hot1), m1.hotCredential());
    assertTrue(m1.active(), "cold1 authorized, term not expired ⇒ counts");
    assertEquals(Optional.of(hot2), m2.hotCredential());
    assertTrue(m2.active(), "cold2 authorized, term not expired ⇒ counts");
    // cold3 resigned: no counting hot credential, does not count.
    assertTrue(m3.hotCredential().isEmpty());
    assertFalse(m3.active(), "cold3 resigned ⇒ does not count");
  }

  @Test
  void committeeStateFromRespectsTermExpiryAtTheQueryEpoch() {
    // A single authorized member with term epoch 500: counts at 500 (inclusive), not at 501.
    Credential cold = Credential.keyHash(Fixtures.hash28(0xC1));
    Credential hot = Credential.keyHash(Fixtures.hash28(0xD1));
    CommitteeStateTracker tracker = new CommitteeStateTracker(Map.of(cold, 500L), Ratio.of(1, 1));
    tracker.apply(block(100, 0x21, 1, new Cert.AuthHotCommittee(cold, hot)));

    assertTrue(BeanRatifyInputs.committeeStateFrom(tracker, 500L).members().get(0).active());
    assertFalse(BeanRatifyInputs.committeeStateFrom(tracker, 501L).members().get(0).active());
  }

  @Test
  void committeeStateFromAnEmptyTrackerYieldsNoMembers() {
    // Negative / from-genesis degrade: a tracker that seeds no committee bridges to a members-less
    // CommitteeState (elected/healthy false) — the honest 0/0 the caller renders as a null ratio.
    CommitteeState cs = BeanRatifyInputs.committeeStateFrom(new CommitteeStateTracker(), 400L);
    assertTrue(cs.members().isEmpty());
    assertFalse(cs.elected());
    assertFalse(cs.healthy());
  }

  // ================================ retained raw pparams (#68) ==================================

  @Test
  void rawProtocolParamsAccessorReturnsSeededArrayAndDefensivelyCopies() {
    LedgerState ls = new LedgerState();
    LedgerAccountingProjection accounting =
        new LedgerAccountingProjection(ls, EPOCH_OF, MAX_SUPPLY, 8);
    assertTrue(accounting.rawProtocolParams().isEmpty(), "absent before install");

    byte[] raw = new byte[] {(byte) 0x82, 0x01, 0x02, 0x03};
    accounting.withRawProtocolParams(raw);

    byte[] got = accounting.rawProtocolParams().orElseThrow();
    assertArrayEquals(raw, got);
    assertNotSame(raw, got, "accessor returns a defensive copy");

    // Mutating the source or the returned array must not corrupt the retained value.
    raw[0] = 0x00;
    got[1] = 0x7F;
    assertArrayEquals(
        new byte[] {(byte) 0x82, 0x01, 0x02, 0x03},
        accounting.rawProtocolParams().orElseThrow(),
        "retained array is isolated from both source and returned copies");
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
