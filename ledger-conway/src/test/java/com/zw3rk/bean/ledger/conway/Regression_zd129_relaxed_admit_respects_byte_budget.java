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

  private static byte[] tx(int i, int padding) {
    CborWriter output = new CborWriter().writeMapHeader(padding > 0 ? 3 : 2);
    output.writeUInt(0).writeBytes(address()).writeUInt(1).writeUInt(1_000_000);
    if (padding > 0) {
      // An inline datum [1, #6.24(bytes .cbor data)] whose data is an indefinite list of
      // `padding` zeros: one byte per element, so the transaction grows a byte at a time.
      byte[] data = new byte[padding + 2];
      data[0] = (byte) 0x9f;
      data[padding + 1] = (byte) 0xff;
      output.writeUInt(2).writeArrayHeader(2).writeUInt(1).writeCborInCbor(data);
    }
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
            .writeEncoded(output.toByteArray())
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
   * The output address: a 29-byte enterprise address. It used to pad the transaction too (a base
   * address followed by padding), but bytes after a Shelley address fail the decode of a Conway
   * output (F4, upstream decodes it at version 9), so the padding is an inline datum now.
   */
  private static byte[] address() {
    byte[] a = fill(29, 0x10);
    a[0] = 0x61;
    return a;
  }

  /** The padding that makes transaction {@code i} exactly {@code size} bytes. */
  private static int paddingFor(int i, long size) {
    int estimate = (int) (size - tx(i, 1).length);
    for (int padding = Math.max(1, estimate - 16); padding <= estimate + 16; padding++) {
      if (tx(i, padding).length == size) {
        return padding;
      }
    }
    throw new IllegalStateException("no padding makes the candidate " + size + " bytes");
  }

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A pool filled to its byte budget with {@link #HELD} equal-sized small transactions. */
  private static Mempool fullPool() {
    long each = tx(0, 0).length + Mempool.PER_TX_OVERHEAD; // CN19: measure = size + 4
    Mempool mempool = Mempool.witnessesValid(each * HELD);
    mempool.setMaxTxCount(HELD + 10);
    for (int i = 0; i < HELD; i++) {
      assertInstanceOf(Mempool.Accepted.class, mempool.admit(tx(i, 0)), "fixture " + i);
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
    long bigSize = budget - Mempool.PER_TX_OVERHEAD; // its measure (size + 4) is the whole budget
    byte[] big = tx(HELD + 1, paddingFor(HELD + 1, bigSize));
    assertEquals(bigSize, big.length, "fixture: the candidate is exactly the budget");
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
    Mempool.Result result = mempool.admit(tx(HELD + 1, 0));
    assertInstanceOf(Mempool.Accepted.class, result);
    assertTrue(mempool.byteSize() <= budget, "one eviction made room; still within budget");
  }
}
