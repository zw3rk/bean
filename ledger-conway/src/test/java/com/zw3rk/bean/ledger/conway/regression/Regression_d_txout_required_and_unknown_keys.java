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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.Arrays;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/**
 * Regression (D-TXOUT): the Babbage+ map-form {@code transaction_output} was decoded as an
 * <b>open</b> map — {@code default -> r.skipValue()}, with the address defaulting to {@code new
 * byte[0]} and the value to {@code ada(0)} — and the {@code [coin, multiasset]} value pair's arity
 * was never checked. So {@code {0: addr, 1: 2000000, 9: h'00'}} decoded, and bean could admit (and
 * forge) a body the network cannot deserialize.
 *
 * <h2>Why this is the ledger's rule, not the CDDL's</h2>
 *
 * The pinned CDDL does close the map, but "the CDDL says so" is exactly the reasoning that produced
 * the {@code [coin, {}]} wedge (see {@code Regression_empty_multiasset_output_value}), so the rule
 * is taken from the decoder. Conway and Dijkstra both reuse {@code BabbageTxOut} ({@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxOut.hs:29} — {@code type TxOut DijkstraEra =
 * BabbageTxOut DijkstraEra}), and {@code decodeTxOut} (cardano-ledger {@code a8202cd7f3}, {@code
 * eras/babbage/impl/src/Cardano/Ledger/Babbage/TxOut.hs:610-665}) is:
 *
 * <pre>{@code
 * ifDecoderVersionAtLeast (natVersion @12)
 *   (decodeSparseKeyed TypeName requiredFields initial decoderByKey)
 *   (decode $ SparseKeyed "TxOut" initial bodyFields requiredFields)
 *   ...
 *   bodyFields n = invalidField n                 -- unknown key => decode failure
 *   decoderByKey txOut = \case 0..3 -> Just ...; _ -> Nothing   -- likewise
 *   requiredFields = [(0, "addr"), (1, "val")]
 * }</pre>
 *
 * Both engines reject an unknown key ({@code invalidField n} → {@code invalidKey};
 * {@code decodeSparseKeyed}'s {@code Nothing -> failMsg "Unknown field key"}) and both fail a
 * missing key 0 or 1 ({@code unusedRequiredKeys} / {@code "Missing required field(s)"}). The key
 * table has been 0..3 since Babbage and no later era widens it.
 *
 * <p>The value pair's arity is upstream's too: {@code decodeValuePair} ({@code
 * eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:306-318}) is {@code decodeRecordNamed "MaryValue"
 * (const 2)} at PV 12 and {@code decode $ RecD MaryValue <! From <! D (decodeMultiAsset …)} below
 * it, and {@code decodeCount (RecD cn) n = decodeRecordNamed "RecD" (const n) …} ({@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Coders.hs}) — so both paths run
 * {@code matchSize} against exactly 2.
 *
 * <h2>The leniency that must survive</h2>
 *
 * {@code decodeRecordNamed} accepts the indefinite-length form, the legacy 2/3-element array TxOut
 * is a different (and still open-ended) shape, and the {@code [coin, {}]} empty-multiasset value is
 * real on-chain data. All three are pinned below as (+) cases.
 */
final class Regression_d_txout_required_and_unknown_keys {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static final byte[] ADDRESS = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);

  /** A {@code transaction_body} {@code {0: [input], 1: [<output>], 2: fee}} around one output. */
  private static byte[] bodyWithOutput(Consumer<CborWriter> output) {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0x01))
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1);
    output.accept(w);
    return w.writeUInt(2).writeUInt(170_000).toByteArray();
  }

  // ─────────────────────────── (−) required keys 0 and 1 ───────────────────────────

  /** {@code requiredFields = [(0,"addr"),(1,"val")]} — a TxOut with no address is a decode failure. */
  @Test
  void aMapTxOutWithNoAddressIsRejected() {
    byte[] body = bodyWithOutput(w -> w.writeMapHeader(1).writeUInt(1).writeUInt(2_000_000));
    assertThrows(RuntimeException.class, () -> ConwayTx.decodeBody(body));
  }

  /** …and one with no value is equally a decode failure, not an implicit {@code ada(0)}. */
  @Test
  void aMapTxOutWithNoValueIsRejected() {
    byte[] body = bodyWithOutput(w -> w.writeMapHeader(1).writeUInt(0).writeBytes(ADDRESS));
    assertThrows(RuntimeException.class, () -> ConwayTx.decodeBody(body));
  }

  /** The empty map — neither required key present. */
  @Test
  void anEmptyMapTxOutIsRejected() {
    byte[] body = bodyWithOutput(w -> w.writeMapHeader(0));
    assertThrows(RuntimeException.class, () -> ConwayTx.decodeBody(body));
  }

  // ─────────────────────────── (−) unknown keys ───────────────────────────

  /** The finding's own vector: {@code {0: addr, 1: 2000000, 9: h'00'}} — key 9 is not in 0..3. */
  @Test
  void aMapTxOutWithAnUnknownKeyIsRejected() {
    byte[] body =
        bodyWithOutput(
            w ->
                w.writeMapHeader(3)
                    .writeUInt(0)
                    .writeBytes(ADDRESS)
                    .writeUInt(1)
                    .writeUInt(2_000_000)
                    .writeUInt(9)
                    .writeBytes(new byte[] {0}));
    assertThrows(RuntimeException.class, () -> ConwayTx.decodeBody(body));
  }

  /** Key 4 is the first key past the table and must not be skipped either. */
  @Test
  void aMapTxOutWithTheFirstKeyPastTheTableIsRejected() {
    byte[] body =
        bodyWithOutput(
            w ->
                w.writeMapHeader(3)
                    .writeUInt(0)
                    .writeBytes(ADDRESS)
                    .writeUInt(1)
                    .writeUInt(2_000_000)
                    .writeUInt(4)
                    .writeUInt(1));
    assertThrows(RuntimeException.class, () -> ConwayTx.decodeBody(body));
  }

  // ─────────────────────────── (−) the value pair's arity ───────────────────────────

  /** {@code decodeRecordNamed "MaryValue" (const 2)} — a three-element value is malformed. */
  @Test
  void aThreeElementValuePairIsRejected() {
    byte[] body =
        bodyWithOutput(
            w ->
                w.writeMapHeader(2)
                    .writeUInt(0)
                    .writeBytes(ADDRESS)
                    .writeUInt(1)
                    .writeArrayHeader(3)
                    .writeUInt(2_000_000)
                    .writeMapHeader(0)
                    .writeUInt(7));
    assertThrows(RuntimeException.class, () -> ConwayTx.decodeBody(body));
  }

  /** A one-element value array is equally a size mismatch. */
  @Test
  void aOneElementValuePairIsRejected() {
    byte[] body =
        bodyWithOutput(
            w ->
                w.writeMapHeader(2)
                    .writeUInt(0)
                    .writeBytes(ADDRESS)
                    .writeUInt(1)
                    .writeArrayHeader(1)
                    .writeUInt(2_000_000));
    assertThrows(RuntimeException.class, () -> ConwayTx.decodeBody(body));
  }

  // ─────────────── (+) every shape the ledger accepts must keep decoding ───────────────

  /** The canonical ada-only map output. */
  @Test
  void theCanonicalMapTxOutStillDecodes() {
    byte[] body =
        bodyWithOutput(
            w ->
                w.writeMapHeader(2)
                    .writeUInt(0)
                    .writeBytes(ADDRESS)
                    .writeUInt(1)
                    .writeUInt(2_000_000));
    Transaction tx = assertDoesNotThrow(() -> ConwayTx.decodeBody(body));
    assertEquals(1, tx.outputs().size());
    assertArrayEquals(ADDRESS, tx.outputs().get(0).address());
    assertEquals(2_000_000, tx.outputs().get(0).value().coin());
  }

  /** Keys 2 and 3 are optional but in the table: a datum-hash output with a script_ref decodes. */
  @Test
  void aMapTxOutCarryingTheOptionalKeysStillDecodes() {
    byte[] plutusV2Script = new CborWriter().writeBytes(filled(8, 0x2a)).toByteArray();
    byte[] scriptRef =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(2) // plutus_v2
            .writeBytes(filled(8, 0x2a))
            .toByteArray();
    byte[] body =
        bodyWithOutput(
            w ->
                w.writeMapHeader(4)
                    .writeUInt(0)
                    .writeBytes(ADDRESS)
                    .writeUInt(1)
                    .writeUInt(2_000_000)
                    .writeUInt(2)
                    .writeArrayHeader(2)
                    .writeUInt(0)
                    .writeBytes(filled(32, 0x0d)) // datum hash
                    .writeUInt(3)
                    .writeCborInCbor(scriptRef));
    Transaction tx = assertDoesNotThrow(() -> ConwayTx.decodeBody(body));
    assertEquals(1, tx.outputs().size());
    assertArrayEquals(filled(32, 0x0d), tx.outputs().get(0).datum().hash());
    assertTrue(plutusV2Script.length > 0);
  }

  /**
   * The {@code [coin, {}]} empty-multiasset value — real on-chain data (PreProd slot 125343500,
   * Preview slot 114551628) that once wedged the follower. The arity check must not touch it.
   */
  @Test
  void theEmptyMultiassetValueStillDecodesAsAda() {
    byte[] body =
        bodyWithOutput(
            w ->
                w.writeMapHeader(2)
                    .writeUInt(0)
                    .writeBytes(ADDRESS)
                    .writeUInt(1)
                    .writeArrayHeader(2)
                    .writeUInt(2_000_000)
                    .writeMapHeader(0));
    Transaction tx = assertDoesNotThrow(() -> ConwayTx.decodeBody(body));
    assertEquals(2_000_000, tx.outputs().get(0).value().coin());
    assertFalse(tx.outputs().get(0).value().hasMultiAsset());
  }

  /**
   * {@code decodeRecordNamed} reads {@code decodeListLenOrIndef} and, on the indefinite form, only
   * requires the break to follow — so an indefinite value pair is accepted upstream and must be
   * accepted here. Rejecting it would be stricter than the node at the decode step.
   */
  @Test
  void anIndefiniteLengthValuePairIsStillAccepted() {
    byte[] indefiniteValue =
        new CborWriter()
            .writeEncoded(new byte[] {(byte) 0x9f}) // indefinite-length array head
            .writeUInt(2_000_000)
            .writeMapHeader(1)
            .writeBytes(filled(28, 0x11))
            .writeMapHeader(1)
            .writeBytes(new byte[] {0x41})
            .writeUInt(5)
            .writeBreak()
            .toByteArray();
    byte[] body =
        bodyWithOutput(
            w ->
                w.writeMapHeader(2)
                    .writeUInt(0)
                    .writeBytes(ADDRESS)
                    .writeUInt(1)
                    .writeEncoded(indefiniteValue));
    Transaction tx = assertDoesNotThrow(() -> ConwayTx.decodeBody(body));
    assertEquals(2_000_000, tx.outputs().get(0).value().coin());
    assertTrue(tx.outputs().get(0).value().hasMultiAsset());
  }

  /** The legacy array TxOut is a different grammar and is untouched by the map-form rules. */
  @Test
  void theLegacyArrayTxOutStillDecodes() {
    byte[] body =
        bodyWithOutput(w -> w.writeArrayHeader(2).writeBytes(ADDRESS).writeUInt(2_000_000));
    Transaction tx = assertDoesNotThrow(() -> ConwayTx.decodeBody(body));
    assertArrayEquals(ADDRESS, tx.outputs().get(0).address());
    assertEquals(2_000_000, tx.outputs().get(0).value().coin());
  }

  /** …including its optional third element, the datum hash. */
  @Test
  void theLegacyArrayTxOutWithADatumHashStillDecodes() {
    byte[] body =
        bodyWithOutput(
            w ->
                w.writeArrayHeader(3)
                    .writeBytes(ADDRESS)
                    .writeUInt(2_000_000)
                    .writeBytes(filled(32, 0x0d)));
    Transaction tx = assertDoesNotThrow(() -> ConwayTx.decodeBody(body));
    assertArrayEquals(filled(32, 0x0d), tx.outputs().get(0).datum().hash());
  }

  /** The collateral return (body key 16) is one TxOut and takes the same grammar. */
  @Test
  void theCollateralReturnTxOutIsHeldToTheSameGrammar() {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0x01))
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(170_000)
            .writeUInt(16)
            .writeMapHeader(3)
            .writeUInt(0)
            .writeBytes(ADDRESS)
            .writeUInt(1)
            .writeUInt(2_000_000)
            .writeUInt(9)
            .writeBytes(new byte[] {0});
    byte[] body = w.toByteArray();
    assertThrows(RuntimeException.class, () -> ConwayTx.decodeBody(body));
  }
}
