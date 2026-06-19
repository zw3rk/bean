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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/** Positive + negative coverage for {@link OutputRef} (rules 4/8). */
final class OutputRefTest {

  private static byte[] txId(int fill) {
    byte[] h = new byte[OutputRef.TXID_LEN];
    Arrays.fill(h, (byte) fill);
    return h;
  }

  @Test
  void accessorsAndKupoForm() {
    OutputRef r = new OutputRef(txId(0xAB), 3);
    assertEquals(3, r.index());
    assertEquals("ab".repeat(OutputRef.TXID_LEN), r.txIdHex());
    assertEquals("3@" + "ab".repeat(OutputRef.TXID_LEN), r.toString(), "Kupo output_index@txid form");
    assertTrue(r.hasTxId(txId(0xAB)));
  }

  @Test
  void defensiveCopyInAndOut() {
    byte[] src = txId(0x01);
    OutputRef r = new OutputRef(src, 0);
    src[0] = 0x7F;
    assertEquals(0x01, r.txId()[0], "input not aliased");
    byte[] out = r.txId();
    out[0] = 0x7F;
    assertEquals(0x01, r.txId()[0], "output is a fresh copy");
  }

  @Test
  void bridgesFromLedgerInput() {
    Transaction.Input in = new Transaction.Input(txId(0x09), 7);
    OutputRef r = OutputRef.of(in);
    assertEquals(7, r.index());
    assertTrue(r.hasTxId(txId(0x09)));
  }

  @Test
  void valueEqualityAndOrder() {
    assertEquals(new OutputRef(txId(0x05), 1), new OutputRef(txId(0x05), 1));
    assertEquals(new OutputRef(txId(0x05), 1).hashCode(), new OutputRef(txId(0x05), 1).hashCode());
    assertNotEquals(new OutputRef(txId(0x05), 1), new OutputRef(txId(0x05), 2));

    assertTrue(new OutputRef(txId(0x01), 9).compareTo(new OutputRef(txId(0x02), 0)) < 0, "txId dominates");
    assertTrue(new OutputRef(txId(0x05), 0).compareTo(new OutputRef(txId(0x05), 1)) < 0, "index breaks tie");
  }

  @Test
  void rejectsBadInputs() {
    assertThrows(NullPointerException.class, () -> new OutputRef(null, 0));
    assertThrows(IllegalArgumentException.class, () -> new OutputRef(new byte[31], 0));
    assertThrows(IllegalArgumentException.class, () -> new OutputRef(txId(0), -1));
  }
}
