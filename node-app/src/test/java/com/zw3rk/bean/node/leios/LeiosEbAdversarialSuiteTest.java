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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.leios.EbCertVerifier;
import com.zw3rk.bean.consensus.leios.LeiosCommittee;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.leios.LeiosCertificate;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.node.SyntheticLeiosBlocks;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.LsmUtxoStore;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The M9.2 <b>adversarial suite</b> ({@code lode/plan/m9.2-authoritative-leios-eb-validation.md} §9)
 * — the negative half of the divergence gate. It broadens the P2 double-spend regression ({@code
 * Regression_leios_authoritative_eb_rejects_invalid_tx}) to the full CIP-0164 / sim-rs threat model a
 * certified Endorser Block must never impose on bean's live UTxO + σ:
 *
 * <ol>
 *   <li><b>an invalid EB tx</b> (decodes but breaks a phase-1 rule — value non-conservation, bad
 *       witness) — <b>Gate B</b> ({@link LeiosEbValidatingGate}) rejects it: MONITOR records the
 *       disagreement and folds the CERTIFIED closure anyway (a network quorum outranks bean's local
 *       verdict; see {@code Regression_certified_eb_closure_wins_over_local_verdict}), ENFORCE parks
 *       the CertRB — a halt, never a silent rewrite;
 *   <li><b>a double-spending EB tx</b> (two txs spending the same input) — the second is {@code
 *       BadInputsUTxO} against the fork the first tombstoned, so the closure is rejected;
 *   <li><b>an equivocated / split EB</b> — bean <b>never applies a split or uncertified EB</b>: an
 *       announced-but-never-certified EB folds nothing, and a certifying RB with no legitimate
 *       announcing parent (a phantom / equivocated cert) applies body-only and fabricates no EB;
 *   <li><b>an under-quorum certificate</b> — <b>Gate A</b> ({@link EbCertVerifier}) rejects a cert
 *       whose signers' stake is below τ, so the EB is never certified and thus never applied.
 * </ol>
 *
 * <p><b>Red on pre-P2 (ACCEPT_ALL) semantics.</b> Each Gate-B case carries a {@code preWiring…}
 * witness that runs the identical bad closure through {@link
 * EbFoldingBlockSink.ClosureValidator#ACCEPT_ALL} (the pre-M9.2 fold, no validation): it forms no
 * verdict, so it records NO disagreement. The gated assertions (a recorded disagreement, or a park)
 * therefore fail against the pre-wiring sink. The FOLD count no longer separates the two — both
 * fold — which is the point: detection is the deliverable, the rewrite never was. Wire builders
 * mirror {@code LedgerHandleTxApplierTest} / the P2 regression.
 */
final class LeiosEbAdversarialSuiteTest {

  private static final byte[] SEED = filled(32, 0x42);
  private static final byte[] WRONG_SEED = filled(32, 0x99);
  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;
  private static final long ANNOUNCE_SLOT = 100;
  private static final long CERT_SLOT = 111;
  private static final byte[] EB_HASH = filled(32, 0x0E);
  private static final byte[] SEED_INPUT = filled(32, 0xAB);

  // =====================================================================================
  // (1) an INVALID EB tx — decodes, breaks phase-1 (value non-conservation) — is rejected.
  // =====================================================================================

  @Test
  void invalidEbTxNonConservationBanneredInMonitor(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seededBase(dir)) {
      Recording rec = new Recording();
      EbFoldingBlockSink sink = leiosSink(rec, List.of(nonConservingTx()), gate(store, monitor()));
      applyAnnouncerAndCert(sink);
      assertEquals(
          1,
          sink.closureDivergence().count(LeiosClosureDivergence.Kind.DISAGREEMENT),
          "Gate B detects the value-non-conserving certified EB tx and RECORDS it");
      assertEquals(1, rec.calls3, "…and the certified closure still folds (the quorum outranks it)");
      assertEquals(1, rec.calls2, "only the announcer applies body-only — adoption continues (WP9)");
    }
  }

  @Test
  void invalidEbTxBadWitnessParksInEnforce(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seededBase(dir)) {
      EbFoldingBlockSink sink = leiosSink(new Recording(), List.of(badWitnessTx()), gate(store, enforce()));
      var announcer = announcer();
      sink.applyBlock(new LedgerPoint(ANNOUNCE_SLOT, announcer.headerHash()), announcer.block());
      var certRb = certRb(announcer.headerHash());
      assertThrows(
          LeiosCertRbParkedException.class,
          () -> sink.applyBlock(new LedgerPoint(CERT_SLOT, certRb.headerHash()), certRb.block()),
          "enforce parks a CertRB whose EB tx carries an unauthorized-spend (bad witness)");
    }
  }

  @Test
  void preWiringAcceptAllFoldsTheInvalidEbTx(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seededBase(dir)) {
      Recording rec = new Recording();
      EbFoldingBlockSink sink =
          leiosSink(rec, List.of(nonConservingTx()), EbFoldingBlockSink.ClosureValidator.ACCEPT_ALL);
      applyAnnouncerAndCert(sink);
      assertEquals(1, rec.calls3, "pre-wiring folds the invalid EB unvalidated");
      assertEquals(
          0,
          sink.closureDivergence().count(LeiosClosureDivergence.Kind.DISAGREEMENT),
          "…and forms no verdict, so nothing is recorded — the observability gap M9.2 closes");
    }
  }

  // =====================================================================================
  // (2) a DOUBLE-SPENDING EB tx — the second spend is BadInputsUTxO — is rejected.
  // =====================================================================================

  @Test
  void doubleSpendingEbClosureBanneredInMonitor(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seededBase(dir)) {
      Recording rec = new Recording();
      EbFoldingBlockSink sink = leiosSink(rec, doubleSpendClosure(), gate(store, monitor()));
      applyAnnouncerAndCert(sink);
      assertEquals(
          1,
          sink.closureDivergence().count(LeiosClosureDivergence.Kind.DISAGREEMENT),
          "Gate B detects the double-spending certified EB and RECORDS it");
      assertEquals(1, rec.calls3, "…and the certified closure still folds (the quorum outranks it)");
      assertEquals(1, rec.calls2, "only the announcer applies body-only");
    }
  }

  @Test
  void doubleSpendingEbClosureParksInEnforce(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seededBase(dir)) {
      EbFoldingBlockSink sink = leiosSink(new Recording(), doubleSpendClosure(), gate(store, enforce()));
      var announcer = announcer();
      sink.applyBlock(new LedgerPoint(ANNOUNCE_SLOT, announcer.headerHash()), announcer.block());
      var certRb = certRb(announcer.headerHash());
      assertThrows(
          LeiosCertRbParkedException.class,
          () -> sink.applyBlock(new LedgerPoint(CERT_SLOT, certRb.headerHash()), certRb.block()),
          "enforce parks a CertRB whose certified EB double-spends an input");
    }
  }

  @Test
  void preWiringAcceptAllFoldsTheDoubleSpend(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seededBase(dir)) {
      Recording rec = new Recording();
      EbFoldingBlockSink sink =
          leiosSink(rec, doubleSpendClosure(), EbFoldingBlockSink.ClosureValidator.ACCEPT_ALL);
      applyAnnouncerAndCert(sink);
      assertEquals(1, rec.calls3, "pre-wiring folds the double-spending EB unvalidated");
      assertEquals(
          0,
          sink.closureDivergence().count(LeiosClosureDivergence.Kind.DISAGREEMENT),
          "…and records nothing — the observability gap M9.2 closes");
    }
  }

  // =====================================================================================
  // (3) an EQUIVOCATED / SPLIT EB — bean never applies a SPLIT or UNCERTIFIED EB.
  // =====================================================================================

  @Test
  void uncertifiedAnnouncedEbIsNeverFolded(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seededBase(dir)) {
      Recording rec = new Recording();
      // A valid closure is announced but NEVER certified (no CertRB child) — it must reach no ledger.
      EbFoldingBlockSink sink = leiosSink(rec, List.of(validSpendTx()), gate(store, monitor()));
      var announcer = announcer();
      sink.applyBlock(new LedgerPoint(ANNOUNCE_SLOT, announcer.headerHash()), announcer.block());
      // A following plain (non-cert) RB continues the chain without certifying the EB.
      var plain = plainRb(announcer.headerHash());
      sink.applyBlock(new LedgerPoint(CERT_SLOT, plain.headerHash()), plain.block());
      assertEquals(0, rec.calls3, "an announced-but-uncertified EB folds NOTHING — certification is required");
      assertEquals(2, rec.calls2, "both RBs applied body-only");
    }
  }

  @Test
  void equivocatedOrphanCertNeverAppliesAnEb(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seededBase(dir)) {
      Recording rec = new Recording();
      // A certifying RB whose parent header was never announced (a phantom / equivocated cert): the
      // fold cannot tie it to a legitimate announcement, so it must apply BODY-ONLY and fabricate no
      // EB closure — never applying a "split" EB.
      EbFoldingBlockSink sink = leiosSink(rec, List.of(validSpendTx()), gate(store, monitor()));
      var orphanCert = certRb(filled(32, 0xDD)); // prevHash never registered as an announcer
      assertDoesNotThrow(
          () -> sink.applyBlock(new LedgerPoint(CERT_SLOT, orphanCert.headerHash()), orphanCert.block()),
          "an orphan cert must never wedge adoption");
      assertEquals(0, rec.calls3, "no EB is fabricated/applied for a cert with no legitimate announcement");
      assertEquals(1, rec.calls2, "the orphan cert applied body-only");
    }
  }

  // =====================================================================================
  // (4) an UNDER-QUORUM certificate — Gate A rejects it, so the EB is never certified.
  // =====================================================================================

  @Test
  void underQuorumCertificateIsRejectedByGateA() {
    // Committee: two small signer pools (stake 10 each) + one large non-signer pool (stake 80). With
    // σ_c = 1/1 all three are seated; voter_ids order ascending-by-stake, so the small pools are
    // seats 0 and 1. The signers hold 20/100 — below τ = 3/4 — so the cert is under-quorum.
    byte[] smallA = poolId(0x0A);
    byte[] smallB = poolId(0x0B);
    byte[] big = poolId(0xFF);
    LeiosCommittee committee =
        LeiosCommittee.select(
            List.of(new PoolStake(smallA, 10), new PoolStake(smallB, 10), new PoolStake(big, 80)),
            1,
            1);

    byte[] electionId = filled(8, 0x01);
    byte[] ebHash = filled(32, 0x0E);
    LeiosCertificate underQuorum =
        new LeiosCertificate(electionId, ebHash, List.of(0, 1), List.of(), filled(48, 0x00));

    EbCertVerifier.Result result =
        EbCertVerifier.verify(
            committee, dummyKeys(committee.size()), underQuorum, ebHash, electionId, 3, 4);

    assertFalse(result.valid(), "an under-quorum certificate must be rejected by Gate A");
    assertTrue(
        result.reason().contains("below quorum"),
        "the rejection cites the quorum shortfall, not an unrelated failure: " + result.reason());

    // Positive control (the discriminator): the SAME quorum predicate, with the two small pools now
    // the majority (80/100), reaches τ = 3/4 — so it is the under-quorum weight, not the machinery,
    // that rejects above.
    LeiosCommittee majoritySigners =
        LeiosCommittee.select(
            List.of(new PoolStake(smallA, 40), new PoolStake(smallB, 40), new PoolStake(big, 20)),
            1,
            1);
    List<Integer> signerSeats = List.of(voterOf(majoritySigners, smallA), voterOf(majoritySigners, smallB));
    assertTrue(
        majoritySigners.reachesQuorum(signerSeats, 3, 4),
        "a majority-stake signer set DOES reach quorum — the gate discriminates on weight");
  }

  // =====================================================================================
  // one Gate-B verdict drives BOTH the UTxO and σ folds byte-identically (§6.3.3 / §9).
  // =====================================================================================

  @Test
  void oneGateBVerdictDrivesBothUtxoAndSigmaSinksIdentically(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seededBase(dir)) {
      // The live loop wraps two sinks — the UTxO fold and the σ/CertState fold — with ONE shared Gate
      // B, so a certified EB is validated once and both sinks route on the same verdict. Model that: a
      // valid EB folds byte-identically into BOTH recording sinks.
      LeiosEbValidatingGate sharedGate = gate(store, monitor());
      Recording utxo = new Recording();
      Recording sigma = new Recording();
      List<byte[]> valid = List.of(validSpendTx());
      EbFoldingBlockSink utxoSink = leiosSink(utxo, valid, sharedGate);
      EbFoldingBlockSink sigmaSink = leiosSink(sigma, valid, sharedGate);

      var announcer = announcer();
      var certRb = certRb(announcer.headerHash());
      utxoSink.applyBlock(new LedgerPoint(ANNOUNCE_SLOT, announcer.headerHash()), announcer.block());
      sigmaSink.applyBlock(new LedgerPoint(ANNOUNCE_SLOT, announcer.headerHash()), announcer.block());
      utxoSink.applyBlock(new LedgerPoint(CERT_SLOT, certRb.headerHash()), certRb.block());
      sigmaSink.applyBlock(new LedgerPoint(CERT_SLOT, certRb.headerHash()), certRb.block());

      assertEquals(1, utxo.calls3, "the valid EB folds once into the UTxO sink");
      assertEquals(1, sigma.calls3, "and once into the σ sink");
      assertSame(valid, utxo.ebSeen, "the UTxO sink folds the exact validated closure (byte-identical)");
      assertSame(valid, sigma.ebSeen, "the σ sink folds the exact SAME validated closure — σ ≡ UTxO feed");
    }
  }

  // ---- scaffolding -----------------------------------------------------------

  private static LeiosEbValidatingGate.Mode monitor() {
    return LeiosEbValidatingGate.Mode.MONITOR;
  }

  private static LeiosEbValidatingGate.Mode enforce() {
    return LeiosEbValidatingGate.Mode.ENFORCE;
  }

  private static LeiosEbValidatingGate gate(LsmUtxoStore store, LeiosEbValidatingGate.Mode mode) {
    LedgerHandle base = LedgerHandle.base(store);
    return new LeiosEbValidatingGate(() -> base, mode);
  }

  private static EbFoldingBlockSink leiosSink(
      Recording delegate, List<byte[]> closure, EbFoldingBlockSink.ClosureValidator validator) {
    return new EbFoldingBlockSink(
        delegate,
        (slot, ebHash) -> slot == ANNOUNCE_SLOT ? Optional.of(closure) : Optional.empty(),
        null,
        0,
        EbFoldingBlockSink.ClosureFetcher.NONE,
        validator);
  }

  private static void applyAnnouncerAndCert(EbFoldingBlockSink sink) {
    var announcer = announcer();
    sink.applyBlock(new LedgerPoint(ANNOUNCE_SLOT, announcer.headerHash()), announcer.block());
    var certRb = certRb(announcer.headerHash());
    sink.applyBlock(new LedgerPoint(CERT_SLOT, certRb.headerHash()), certRb.block());
  }

  private static SyntheticLeiosBlocks.Built announcer() {
    return SyntheticLeiosBlocks.v2Block(
        1, ANNOUNCE_SLOT, filled(32, 1), SyntheticLeiosBlocks.announcement(EB_HASH, 1082), false, null, List.of());
  }

  private static SyntheticLeiosBlocks.Built certRb(byte[] prevHash) {
    return SyntheticLeiosBlocks.v2Block(
        2,
        CERT_SLOT,
        prevHash,
        null,
        true,
        SyntheticLeiosBlocks.wellFormedCertificate(),
        List.of());
  }

  private static SyntheticLeiosBlocks.Built plainRb(byte[] prevHash) {
    return SyntheticLeiosBlocks.v2Block(2, CERT_SLOT, prevHash, null, false, null, List.of());
  }

  /** A two-tx intra-EB double-spend: both spend SEED_INPUT#0 (the second is BadInputsUTxO). */
  private static List<byte[]> doubleSpendClosure() {
    return List.of(validSpendTx(), secondSpendOfSameInput());
  }

  /** tx: SEED_INPUT#0 (1_170_000) → 1_000_000 + fee 170_000, witnessed by SEED — VALID. */
  private static byte[] validSpendTx() {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] rawBody = conwayShapedBody(SEED_INPUT, 0, com.zw3rk.bean.testkit.TestAddresses.enterprise(0x11), 1_000_000, 170_000);
    return standaloneTx(rawBody, vkeyWitnessSet(SEED, vkey, Blake2b.hash256(rawBody)));
  }

  /** tx: also spends SEED_INPUT#0 — after validSpendTx tombstoned it, this is BadInputsUTxO. */
  private static byte[] secondSpendOfSameInput() {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] rawBody = conwayShapedBody(SEED_INPUT, 0, com.zw3rk.bean.testkit.TestAddresses.enterprise(0x22), 900_000, 270_000);
    return standaloneTx(rawBody, vkeyWitnessSet(SEED, vkey, Blake2b.hash256(rawBody)));
  }

  /** tx: SEED_INPUT#0 (1_170_000) → 1_000_000 + fee 100_000 — Σout+fee ≠ Σin, non-conserving. */
  private static byte[] nonConservingTx() {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] rawBody = conwayShapedBody(SEED_INPUT, 0, com.zw3rk.bean.testkit.TestAddresses.enterprise(0x11), 1_000_000, 100_000);
    return standaloneTx(rawBody, vkeyWitnessSet(SEED, vkey, Blake2b.hash256(rawBody)));
  }

  /** tx: value-conserving but witnessed by the WRONG key — UTXOW rejects the unauthorized spend. */
  private static byte[] badWitnessTx() {
    byte[] wrongVkey = Ed25519.derivePublicKey(WRONG_SEED);
    byte[] rawBody = conwayShapedBody(SEED_INPUT, 0, com.zw3rk.bean.testkit.TestAddresses.enterprise(0x11), 1_000_000, 170_000);
    return standaloneTx(rawBody, vkeyWitnessSet(WRONG_SEED, wrongVkey, Blake2b.hash256(rawBody)));
  }

  /** A settled base with SEED_INPUT#0 live, locked by SEED's own enterprise address. */
  private static LsmUtxoStore seededBase(Path dir) throws IOException {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] inAddr = enterprise(Blake2b.hash224(vkey));
    LsmUtxoStore s = LsmUtxoStore.create(dir, BPK);
    s.put(SEED_INPUT, 0, txOut(inAddr, 1_170_000), 5);
    s.flush(5);
    return s;
  }

  private static int voterOf(LeiosCommittee committee, byte[] poolId) {
    return committee.voterId(poolId).orElseThrow();
  }

  private static List<byte[]> dummyKeys(int n) {
    java.util.List<byte[]> keys = new java.util.ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      keys.add(filled(96, 0x30 + i)); // BLS G2 pubkey size — unreached (quorum fails first)
    }
    return keys;
  }

  private static byte[] poolId(int tag) {
    byte[] id = new byte[28];
    Arrays.fill(id, (byte) tag);
    return id;
  }

  /** Records which {@link BlockSink} overload the decorator invoked (the fold vs body-only). */
  private static final class Recording implements BlockSink {
    int calls2;
    int calls3;
    List<byte[]> ebSeen;

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      calls2++;
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> endorserBlockTxBodies) {
      calls3++;
      ebSeen = endorserBlockTxBodies;
    }

    @Override
    public void rollbackTo(LedgerPoint point) {}

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return Optional.empty();
    }
  }

  // ---- wire builders (mirrored from LedgerHandleTxApplierTest / the P2 regression) -------------

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] conwayShapedBody(byte[] inputTxId, long index, byte[] address, long coin, long fee) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(inputTxId)
        .writeUInt(index)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(2)
        .writeUInt(fee)
        .toByteArray();
  }

  private static byte[] txOut(byte[] address, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static byte[] standaloneTx(byte[] rawBody, byte[] rawWits) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(rawBody)
        .writeEncoded(rawWits)
        .writeNull()
        .toByteArray();
  }

  /** A vkey witness set signed by {@code signingSeed} (so a wrong seed yields an invalid witness). */
  private static byte[] vkeyWitnessSet(byte[] signingSeed, byte[] vkey, byte[] bodyId) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(vkey)
        .writeBytes(Ed25519.sign(signingSeed, bodyId))
        .toByteArray();
  }

  private static byte[] enterprise(byte[] paymentKeyHash) {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(paymentKeyHash, 0, addr, 1, 28);
    return addr;
  }
}
