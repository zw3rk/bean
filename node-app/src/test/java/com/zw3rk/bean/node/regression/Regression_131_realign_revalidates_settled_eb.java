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
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #131 regression — the <b>realign re-validation false-reject</b> (Option E, {@code
 * lode/reports/…-leios-utxo-authoritative-131.md}). On a non-clean restart the durable UTxO
 * overlay's checkpoint can sit AHEAD of the chain-store tip ({@code
 * GenesisOverlayResume.REALIGN_TO_TIP}); the realign rewinds the applied POINT but leaves the
 * durable settled runs at their ahead net state ({@code SnapshotUtxoLsm.realignTo} is pointer-only
 * — no value-undo). On the re-follow, Gate B ({@link LeiosEbValidatingGate}) re-validates each
 * already-durably-folded certified EB against those ahead runs — which already contain the EB's OWN
 * spends — so the EB's inputs read as already-spent and it FALSE-rejects ("input not found in
 * UTxO"): a spurious banner burst for the UTxO sink AND a σ-drop for the CertState sink (the
 * EB-carried delegations/pool-certs in the realign window are dropped from σ), and — under the
 * owner-gated ENFORCE flip — a PARK that would wedge the re-follow.
 *
 * <p><b>The fix (contained):</b> {@link EbFoldingBlockSink} takes a {@code durableSettledFrontier}
 * ({@code SnapshotUtxoLsm.highestFlushedSlot}); a certified EB whose CertRB is at or below it was
 * already durably folded on THIS (same) chain ({@code REALIGN_TO_TIP} is same-chain-only), so it
 * FOLDS <b>unvalidated</b> (Gate B skipped) — idempotent for the UTxO sink (a no-op diff over the
 * ahead base), first-time-correct-once for the σ sink (its per-point idempotency guard). Above the
 * frontier Gate B runs UNCHANGED (monitor verdict / enforce park preserved — the M9.2 behaviour is
 * not weakened where it matters).
 *
 * <p><b>What the false reject costs now</b> ({@code fix/leios-certificate-wins}). A rejected
 * certified closure is no longer dropped — it folds on the certificate's authority — so the
 * false reject no longer loses the EB's transactions. What it still costs is real and is what these
 * tests now measure: a SPURIOUS {@link LeiosClosureDivergence.Kind#DISAGREEMENT}, which drowns the
 * genuine divergence signal an enforce flip depends on, plus (under ENFORCE) a spurious PARK that
 * wedges the re-follow for the whole fallback window. The frontier skip is what prevents both.
 *
 * <p>The realign scenario is modelled by an <b>ahead runs</b> handle whose SEED_INPUT#0 is already
 * TOMBSTONED (the EB's own spend already durably folded); the certified EB carries a <em>valid</em>
 * spend of SEED_INPUT#0 (valid at its parent state, before the ahead runs consumed it). Wire
 * builders mirror {@code Regression_leios_authoritative_eb_rejects_invalid_tx} / {@code
 * LeiosEbValidatingGateTest}.
 */
final class Regression_131_realign_revalidates_settled_eb {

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

  // ---- red: pre-fix the SETTLED EB false-rejects against the ahead runs (BODY_ONLY) ----------

  @Test
  void redPreFixTheSettledEbFalseRejectsAgainstTheAheadRuns(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seededBase(dir)) {
      Recording rec = new Recording();
      // The pre-fix (6-arg) sink — NO durable-settled-frontier: Gate B re-validates the settled EB
      // against the ahead runs (SEED_INPUT#0 already tombstoned) → BadInputsUTxO → a rejection.
      // THIS IS THE BUG: a perfectly good, already-folded EB judged divergent.
      EbFoldingBlockSink sink = leiosSink(rec, List.of(validEbSpend()), gate(aheadRuns(store)));

      applyAnnouncerAndCert(sink);

      assertEquals(
          1,
          sink.closureDivergence().count(LeiosClosureDivergence.Kind.DISAGREEMENT),
          "pre-fix: the already-settled EB false-rejects — a SPURIOUS recorded divergence (the bug)");
    }
  }

  // ---- green: at/below the durable frontier the SETTLED EB folds unvalidated (Gate B skipped) --

  @Test
  void greenBelowFrontierTheSettledEbFoldsUnvalidated(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seededBase(dir)) {
      Recording rec = new Recording();
      List<byte[]> closure = List.of(validEbSpend());
      // The CertRB (slot 111) is AT the durable settled frontier — already durably folded on this
      // chain — so the fold skips Gate B entirely and folds the closure unvalidated.
      EbFoldingBlockSink sink =
          leiosSinkWithFrontier(rec, closure, gate(aheadRuns(store)), () -> CERT_SLOT);

      applyAnnouncerAndCert(sink);

      assertEquals(1, rec.calls3, "below the frontier the settled EB FOLDS (Gate B skipped)");
      assertSame(
          closure, rec.ebSeen, "the exact closure is folded through — the pre-M9.2 fold path");
      assertEquals(
          1, rec.calls2, "only the announcer applies body-only; no body-only for the CertRB");
      assertEquals(
          0,
          sink.closureDivergence().count(LeiosClosureDivergence.Kind.DISAGREEMENT),
          "…and Gate B never ran, so no spurious divergence is recorded — THAT is the #131 fix");
    }
  }

  // ---- negative: ABOVE the frontier a genuinely invalid EB is still Gate-B'd (not weakened) ----

  @Test
  void negativeAboveFrontierAGenuineDoubleSpendStillBodyOnlyInMonitor(@TempDir Path dir)
      throws Exception {
    try (LsmUtxoStore store = seededBase(dir)) {
      Recording rec = new Recording();
      // The CertRB (slot 111) is ABOVE the frontier (110) — a freshly-followed EB, NOT already
      // settled — so Gate B runs. The closure is a genuine intra-EB double-spend → BODY_ONLY.
      EbFoldingBlockSink sink =
          leiosSinkWithFrontier(
              rec, doubleSpendClosure(), gate(LedgerHandle.base(store)), () -> CERT_SLOT - 1);

      applyAnnouncerAndCert(sink);

      assertEquals(
          1,
          sink.closureDivergence().count(LeiosClosureDivergence.Kind.DISAGREEMENT),
          "above the frontier Gate B still rejects a genuine double-spend — NOT weakened here");
      assertEquals(
          1, rec.calls3, "the certified closure still folds; the verdict is recorded, not enforced");
    }
  }

  @Test
  void negativeAboveFrontierAGenuineDoubleSpendStillParksInEnforce(@TempDir Path dir)
      throws Exception {
    try (LsmUtxoStore store = seededBase(dir)) {
      EbFoldingBlockSink sink =
          leiosSinkWithFrontier(
              new Recording(),
              doubleSpendClosure(),
              enforceGate(LedgerHandle.base(store)),
              () -> CERT_SLOT - 1);
      var announcer = announcer();
      sink.applyBlock(new LedgerPoint(ANNOUNCE_SLOT, announcer.headerHash()), announcer.block());
      var certRb = certRb(announcer.headerHash());
      assertThrows(
          LeiosCertRbParkedException.class,
          () -> sink.applyBlock(new LedgerPoint(CERT_SLOT, certRb.headerHash()), certRb.block()),
          "above the frontier enforce still parks a genuinely-invalid certified EB");
    }
  }

  // ---- σ-fold: below the frontier BOTH sinks fold; pre-fix BOTH drop to body-only (the σ-drop) --

  @Test
  void bothUtxoAndSigmaSinksFoldTheSettledEbBelowFrontier(@TempDir Path dir) throws Exception {
    // The production shape: ONE Gate B + ONE durable frontier shared by the UTxO sink and the σ
    // (CertState) sink. Below the frontier BOTH skip Gate B and fold — so the σ sink applies the
    // EB-carried certs instead of dropping them (the σ-drop the false reject used to cause).
    try (LsmUtxoStore store = seededBase(dir)) {
      LeiosEbValidatingGate shared = gate(aheadRuns(store));
      LongSupplier frontier = () -> CERT_SLOT; // the CertRB is at the durable settled frontier

      Recording utxo = new Recording();
      Recording sigma = new Recording();
      EbFoldingBlockSink utxoSink =
          leiosSinkWithFrontier(utxo, List.of(validEbSpend()), shared, frontier);
      EbFoldingBlockSink sigmaSink =
          leiosSinkWithFrontier(sigma, List.of(validEbSpend()), shared, frontier);

      applyAnnouncerAndCert(utxoSink);
      applyAnnouncerAndCert(sigmaSink);

      assertEquals(
          1, utxo.calls3, "UTxO sink folds the settled EB below the frontier (Gate B skipped)");
      assertEquals(
          1,
          sigma.calls3,
          "σ sink folds the settled EB's certs below the frontier — the σ-drop is fixed");
    }
  }

  @Test
  void preFixBothSinksFalseRejectTheSettledEb(@TempDir Path dir) throws Exception {
    // Pre-fix contrast (6-arg, no frontier): the shared Gate B re-validates the settled EB against
    // the ahead runs and false-rejects it in BOTH sinks. Each sink keeps its own divergence record
    // here (they are not wired to a shared one), so each counts the spurious verdict once.
    try (LsmUtxoStore store = seededBase(dir)) {
      LeiosEbValidatingGate shared = gate(aheadRuns(store));

      Recording utxo = new Recording();
      Recording sigma = new Recording();
      EbFoldingBlockSink utxoSink = leiosSink(utxo, List.of(validEbSpend()), shared);
      EbFoldingBlockSink sigmaSink = leiosSink(sigma, List.of(validEbSpend()), shared);

      applyAnnouncerAndCert(utxoSink);
      applyAnnouncerAndCert(sigmaSink);

      assertEquals(
          1,
          utxoSink.closureDivergence().count(LeiosClosureDivergence.Kind.DISAGREEMENT),
          "pre-fix: the UTxO sink false-rejects the settled EB (a spurious divergence)");
      assertEquals(
          1,
          sigmaSink.closureDivergence().count(LeiosClosureDivergence.Kind.DISAGREEMENT),
          "pre-fix: so does the σ sink — the same spurious verdict, twice over");
    }
  }

  // ---- scaffolding -----------------------------------------------------------

  /** A Gate B (MONITOR) over the given live base handle. */
  private static LeiosEbValidatingGate gate(LedgerHandle base) {
    return new LeiosEbValidatingGate(() -> base, LeiosEbValidatingGate.Mode.MONITOR);
  }

  private static LeiosEbValidatingGate enforceGate(LedgerHandle base) {
    return new LeiosEbValidatingGate(() -> base, LeiosEbValidatingGate.Mode.ENFORCE);
  }

  /** The pre-fix (6-arg) EB fold — Gate B runs for every certified EB (no realign skip). */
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

  /**
   * The fixed (7-arg) EB fold — Gate B is SKIPPED for a CertRB at/below {@code frontier} (#131).
   */
  private static EbFoldingBlockSink leiosSinkWithFrontier(
      Recording delegate,
      List<byte[]> closure,
      EbFoldingBlockSink.ClosureValidator validator,
      LongSupplier frontier) {
    return new EbFoldingBlockSink(
        delegate,
        (slot, ebHash) -> slot == ANNOUNCE_SLOT ? Optional.of(closure) : Optional.empty(),
        null,
        0,
        EbFoldingBlockSink.ClosureFetcher.NONE,
        validator,
        frontier);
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

  /**
   * The ahead durable runs: a base handle with SEED_INPUT#0 present, then TOMBSTONED — modelling
   * the realign case where the settled runs already contain the certified EB's OWN spend, so
   * re-validating the EB reads its input as already-spent ({@code BadInputsUTxO}). Mirrors the
   * post-fold handle in {@code LeiosEbValidatingGateTest}.
   */
  private static LedgerHandle aheadRuns(LsmUtxoStore store) {
    return LedgerHandle.base(store)
        .apply(Map.of(new UtxoKey(SEED_INPUT, 0), UtxoLookup.TOMBSTONE), CERT_SLOT);
  }

  /** A two-tx intra-EB double-spend: both spend SEED_INPUT#0 (the second is BadInputsUTxO). */
  private static List<byte[]> doubleSpendClosure() {
    return List.of(validEbSpend(), secondSpendOfSameInput());
  }

  /**
   * SEED_INPUT#0 (1_170_000) → 1_000_000 + fee 170_000, witnessed by SEED — valid at its parent.
   */
  private static byte[] validEbSpend() {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] rawBody = conwayShapedBody(SEED_INPUT, 0, com.zw3rk.bean.testkit.TestAddresses.enterprise(0x11), 1_000_000, 170_000);
    return standaloneTx(rawBody, vkeyWitnessSet(vkey, Blake2b.hash256(rawBody)));
  }

  /**
   * Also spends SEED_INPUT#0 — after {@link #validEbSpend()} tombstoned it, this is BadInputsUTxO.
   */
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

  // ---- wire builders (mirrored from Regression_leios_authoritative_eb_rejects_invalid_tx) ------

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
