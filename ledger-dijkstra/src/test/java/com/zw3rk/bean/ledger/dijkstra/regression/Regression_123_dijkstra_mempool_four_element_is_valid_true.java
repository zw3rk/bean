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
package com.zw3rk.bean.ledger.dijkstra.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Regression (bean #123): {@code DijkstraTx.decodeTransaction} was over-strict — it rejected the
 * 4-element transaction form outright ("must be a 3-element … got 4 elements"), even when the
 * fourth-from-front {@code is_valid} bool was {@code true}.
 *
 * <p>But the Dijkstra CDDL (cardano-ledger dijkstra @ {@code
 * 9edd1c664054803348e5f9edfa13529e4e844284}, {@code eras/dijkstra/impl/cddl/data/dijkstra.cddl})
 * defines the incoming mempool shape as
 *
 * <pre>{@code
 * transaction_mempool = transaction
 *                     / [transaction_body, transaction_witness_set, true, auxiliary_data / nil]
 * }</pre>
 *
 * so the 4-element form with {@code is_valid == true} is <b>explicitly accepted</b> as an incoming
 * mempool transaction ({@code is_valid} is deprecated but backwards-compatible; it is stripped only
 * at block inclusion). Rejecting it made bean drop valid incoming 4-element(is_valid=true) peer /
 * N2C transactions.
 *
 * <p>The fix accepts <b>both</b> arities and normalizes {@code is_valid} away (it defaults {@code
 * true} internally): the 3-element {@code transaction} and the 4-element {@code is_valid == true}
 * mempool form both decode to the same body/txid; only the 4-element {@code is_valid == false}
 * shape — which is <em>not</em> in {@code transaction_mempool} — is rejected, along with any arity
 * outside {3, 4}.
 */
final class Regression_123_dijkstra_mempool_four_element_is_valid_true {

  /** A Conway-shaped tx_body {0: inputs, 1: outputs, 2: fee} (keys 0-22 unchanged in Dijkstra). */
  private static byte[] body() {
    return new CborWriter()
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
        .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00))
        .writeUInt(1)
        .writeUInt(1_000_000)
        .writeUInt(2) // fee
        .writeUInt(170_000)
        .toByteArray();
  }

  private static byte[] emptyWits() {
    return new CborWriter().writeMapHeader(0).toByteArray();
  }

  /**
   * The native 3-element {@code transaction = [body, witness_set, auxiliary_data / nil]} (0x83).
   */
  private static byte[] threeElement(byte[] body, byte[] wits) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(body)
        .writeEncoded(wits)
        .writeNull()
        .toByteArray();
  }

  /** The 4-element mempool form {@code [body, witness_set, is_valid, auxiliary_data / nil]}. */
  private static byte[] fourElement(byte[] body, byte[] wits, boolean isValid) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(wits)
        .writeBool(isValid)
        .writeNull()
        .toByteArray();
  }

  @Test
  void acceptsFourElementMempoolFormWithIsValidTrue() {
    // The core bug: a 4-element [body, wits, true, aux] mempool tx must decode (it is
    // `transaction_mempool`), producing the SAME body/txid as the native 3-element form.
    byte[] body = body();
    byte[] wits = emptyWits();

    DijkstraTx.DecodedTransaction three = DijkstraTx.decodeTransaction(threeElement(body, wits));
    DijkstraTx.DecodedTransaction four =
        DijkstraTx.decodeTransaction(fourElement(body, wits, true));

    // is_valid is normalized away — both forms are valid, both carry the identical body.
    assertTrue(four.valid(), "a 4-element is_valid=true tx normalizes to valid=true");
    assertArrayEquals(
        body, four.rawBody(), "the body is preserved verbatim from the 4-element form");
    assertArrayEquals(
        Blake2b.hash256(body), four.body().txId(), "txid = Blake2b-256 of the exact body bytes");
    // The 4-element(is_valid=true) form and the 3-element form are the SAME transaction.
    assertArrayEquals(three.rawBody(), four.rawBody(), "3-element and 4-element bodies match");
    assertArrayEquals(
        three.body().txId(), four.body().txId(), "3-element and 4-element txids match");
    assertArrayEquals(three.rawWitnessSet(), four.rawWitnessSet(), "witness sets match");
  }

  @Test
  void stillAcceptsNativeThreeElementForm() {
    // The native standalone `transaction` (3-element) keeps decoding unchanged.
    byte[] body = body();
    DijkstraTx.DecodedTransaction d = DijkstraTx.decodeTransaction(threeElement(body, emptyWits()));
    assertTrue(d.valid());
    assertArrayEquals(Blake2b.hash256(body), d.body().txId());
  }

  @Test
  void rejectsFourElementFormWithIsValidFalse() {
    // The 4-element `is_valid == false` shape is NOT in transaction_mempool (an invalid tx is
    // carried only at block level, never admitted to the mempool). Reject it.
    byte[] tx = fourElement(body(), emptyWits(), false);
    assertThrows(IllegalStateException.class, () -> DijkstraTx.decodeTransaction(tx));
  }

  @Test
  void rejectsArityOutsideThreeOrFour() {
    // A 2- or 5-element array is neither `transaction` nor the mempool form — reject it.
    byte[] body = body();
    byte[] wits = emptyWits();
    byte[] two =
        new CborWriter().writeArrayHeader(2).writeEncoded(body).writeEncoded(wits).toByteArray();
    byte[] five =
        new CborWriter()
            .writeArrayHeader(5)
            .writeEncoded(body)
            .writeEncoded(wits)
            .writeBool(true)
            .writeNull()
            .writeNull()
            .toByteArray();
    assertThrows(IllegalStateException.class, () -> DijkstraTx.decodeTransaction(two));
    assertThrows(IllegalStateException.class, () -> DijkstraTx.decodeTransaction(five));
  }

  @Test
  void assertsExpectedTxidForKnownBody() {
    // Pin the txid so a body re-encode can never silently change the identity across the arities.
    byte[] body = body();
    String expected = java.util.HexFormat.of().formatHex(Blake2b.hash256(body));
    assertEquals(
        expected,
        java.util.HexFormat.of()
            .formatHex(
                DijkstraTx.decodeTransaction(fourElement(body, emptyWits(), true)).body().txId()));
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
