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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborException;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * The behavioural spec (positive + negative) for the {@link StrictTxArityCheck} monitor — the
 * standalone-transaction envelope arity grammar (review workstream B5 / CBOR-05). The keystone
 * negative is the <b>declared-longer</b> envelope: an array header of {@code 0x85} ("array of 5")
 * carrying only the four real parts. bean's lenient {@link ConwayTx#decodeTransaction} reads the
 * elements positionally and <b>accepts</b> it (the declared count only gates {@code is_valid}); the
 * strict check <b>fires</b> — the "accept-what-the-node-rejects" divergence the reject-differential
 * harness measures against settled history. The positive vectors pin that the check accepts both
 * era envelope shapes (Conway 4-element, Dijkstra 3-element) so it can never false-reject a real
 * transaction.
 *
 * <p>Node reference: the envelope is {@code toCBORForMempoolSubmission} (Alonzo {@code Tx.hs}), a
 * fixed {@code RecD AlonzoTx} record decoded by {@code decodeRecordNamed "RecD" (const 4)} → {@code
 * matchSize} (cardano-ledger-binary {@code Decoding/Coders.hs} + {@code Decoding/Decoder.hs}),
 * which rejects any definite arity ≠ the field count; {@code decodeFullAnnotator} additionally
 * rejects trailing bytes.
 */
final class StrictTxArityCheckTest {

  private static byte[] hex(String h) {
    return HexFormat.of().parseHex(h.replace(" ", ""));
  }

  // A plain-payment transaction_body the lenient decodeBody accepts (keys 0,1,2 —
  // inputs/outputs/fee).
  private static final String BODY =
      "a3"
          + "00 81 82 5820 0000000000000000000000000000000000000000000000000000000000000000 00"
          + "01 81 82 4100 1a000dbba0"
          + "02 1a000186a0";

  private static final String WITS =
      "a0"; //  empty witness set (writeMapHeader(0)) — decodeWitnessSet-valid
  private static final String IS_VALID = "f5"; //  bool true
  private static final String NULL_AUX = "f6"; //  auxiliary_data == null

  // ────────────────────────── positive: both era envelope shapes accept ──────────────────────────

  @Test
  void acceptsAValidConwayEnvelope() {
    // 0x84 = [body, wits, is_valid, aux/null] — the Conway toCBORForMempoolSubmission shape.
    byte[] env = hex("84" + BODY + WITS + IS_VALID + NULL_AUX);
    assertDoesNotThrow(() -> ConwayTx.decodeTransaction(env), "the lenient decoder accepts it");
    assertDoesNotThrow(
        () -> StrictTxArityCheck.inspect(env), "the strict check accepts a real envelope");
  }

  @Test
  void acceptsAValidDijkstraShapeEnvelope() {
    // 0x83 = [body, wits, aux/null] — the is_valid-less 3-element Dijkstra envelope. The band [3,4]
    // must accept it too, so the era-generic check never false-rejects a Dijkstra transaction.
    byte[] env = hex("83" + BODY + WITS + NULL_AUX);
    assertDoesNotThrow(() -> ConwayTx.decodeTransaction(env));
    assertDoesNotThrow(() -> StrictTxArityCheck.inspect(env));
  }

  // ────────────────────────── proof (a): fires where the lenient decoder accepts ─────────────────

  @Test
  void firesOnADeclaredLongerArrayTheLenientDecoderAccepts() {
    // 0x85 ("array of 5") wrapping only the four real parts. The node reads exactly five list items
    // and errors (DecoderErrorSizeMismatch / EOF on the 5th); bean's lenient decodeTransaction is
    // count-blind — it consumes the four parts positionally and, seeing no trailing bytes, ACCEPTS.
    byte[] env = hex("85" + BODY + WITS + IS_VALID + NULL_AUX);

    assertDoesNotThrow(
        () -> ConwayTx.decodeTransaction(env),
        "the lenient decoder accepts the over-declared envelope (the gap under monitor)");

    // The strict monitor fires — a would-be reject, recorded (never enforced) by the harness.
    assertThrows(
        CborException.class,
        () -> StrictTxArityCheck.inspect(env),
        "n=5 is out of the [3,4] envelope arity band");
  }

  // ────────────────────────── negative: the rest of the arity grammar ──────────────────────────

  @Test
  void rejectsTooFewElements() {
    // 0x82 = [body, wits] — below the band; no auxiliary slot at all.
    byte[] env = hex("82" + BODY + WITS);
    assertThrows(CborException.class, () -> StrictTxArityCheck.inspect(env));
  }

  @Test
  void acceptsAnIndefiniteEnvelopeAndStoresItCanonical() {
    // 0x9f … 0xff — indefinite array. The node's decodeRecordNamedT accepts an indefinite record
    // that ends on the break (cardano-ledger a8202cd7f3 Decoder.hs:690-698) and re-encodes it as
    // the definite Rec (Alonzo/Tx.hs:496-503). Owner approval 2026-10-01 (C7, WS71): match
    // upstream — the check and the decoder accept it, and its canonical form is the 0x84 record.
    byte[] env = hex("9f" + BODY + WITS + IS_VALID + NULL_AUX + "ff");
    assertDoesNotThrow(() -> StrictTxArityCheck.inspect(env));
    assertDoesNotThrow(() -> ConwayTx.decodeTransaction(env));
    assertArrayEquals(
        hex("84" + BODY + WITS + IS_VALID + NULL_AUX),
        Mempool.Tx.decode(env).standaloneCborConway().orElseThrow(),
        "the canonical Conway envelope of the indefinite submission is the definite record");
  }

  @Test
  void rejectsTrailingBytesAfterTheEnvelope() {
    // A valid 4-element envelope with one extra byte (0x00) appended. requireFullyConsumed catches
    // it; bean's lenient decodeTransaction rejects trailing bytes too (its F2 guard), so both
    // agree.
    byte[] env = hex("84" + BODY + WITS + IS_VALID + NULL_AUX + "00");
    assertThrows(CborException.class, () -> StrictTxArityCheck.inspect(env));
  }

  @Test
  void rejectsADeclaredButIncompleteArray() {
    // 0x84 header (declares 4) with only three items present (body, wits, is_valid — no aux slot).
    // Skipping the declared fourth element runs into end-of-input.
    byte[] env = hex("84" + BODY + WITS + IS_VALID);
    assertThrows(CborException.class, () -> StrictTxArityCheck.inspect(env));
  }
}
