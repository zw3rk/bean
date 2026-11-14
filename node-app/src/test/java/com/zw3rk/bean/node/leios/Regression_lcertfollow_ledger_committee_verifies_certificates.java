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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosBlsStakeDistribution;
import com.zw3rk.bean.consensus.leios.LeiosCertVerifier;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.LeiosVoteTally;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.network.protocols.leios.LeiosCert;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.node.EbFoldingBlockSink.CertVerdict;
import com.zw3rk.bean.node.SyntheticLeiosBlocks;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongFunction;
import org.junit.jupiter.api.Test;

/**
 * L-CERTFOLLOW (+ the crypto review's C1 and C3): every node verifies Leios certificates against a
 * committee built from its own ledger, for the announcing PARENT's epoch, and only OBSERVES the
 * verdict — the certified closure folds whatever it is, unless ENFORCE is set.
 *
 * <p>Upstream: {@code Forker.applyBlock} checks a CertRB against {@code getLeiosCommittee} of the
 * parent's pre-tick state ({@code ssStakeSet.ssLeiosCommittee}) with that state's {@code
 * ppLeiosQuorumStakeThreshold}; the set's committee was seated when the mark taken at the boundary
 * into {@code E-1} rotated in, with that mark's {@code msLeiosCommitteeSize}.
 */
final class Regression_lcertfollow_ledger_committee_verifies_certificates {

  /** 100-slot epochs: slot 199 is epoch 1, slot 205 is epoch 2. */
  private static final long EPOCH_LENGTH = 100;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] pid(int n) {
    byte[] b = new byte[28];
    b[0] = (byte) 0xF0;
    b[27] = (byte) n;
    return b;
  }

  /**
   * Three keyed pools, stakes 100/200/300, seated by descending stake: seats {0, 1} hold 500 of 600
   * ≥ τ = 3/4.
   */
  private static final List<PoolStake> POOLS =
      List.of(new PoolStake(pid(1), 100), new PoolStake(pid(2), 200), new PoolStake(pid(3), 300));

  /** Another key set: the committee of a different epoch. */
  private static final List<PoolStake> OTHER_POOLS =
      List.of(new PoolStake(pid(4), 100), new PoolStake(pid(5), 200), new PoolStake(pid(6), 300));

  private static LeiosParams params(long tauNum, long tauDen, long committeeSize) {
    return new LeiosParams(
        1,
        4,
        40,
        90_000,
        65_536,
        12_000_000,
        1,
        1,
        tauNum,
        tauDen,
        committeeSize,
        LeiosParams.MIN_CERTIFICATION_GAP);
  }

  private static final LeiosParams PARAMS = params(3, 4, 0);

  private static LeiosLedgerCertVerifier.EpochCommittee committeeOf(List<PoolStake> pools) {
    return LeiosLedgerCertVerifier.fromLedger(
            () -> 0,
            e -> Optional.of(LeiosTestStake.keyed(pools)),
            e -> PARAMS,
            LeiosPrototype.NONE)
        .apply(0)
        .orElseThrow();
  }

  /** A respin certificate over {@code parentHash} signed by the pools at {@code signerSeats}. */
  private static byte[] certBy(
      LeiosLedgerCertVerifier.EpochCommittee c, List<Integer> signerSeats, byte[] parentHash) {
    byte[] preimage = LeiosVoteTally.preimage(parentHash);
    List<byte[]> sigs = new ArrayList<>();
    for (int seat : signerSeats) {
      BigInteger sk = LeiosTestStake.secretFor(c.committee().member(seat).orElseThrow().poolId());
      sigs.add(BlsVote.signDemoVote(sk, preimage));
    }
    return new LeiosCert(
            LeiosCert.bitfield(c.committee().size(), signerSeats),
            BlsVote.aggregateSignatures(sigs))
        .encode();
  }

  /** Epoch 1 has {@code POOLS}' committee, epoch 2 has {@code OTHER_POOLS}'; nothing else. */
  private static LongFunction<Optional<LeiosLedgerCertVerifier.EpochCommittee>> twoEpochs(
      AtomicInteger builds) {
    LeiosLedgerCertVerifier.EpochCommittee e1 = committeeOf(POOLS);
    LeiosLedgerCertVerifier.EpochCommittee e2 = committeeOf(OTHER_POOLS);
    return epoch -> {
      builds.incrementAndGet();
      return epoch == 1 ? Optional.of(e1) : epoch == 2 ? Optional.of(e2) : Optional.empty();
    };
  }

  private static LeiosLedgerCertVerifier verifier(AtomicInteger builds) {
    return new LeiosLedgerCertVerifier(slot -> slot / EPOCH_LENGTH, twoEpochs(builds));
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

  /** The sink after following an announcer at slot 199 (epoch 1) and a CertRB at slot 205. */
  private record Followed(RecordingSink rec, EbFoldingBlockSink sink) {}

  /**
   * Announcer at slot 199 (epoch 1), CertRB at slot 205 (epoch 2) carrying a certificate signed by
   * {@code signers}' committee, through a sink with {@code verifier} and the given posture.
   */
  private static Followed followAcrossTheBoundary(
      EbFoldingBlockSink.CertVerifier verifier, List<PoolStake> signers, boolean enforce) {
    RecordingSink rec = new RecordingSink();
    byte[] announcedEb = filled(32, 0x0E);
    List<byte[]> closure = List.of(new byte[] {0x11, 0x22});
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(
            rec,
            (slot, eb) -> Arrays.equals(eb, announcedEb) ? Optional.of(closure) : Optional.empty(),
            verifier);
    sink.setCertEnforce(enforce);
    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            199,
            filled(32, 0x01),
            SyntheticLeiosBlocks.announcement(announcedEb, 1082),
            false,
            null,
            List.of());
    sink.applyBlock(new LedgerPoint(199L, announcer.headerHash()), announcer.block());
    byte[] cert = certBy(committeeOf(signers), List.of(0, 1), announcer.headerHash());
    SyntheticLeiosBlocks.Built certRb =
        SyntheticLeiosBlocks.v2Block(2, 205, announcer.headerHash(), null, true, cert, List.of());
    sink.applyBlock(new LedgerPoint(205L, certRb.headerHash()), certRb.block());
    return new Followed(rec, sink);
  }

  /**
   * (+) A certificate that verifies against the ledger committee of the parent's epoch folds its
   * closure and is counted as verified. Before L-CERTFOLLOW the sink gave the verifier no parent
   * slot, so a node without a producer could not pick a committee at all.
   */
  @Test
  void aVerifiedCertificateFoldsAndIsCounted() {
    Followed f = followAcrossTheBoundary(verifier(new AtomicInteger()), POOLS, false);

    assertEquals(1, f.rec().closures.size(), "the certified EB's closure is folded");
    assertEquals(
        1, f.sink().certObservation().verifiedCount(), f.sink().certObservation().statusLine());
  }

  /**
   * (+/−) The committee is the PARENT's epoch. The CertRB is in epoch 2, its announcing parent in
   * epoch 1: epoch 1's committee verifies it; epoch 2's does not.
   */
  @Test
  void theCommitteeIsTheAnnouncingParentsEpochNotTheCertifyingBlocks() {
    byte[] parent = filled(32, 0x42);
    LeiosLedgerCertVerifier v = verifier(new AtomicInteger());

    assertEquals(
        CertVerdict.VALID,
        v.verify(certBy(committeeOf(POOLS), List.of(0, 1), parent), parent, 199));
    assertEquals(
        CertVerdict.INVALID,
        v.verify(certBy(committeeOf(OTHER_POOLS), List.of(0, 1), parent), parent, 199));
  }

  /**
   * C1 (the crypto review). The pre-fix producer path verified against the committee INSTALLED now
   * — epoch 2's, one boundary past the parent — with a constant τ, and returned INVALID, which the
   * sink turned into a throw: a producer hard-rejected a network-valid CertRB at every boundary
   * where the committee changed. That verifier is reproduced here exactly (the installed epoch-2
   * committee, τ = 3/4). With the observe-only sink it must not throw, the closure must fold, and
   * the verdict must be counted.
   */
  @Test
  void c1_aProducersInstalledNextEpochCommitteeNeitherThrowsNorBlocksTheFold() {
    LeiosLedgerCertVerifier.EpochCommittee installedE2 = committeeOf(OTHER_POOLS);
    EbFoldingBlockSink.CertVerifier preFixProducer =
        EbFoldingBlockSink.CertVerifier.ofChecked(
            (cert, parent) ->
                LeiosCertVerifier.verify(
                    cert, parent, installedE2.committee(), installedE2.keys(), 3, 4));

    Followed f = followAcrossTheBoundary(preFixProducer, POOLS, false);

    assertEquals(2, f.rec().applied.size(), "no throw: both blocks apply");
    assertEquals(1, f.rec().closures.size(), "and the certified closure folds");
    assertEquals(
        1, f.sink().certObservation().localInvalidCount(), f.sink().certObservation().statusLine());
  }

  /**
   * C1, the other half: the verifier every node now uses picks the committee of the parent's epoch,
   * so the same boundary CertRB VERIFIES — the producer no longer consults its installed committee.
   */
  @Test
  void c1_theLedgerVerifierPicksTheParentsCommitteeAtTheBoundary() {
    Followed f = followAcrossTheBoundary(verifier(new AtomicInteger()), POOLS, false);
    assertEquals(1, f.sink().certObservation().verifiedCount());
    assertEquals(0, f.sink().certObservation().localInvalidCount());
    assertFalse(
        Arrays.stream(LeiosProducerService.class.getDeclaredMethods())
            .anyMatch(m -> m.getName().equals("verifyCert")),
        "the producer's installed-committee verifier is gone, so it cannot be rewired");
  }

  /** (−) A local failure is observed only: body applies, closure folds, counted local-invalid. */
  @Test
  void aLocalFailureStillFoldsUnderMonitor() {
    Followed f = followAcrossTheBoundary(verifier(new AtomicInteger()), OTHER_POOLS, false);

    assertEquals(2, f.rec().applied.size());
    assertEquals(1, f.rec().closures.size(), "observe-only: the closure folds regardless");
    assertEquals(1, f.sink().certObservation().localInvalidCount());
  }

  /**
   * R1 (crypto re-review). Building the committee can throw (parameters, seating, {@code
   * Math.addExact}). Under MONITOR that must not escape {@code applyBlock}: the block applies, the
   * closure folds, and the failure is counted as its own class and treated as UNVERIFIABLE.
   */
  @Test
  void r1_aThrowingVerifierIsCountedAsAnErrorAndTheClosureStillFolds() {
    EbFoldingBlockSink.CertVerifier throwing =
        (cert, parent) -> {
          throw new ArithmeticException("long overflow");
        };

    Followed f = followAcrossTheBoundary(throwing, POOLS, false);

    assertEquals(2, f.rec().applied.size(), "no throw out of applyBlock");
    assertEquals(1, f.rec().closures.size(), "and the certified closure folds");
    assertEquals(
        1, f.sink().certObservation().errorCount(), f.sink().certObservation().statusLine());
    assertTrue(f.sink().certObservation().statusLine().contains("error=1"));
  }

  /** A CertRB that also carries a transaction: upstream's certificate-XOR-transactions clause. */
  private static Followed certRbWithATransaction(boolean verdictEnforce, boolean structural) {
    RecordingSink rec = new RecordingSink();
    byte[] announcedEb = filled(32, 0x0E);
    List<byte[]> closure = List.of(new byte[] {0x11, 0x22});
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(
            rec,
            (slot, eb) -> Arrays.equals(eb, announcedEb) ? Optional.of(closure) : Optional.empty(),
            verifier(new AtomicInteger()));
    sink.setCertEnforce(verdictEnforce);
    sink.setCertStructuralEnforce(structural);
    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            199,
            filled(32, 0x01),
            SyntheticLeiosBlocks.announcement(announcedEb, 1082),
            false,
            null,
            List.of());
    sink.applyBlock(new LedgerPoint(199L, announcer.headerHash()), announcer.block());
    byte[] cert = certBy(committeeOf(POOLS), List.of(0, 1), announcer.headerHash());
    byte[] tx = {(byte) 0x83, 0x40, 0x40, (byte) 0xf6}; // [h'', h'', null]
    SyntheticLeiosBlocks.Built certRb =
        SyntheticLeiosBlocks.v2Block(2, 205, announcer.headerHash(), null, true, cert, List.of(tx));
    sink.applyBlock(new LedgerPoint(205L, certRb.headerHash()), certRb.block());
    return new Followed(rec, sink);
  }

  /**
   * R3 (crypto re-review). A body carrying a certificate AND transactions is structurally invalid
   * upstream ({@code blockMatchesHeader}). With both switches off (MONITOR) it is counted as
   * malformed and applied as before.
   */
  @Test
  void r3_aCertRbWithTransactionsIsMalformedButObservedOnly() {
    Followed f = certRbWithATransaction(false, false);
    assertEquals(2, f.rec().applied.size(), "both switches off: applied as before");
    assertEquals(
        1, f.sink().certObservation().malformedCount(), f.sink().certObservation().statusLine());
  }

  /**
   * F5 (review F5-2): the verdict switch alone refuses it too. The block claims {@code
   * leios_certified}, so applying it would fold the parent's closure on a malformed body whose
   * certificate was never judged: with the structural check off, the certificate check still
   * refuses it. This used to be applied ("the verdict switch does not act on structure").
   */
  @Test
  void f5_theVerdictSwitchRefusesAMalformedCertifyingBlockEvenWithTheStructuralCheckOff() {
    LeiosCertValidationException ex =
        assertThrows(LeiosCertValidationException.class, () -> certRbWithATransaction(true, false));
    assertTrue(ex.getMessage().contains("claims leios_certified"), ex.getMessage());
  }

  /** R3: the structural switch is what rejects it. */
  @Test
  void r3_theStructuralSwitchRejectsIt() {
    LeiosCertValidationException ex =
        assertThrows(LeiosCertValidationException.class, () -> certRbWithATransaction(false, true));
    assertTrue(ex.getMessage().contains("a certificate XOR transactions"), ex.getMessage());
  }

  /** ENFORCE is the explicit opt-in that acts on the verdict. */
  @Test
  void enforceRejectsALocalFailure() {
    assertThrows(
        LeiosCertValidationException.class,
        () -> followAcrossTheBoundary(verifier(new AtomicInteger()), OTHER_POOLS, true));
  }

  /** No committee for the parent's epoch, or no parent slot: UNVERIFIABLE. */
  @Test
  void noCommitteeOrNoParentSlotIsUnverifiable() {
    byte[] parent = filled(32, 0x42);
    byte[] cert = certBy(committeeOf(POOLS), List.of(0, 1), parent);
    LeiosLedgerCertVerifier v = verifier(new AtomicInteger());

    assertEquals(CertVerdict.UNVERIFIABLE, v.verify(cert, parent, 350), "epoch 3: none built");
    assertEquals(CertVerdict.UNVERIFIABLE, v.verify(cert, parent, -1), "parent slot unknown");
    assertEquals(CertVerdict.UNVERIFIABLE, v.verify(cert, parent), "two-argument form");
  }

  /** A built committee is cached per epoch, and one block is verified once across sinks. */
  @Test
  void anEpochsCommitteeIsBuiltOnceAndABlockIsVerifiedOnce() {
    AtomicInteger builds = new AtomicInteger();
    LeiosLedgerCertVerifier v = verifier(builds);
    byte[] parent = filled(32, 0x42);
    byte[] cert = certBy(committeeOf(POOLS), List.of(0, 1), parent);
    for (int i = 0; i < 5; i++) {
      assertEquals(CertVerdict.VALID, v.verify(cert, parent, 150 + i));
    }
    assertEquals(1, builds.get(), "one build for epoch 1");

    LeiosCertObservation obs = new LeiosCertObservation();
    AtomicInteger checks = new AtomicInteger();
    for (int sink = 0; sink < 3; sink++) {
      obs.observe(
          "ab",
          1L,
          () -> {
            checks.incrementAndGet();
            return CertVerdict.VALID;
          });
    }
    assertEquals(1, checks.get(), "UTxO, σ and governance sinks share one verification");
    assertEquals(1, obs.verifiedCount(), "and one count");
  }

  /**
   * C3. The seats come from the committee size captured with the mark, i.e. the parameters of the
   * epoch BEFORE; τ comes from the committee's own epoch. Under {@code prototype-2026w36} (seats by
   * count) a size of 2 in epoch 4 and 3 in epoch 5 must seat 2 for epoch 5.
   */
  @Test
  void c3_committeeSizeFromThePreviousEpochThresholdFromThisOne() {
    LeiosBlsStakeDistribution dist = LeiosTestStake.keyed(POOLS);
    LongFunction<LeiosParams> paramsFor = e -> e == 4 ? params(3, 4, 2) : params(2, 3, 3);
    LeiosLedgerCertVerifier.EpochCommittee c =
        LeiosLedgerCertVerifier.fromLedger(
                () -> 5, e -> Optional.of(dist), paramsFor, LeiosPrototype.W42)
            .apply(5)
            .orElseThrow();

    assertEquals(2, c.committee().size(), "seated under epoch 4's leiosCommitteeSize");
    assertEquals(2, c.tauNum(), "τ from epoch 5's parameters");
    assertEquals(3, c.tauDen());
  }

  /** {@code fromLedger} builds only the ledger's current epoch — the set, never the mark. */
  @Test
  void fromLedgerBuildsOnlyTheCurrentEpoch() {
    LeiosBlsStakeDistribution dist = LeiosTestStake.keyed(POOLS);
    LongFunction<Optional<LeiosLedgerCertVerifier.EpochCommittee>> ledger =
        LeiosLedgerCertVerifier.fromLedger(
            () -> 5, e -> Optional.of(dist), e -> PARAMS, LeiosPrototype.NONE);

    assertTrue(ledger.apply(4).isEmpty(), "a past epoch is not served");
    assertTrue(ledger.apply(6).isEmpty(), "the next epoch (the mark) is not served");
    assertTrue(ledger.apply(5).isPresent());
    assertTrue(
        LeiosLedgerCertVerifier.fromLedger(
                () -> 5, e -> Optional.empty(), e -> PARAMS, LeiosPrototype.NONE)
            .apply(5)
            .isEmpty(),
        "a failed leios_key join builds nothing");
  }
}
