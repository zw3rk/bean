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

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * From {@code prototype-2026w36} there are TWO four-element transaction arrays on the wire and
 * their {@code bool} is in a different position, so reading one with the other's decoder would put
 * a transaction's auxiliary data where its validity belongs:
 *
 * <pre>
 *   mempool_transaction  = [transaction_body, transaction_witness_set, true, auxiliary_data/nil]
 *   block_transaction    = [transaction_body, transaction_witness_set, auxiliary_data/nil, bool]
 * </pre>
 *
 * (cardano-ledger {@code 1587f21a7d1306dc590c2749a5c66232ef66aad0}, {@code
 * eras/dijkstra/impl/cddl/data/dijkstra.cddl:5-24}. The mempool form is the deprecated
 * backwards-compatible arm and is unchanged from w35; only the block form is new.)
 *
 * <p>The two shapes reach different decoders — {@link DijkstraTx#decodeTransaction} for a
 * standalone/mempool transaction, {@link ConwayBlockBody#decodeNonSegregated} for a block body —
 * and this pins that handing either shape to the other's decoder is a LOUD refusal rather than a
 * transaction whose auxiliary data is read as its validity.
 */
final class Regression_w36_mempool_and_block_four_element_shapes_differ {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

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
    return new CborWriter().writeMapHeader(0).toByteArray();
  }

  /** {@code mempool_transaction}'s deprecated arm: the flag is element 3, auxiliary data element 4. */
  private static byte[] mempoolTransaction() {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(txBody())
        .writeEncoded(witnessSet())
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  /** {@code block_transaction}: auxiliary data is element 3, the flag element 4. */
  private static byte[] blockTransaction(boolean isValid) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(txBody())
        .writeEncoded(witnessSet())
        .writeNull()
        .writeBool(isValid)
        .toByteArray();
  }

  @Test
  void theMempoolFormStillDecodesUnderBothGenerations() {
    for (LeiosPrototype prototype : LeiosPrototype.values()) {
      DijkstraTx.DecodedTransaction decoded =
          DijkstraTx.decodeTransaction(mempoolTransaction(), prototype);
      assertTrue(decoded.valid(), "the mempool arm admits only is_valid == true");
    }
  }

  @Test
  void aBlockTransactionIsRefusedByTheStandaloneDecoder() {
    for (LeiosPrototype prototype : LeiosPrototype.values()) {
      // Element 3 is CBOR null, not a bool: reading it as the mempool flag must throw, not coerce.
      assertThrows(
          RuntimeException.class,
          () -> DijkstraTx.decodeTransaction(blockTransaction(false), prototype),
          "a block_transaction must never be read as a mempool_transaction");
    }
  }

  @Test
  void aMempoolTransactionIsRefusedByTheBlockBodyDecoder() {
    byte[] w36Body =
        new CborWriter()
            .writeArrayHeader(3)
            .writeArrayHeader(1)
            .writeEncoded(mempoolTransaction())
            .writeNull()
            .writeNull()
            .toByteArray();
    // The arity matches (4), so the refusal comes from the trailing element not being a bool.
    assertThrows(
        RuntimeException.class,
        () -> ConwayBlockBody.decodeNonSegregated(w36Body),
        "a mempool_transaction's auxiliary_data must never be read as is_valid");
  }

  @Test
  void aBlockTransactionDecodesInTheBlockBody() {
    byte[] w36Body =
        new CborWriter()
            .writeArrayHeader(3)
            .writeArrayHeader(1)
            .writeEncoded(blockTransaction(false))
            .writeNull()
            .writeNull()
            .toByteArray();
    ConwayBlockBody body = ConwayBlockBody.decodeNonSegregated(w36Body);
    assertTrue(!body.transactions().get(0).valid());
  }
}
