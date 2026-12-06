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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * w45a review: a recompute that lowers the dynamic budget below the held bytes must not evict held
 * transactions (upstream's capacity only gates admission). New admissions are refused with the
 * ordinary mempool-full rejection until the pool drains within the budget.
 */
final class Regression_w45a_lowered_budget_keeps_held {

  private static final int HELD = 100;

  private static byte[] tx(int i) {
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
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10))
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
    return id;
  }

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  @Test
  void heldTransactionsSurviveALoweredBudgetAndAdmissionResumesAfterDrain() {
    long each = tx(0).length + Mempool.PER_TX_OVERHEAD; // CN19: measure = size + 4
    AtomicLong budget = new AtomicLong(each * HELD);
    Mempool m = Mempool.witnessesValid(1);
    m.setDynamicCapacity(p -> budget.get());
    for (int i = 0; i < HELD; i++) {
      assertInstanceOf(Mempool.Accepted.class, m.admit(tx(i)), "fixture " + i);
    }
    long full = m.byteSize();
    assertEquals(each * HELD, full);

    budget.set(each * HELD / 10);
    m.recomputeCapacity();
    assertEquals(each * HELD / 10, m.capacityBytes());

    Mempool.Result refused = m.admit(tx(HELD + 1));
    Mempool.Rejected r = assertInstanceOf(Mempool.Rejected.class, refused);
    assertTrue(r.reason().contains("byte budget exceeded"), r.reason());
    assertEquals(full, m.byteSize(), "no held transaction was evicted");

    // Drain below the lowered budget: admission resumes under the ordinary rules.
    List<byte[]> held = new ArrayList<>(m.txIds());
    m.remove(held.subList(0, HELD - 5));
    assertTrue(m.byteSize() <= m.capacityBytes());
    assertInstanceOf(Mempool.Accepted.class, m.admit(tx(HELD + 2)));
  }
}
