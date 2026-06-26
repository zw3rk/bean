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
package com.zw3rk.bean.index.dex;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Pending DEX-order detection: outputs at a known order/batcher script (rules 4/8). */
final class PendingOrderDetectorTest {

  /** A mainnet enterprise script address (type 0x71) with the given 28-byte payment credential. */
  private static byte[] scriptAddr(byte[] cred) {
    byte[] addr = new byte[29];
    addr[0] = 0x71;
    System.arraycopy(cred, 0, addr, 1, 28);
    return addr;
  }

  @Test
  void detectsAnOrderOutputAtTheV2OrderScript() {
    byte[] orderAddr = scriptAddr(HexFormat.of().parseHex(MinswapV2.ORDER_CRED_HEX));
    Transaction tx = Fixtures.tx(0x10, List.of(), List.of(Fixtures.adaOut(orderAddr, 5_000_000L)));
    List<PendingDexOrder> orders = new PendingOrderDetector().detect(tx, "tx1");
    assertEquals(1, orders.size());
    assertEquals(Dex.MINSWAP_V2, orders.get(0).dex());
    assertEquals(0, orders.get(0).outputIndex());
    assertEquals(5_000_000L, orders.get(0).coin());
    assertEquals("tx1", orders.get(0).txId());
    assertTrue(orders.get(0).intent().isEmpty());
  }

  @Test
  void aNonOrderTransactionYieldsNothing() {
    Transaction tx =
        Fixtures.tx(
            0x20,
            List.of(),
            List.of(Fixtures.adaOut(Fixtures.baseAddress(0x01, 0x02), 1_000_000L)));
    assertTrue(new PendingOrderDetector().detect(tx, "tx2").isEmpty());
  }
}
