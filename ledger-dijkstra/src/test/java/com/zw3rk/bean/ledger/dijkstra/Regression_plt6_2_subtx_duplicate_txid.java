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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * PLT6-2: {@code sub_transactions} admits no two elements with the same transaction id.
 *
 * <p>The transaction id is a hash of the sub-transaction body alone, so two elements can share it
 * while differing in their witness set or auxiliary data — and would then be validated (and
 * double-counted in the aggregate balance) twice. Upstream's {@code OSet} admits no such pair, so
 * neither does this decoder: verbatim-distinct elements with a repeated id are refused.
 */
final class Regression_plt6_2_subtx_duplicate_txid {

  private static final byte[] ADDRESS = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);

  /**
   * (+) two sub-transactions with distinct bodies decode in wire order. Passes before and after the
   * fix.
   */
  @Test
  void twoDistinctSubTransactionsDecodeInWireOrder() {
    byte[] firstBody =
        DijkstraTestWire.subTransactionBody(DijkstraTestWire.filled(32, 0xB2), 0, ADDRESS, 500_000);
    byte[] secondBody =
        DijkstraTestWire.subTransactionBody(DijkstraTestWire.filled(32, 0xC3), 0, ADDRESS, 500_000);
    byte[] oset =
        new CborWriter()
            .writeTag(258)
            .writeArrayHeader(2)
            .writeEncoded(DijkstraTestWire.tx3(firstBody, wits(0xA1, firstBody)))
            .writeEncoded(DijkstraTestWire.tx3(secondBody, wits(0xA2, secondBody)))
            .toByteArray();

    List<SubTransaction> subs = SubTransaction.decodeOrderedSet(oset, LeiosPrototype.NONE);

    assertEquals(2, subs.size(), "two distinct sub-transactions decode in wire order");
  }

  /**
   * (-) the same body twice with different witness sets is refused: the ids collide even though the
   * elements differ. Before the fix only verbatim duplicates were rejected, so this decoded; after
   * the fix it throws.
   */
  @Test
  void sameBodyWithDifferentWitnessSetsIsARepeatedTxId() {
    byte[] body =
        DijkstraTestWire.subTransactionBody(DijkstraTestWire.filled(32, 0xB2), 0, ADDRESS, 500_000);
    byte[] oset =
        new CborWriter()
            .writeTag(258)
            .writeArrayHeader(2)
            .writeEncoded(DijkstraTestWire.tx3(body, wits(0xA1, body)))
            .writeEncoded(DijkstraTestWire.tx3(body, wits(0xA2, body)))
            .toByteArray();

    CborException refused =
        assertThrows(
            CborException.class,
            () -> SubTransaction.decodeOrderedSet(oset, LeiosPrototype.NONE),
            "verbatim-distinct elements sharing one txId are refused");
    assertTrue(
        refused.getMessage().contains("duplicate sub_transaction txId"), refused.getMessage());
  }

  /**
   * A witness set carrying one vkey witness. Any signed bytes do: decode does not verify the
   * signature. Distinct vkeys give distinct witness bytes for the same body.
   */
  private static byte[] wits(int vkeyFill, byte[] body) {
    return DijkstraTestWire.vkeyWitnessSet(
        DijkstraTestWire.filled(32, vkeyFill), DijkstraTestWire.filled(32, 0x1D));
  }
}
