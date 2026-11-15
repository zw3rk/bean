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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.testkit.DijkstraSubTxWire;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * HC1 (Dijkstra-only keys): a supplied but empty key 23 (sub-transactions), 24 (required top-level
 * guards), 25 (direct deposits), 26 (account balance intervals) or 27 (starting account balance
 * intervals) fails the body decode.
 *
 * <p>Every Leios pin refuses it at decode ({@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/
 * TxBody.hs}: {@code decodeNonEmptySetLikeEnforceNoDuplicatesAnn} for 23, {@code failOnNull …
 * "non-empty"} for 24 to 27 at {@code d93c6546} and {@code 505fa722}; at {@code 9df9f98c} key 24 is
 * {@code decodeNonEmptyMapNoDuplicatesAnn}). bean kept the raw item and accepted an empty one at
 * decode ({@code DijkstraTx.decodeBody}); only a rule that later typed the field refused it.
 *
 * <p>(-) cases fail before the fix and pass after; (+) cases hold on both.
 */
final class Regression_hc1b_dijkstra_only_keys_non_empty {

  private static final HexFormat HEX = HexFormat.of();

  private static final byte[] ADDRESS = DijkstraSubTxWire.enterpriseAddress();

  private static final List<String> EMPTY = List.of("a0", "bfff", "80", "9fff", "d9010280");

  private static byte[] body(boolean sub, int key, byte[] value) {
    Map<Integer, byte[]> fields = new HashMap<>();
    fields.put(0, DijkstraSubTxWire.inputSet(DijkstraSubTxWire.filled(32, 0x01), 0));
    fields.put(1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(ADDRESS, 2_000_000)));
    if (!sub) {
      fields.put(2, new CborWriter().writeUInt(200_000).toByteArray());
    }
    fields.put(key, value);
    return DijkstraSubTxWire.body(fields);
  }

  /** (-) Each Dijkstra-only key, empty in every spelling, fails at the top level (W42). */
  @Test
  void anEmptyDijkstraOnlyKeyIsRefusedAtTheTopLevel() {
    for (int key : new int[] {23, 24, 25, 26, 27}) {
      for (String empty : EMPTY) {
        byte[] b = body(false, key, HEX.parseHex(empty));
        IllegalStateException refused =
            assertThrows(
                IllegalStateException.class,
                () -> DijkstraTx.decodeBody(b, LeiosPrototype.W42),
                "key " + key + " = " + empty);
        assertTrue(
            refused.getMessage().contains("must be non-empty when supplied"),
            "key " + key + ": " + refused.getMessage());
      }
    }
  }

  /** (-) The keys a sub-transaction may carry (24, 25, 26) are held to it there as well. */
  @Test
  void anEmptyDijkstraOnlyKeyIsRefusedAtTheSubLevel() {
    for (int key : new int[] {24, 25, 26}) {
      byte[] b = body(true, key, HEX.parseHex("a0"));
      assertThrows(
          IllegalStateException.class,
          () -> DijkstraTx.decodeBody(b, true, LeiosPrototype.W42),
          "sub-level key " + key);
    }
  }

  /** (+) A non-empty direct-deposits map and a non-empty sub-transaction set still decode. */
  @Test
  void nonEmptyValuesStillDecode() {
    byte[] deposits =
        new CborWriter()
            .writeMapHeader(1)
            .writeBytes(DijkstraSubTxWire.rewardAddress(0x07))
            .writeUInt(1)
            .toByteArray();
    assertDoesNotThrow(() -> DijkstraTx.decodeBody(body(false, 25, deposits), LeiosPrototype.W42));
    byte[] sub =
        DijkstraSubTxWire.subTransactionSet(
            List.of(
                DijkstraSubTxWire.subTransaction(
                    DijkstraSubTxWire.subTransactionBody(
                        DijkstraSubTxWire.filled(32, 0x02), 0, ADDRESS, 1_000_000))));
    assertDoesNotThrow(() -> DijkstraTx.decodeBody(body(false, 23, sub), LeiosPrototype.W42));
  }
}
