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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosCertVerifier;
import com.zw3rk.bean.consensus.leios.LeiosCommittee;
import com.zw3rk.bean.consensus.leios.LeiosVoteTally;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.PreDecodedBlock;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.leios.LeiosCert;
import com.zw3rk.bean.network.protocols.leios.LeiosCertificate;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.node.SyntheticLeiosBlocks;
import com.zw3rk.bean.node.leios.LeiosCertValidationException;
import com.zw3rk.bean.node.leios.LeiosClosureDivergence;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression and falsification tests for <b>L-CERT</b>: "Verify Leios Endorser Block Certificates
 * Before Applying to UTxO".
 *
 * <p>Validates consensus invariants:
 *
 * <ol>
 *   <li>Rule A: A block asserting {@code leiosCertified == false} must NOT carry a certificate.
 *   <li>Rule B: A block asserting {@code leiosCertified == true} MUST carry a certificate.
 *   <li>Rule C: A block asserting {@code leiosCertified == true} must carry a cryptographically
 *       valid certificate signed by a quorum threshold {@code τ} over the announcing parent RB
 *       hash.
 * </ol>
 */
final class Regression_lcert_verify_eb_certificates {

  private static final long TAU_NUM = 3;
  private static final long TAU_DEN = 4;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] pid(int n) {
    byte[] b = new byte[28];
    for (int i = 0; i < 28; i++) {
      b[i] = (byte) (n * 17 + i);
    }
    return b;
  }

  private static byte[] eid(int seed) {
    byte[] b = new byte[8];
    b[7] = (byte) seed;
    return b;
  }

  /** stakes 100, 200, 300 (total 600) — seats: 0→100, 1→200, 2→300. */
  private static LeiosCommittee committee() {
    return LeiosCommittee.select(
        List.of(new PoolStake(pid(1), 100), new PoolStake(pid(2), 200), new PoolStake(pid(3), 300)),
        1,
        1);
  }

  private static List<byte[]> keys(LeiosCommittee c) {
    List<byte[]> keys = new ArrayList<>();
    for (LeiosCommittee.Member m : c.members()) {
      keys.add(BlsVote.publicKey(BlsVote.demoVoteSecretKeyFromPoolId(m.poolId())));
    }
    return keys;
  }

  private static byte[] createRespinCert(
      LeiosCommittee c, List<Integer> signers, byte[] parentHash) {
    List<byte[]> sigs = new ArrayList<>();
    byte[] preimage = LeiosVoteTally.preimage(parentHash);
    for (int id : signers) {
      BigInteger sk = BlsVote.demoVoteSecretKeyFromPoolId(c.member(id).orElseThrow().poolId());
      sigs.add(BlsVote.signDemoVote(sk, preimage));
    }
    byte[] agg = BlsVote.aggregateSignatures(sigs);
    byte[] bitfield = LeiosCert.bitfield(c.size(), signers);
    return new LeiosCert(bitfield, agg).encode();
  }

  private static byte[] createCip164Cert(
      LeiosCommittee c, List<Integer> signers, byte[] eid, byte[] parentHash) {
    List<byte[]> sigs = new ArrayList<>();
    for (int id : signers) {
      BigInteger sk = BlsVote.demoVoteSecretKeyFromPoolId(c.member(id).orElseThrow().poolId());
      sigs.add(BlsVote.signVoteMessage(sk, eid, parentHash));
    }
    byte[] agg = BlsVote.aggregateSignatures(sigs);
    return new LeiosCertificate(eid, parentHash, signers, List.of(), agg).encode();
  }

  private static final class RecordingSink implements BlockSink {
    final List<LedgerPoint> applied = new ArrayList<>();
    final List<List<byte[]>> closures = new ArrayList<>();

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      applied.add(point);
    }

    @Override
    public void applyCertifiedBlock(
        LedgerPoint point, byte[] rawBlock, List<byte[]> certifiedClosure) {
      applied.add(point);
      closures.add(certifiedClosure);
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      applied.removeIf(p -> p.slot() > point.slot());
    }
  }

  @Test
  void ruleA_rejectCertifiedFalseWithCertSegment() {
    RecordingSink rec = new RecordingSink();
    EbFoldingBlockSink sink = new EbFoldingBlockSink(rec, (slot, eb) -> Optional.empty());
    sink.setCertStructuralEnforce(true); // R3: header/body consistency has its own switch

    byte[] dummyCert = SyntheticLeiosBlocks.wellFormedCertificate();
    SyntheticLeiosBlocks.Built blk =
        SyntheticLeiosBlocks.v2Block(1, 100, filled(32, 0x01), null, false, dummyCert, List.of());

    LeiosCertValidationException ex =
        assertThrows(
            LeiosCertValidationException.class,
            () -> sink.applyBlock(new LedgerPoint(100L, blk.headerHash()), blk.block()));
    assertTrue(ex.getMessage().contains("asserts leiosCertified=false but carries a leios_cert"));
  }

  @Test
  void ruleB_rejectCertifiedTrueWithoutCertSegment() {
    RecordingSink rec = new RecordingSink();
    EbFoldingBlockSink sink = new EbFoldingBlockSink(rec, (slot, eb) -> Optional.empty());
    sink.setCertStructuralEnforce(true); // R3: header/body consistency has its own switch

    SyntheticLeiosBlocks.Built blk =
        SyntheticLeiosBlocks.v2Block(1, 100, filled(32, 0x01), null, true, null, List.of());

    LeiosCertValidationException ex =
        assertThrows(
            LeiosCertValidationException.class,
            () -> sink.applyBlock(new LedgerPoint(100L, blk.headerHash()), blk.block()));
    assertTrue(ex.getMessage().contains("asserts leiosCertified=true but carries no leios_cert"));
  }

  @Test
  void ruleB_underMonitorIsCountedAndTheBlockAppliesAsBefore() {
    RecordingSink rec = new RecordingSink();
    EbFoldingBlockSink sink = new EbFoldingBlockSink(rec, (slot, eb) -> Optional.empty());
    // F5: MONITOR needs both switches off now. With the certificate check on (the default) a block
    // claiming leios_certified without a certificate is refused even with the structural check off
    // (Regression_f5_reapply_exemption_and_structural_escape).
    sink.setCertEnforce(false);
    sink.setCertStructuralEnforce(false); // the structural field default is ENFORCE now (P3)

    SyntheticLeiosBlocks.Built blk =
        SyntheticLeiosBlocks.v2Block(1, 100, filled(32, 0x01), null, true, null, List.of());
    sink.applyBlock(new LedgerPoint(100L, blk.headerHash()), blk.block());

    assertEquals(1, rec.applied.size(), "no throw under the default MONITOR");
    assertEquals(1, sink.certObservation().malformedCount(), sink.certObservation().statusLine());
  }

  @Test
  void ruleC_rejectCertifiedTrueWithInvalidSignature() {
    RecordingSink rec = new RecordingSink();
    LeiosCommittee c = committee();
    List<byte[]> k = keys(c);
    LeiosCertVerifier verifier = new LeiosCertVerifier(c, k, TAU_NUM, TAU_DEN);
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(rec, (slot, eb) -> Optional.empty(),
            EbFoldingBlockSink.CertVerifier.ofChecked(verifier::verify));
    sink.setCertEnforce(true); // observe-only by default (2026-09-27); ENFORCE acts on it

    byte[] announcedEb = filled(32, 0x0E);
    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            100,
            filled(32, 0x01),
            SyntheticLeiosBlocks.announcement(announcedEb, 1082),
            false,
            null,
            List.of());
    sink.applyBlock(new LedgerPoint(100L, announcer.headerHash()), announcer.block());

    // Bad signature
    byte[] validCertBytes = createRespinCert(c, List.of(1, 2), announcer.headerHash());
    LeiosCert cert = LeiosCert.decode(validCertBytes);
    byte[] badSig = cert.aggregatedSignature().clone();
    badSig[0] ^= 0x01;
    byte[] badCert = new LeiosCert(cert.signers(), badSig).encode();

    SyntheticLeiosBlocks.Built certRb =
        SyntheticLeiosBlocks.v2Block(
            2, 120, announcer.headerHash(), null, true, badCert, List.of());

    LeiosCertValidationException ex =
        assertThrows(
            LeiosCertValidationException.class,
            () -> sink.applyBlock(new LedgerPoint(120L, certRb.headerHash()), certRb.block()));
    assertTrue(ex.getMessage().contains("that does not verify"));
  }

  @Test
  void ruleC_rejectCertifiedTrueWithUnderQuorumCert() {
    RecordingSink rec = new RecordingSink();
    LeiosCommittee c = committee();
    List<byte[]> k = keys(c);
    LeiosCertVerifier verifier = new LeiosCertVerifier(c, k, TAU_NUM, TAU_DEN);
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(rec, (slot, eb) -> Optional.empty(),
            EbFoldingBlockSink.CertVerifier.ofChecked(verifier::verify));
    sink.setCertEnforce(true); // observe-only by default (2026-09-27); ENFORCE acts on it

    byte[] announcedEb = filled(32, 0x0E);
    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            100,
            filled(32, 0x01),
            SyntheticLeiosBlocks.announcement(announcedEb, 1082),
            false,
            null,
            List.of());
    sink.applyBlock(new LedgerPoint(100L, announcer.headerHash()), announcer.block());

    // Under quorum: seats {0, 1} = 300 < 450
    byte[] underQuorumCert = createRespinCert(c, List.of(0, 1), announcer.headerHash());
    SyntheticLeiosBlocks.Built certRb =
        SyntheticLeiosBlocks.v2Block(
            2, 120, announcer.headerHash(), null, true, underQuorumCert, List.of());

    LeiosCertValidationException ex =
        assertThrows(
            LeiosCertValidationException.class,
            () -> sink.applyBlock(new LedgerPoint(120L, certRb.headerHash()), certRb.block()));
    assertTrue(ex.getMessage().contains("that does not verify"));
  }

  @Test
  void ruleC_rejectCertifiedTrueWithWrongParentHash() {
    RecordingSink rec = new RecordingSink();
    LeiosCommittee c = committee();
    List<byte[]> k = keys(c);
    LeiosCertVerifier verifier = new LeiosCertVerifier(c, k, TAU_NUM, TAU_DEN);
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(rec, (slot, eb) -> Optional.empty(),
            EbFoldingBlockSink.CertVerifier.ofChecked(verifier::verify));
    sink.setCertEnforce(true); // observe-only by default (2026-09-27); ENFORCE acts on it

    byte[] announcedEb = filled(32, 0x0E);
    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            100,
            filled(32, 0x01),
            SyntheticLeiosBlocks.announcement(announcedEb, 1082),
            false,
            null,
            List.of());
    sink.applyBlock(new LedgerPoint(100L, announcer.headerHash()), announcer.block());

    // Cert is signed for a foreign hash, not announcer.headerHash()
    byte[] wrongParentCert = createRespinCert(c, List.of(1, 2), filled(32, 0x99));
    SyntheticLeiosBlocks.Built certRb =
        SyntheticLeiosBlocks.v2Block(
            2, 120, announcer.headerHash(), null, true, wrongParentCert, List.of());

    LeiosCertValidationException ex =
        assertThrows(
            LeiosCertValidationException.class,
            () -> sink.applyBlock(new LedgerPoint(120L, certRb.headerHash()), certRb.block()));
    assertTrue(ex.getMessage().contains("that does not verify"));
  }

  @Test
  void ruleC_acceptValidRespinCertAndApplyClosure() {
    RecordingSink rec = new RecordingSink();
    LeiosCommittee c = committee();
    List<byte[]> k = keys(c);
    LeiosCertVerifier verifier = new LeiosCertVerifier(c, k, TAU_NUM, TAU_DEN);

    byte[] announcedEb = filled(32, 0x0E);
    List<byte[]> expectedClosure = List.of(new byte[] {0x11, 0x22});
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(
            rec,
            (slot, eb) ->
                Arrays.equals(eb, announcedEb) ? Optional.of(expectedClosure) : Optional.empty(),
            EbFoldingBlockSink.CertVerifier.ofChecked(verifier::verify));

    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            100,
            filled(32, 0x01),
            SyntheticLeiosBlocks.announcement(announcedEb, 1082),
            false,
            null,
            List.of());
    sink.applyBlock(new LedgerPoint(100L, announcer.headerHash()), announcer.block());

    // Valid cert signed by seats {1, 2} = 500 >= 450
    byte[] validCert = createRespinCert(c, List.of(1, 2), announcer.headerHash());
    SyntheticLeiosBlocks.Built certRb =
        SyntheticLeiosBlocks.v2Block(
            2, 120, announcer.headerHash(), null, true, validCert, List.of());

    sink.applyBlock(new LedgerPoint(120L, certRb.headerHash()), certRb.block());

    assertEquals(2, rec.applied.size());
    assertEquals(1, rec.closures.size());
    assertEquals(expectedClosure, rec.closures.get(0));
  }

  @Test
  void ruleC_acceptValidCip164CertAndApplyClosure() {
    RecordingSink rec = new RecordingSink();
    LeiosCommittee c = committee();
    List<byte[]> k = keys(c);
    LeiosCertVerifier verifier = new LeiosCertVerifier(c, k, TAU_NUM, TAU_DEN);

    byte[] announcedEb = filled(32, 0x0E);
    List<byte[]> expectedClosure = List.of(new byte[] {0x33, 0x44});
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(
            rec,
            (slot, eb) ->
                Arrays.equals(eb, announcedEb) ? Optional.of(expectedClosure) : Optional.empty(),
            EbFoldingBlockSink.CertVerifier.ofChecked(verifier::verify));

    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            100,
            filled(32, 0x01),
            SyntheticLeiosBlocks.announcement(announcedEb, 1082),
            false,
            null,
            List.of());
    sink.applyBlock(new LedgerPoint(100L, announcer.headerHash()), announcer.block());

    // Valid 5-element CIP-0164 cert
    byte[] validCert = createCip164Cert(c, List.of(1, 2), eid(7), announcer.headerHash());
    SyntheticLeiosBlocks.Built certRb =
        SyntheticLeiosBlocks.v2Block(
            2, 120, announcer.headerHash(), null, true, validCert, List.of());

    sink.applyBlock(new LedgerPoint(120L, certRb.headerHash()), certRb.block());

    assertEquals(2, rec.applied.size());
    assertEquals(1, rec.closures.size());
    assertEquals(expectedClosure, rec.closures.get(0));
  }

  @Test
  void applyDecodedEnforcesCertInvariants() {
    RecordingSink rec = new RecordingSink();
    EbFoldingBlockSink sink = new EbFoldingBlockSink(rec, (slot, eb) -> Optional.empty());
    sink.setCertStructuralEnforce(true); // R3: header/body consistency has its own switch

    // Block with certified=false but cert present
    byte[] dummyCert = SyntheticLeiosBlocks.wellFormedCertificate();
    SyntheticLeiosBlocks.Built badBlk =
        SyntheticLeiosBlocks.v2Block(1, 100, filled(32, 0x01), null, false, dummyCert, List.of());
    PreDecodedBlock pre =
        new PreDecodedBlock(
            new LedgerPoint(100L, badBlk.headerHash()),
            badBlk.block(),
            List.of(),
            true,
            null,
            null,
            null);

    assertThrows(LeiosCertValidationException.class, () -> sink.applyDecoded(pre));
  }

  // ---- L-CERT fail-open: "cannot verify" is neither accept nor reject ------------------------
  //
  // The fix above verified certificates, but the WIRING was fail-open, so on the node shape L-CERT
  // defends it was a no-op. `FullNodeMain`'s verifier returned `true` whenever no Leios producer
  // had been built — and `leiosProducerRef` is null unless (leiosProduce && producerMode), i.e. on
  // every NON-PRODUCING FOLLOWER. The attacker in the finding is a producer; the victims are
  // followers; followers were the configuration that still accepted. Nothing caught it because no
  // test exercised the no-producer path — `EbFoldingBlockSink.CertVerifier` had no test user at
  // all.
  //
  // The verdict is now tri-state. These tests pin the behaviour of the third state.

  /** A verifier that CANNOT check — the no-producer / no-committee case, not a bad certificate. */
  private static final EbFoldingBlockSink.CertVerifier CANNOT_VERIFY =
      (cert, parent) -> EbFoldingBlockSink.CertVerdict.UNVERIFIABLE;

  /** Announcer + CertRB carrying a genuinely valid certificate, with its closure available. */
  private record Scenario(
      EbFoldingBlockSink sink,
      RecordingSink rec,
      SyntheticLeiosBlocks.Built announcer,
      SyntheticLeiosBlocks.Built certRb,
      List<byte[]> closure) {}

  private static Scenario scenarioWith(EbFoldingBlockSink.CertVerifier verifier) {
    RecordingSink rec = new RecordingSink();
    LeiosCommittee c = committee();
    byte[] announcedEb = filled(32, 0x0E);
    List<byte[]> closure = List.of(new byte[] {0x11, 0x22});
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(
            rec,
            (slot, eb) -> Arrays.equals(eb, announcedEb) ? Optional.of(closure) : Optional.empty(),
            verifier);
    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            100,
            filled(32, 0x01),
            SyntheticLeiosBlocks.announcement(announcedEb, 1082),
            false,
            null,
            List.of());
    byte[] validCert = createRespinCert(c, List.of(1, 2), announcer.headerHash());
    SyntheticLeiosBlocks.Built certRb =
        SyntheticLeiosBlocks.v2Block(
            2, 120, announcer.headerHash(), null, true, validCert, List.of());
    return new Scenario(sink, rec, announcer, certRb, closure);
  }

  @Test
  void unverifiableCertificateStillFoldsUnderMonitor() {
    // OWNER DECISION 2026-09-27 (observe-only until proven): this test used to assert the
    // OPPOSITE — body-only on an unverifiable certificate. bean's committee is not proven equal to
    // the network's, so under the default MONITOR every node folds the certified closure as the
    // integration head did before L-CERT, and only counts the verdict.
    //
    // F5 (owner 2026-11-14): ENFORCE is the default now; MONITOR is the explicit escape hatch
    // (-Dcardano.bean.leios.cert.enforce=false), pinned here. The default refusal is pinned by
    // unverifiableCertificateIsRejectedUnderEnforce and Regression_f5_cert_verdict_enforced_by_default.
    Scenario sc = scenarioWith(CANNOT_VERIFY);
    sc.sink().setCertEnforce(false);
    sc.sink().applyBlock(new LedgerPoint(100L, sc.announcer().headerHash()), sc.announcer().block());
    sc.sink().applyBlock(new LedgerPoint(120L, sc.certRb().headerHash()), sc.certRb().block());

    assertEquals(2, sc.rec().applied.size(), "both blocks apply — MONITOR must not wedge");
    assertEquals(1, sc.rec().closures.size(), "and the certified closure folds");
  }

  @Test
  void unverifiableCertificateIsCountedInItsOwnClass() {
    // Not merged into UNOBTAINABLE: there bean lacks the data but the certificate's authority is
    // established; here bean has the data and no basis to trust it. Conflating them hides a node
    // silently applying attacker-chosen transactions behind a data-availability counter.
    // F5: under the default ENFORCE the CertRB is refused; the verdict is counted before that.
    Scenario sc = scenarioWith(CANNOT_VERIFY);
    LeiosClosureDivergence divergence = new LeiosClosureDivergence();
    sc.sink().setClosureDivergence(divergence);
    sc.sink().applyBlock(new LedgerPoint(100L, sc.announcer().headerHash()), sc.announcer().block());
    assertThrows(
        LeiosCertValidationException.class,
        () ->
            sc.sink()
                .applyBlock(new LedgerPoint(120L, sc.certRb().headerHash()), sc.certRb().block()));

    assertEquals(
        1, sc.sink().certObservation().noCommitteeCount(), "own counter, incremented");
    assertEquals(
        0,
        divergence.count(LeiosClosureDivergence.Kind.UNOBTAINABLE),
        "and NOT filed as a data-availability fault");
    assertTrue(
        sc.sink().certObservation().statusLine().contains("no-committee=1"),
        "the operator sees it on every status line, not once in a banner");
  }

  @Test
  void unverifiableCertificateIsRejectedUnderEnforce() {
    Scenario sc = scenarioWith(CANNOT_VERIFY);
    sc.sink().setCertEnforce(true);
    sc.sink().applyBlock(new LedgerPoint(100L, sc.announcer().headerHash()), sc.announcer().block());

    LeiosCertValidationException ex =
        assertThrows(
            LeiosCertValidationException.class,
            () ->
                sc.sink()
                    .applyBlock(new LedgerPoint(120L, sc.certRb().headerHash()), sc.certRb().block()));
    assertTrue(ex.getMessage().contains("could not be verified"));
  }

  @Test
  void aSinkWiredNotToVerifyStillFoldsAndCounts() {
    // NOT_WIRED is the posture a site chooses when it KNOWS it cannot check (no committee). It must
    // behave like any other UNVERIFIABLE source: body-only, never a fold on an unchecked
    // certificate.
    //
    // Gap 3 — accept-all being inherited SILENTLY by a production sink — is guarded separately, at
    // build time, by Regression_lcert_every_production_sink_declares_a_cert_posture. Flipping the
    // field default was tried instead and rejected on evidence: 48 closure-mechanics tests broke
    // with messages pointing at the closure machinery rather than at the missing wiring.
    //
    // OWNER DECISION 2026-09-27: observe-only. An unwired sink now folds like any other under
    // MONITOR and counts the certificate as no-committee; it used to apply body-only.
    //
    // F5 (owner 2026-11-14): ENFORCE is the default, so an unwired sink refuses the CertRB and
    // folds nothing; under the explicit observe-only posture it still folds and counts.
    Scenario refused = scenarioWith(EbFoldingBlockSink.CertVerifier.NOT_WIRED);
    refused
        .sink()
        .applyBlock(
            new LedgerPoint(100L, refused.announcer().headerHash()), refused.announcer().block());
    assertThrows(
        LeiosCertValidationException.class,
        () ->
            refused
                .sink()
                .applyBlock(
                    new LedgerPoint(120L, refused.certRb().headerHash()),
                    refused.certRb().block()));
    assertEquals(0, refused.rec().closures.size(), "enforce: nothing folds on an unchecked cert");

    Scenario sc = scenarioWith(EbFoldingBlockSink.CertVerifier.NOT_WIRED);
    sc.sink().setCertEnforce(false);
    sc.sink().applyBlock(new LedgerPoint(100L, sc.announcer().headerHash()), sc.announcer().block());
    sc.sink().applyBlock(new LedgerPoint(120L, sc.certRb().headerHash()), sc.certRb().block());

    assertEquals(1, sc.rec().closures.size(), "observe-only: the certified closure folds");
    assertEquals(1, sc.sink().certObservation().noCommitteeCount());
  }

  @Test
  void aCheckedVerifierStillDistinguishesValidFromInvalid() {
    // The adapter must not turn a real verifier's `false` into UNVERIFIABLE: a bad certificate is
    // still a hard reject, and that distinction is what keeps the MONITOR fallback narrow.
    assertEquals(
        EbFoldingBlockSink.CertVerdict.VALID,
        EbFoldingBlockSink.CertVerifier.ofChecked((c, p) -> true).verify(null, null));
    assertEquals(
        EbFoldingBlockSink.CertVerdict.INVALID,
        EbFoldingBlockSink.CertVerifier.ofChecked((c, p) -> false).verify(null, null));
    assertEquals(
        EbFoldingBlockSink.CertVerdict.UNVERIFIABLE,
        EbFoldingBlockSink.CertVerifier.NOT_WIRED.verify(null, null));
  }
}
