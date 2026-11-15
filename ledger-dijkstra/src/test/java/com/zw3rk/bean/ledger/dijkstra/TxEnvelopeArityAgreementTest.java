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
package com.zw3rk.bean.ledger.dijkstra;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.StrictTxArityCheck;
import com.zw3rk.bean.ledger.conway.StrictWireValidation;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The <b>DRY-22 agreement lattice</b> over the standalone-transaction wire envelope.
 *
 * <p>Five sites encode the one wire-grammar fact — {@code transaction = [body, witness_set,
 * (is_valid,) auxiliary_data/nil]}, 4 elements in Conway, 3 in Dijkstra. Since WS71 (owner
 * decision 2026-10-01) the first four read the envelope through one reader, {@code
 * TxEnvelope.read} (upstream {@code decodeRecordNamed}: the flag by token, a definite header equal
 * to the record size, an indefinite record ended by the break, no trailing bytes), and differ only
 * in their era rules:
 *
 * <ol>
 *   <li>{@link ConwayTx#decodeTransaction} — keeps {@code is_valid} as decoded ({@code false}
 *       included);
 *   <li>{@link DijkstraTx#decodeTransaction} — {@code is_valid == false} is rejected; normalizes
 *       {@code valid = true};
 *   <li>{@link StrictTxArityCheck#inspect} — the grammar alone (the monitor band);
 *   <li>{@link StrictWireValidation#inspectStandalone} — the grammar, then the Conway-exact
 *       four-field record ({@code is_valid} present), plus source-verified domain checks over the
 *       parts;
 *   <li>{@link Mempool.Tx#standaloneCborDijkstra()} / {@link Mempool.Tx#asDijkstraShape()} — the
 *       encoder: re-wraps any accepted submission to the native 3-element Dijkstra shape,
 *       dropping {@code is_valid}.
 * </ol>
 *
 * <p>Before WS71 the sites kept deliberately different envelope strictness (the monitor-then-enforce
 * split); ENV-SECURITY V8/V12 showed that two readers disagreeing on the same bytes is itself
 * exploitable, so the envelope grammar is now one reader and only the era rules and the owner-gated
 * domain checks differ. Two prior production bugs live in exactly this family —
 * the 3-element Dijkstra decode wedge ({@code "expected boolean but found 0xf6"}, fixed in {@code
 * ConwayTx}) and the 4-element re-encode that kept bean's txs off magic-164 ({@code
 * Regression_dijkstra_tx_diffusion_reencode_arity}, issue #120). What this test pins instead is the
 * <b>lattice</b> between the five sites, over an envelope corpus spanning the axes no pairwise test
 * covers together: declared arity 0..6 × definite/indefinite × slot-3 content ({@code is_valid}
 * true/false, or the aux slot in the 3-shape) × auxiliary data nil/present × a trailing byte —
 * built from a REAL magic-164 cli transaction and from synthetic era-real parts.
 *
 * <p>Assertions: (a) every envelope {@code DijkstraTx} accepts passes {@code
 * StrictTxArityCheck.inspect} (the monitor band never false-rejects an era-valid tx); (b) every
 * 4-element definite envelope {@code ConwayTx} accepts passes {@code inspectStandalone}; (c) every
 * accepted submission's {@code standaloneCborDijkstra()} round-trips through {@code
 * DijkstraTx.decodeTransaction} with identical part slices and {@code valid == true}; (d) whenever
 * both era decoders accept one envelope their part slices agree byte-for-byte; (e) the grammar
 * facts and the known, documented divergences are pinned <em>positively</em> — every reader
 * REJECTS an over-declared arity-5 header and ACCEPTS an indefinite envelope identically (owner
 * approval 2026-10-01, C7, WS71: the upstream {@code decodeRecordNamed} grammar, one reader), a
 * 4-element {@code is_valid == false} splits the era decoders, the 3-element Dijkstra shape splits
 * the band from the Conway-exact check, and auxiliary data without a declared hash splits the
 * lenient decode from {@code inspectStandalone} — so any silent tightening or loosening trips this
 * test.
 *
 * <p><b>Corpus pairing rule</b>: {@code inspectStandalone} composes domain checks beyond the
 * envelope grammar ({@code StrictAuxiliaryDataCheck} binds carried auxiliary data to the body's
 * {@code auxiliary_data_hash}). To keep assertion (b) about the <em>envelope</em> axes, every
 * aux-present envelope uses a body declaring the matching hash; the unpaired combination is pinned
 * separately as its own documented divergence.
 */
final class TxEnvelopeArityAgreementTest {

  /**
   * A real 3-element Dijkstra standalone tx built by cardano-cli 11.0.0.0 (leios-prototype,
   * magic-164) — the same vector as {@code ConwayTxTest.decodesDijkstraThreeElementTransaction}
   * and {@code Regression_dijkstra_tx_diffusion_reencode_arity}. Its body/witness slices seed the
   * "real" part set.
   */
  private static final byte[] REAL_DIJKSTRA_TX =
      HexFormat.of()
          .parseHex(
              "83a300d901028182582001c5d93d0d819cc846211e0503e562014ae8458be55c07a78145e7da6d416a8d00018282581d60835d206be661f51cb7c108b054b7a5b7726c97ef65e7672eb5f0f46c1a3b9aca0082581d601faeec190a498f3f9fe91511c9e76b12c07d7d4f25184d53630439791b00000002186978e0021a0007a120a100d90102818258200d709d9e78c2b40d6be3c21247098e1bb99dbb5238b70981b8aaaa9a0edc33105840fb57b9a852d00b9d94908873d11e13fde98441784698fadf9004ddc5cd6f9bcf7fd99e0aa2302152639e591d2ed5855ea7ba9244efea940c058dcd720189d10ef6");

  private static final byte[] TRUE_ITEM = {(byte) 0xF5};
  private static final byte[] FALSE_ITEM = {(byte) 0xF4};
  private static final byte[] NULL_ITEM = {(byte) 0xF6};

  /** One body/witness/aux part set the envelope generator wraps. {@code aux == null} = no aux. */
  private record Parts(String label, byte[] body, byte[] wits, byte[] aux) {}

  /** One generated envelope with its generation coordinates (for filtering and messages). */
  private record Envelope(String label, byte[] cbor, boolean definite, int arity, boolean trailing) {}

  // ---- part sets --------------------------------------------------------------------------

  private static List<Parts> partSets() {
    // Real magic-164 parts, sliced by the strict decoder itself (its decode of this exact vector
    // is already pinned by Regression_dijkstra_tx_diffusion_reencode_arity / ConwayTxTest).
    DijkstraTx.DecodedTransaction real = DijkstraTx.decodeTransaction(REAL_DIJKSTRA_TX);

    // Synthetic era-real parts: enterprise address (strict-valid: header 0x60, 29 bytes) and a
    // vkey witness over the body — the same shapes DijkstraTestWire's conformance tests use.
    byte[] address = enterpriseAddress();
    byte[] bodyNoAux =
        DijkstraTestWire.conwayShapedBody(
            DijkstraTestWire.filled(32, 0xAB), 0, address, 1_000_000, 170_000);

    // Aux-present parts: metadata {674: "bean"} with the body declaring its Blake2b-256 hash
    // (key 7), so inspectStandalone's aux-binding domain check cannot confound the envelope axes.
    byte[] aux = new CborWriter().writeMapHeader(1).writeUInt(674).writeText("bean").toByteArray();
    byte[] bodyAux = bodyDeclaringAuxHash(address, Blake2b.hash256(aux));

    return List.of(
        new Parts("real-magic164", real.rawBody(), real.rawWitnessSet(), null),
        new Parts("synthetic", bodyNoAux, witnessOver(bodyNoAux), null),
        new Parts("synthetic-aux", bodyAux, witnessOver(bodyAux), aux));
  }

  private static byte[] witnessOver(byte[] body) {
    return DijkstraTestWire.vkeyWitnessSet(DijkstraTestWire.vkey(), DijkstraTestWire.bodyId(body));
  }

  private static byte[] enterpriseAddress() {
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10);
    address[0] = (byte) 0x60; // Shelley enterprise (key-hash payment, no stake part), network 0
    return address;
  }

  /** A Conway-shaped body {0: inputs, 1: outputs, 2: fee, 7: auxiliary_data_hash}. */
  private static byte[] bodyDeclaringAuxHash(byte[] address, byte[] auxHash) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(DijkstraTestWire.filled(32, 0xAB))
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(1_000_000)
        .writeUInt(2)
        .writeUInt(170_000)
        .writeUInt(7)
        .writeBytes(auxHash)
        .toByteArray();
  }

  // ---- envelope generator -----------------------------------------------------------------

  /**
   * The slot-1..k item layouts for declared arity {@code n}. Arity 3's third slot is the aux slot
   * (nil / present per the part set) plus the era-invalid bool-in-slot-3 shapes; arity 4..6 carry
   * the four Conway parts with the {@code is_valid} axis (an over-declared definite header keeps
   * the four real parts — that IS the over-declaration axis).
   */
  private static List<List<byte[]>> layouts(Parts p, int n) {
    byte[] auxItem = p.aux() == null ? NULL_ITEM : p.aux();
    return switch (n) {
      case 0 -> List.of(List.of());
      case 1 -> List.of(List.of(p.body()));
      case 2 -> List.of(List.of(p.body(), p.wits()));
      case 3 ->
          List.of(
              List.of(p.body(), p.wits(), auxItem),
              List.of(p.body(), p.wits(), TRUE_ITEM),
              List.of(p.body(), p.wits(), FALSE_ITEM));
      default ->
          List.of(
              List.of(p.body(), p.wits(), TRUE_ITEM, auxItem),
              List.of(p.body(), p.wits(), FALSE_ITEM, auxItem));
    };
  }

  private static byte[] envelope(boolean definite, int arity, List<byte[]> items, boolean trailing) {
    CborWriter w = new CborWriter();
    if (definite) {
      w.writeArrayHeader(arity);
    } else {
      w.beginIndefiniteArray();
    }
    for (byte[] item : items) {
      w.writeEncoded(item);
    }
    if (!definite) {
      w.writeBreak();
    }
    if (trailing) {
      w.writeUInt(0); // one trailing 0x00 byte after the envelope
    }
    return w.toByteArray();
  }

  /**
   * The full corpus: 3 part sets × arity 0..6 × definite/indefinite × slot-3 axis × aux axis ×
   * ±trailing byte. An indefinite "arity n" pads to n actual items (there is no declared header);
   * a definite over-declared header (5, 6) keeps the four real parts. (A definite header 5 with a
   * genuine 5th element is rejected by the same size rule as an over-declared header, so it is
   * covered by the over-declared and trailing axes.)
   */
  private static List<Envelope> corpus() {
    List<Envelope> out = new ArrayList<>();
    for (Parts p : partSets()) {
      for (int n = 0; n <= 6; n++) {
        for (List<byte[]> base : layouts(p, n)) {
          for (boolean definite : new boolean[] {true, false}) {
            List<byte[]> items = new ArrayList<>(base);
            if (!definite) {
              while (items.size() < n) {
                items.add(NULL_ITEM); // realize "n items" — an indefinite array has no header
              }
            }
            for (boolean trailing : new boolean[] {false, true}) {
              String label =
                  p.label()
                      + (definite ? " definite[" + n + "]" : " indefinite(" + n + ")")
                      + " items="
                      + items.size()
                      + (trailing ? " +trailing" : "");
              out.add(new Envelope(label, envelope(definite, n, items, trailing), definite, n, trailing));
            }
          }
        }
      }
    }
    return out;
  }

  private static boolean conwayAccepts(byte[] cbor) {
    try {
      ConwayTx.decodeTransaction(cbor);
      return true;
    } catch (RuntimeException reject) {
      return false;
    }
  }

  private static boolean dijkstraAccepts(byte[] cbor) {
    try {
      DijkstraTx.decodeTransaction(cbor);
      return true;
    } catch (RuntimeException reject) {
      return false;
    }
  }

  // ---- (a)-(d): the lattice over the corpus ------------------------------------------------

  @Test
  void monitorBandNeverFalseRejectsAnEnvelopeTheDijkstraDecoderAccepts() {
    // (a) DijkstraTx-accepted ⇒ StrictTxArityCheck-accepted. The band's whole reason to exist is
    // zero false-rejects of era-valid traffic; a tightening of the band (or a loosening of
    // DijkstraTx onto an axis the band rejects) breaks this implication.
    int accepted = 0;
    for (Envelope e : corpus()) {
      if (dijkstraAccepts(e.cbor())) {
        accepted++;
        assertDoesNotThrow(
            () -> StrictTxArityCheck.inspect(e.cbor()),
            "monitor band false-rejected a Dijkstra-era-valid envelope: " + e.label());
      }
    }
    assertEquals(
        12,
        accepted,
        "DijkstraTx accepts exactly the non-trailing 3-element and 4-element(is_valid true)"
            + " shapes, definite and indefinite — four per part set (WS71: decodeRecordNamed"
            + " accepts an indefinite record); a changed count means its envelope grammar moved");
  }

  @Test
  void conwayExactInspectionNeverFalseRejectsAFourElementDefiniteConwayAccept() {
    // (b) ConwayTx-accepted ∧ definite ∧ declared arity 4 ⇒ inspectStandalone-accepted. The
    // corpus keeps parts domain-valid (strict addresses, paired aux hash) so this isolates the
    // envelope axes — the domain gap itself is pinned in
    // auxiliaryDataWithoutDeclaredHashSplitsLenientDecodeFromStandaloneInspection.
    int accepted = 0;
    for (Envelope e : corpus()) {
      if (e.definite() && e.arity() == 4 && conwayAccepts(e.cbor())) {
        accepted++;
        assertDoesNotThrow(
            () -> StrictWireValidation.inspectStandalone(e.cbor()),
            "Conway-exact inspection false-rejected a Conway-accepted 4-element envelope: "
                + e.label());
      }
    }
    assertEquals(
        6,
        accepted,
        "ConwayTx accepts exactly the definite, non-trailing 4-element is_valid true/false shapes"
            + " — two per part set");
  }

  @Test
  void mempoolReWrapRoundTripsThroughTheDijkstraDecoderForEveryAcceptedSubmission() {
    // (c) For every envelope the Conway decoder (= mempool admission) accepts, the re-wrapped
    // native Dijkstra shape decodes strictly with identical part slices and valid == true. This
    // also pins that the re-wrap turns every accepted envelope (indefinite records, is_valid ==
    // false) into the one era-valid shape, and that asDijkstraShape() stores exactly that shape.
    int accepted = 0;
    for (Envelope e : corpus()) {
      if (!conwayAccepts(e.cbor())) {
        continue;
      }
      accepted++;
      ConwayTx.DecodedTransaction c = ConwayTx.decodeTransaction(e.cbor());
      Mempool.Tx tx = Mempool.Tx.decode(e.cbor());
      byte[] reWrapped =
          tx.standaloneCborDijkstra()
              .orElseThrow(() -> new AssertionError("a decoded tx carries raw bytes: " + e.label()));
      assertEquals(
          (byte) 0x83, reWrapped[0], "the re-wrap is the native 3-element shape: " + e.label());
      assertArrayEquals(
          reWrapped,
          tx.asDijkstraShape()
              .standaloneCbor()
              .orElseThrow(() -> new AssertionError("reshaped tx keeps raw bytes: " + e.label())),
          "asDijkstraShape() stores exactly standaloneCborDijkstra(): " + e.label());
      DijkstraTx.DecodedTransaction d =
          assertDoesNotThrow(
              () -> DijkstraTx.decodeTransaction(reWrapped),
              "the strict decoder rejected the mempool's own re-wrap: " + e.label());
      assertArrayEquals(c.rawBody(), d.rawBody(), "rawBody drifted through the re-wrap: " + e.label());
      assertArrayEquals(
          c.rawWitnessSet(), d.rawWitnessSet(), "rawWitnessSet drifted: " + e.label());
      assertArrayEquals(
          c.rawAuxiliaryData(), d.rawAuxiliaryData(), "rawAuxiliaryData drifted: " + e.label());
      assertTrue(d.valid(), "the re-wrap normalizes is_valid away (always true): " + e.label());
    }
    assertEquals(
        18,
        accepted,
        "ConwayTx accepts, per part set, the non-trailing 3-element (1) and 4-element × is_valid"
            + " true/false (2) shapes, each definite and indefinite: 6 × 3 part sets = 18. Since"
            + " WS71 a definite header must equal the record size, so the over-declared 5/6 and the"
            + " declared-2-plus-extra-item shapes are rejected; a changed count means the grammar"
            + " moved (see the arity-5 pin)");
  }

  @Test
  void bothEraDecodersSliceIdenticalPartsWheneverBothAccept() {
    // (d) On the both-accept intersection the two decoders must be the SAME reader of the same
    // bytes: identical body/witness/aux slices and the same normalized validity.
    int both = 0;
    for (Envelope e : corpus()) {
      if (!conwayAccepts(e.cbor()) || !dijkstraAccepts(e.cbor())) {
        continue;
      }
      both++;
      ConwayTx.DecodedTransaction c = ConwayTx.decodeTransaction(e.cbor());
      DijkstraTx.DecodedTransaction d = DijkstraTx.decodeTransaction(e.cbor());
      assertArrayEquals(c.rawBody(), d.rawBody(), "rawBody slices disagree: " + e.label());
      assertArrayEquals(
          c.rawWitnessSet(), d.rawWitnessSet(), "rawWitnessSet slices disagree: " + e.label());
      assertArrayEquals(
          c.rawAuxiliaryData(), d.rawAuxiliaryData(), "rawAuxiliaryData slices disagree: " + e.label());
      assertEquals(c.valid(), d.valid(), "validity reading disagrees: " + e.label());
    }
    assertEquals(
        12, both, "the both-accept intersection is exactly DijkstraTx's accept set here");
  }

  // ---- (e): the known documented divergences, pinned positively -----------------------------

  @Test
  void overDeclaredArityFiveIsRejectedByEveryReader() {
    // Owner approval 2026-10-01 (C7, WS71): an over-declared 0x85 header over the four real parts
    // fails matchSize 5 /= 4 upstream (cardano-ledger a8202cd7f3 Decoder.hs:1358-1365, via
    // decodeRecordNamed :655-657). ConwayTx read the items positionally and accepted it (V8); it
    // now rejects it like every other reader, while the honest 4-element envelope still decodes.
    Parts real = partSets().get(0);
    List<byte[]> fourParts = List.of(real.body(), real.wits(), TRUE_ITEM, NULL_ITEM);
    byte[] five = envelope(true, 5, fourParts, false);
    byte[] four = envelope(true, 4, fourParts, false);

    assertThrows(CborException.class, () -> ConwayTx.decodeTransaction(five), "matchSize 5 /= 4");
    assertDoesNotThrow(() -> ConwayTx.decodeTransaction(four), "the honest envelope still decodes");

    assertThrows(CborException.class, () -> StrictTxArityCheck.inspect(five), "band [3,4]");
    assertThrows(
        CborException.class, () -> StrictWireValidation.inspectStandalone(five), "Conway-exact 4");
    assertThrows(
        IllegalStateException.class, () -> DijkstraTx.decodeTransaction(five), "n ∈ {3,4}");
  }

  @Test
  void indefiniteEnvelopeIsAcceptedByEveryReaderIdentically() {
    // Owner approval 2026-10-01 (C7, WS71): match upstream. decodeRecordNamed accepts an
    // indefinite record that ends on the break (cardano-ledger a8202cd7f3 Decoder.hs:690-698), in
    // Conway (Alonzo/Tx.hs:537-553) and Dijkstra (Dijkstra/Tx.hs:144-161) alike. Every reader
    // accepts it and reads the same parts as from the definite record.
    Parts real = partSets().get(0);
    List<byte[]> items = List.of(real.body(), real.wits(), TRUE_ITEM, NULL_ITEM);
    byte[] indefinite = envelope(false, 4, items, false);
    byte[] definite = envelope(true, 4, items, false);

    assertDoesNotThrow(() -> StrictTxArityCheck.inspect(indefinite));
    assertDoesNotThrow(() -> StrictWireValidation.inspectStandalone(indefinite));
    ConwayTx.DecodedTransaction reference = ConwayTx.decodeTransaction(definite);
    ConwayTx.DecodedTransaction c = ConwayTx.decodeTransaction(indefinite);
    DijkstraTx.DecodedTransaction d = DijkstraTx.decodeTransaction(indefinite);
    assertArrayEquals(reference.rawBody(), c.rawBody());
    assertArrayEquals(reference.rawWitnessSet(), c.rawWitnessSet());
    assertArrayEquals(reference.rawAuxiliaryData(), c.rawAuxiliaryData());
    assertArrayEquals(reference.rawBody(), d.rawBody());
    assertArrayEquals(reference.rawWitnessSet(), d.rawWitnessSet());
    assertArrayEquals(reference.rawAuxiliaryData(), d.rawAuxiliaryData());
    assertTrue(c.valid());
    assertTrue(d.valid());
  }

  @Test
  void isValidFalseInSlotThreeSplitsTheEraDecodersButNotTheArityChecks() {
    // A definite 4-element envelope with is_valid == false: Conway records valid = false;
    // Dijkstra rejects it outright (transaction_mempool admits only the true shape). Both arity
    // checks accept — the split is a VALUE rule, deliberately owned by the era decoders alone.
    Parts p = partSets().get(1); // synthetic, no aux
    byte[] false4 = envelope(true, 4, List.of(p.body(), p.wits(), FALSE_ITEM, NULL_ITEM), false);

    ConwayTx.DecodedTransaction c = ConwayTx.decodeTransaction(false4);
    assertFalse(c.valid(), "Conway preserves the submitted is_valid == false");
    IllegalStateException rejected =
        assertThrows(IllegalStateException.class, () -> DijkstraTx.decodeTransaction(false4));
    assertTrue(
        rejected.getMessage().contains("is_valid"),
        "the Dijkstra reject names the is_valid rule, was: " + rejected.getMessage());
    assertDoesNotThrow(() -> StrictTxArityCheck.inspect(false4));
    assertDoesNotThrow(() -> StrictWireValidation.inspectStandalone(false4));
  }

  @Test
  void threeElementDijkstraShapeSplitsTheMonitorBandFromTheConwayExactCheck() {
    // The band [3,4] accepts the era-valid 3-element Dijkstra shape; the Conway-exact
    // inspectStandalone rejects it (arity == 4). That asymmetry is the deliberate design: the
    // monitor band is era-generic, the exact check is Conway-only and owner-gated.
    Parts p = partSets().get(1);
    byte[] dijkstra3 = envelope(true, 3, List.of(p.body(), p.wits(), NULL_ITEM), false);

    assertDoesNotThrow(() -> DijkstraTx.decodeTransaction(dijkstra3));
    assertDoesNotThrow(() -> StrictTxArityCheck.inspect(dijkstra3));
    assertDoesNotThrow(() -> ConwayTx.decodeTransaction(dijkstra3));
    assertThrows(CborException.class, () -> StrictWireValidation.inspectStandalone(dijkstra3));
  }

  @Test
  void auxiliaryDataWithoutDeclaredHashSplitsLenientDecodeFromStandaloneInspection() {
    // The domain divergence that forces the corpus pairing rule: carried auxiliary data whose
    // body declares no auxiliary_data_hash is ACCEPTED by the lenient decode (hash binding is a
    // separate validation step there) but REJECTED by inspectStandalone's aux-binding check. It
    // is a strictness split beyond the arity fact — pinned so it cannot silently confound (b).
    byte[] address = enterpriseAddress();
    byte[] bodyNoHash =
        DijkstraTestWire.conwayShapedBody(
            DijkstraTestWire.filled(32, 0xAB), 0, address, 1_000_000, 170_000);
    byte[] aux = new CborWriter().writeMapHeader(1).writeUInt(674).writeText("bean").toByteArray();
    byte[] unpaired = envelope(true, 4, List.of(bodyNoHash, witnessOver(bodyNoHash), TRUE_ITEM, aux), false);

    assertDoesNotThrow(() -> ConwayTx.decodeTransaction(unpaired));
    assertThrows(CborException.class, () -> StrictWireValidation.inspectStandalone(unpaired));
  }
}
