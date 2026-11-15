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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.node.SyntheticLeiosBlocks;
import com.zw3rk.bean.node.leios.LeiosCertRbParkedException;
import com.zw3rk.bean.node.leios.LeiosClosureDivergence;
import com.zw3rk.bean.node.leios.LeiosEbValidatingGate;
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
 * M9.2 P2 regression (§6.3, {@code lode/plan/m9.2-authoritative-leios-eb-validation.md}): Gate B
 * ({@link LeiosEbValidatingGate}) must DETECT a certified Endorser Block carrying an <b>invalid /
 * double-spending</b> transaction. Before P2 the live {@link EbFoldingBlockSink} fold applied a
 * certified EB's closure with no verdict at all — nothing observed the divergence (the Q4
 * best-effort gap).
 *
 * <p><b>What the verdict is allowed to DO changed</b> ({@code fix/leios-certificate-wins}). In the
 * shipped MONITOR default a rejected closure is still <b>folded</b> — a certified EB carries a
 * network quorum's signature, upstream applies it without re-validation, and bean overriding that
 * with a silent content rewrite made it a different ledger protocol (2,120 dropped closures on a
 * live producer). The rejection is now RECORDED ({@link LeiosClosureDivergence}) rather than acted
 * on. Under the owner-gated ENFORCE flip the CertRB still <b>parks</b> — a halt, not a rewrite.
 *
 * <p><b>Fails on pre-wiring code.</b> {@link #preWiringAcceptAllFoldsTheInvalidEbTheBugThisGuards}
 * runs the identical certified EB through the pre-M9.2 fold ({@link
 * EbFoldingBlockSink.ClosureValidator#ACCEPT_ALL}), which forms no verdict and so records NO
 * disagreement; the gated tests assert a recorded disagreement (and, in enforce, a park), so they
 * fail against the pre-wiring (ungated) sink. The fold count no longer separates the two — the
 * verdict does.
 *
 * <p>The closure is a two-tx intra-EB <b>double-spend</b>: both txs spend the same base input, so
 * the second fails {@code BadInputsUTxO} against the fork the first already tombstoned — the exact
 * conflict a certified EB must never carry. Wire builders mirror {@code LedgerHandleTxApplierTest}.
 */
final class Regression_leios_authoritative_eb_rejects_invalid_tx {

  private static final byte[] SEED = filled(32, 0x42);
  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;
  private static final long ANNOUNCE_SLOT = 100;
  private static final long CERT_SLOT = 111;
  private static final byte[] EB_HASH = filled(32, 0x0E);
  private static final byte[] SEED_INPUT = filled(32, 0xAB);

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

  // ---- (-) MONITOR: Gate B records the divergence; the CERTIFIED closure still folds ------

  @Test
  void invalidCertifiedEbIsRecordedAndFoldedOnTheCertificateInMonitor(@TempDir Path dir)
      throws Exception {
    try (LsmUtxoStore store = seededBase(dir)) {
      Recording rec = new Recording();
      EbFoldingBlockSink sink = leiosSink(rec, doubleSpendClosure(), gate(store, monitor()));

      applyAnnouncerAndCert(sink);

      // Gate B rejected it — and that rejection is the deliverable. What it must NOT do is drop
      // the closure: the network certified these transactions, so bean applies them and reports.
      assertEquals(
          1,
          sink.closureDivergence().count(LeiosClosureDivergence.Kind.DISAGREEMENT),
          "Gate B must still detect and RECORD the divergent certified EB");
      assertEquals(
          1, rec.calls3, "…and the certified closure still folds — the certificate outranks it");
      assertEquals(1, rec.calls2, "only the announcer applies body-only");
    }
  }

  @Test
  void monitorNeverWedgesOnInvalidEb(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seededBase(dir)) {
      EbFoldingBlockSink sink =
          leiosSink(new Recording(), doubleSpendClosure(), gate(store, monitor()));
      var announcer = announcer();
      sink.applyBlock(new LedgerPoint(ANNOUNCE_SLOT, announcer.headerHash()), announcer.block());
      var certRb = certRb(announcer.headerHash());
      assertDoesNotThrow(
          () -> sink.applyBlock(new LedgerPoint(CERT_SLOT, certRb.headerHash()), certRb.block()),
          "monitor must NEVER throw out of adoption on a bad EB (WP9 no-wedge)");
    }
  }

  // ---- pre-wiring: the SAME EB folds unvalidated (the bug this regression guards) ---------

  @Test
  void preWiringAcceptAllFoldsTheInvalidEbTheBugThisGuards(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seededBase(dir)) {
      Recording rec = new Recording();
      // ACCEPT_ALL == the pre-M9.2 fold: it applies the closure with NO phase-1 validation.
      EbFoldingBlockSink sink =
          leiosSink(rec, doubleSpendClosure(), EbFoldingBlockSink.ClosureValidator.ACCEPT_ALL);

      applyAnnouncerAndCert(sink);

      assertEquals(
          0,
          sink.closureDivergence().count(LeiosClosureDivergence.Kind.DISAGREEMENT),
          "ACCEPT_ALL forms no verdict, so there is nothing to disagree with — that is the gap");

      assertEquals(
          1,
          rec.calls3,
          "pre-wiring folds the invalid certified EB unvalidated — the divergence M9.2 P2 closes");
    }
  }

  // ---- (+) a VALID certified EB still folds byte-identically (no honest-history regression) --

  @Test
  void validCertifiedEbFoldsByteIdentically(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seededBase(dir)) {
      Recording rec = new Recording();
      List<byte[]> valid = List.of(validSpendTx());
      EbFoldingBlockSink sink = leiosSink(rec, valid, gate(store, monitor()));

      applyAnnouncerAndCert(sink);

      assertEquals(1, rec.calls3, "a valid certified EB folds exactly once");
      assertSame(
          valid, rec.ebSeen, "the exact validated closure is folded through — byte-identical");
    }
  }

  // ---- (-) ENFORCE: the invalid certified EB parks the CertRB (owner-gated) ---------------

  @Test
  void invalidCertifiedEbParksInEnforce(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seededBase(dir)) {
      EbFoldingBlockSink sink =
          leiosSink(new Recording(), doubleSpendClosure(), gate(store, enforce()));
      var announcer = announcer();
      sink.applyBlock(new LedgerPoint(ANNOUNCE_SLOT, announcer.headerHash()), announcer.block());
      var certRb = certRb(announcer.headerHash());
      assertThrows(
          LeiosCertRbParkedException.class,
          () -> sink.applyBlock(new LedgerPoint(CERT_SLOT, certRb.headerHash()), certRb.block()),
          "enforce parks a CertRB whose certified EB carries an invalid tx");
    }
  }

  // ---- scaffolding -----------------------------------------------------------

  private static LeiosEbValidatingGate.Mode monitor() {
    return LeiosEbValidatingGate.Mode.MONITOR;
  }

  private static LeiosEbValidatingGate.Mode enforce() {
    return LeiosEbValidatingGate.Mode.ENFORCE;
  }

  /** A Gate B over the live base handle (the settled store holding the EB's spendable input). */
  private static LeiosEbValidatingGate gate(LsmUtxoStore store, LeiosEbValidatingGate.Mode mode) {
    LedgerHandle base = LedgerHandle.base(store);
    return new LeiosEbValidatingGate(() -> base, mode);
  }

  /** The live EB fold decorator: resolves the closure for the announce slot and gates it. */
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
        1,
        ANNOUNCE_SLOT,
        filled(32, 1),
        SyntheticLeiosBlocks.announcement(EB_HASH, 1082),
        false,
        null,
        List.of());
  }

  private static SyntheticLeiosBlocks.Built certRb(byte[] announcerHash) {
    return SyntheticLeiosBlocks.v2Block(
        2,
        CERT_SLOT,
        announcerHash,
        null,
        true,
        SyntheticLeiosBlocks.wellFormedCertificate(),
        List.of());
  }

  /** A two-tx intra-EB double-spend: both spend SEED_INPUT#0 (the second is BadInputsUTxO). */
  private static List<byte[]> doubleSpendClosure() {
    return List.of(validSpendTx(), secondSpendOfSameInput());
  }

  /** tx_a: SEED_INPUT#0 (1_170_000) → 1_000_000 + fee 170_000, witnessed by SEED — valid. */
  private static byte[] validSpendTx() {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] rawBody = conwayShapedBody(SEED_INPUT, 0, com.zw3rk.bean.testkit.TestAddresses.enterprise(0x11), 1_000_000, 170_000);
    return standaloneTx(rawBody, vkeyWitnessSet(vkey, Blake2b.hash256(rawBody)));
  }

  /** tx_b: also spends SEED_INPUT#0 — after tx_a tombstoned it, this is BadInputsUTxO. */
  private static byte[] secondSpendOfSameInput() {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] rawBody = conwayShapedBody(SEED_INPUT, 0, com.zw3rk.bean.testkit.TestAddresses.enterprise(0x22), 900_000, 270_000);
    return standaloneTx(rawBody, vkeyWitnessSet(vkey, Blake2b.hash256(rawBody)));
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

  // ---- wire builders (mirrored from LedgerHandleTxApplierTest) ----------------

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] conwayShapedBody(
      byte[] inputTxId, long index, byte[] address, long coin, long fee) {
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

  private static byte[] vkeyWitnessSet(byte[] vkey, byte[] bodyId) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(vkey)
        .writeBytes(Ed25519.sign(SEED, bodyId))
        .toByteArray();
  }

  private static byte[] enterprise(byte[] paymentKeyHash) {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(paymentKeyHash, 0, addr, 1, 28);
    return addr;
  }
}
