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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * ZD129: the relaxed admit path ignored {@code evictToFit}'s failure return. When the 4096-eviction
 * cap stopped eviction while {@code bytes + incoming > maxBytes}, the candidate was stored anyway
 * and the held set passed the byte budget. {@code admitWithEviction} rejects the same condition
 * with "mempool byte budget exceeded"; the relaxed path now does too.
 */
final class Regression_zd129_relaxed_admit_respects_byte_budget {

  /** Held transactions: more than the 4096-eviction cap, so one candidate cannot evict them all. */
  private static final int HELD = 4100;

  private static byte[] tx(int i, int addressLength) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(id(i))
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(address(addressLength))
            .writeUInt(1)
            .writeUInt(1_000_000)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(new CborWriter().writeMapHeader(0).toByteArray())
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] id(int i) {
    byte[] id = new byte[32];
    id[0] = (byte) i;
    id[1] = (byte) (i >> 8);
    id[2] = (byte) (i >> 16);
    return id;
  }

  /**
   * The output address, whose length pads the transaction to the size under test: a 29-byte
   * enterprise address, or a base address followed by padding (the output decoder reads an address
   * as upstream does, so a header and a length that no address has are refused). Length 0 is only
   * measured, never decoded.
   */
  private static byte[] address(int n) {
    byte[] a = fill(n, 0x10);
    if (n == 29) {
      a[0] = 0x61;
    } else if (n >= 57) {
      a[0] = 0x01;
    }
    return a;
  }

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A pool filled to its byte budget with {@link #HELD} equal-sized small transactions. */
  private static Mempool fullPool() {
    long each = tx(0, 29).length;
    Mempool mempool = Mempool.witnessesValid(each * HELD);
    mempool.setMaxTxCount(HELD + 10);
    for (int i = 0; i < HELD; i++) {
      assertInstanceOf(Mempool.Accepted.class, mempool.admit(tx(i, 29)), "fixture " + i);
    }
    assertEquals(each * HELD, mempool.byteSize(), "fixture: exactly at the byte budget");
    return mempool;
  }

  @Test
  @DisplayName("(-) a candidate the eviction cap cannot make room for is refused, not stored")
  void aCandidateThatCannotBeMadeRoomForIsRefused() {
    Mempool mempool = fullPool();
    long budget = mempool.byteSize();
    // As large as the whole budget: it fits only if every held tx goes, but the cap stops at 4096.
    int pad = (int) (budget - tx(0, 0).length - 4); // a 5-byte bstr header, not a 1-byte one
    byte[] big = tx(HELD + 1, pad);
    assertEquals(budget, big.length, "fixture: the candidate is exactly the budget");
    Mempool.Result result = mempool.admit(big);
    Mempool.Rejected rejected = assertInstanceOf(Mempool.Rejected.class, result);
    assertTrue(rejected.reason().contains("byte budget exceeded"), rejected.reason());
    assertTrue(mempool.byteSize() <= budget, "the held set never passes the byte budget");
  }

  @Test
  @DisplayName("(+) a candidate that fits after bounded eviction is still admitted")
  void aCandidateThatFitsAfterEvictionIsAdmitted() {
    Mempool mempool = fullPool();
    long budget = mempool.byteSize();
    Mempool.Result result = mempool.admit(tx(HELD + 1, 29));
    assertInstanceOf(Mempool.Accepted.class, result);
    assertTrue(mempool.byteSize() <= budget, "one eviction made room; still within budget");
  }
}
