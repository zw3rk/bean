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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * A Dijkstra {@code transaction_body} with {@code total_collateral} (key 17) or {@code
 * current_treasury_value} (key 21) of 2^63 or more decodes, and the Conway projection keeps the raw
 * bits and the presence flag. cardano-ledger at the Leios pin {@code d93c6546},
 * eras/dijkstra/impl/.../Dijkstra/TxBody.hs:406-408 (key 17) and :430 (key 21): both are plain
 * {@code Coin}s decoded through {@code Word64}; the ledger reads key 17 only with redeemers
 * (Dijkstra/Rules/Utxo.hs:270-278) and key 21 only on the Phase2Valid arm (Dijkstra/Rules/Ledger.hs
 * :419-422). Mirrors the key shapes of {@code dijkstra:transaction_body/valid/00009-...} (17) and
 * {@code dijkstra:transaction/valid/00034-...} (21).
 */
final class Regression_cbd_uint64_total_collateral_and_treasury_value_keep {

  private static final long TWO_POW_63 = Long.MIN_VALUE;
  private static final long UINT64_MAX = -1L;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] body(int key, long value) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(filled(32, 0x11))
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(com.zw3rk.bean.testkit.TestAddresses.uniform(0x61))
        .writeUInt(1)
        .writeUInt(800_000)
        .writeUInt(2)
        .writeUInt(200_000)
        .writeUInt(key)
        .writeUInt(value)
        .toByteArray();
  }

  private static DijkstraTx.DecodedTransaction wire(byte[] body, boolean valid) {
    byte[] tx =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(body)
            .writeMapHeader(0)
            .writeBool(valid)
            .writeNull()
            .toByteArray();
    return DijkstraTx.decodeTransaction(tx);
  }

  @Test
  void totalCollateralOfTwoPow63IsKeptOnTheWirePath() {
    Transaction conway = DijkstraLedgerValidator.conwayProjection(wire(body(17, TWO_POW_63), true));
    assertEquals(TWO_POW_63, conway.collateral().total());
    assertTrue(conway.collateral().totalPresent());
  }

  @Test
  void currentTreasuryValueOfTwoPow63IsKeptAndPresentOnTheWirePath() {
    // A mempool transaction is is_valid=true by construction; the is_valid=false arm (where the
    // ledger does not judge the value at all) is a block-level shape, covered in ledger-conway.
    Transaction conway = DijkstraLedgerValidator.conwayProjection(wire(body(21, TWO_POW_63), true));
    assertEquals(TWO_POW_63, conway.currentTreasuryValue());
    assertTrue(conway.currentTreasuryValuePresent());
  }

  @Test
  void currentTreasuryValueOfUint64MaxIsStillPresentAfterTheGuardRebuild() {
    // The raw bits equal the old "absent" sentinel; the rebuild in withGuards must carry the flag.
    Transaction conway = DijkstraLedgerValidator.conwayProjection(wire(body(21, UINT64_MAX), true));
    assertTrue(conway.currentTreasuryValuePresent());
  }

  @Test
  void aBodyWithoutKey21HasNoDeclaredTreasury() {
    Transaction conway = DijkstraLedgerValidator.conwayProjection(wire(body(17, 5_000_000L), true));
    assertFalse(conway.currentTreasuryValuePresent());
    assertEquals(-1L, conway.currentTreasuryValue());
  }
}
