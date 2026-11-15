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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MempoolTxs;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression: serving a transaction over N2N {@code TxSubmission2} must re-emit the <em>exact</em>
 * standalone CBOR that was submitted, byte-for-byte — for <em>any</em> era.
 *
 * <p>{@code Mempool.Tx.standaloneCbor()} used to <em>re-assemble</em> the standalone tx as a
 * hardcoded 4-element array {@code [body, witness_set, is_valid, auxiliary_data/null]} — the
 * <b>Conway</b> shape. But a <b>Dijkstra</b> standalone tx is the 3-element {@code [body,
 * witness_set, auxiliary_data/null]} (the top-level {@code is_valid} bool moved to the block-level
 * {@code invalid_transactions}). bean's <em>decoder</em> ({@code ConwayTx.decodeTransaction}) was
 * already fixed to accept both arities, but the re-encoder still wrote 4 elements. So a 3-element
 * Dijkstra tx accepted over N2C and then served over N2N came out as a 4-element, Conway-shaped,
 * era-malformed body: the relay acked the txid (= Blake2b256(rawBody), unchanged) but producers
 * rejected the 4-element body at forge time, so the tx was never included on the magic-164
 * (Dijkstra/Leios) testnet. (A real cardano-node serving the correct 3-element tx lands it in ~80s
 * on the same relay.)
 *
 * <p>The fix preserves the original standalone bytes verbatim: {@code standaloneCbor()} returns
 * exactly what was submitted/decoded, which auto-produces the correct shape for any era. This test
 * pins the byte-identity for both a real Dijkstra 3-element tx (top byte {@code 0x83}) and a
 * synthetic Conway 4-element tx (top byte {@code 0x84}).
 */
final class Regression_dijkstra_tx_diffusion_reencode_arity {

  /**
   * A real 3-element Dijkstra standalone tx built by cardano-cli 11.0.0.0 (leios-prototype,
   * magic-164), top byte {@code 0x83} (the same vector as {@code
   * ConwayTxTest.decodesDijkstraThreeElementTransaction}).
   */
  private static final byte[] DIJKSTRA_TX =
      HexFormat.of()
          .parseHex(
              "83a300d901028182582001c5d93d0d819cc846211e0503e562014ae8458be55c07a78145e7da6d416a8d00018282581d60835d206be661f51cb7c108b054b7a5b7726c97ef65e7672eb5f0f46c1a3b9aca0082581d601faeec190a498f3f9fe91511c9e76b12c07d7d4f25184d53630439791b00000002186978e0021a0007a120a100d90102818258200d709d9e78c2b40d6be3c21247098e1bb99dbb5238b70981b8aaaa9a0edc33105840fb57b9a852d00b9d94908873d11e13fde98441784698fadf9004ddc5cd6f9bcf7fd99e0aa2302152639e591d2ed5855ea7ba9244efea940c058dcd720189d10ef6");

  @Test
  void servesDijkstraThreeElementTxByteIdentical() {
    Mempool.Tx tx = Mempool.Tx.decode(DIJKSTRA_TX);

    // It really is a 3-element (0x83) standalone tx.
    assertEquals((byte) 0x83, DIJKSTRA_TX[0], "the input is a 3-element Dijkstra tx (0x83)");

    byte[] served =
        tx.standaloneCbor().orElseThrow(() -> new AssertionError("must carry raw bytes"));

    // The served bytes must be the ORIGINAL submitted bytes, not a 4-element Conway re-encode.
    assertEquals(
        (byte) 0x83,
        served[0],
        "served array header must stay 0x83 (3-element), not become 0x84 (4-element re-encode)");
    assertArrayEquals(
        DIJKSTRA_TX, served, "the standalone CBOR served over N2N is byte-identical to the input");
  }

  @Test
  void servesConwayFourElementTxByteIdentical() {
    // A synthetic Conway 4-element [body, witness_set, is_valid, auxiliary_data/null] (0x84).
    byte[] rawBody =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0) // inputs
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0xAB))
            .writeUInt(0)
            .writeUInt(1) // outputs
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10))
            .writeUInt(1)
            .writeUInt(1_000_000)
            .writeUInt(2) // fee
            .writeUInt(170_000)
            .toByteArray();
    byte[] rawWits = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] conwayTx =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(rawBody)
            .writeEncoded(rawWits)
            .writeBool(true)
            .writeNull()
            .toByteArray();

    Mempool.Tx tx = Mempool.Tx.decode(conwayTx);
    byte[] served =
        tx.standaloneCbor().orElseThrow(() -> new AssertionError("must carry raw bytes"));

    assertEquals((byte) 0x84, served[0], "a Conway tx stays a 4-element array (0x84)");
    assertArrayEquals(conwayTx, served, "the Conway standalone CBOR is preserved byte-identical");
  }

  @Test
  void validationOnlyTxServesNothing() {
    // A Tx without standalone bytes cannot be served over N2N. HC29: the raw body is mandatory, so
    // only the standalone CBOR is absent here, and this value is never offered to admission.
    Transaction t =
        new Transaction(
            new byte[32], List.of(new Transaction.Input(filled(32, 0x0A), 0)), List.of(), 0);
    Mempool.Tx real = MempoolTxs.of(t);
    Mempool.Tx tx =
        new Mempool.Tx(
            real.transaction(),
            real.witnessSet(),
            real.rawBody(),
            real.rawWitnessSet(),
            real.rawAuxiliaryData(),
            null,
            true,
            100);
    assertTrue(tx.standaloneCbor().isEmpty(), "validation-only tx carries no raw standalone CBOR");
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
