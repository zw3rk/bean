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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosCommittee;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.LeiosSeatEvidence;
import com.zw3rk.bean.consensus.leios.LeiosVoteTally;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosAnnounce;
import com.zw3rk.bean.network.protocols.leios.LeiosCert;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.node.SyntheticLeiosBlocks;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * WS93 own-bit design, wired: VALID certificates the follow verifies become network evidence (with
 * the certifying block's slot), a rollback forgets them, only immutable ones count, and a producer
 * with the evidence source embeds only proven bits.
 */
final class Regression_ws93_seat_evidence_wiring {

  private static byte[] pid(int n) {
    byte[] b = new byte[28];
    b[0] = (byte) 0xE0;
    b[27] = (byte) n;
    return b;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static final List<PoolStake> POOLS =
      List.of(new PoolStake(pid(1), 100), new PoolStake(pid(2), 200), new PoolStake(pid(3), 300));

  private static final LeiosParams PARAMS =
      new LeiosParams(
          1, 4, 40, 90_000, 65_536, 12_000_000, 1, 1, 3, 4, 0, LeiosParams.MIN_CERTIFICATION_GAP);

  private static LeiosLedgerCertVerifier.EpochCommittee committee() {
    return LeiosLedgerCertVerifier.fromLedger(
            () -> 0, e -> Optional.of(LeiosTestStake.keyed(POOLS)), e -> PARAMS, LeiosPrototype.NONE)
        .apply(0)
        .orElseThrow();
  }

  private static byte[] certBy(
      LeiosLedgerCertVerifier.EpochCommittee c, List<Integer> seats, byte[] parentHash) {
    List<byte[]> sigs = new ArrayList<>();
    for (int seat : seats) {
      BigInteger sk = LeiosTestStake.secretFor(c.committee().member(seat).orElseThrow().poolId());
      sigs.add(BlsVote.signDemoVote(sk, LeiosVoteTally.preimage(parentHash)));
    }
    return new LeiosCert(
            LeiosCert.bitfield(c.committee().size(), seats), BlsVote.aggregateSignatures(sigs))
        .encode();
  }

  private static final long EPOCH_LENGTH = 1000;

  private static LeiosLedgerCertVerifier verifierWith(LeiosSeatEvidenceBook book) {
    LeiosLedgerCertVerifier.EpochCommittee c = committee();
    LeiosLedgerCertVerifier v =
        new LeiosLedgerCertVerifier(
            slot -> slot / EPOCH_LENGTH, e -> e == 1 ? Optional.of(c) : Optional.empty());
    v.setSeatEvidenceBook(book);
    return v;
  }

  // ---------------------------------------------------------------------------------------------
  // The book
  // ---------------------------------------------------------------------------------------------

  @Test
  void onlyImmutableCertificatesOfTheSameCommitteeAndEpochCount() {
    List<byte[]> keys = committee().keys();
    byte[] fp = LeiosSeatEvidence.fingerprint(keys);
    LeiosSeatEvidenceBook book = new LeiosSeatEvidenceBook();
    book.record(1, fp, 1100, filled(32, 1), List.of(0, 1));
    book.record(1, fp, 1200, filled(32, 2), List.of(0, 2));
    book.record(1, filled(32, 9), 1050, filled(32, 3), List.of(1, 2)); // another committee
    book.record(1, fp, 1100, filled(32, 1), List.of(0, 1)); // re-delivered: one certificate
    assertEquals(0, book.evidenceFor(1, keys, 1099).certificateCount(), "none immutable yet");
    assertEquals(1, book.evidenceFor(1, keys, 1100).certificateCount());
    assertEquals(2, book.evidenceFor(1, keys, 5000).certificateCount());
    assertEquals(0, book.evidenceFor(2, keys, 5000).certificateCount(), "another epoch");
    book.rollbackTo(1150);
    assertEquals(1, book.evidenceFor(1, keys, 5000).certificateCount(), "rolled back away");
  }

  // ---------------------------------------------------------------------------------------------
  // The verifier records VALID certificates only, with the certifying slot
  // ---------------------------------------------------------------------------------------------

  @Test
  void theVerifierRecordsValidCertificatesWithTheirCertifyingSlot() {
    LeiosSeatEvidenceBook book = new LeiosSeatEvidenceBook();
    LeiosLedgerCertVerifier v = verifierWith(book);
    LeiosLedgerCertVerifier.EpochCommittee c = committee();
    byte[] parent = filled(32, 0x41);
    assertEquals(
        EbFoldingBlockSink.CertVerdict.VALID,
        v.verify(certBy(c, List.of(0, 1), parent), parent, 1010, 1024));
    byte[] other = filled(32, 0x42);
    assertEquals(
        EbFoldingBlockSink.CertVerdict.INVALID,
        v.verify(certBy(c, List.of(0, 1), other), filled(32, 0x43), 1020, 1030),
        "a certificate over another parent fails");
    byte[] noSlot = filled(32, 0x44);
    v.verify(certBy(c, List.of(0, 2), noSlot), noSlot, 1030); // 3-arg: no certifying slot
    assertEquals(1, book.size(), "only the VALID certificate with a certifying slot");
    LeiosSeatEvidence e = book.evidenceFor(1, c.keys(), 1024);
    assertEquals(Set.of(0, 1), e.provable(Set.of(0, 1)));
    v.rollbackTo(1000);
    assertEquals(0, book.size(), "the verifier forwards a rollback to the book");
  }

  // ---------------------------------------------------------------------------------------------
  // The fold sink hands the verifier the certifying slot, and its rollbacks
  // ---------------------------------------------------------------------------------------------

  private static final class NullSink implements BlockSink {
    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }

  @Test
  void theFoldSinkPassesTheCertifyingSlotAndRollbacks() {
    AtomicLong certifying = new AtomicLong(-2);
    AtomicLong rolledTo = new AtomicLong(-2);
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(new NullSink(), (slot, eb) -> Optional.of(List.of(filled(8, 1))));
    sink.setCertVerifier(
        new EbFoldingBlockSink.CertVerifier() {
          @Override
          public EbFoldingBlockSink.CertVerdict verify(byte[] cert, byte[] parent) {
            return EbFoldingBlockSink.CertVerdict.VALID;
          }

          @Override
          public EbFoldingBlockSink.CertVerdict verify(
              byte[] cert, byte[] parent, long parentSlot, long certifyingSlot) {
            certifying.set(certifyingSlot);
            return EbFoldingBlockSink.CertVerdict.VALID;
          }

          @Override
          public void rollbackTo(long slot) {
            rolledTo.set(slot);
          }
        });
    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            0,
            1000,
            new byte[32],
            SyntheticLeiosBlocks.announcement(filled(32, 0x0E), 1082),
            false,
            null,
            List.of());
    sink.applyBlock(new LedgerPoint(1000, announcer.headerHash()), announcer.block());
    SyntheticLeiosBlocks.Built certRb =
        SyntheticLeiosBlocks.v2Block(
            1,
            1015,
            announcer.headerHash(),
            null,
            true,
            SyntheticLeiosBlocks.wellFormedCertificate(),
            List.of());
    sink.applyBlock(new LedgerPoint(1015, certRb.headerHash()), certRb.block());
    assertEquals(1015, certifying.get(), "the certifying block's slot reaches the verifier");
    sink.rollbackTo(new LedgerPoint(1000, announcer.headerHash()));
    assertEquals(1000, rolledTo.get(), "and the sink's rollback");
  }

  /**
   * A certifying block, its rollback, and the same block adopted again. The observation memo used
   * to answer VALID without calling the verifier, so the evidence book stayed empty after the
   * certificate was immutable again.
   */
  private record Adopted(
      EbFoldingBlockSink sink,
      LeiosSeatEvidenceBook book,
      SyntheticLeiosBlocks.Built announcer,
      SyntheticLeiosBlocks.Built certRb) {}

  private static Adopted adoptCertifyingChild() {
    LeiosSeatEvidenceBook book = new LeiosSeatEvidenceBook();
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(new NullSink(), (slot, eb) -> Optional.of(List.of(filled(8, 1))));
    sink.setCertVerifier(verifierWith(book));
    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            0,
            1000,
            new byte[32],
            SyntheticLeiosBlocks.announcement(filled(32, 0x0E), 1082),
            false,
            null,
            List.of());
    sink.applyBlock(new LedgerPoint(1000, announcer.headerHash()), announcer.block());
    byte[] cert = certBy(committee(), List.of(0, 1), announcer.headerHash());
    SyntheticLeiosBlocks.Built certRb =
        SyntheticLeiosBlocks.v2Block(1, 1015, announcer.headerHash(), null, true, cert, List.of());
    sink.applyBlock(new LedgerPoint(1015, certRb.headerHash()), certRb.block());
    return new Adopted(sink, book, announcer, certRb);
  }

  @Test
  void reAdoptedValidCertificateRestoresEvidenceOnlyWhenImmutable() {
    Adopted adopted = adoptCertifyingChild();
    List<byte[]> keys = committee().keys();
    assertEquals(0, adopted.book.evidenceFor(1, keys, 1014).certificateCount());
    assertEquals(1, adopted.book.evidenceFor(1, keys, 1015).certificateCount());
    assertEquals(Set.of(), adopted.book.evidenceFor(1, keys, 1015).provable(Set.of(0)));
    assertEquals(Set.of(0, 1), adopted.book.evidenceFor(1, keys, 1015).provable(Set.of(0, 1)));
    assertEquals(1, adopted.sink.certObservation().verifiedCount());

    adopted.sink.rollbackTo(new LedgerPoint(1000, adopted.announcer.headerHash()));
    assertEquals(0, adopted.book.size(), "the rolled-back certificate left the book");

    adopted.sink.applyBlock(
        new LedgerPoint(1015, adopted.certRb.headerHash()), adopted.certRb.block());
    assertEquals(2, adopted.sink.certObservation().verifiedCount(), "re-adoption verifies again");
    assertEquals(0, adopted.book.evidenceFor(1, keys, 1014).certificateCount());
    LeiosSeatEvidence restored = adopted.book.evidenceFor(1, keys, 1015);
    assertEquals(1, restored.certificateCount());
    assertEquals(Set.of(), restored.provable(Set.of(0)), "an incomplete atom stays unprovable");
    assertEquals(Set.of(0, 1), restored.provable(Set.of(0, 1)));
  }

  /** Re-derive keeps ancestor evidence. The memo must still answer, or the replay cannot record. */
  @Test
  void rederiveKeepsAncestorEvidenceAndDoesNotReverify() {
    Adopted adopted = adoptCertifyingChild();
    adopted.sink.rollbackForRederive(new LedgerPoint(1000, adopted.announcer.headerHash()));
    assertEquals(1, adopted.book.size(), "re-derive does not drop the certificate");
    adopted.sink.applyBlock(
        new LedgerPoint(1015, adopted.certRb.headerHash()), adopted.certRb.block());
    assertEquals(1, adopted.sink.certObservation().verifiedCount(), "the memo still answers");
    assertEquals(1, adopted.book.evidenceFor(1, committee().keys(), 1015).certificateCount());
  }

  // ---------------------------------------------------------------------------------------------
  // The producer embeds only proven bits
  // ---------------------------------------------------------------------------------------------

  private final byte[] p0 = pid(10);
  private final byte[] p1 = pid(40);

  private static final LeiosParams PRODUCER_PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  private LeiosProducerService service(LeiosProducerService.SeatEvidenceSource source) {
    List<PoolStake> dist = List.of(new PoolStake(p0, 100), new PoolStake(p1, 300));
    LeiosProducerService svc =
        LeiosProducerService.build(
                0,
                LeiosTestStake.DEVNET_EPOCHS,
                LeiosTestStake.keyed(dist),
                LeiosTestStake.operators(List.of(p0)),
                List.of(p0),
                PRODUCER_PARAMS,
                new Mempool(new HashMap<>(), null, -1, 1 << 20),
                new LeiosProducerStore())
            .orElseThrow();
    svc.enableDemoWire();
    svc.setSeatEvidenceSource(source);
    return svc;
  }

  private static byte[] rb(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed * 5 + i);
    }
    return b;
  }

  private static void announceWithClosure(LeiosProducerService svc, byte[] rbHash, long slot) {
    EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(rb(90), 48)));
    svc.onRbAnnouncement(rbHash, slot, eb.id());
    svc.sink().announced(new LeiosAnnounce.BlockAnnouncement(slot, eb.id(), 0));
    svc.sink().ebFetched(eb, List.of(new byte[48]));
  }

  /** p1 (300 of 400 ⇒ τ alone) votes at its seat 0 (w32 seats by descending σ). */
  private DemoLeiosNotify.Vote p1Vote(byte[] rbHash) {
    byte[] sig =
        BlsVote.signDemoVote(LeiosTestStake.secretFor(p1), LeiosVoteTally.preimage(rbHash));
    return new DemoLeiosNotify.Vote(rbHash, 0, sig);
  }

  private LeiosProducerService.CommitteeState state() {
    List<PoolStake> dist = List.of(new PoolStake(p0, 100), new PoolStake(p1, 300));
    return LeiosProducerService.buildCommitteeState(
            0, LeiosTestStake.keyed(dist), LeiosTestStake.operators(List.of(p0)), List.of(p0))
        .orElseThrow();
  }

  @Test
  void withoutProofTheProducerCertifiesNothing() {
    AtomicReference<Long> askedEpoch = new AtomicReference<>();
    LeiosProducerService svc =
        service(
            (epoch, keys) -> {
              askedEpoch.set(epoch);
              return Optional.of(LeiosSeatEvidence.none(keys));
            });
    byte[] rbHash = rb(1);
    announceWithClosure(svc, rbHash, 1000);
    svc.onDemoVotes(List.of(p1Vote(rbHash)));
    assertFalse(
        svc.certifyFor(1015, rbHash, 1000).isPresent(),
        "a quorum of votes, but no network evidence proves seat 0: no certificate");
    assertEquals(0L, askedEpoch.get(), "asked about the committee of the RB's epoch");
  }

  @Test
  void withProofTheProducerCertifiesAndTheCertificateVerifies() {
    LeiosProducerService svc =
        service((epoch, keys) -> Optional.of(LeiosSeatEvidence.none(keys).with(List.of(0))));
    byte[] rbHash = rb(2);
    announceWithClosure(svc, rbHash, 2000);
    svc.onDemoVotes(List.of(p1Vote(rbHash)));
    Optional<byte[]> embedded = svc.certifyFor(2015, rbHash, 2000);
    assertTrue(embedded.isPresent(), "seat 0 is proven: the certificate is embedded");
    LeiosCommittee c = state().committee();
    assertTrue(
        LeiosVoteTally.verify(
            c, state().committeeKeys(), rbHash, LeiosCert.decode(embedded.get()), 3, 4));
  }

  @Test
  void anEmptySourceCertifiesNothing() {
    LeiosProducerService svc = service((epoch, keys) -> Optional.empty());
    byte[] rbHash = rb(3);
    announceWithClosure(svc, rbHash, 3000);
    svc.onDemoVotes(List.of(p1Vote(rbHash)));
    assertFalse(svc.certifyFor(3015, rbHash, 3000).isPresent());
  }
}
