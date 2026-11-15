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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Task #184 (LF-5): {@link ConwayBlockBody#decodeNonSegregated} pairs the transactions of a
 * Dijkstra <b>non-segregated</b> {@code block_body} (CIP-176) — {@code [invalid_transactions/nil,
 * [*transaction], leios_certificate/nil, peras_certificate/nil]} where each {@code transaction =
 * [transaction_body, transaction_witness_set, auxiliary_data/nil]}. This is the tx-decode
 * counterpart to the non-segregated body-hash; without it, folding a post-fork Leios-testnet block
 * into the UTxO / mempool sinks would throw (the segregated {@code subList(0, 4)} has no segments
 * here).
 */
final class ConwayBlockBodyNonSegregatedTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A minimal, decodable Conway transaction body (one input, one output, a fee). */
  private static byte[] txBody() {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(filled(32, 0x01))
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00))
        .writeUInt(1)
        .writeUInt(1_000_000)
        .writeUInt(2)
        .writeUInt(170_000)
        .toByteArray();
  }

  private static byte[] witnessSet() {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(filled(32, 0x11))
        .writeBytes(filled(64, 0x22))
        .toByteArray();
  }

  /** One combined transaction: [transaction_body, transaction_witness_set, aux/nil]. */
  private static CborWriter writeTransaction(CborWriter w, byte[] body, byte[] wits) {
    return w.writeArrayHeader(3).writeEncoded(body).writeEncoded(wits).writeNull();
  }

  @Test
  void emptyNonSegregatedBodyDecodesToNoTransactions() {
    // The real magic-164 fork-boundary block 17247: [nil, [], nil, nil].
    byte[] body =
        new CborWriter()
            .writeArrayHeader(4)
            .writeNull() // invalid_transactions
            .writeArrayHeader(0) // transactions
            .writeNull() // leios_certificate
            .writeNull() // peras_certificate
            .toByteArray();

    ConwayBlockBody bb = ConwayBlockBody.decodeNonSegregated(body);
    assertEquals(
        0, bb.transactions().size(), "an empty non-segregated body carries no transactions");
  }

  @Test
  void pairsCombinedTransactionBodyAndWitness() {
    byte[] body = txBody();
    byte[] wits = witnessSet();
    CborWriter w = new CborWriter().writeArrayHeader(4).writeNull(); // invalid_transactions = nil
    w.writeArrayHeader(1); // one transaction
    writeTransaction(w, body, wits);
    w.writeNull().writeNull(); // leios_certificate, peras_certificate

    ConwayBlockBody bb = ConwayBlockBody.decodeNonSegregated(w.toByteArray());
    assertEquals(1, bb.transactions().size());

    ConwayBlockBody.BlockTransaction bt = bb.transactions().get(0);
    assertTrue(bt.valid(), "not in invalid_transactions ⇒ valid");
    assertNull(bt.auxBytes(), "nil aux slot ⇒ no auxiliary data");
    assertEquals(170_000, bt.tx().fee(), "fee decoded from the combined body");
    assertEquals(1, bt.witnessSet().vkeyWitnesses().size(), "witness paired from the same triple");
  }

  @Test
  void invalidTransactionIndexMarksTheTransactionInvalid() {
    byte[] body = txBody();
    byte[] wits = witnessSet();
    // invalid_transactions = [0] ⇒ the single tx is a phase-2 failure (collateral, not inputs).
    CborWriter w = new CborWriter().writeArrayHeader(4).writeArrayHeader(1).writeUInt(0);
    w.writeArrayHeader(1);
    writeTransaction(w, body, wits);
    w.writeNull().writeNull();

    ConwayBlockBody bb = ConwayBlockBody.decodeNonSegregated(w.toByteArray());
    assertEquals(1, bb.transactions().size());
    assertFalse(bb.transactions().get(0).valid(), "index 0 in invalid_transactions ⇒ not valid");
  }

  @Test
  void rejectsHugeDeclaredTransactionCountBeforePreallocation() {
    byte[] tinyHugeBody =
        new CborWriter()
            .writeArrayHeader(4)
            .writeNull()
            .writeArrayHeader(0x1_0000_0003L)
            .writeNull()
            .writeNull()
            .toByteArray();

    IllegalStateException ex =
        assertThrows(
            IllegalStateException.class, () -> ConwayBlockBody.decodeNonSegregated(tinyHugeBody));
    assertTrue(ex.getMessage().contains("transaction count"), ex.getMessage());
  }

  @Test
  void rejectsDefiniteTransactionCountAboveTheDecodedItemBudget() {
    byte[] body = minimalTransactions(13_889, false);
    IllegalStateException ex =
        assertThrows(IllegalStateException.class, () -> ConwayBlockBody.decodeNonSegregated(body));
    assertTrue(ex.getMessage().contains("transaction count"), ex.getMessage());
  }

  @Test
  void rejectsIndefiniteTransactionCountAboveTheDecodedItemBudget() {
    byte[] body = minimalTransactions(13_889, true);
    IllegalStateException ex =
        assertThrows(IllegalStateException.class, () -> ConwayBlockBody.decodeNonSegregated(body));
    assertTrue(ex.getMessage().contains("transaction count"), ex.getMessage());
  }

  @Test
  void acceptsTheExactDecodedTransactionItemBudget() {
    ConwayBlockBody decoded =
        ConwayBlockBody.decodeNonSegregated(minimalTransactions(13_888, true));
    assertEquals(13_888, decoded.transactions().size());
  }

  private static byte[] minimalTransactions(int count, boolean indefinite) {
    CborWriter w = new CborWriter().writeArrayHeader(4).writeNull();
    if (indefinite) {
      w.beginIndefiniteArray();
    } else {
      w.writeArrayHeader(count);
    }
    byte[] emptyMap = new CborWriter().writeMapHeader(0).toByteArray();
    // {0: [], 1: [], 2: 0}: the smallest transaction_body the decoder reads (inputs, outputs and
    // fee are required). An empty map is not a transaction body.
    byte[] minimalBody =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(0)
            .writeUInt(1)
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    for (int i = 0; i < count; i++) {
      // The smallest LEGAL w35 transaction: [transaction_body, transaction_witness_set, nil].
      // (This fixture used to emit a 2-element array, which the CDDL has never permitted; the
      // decoder now asserts the arity, so the budget is exercised with a well-formed shape. It
      // also used an empty map as the body, which no transaction decoder reads.)
      w.writeArrayHeader(3).writeEncoded(minimalBody).writeEncoded(emptyMap).writeNull();
    }
    if (indefinite) {
      w.writeBreak();
    }
    return w.writeNull().writeNull().toByteArray();
  }
}
