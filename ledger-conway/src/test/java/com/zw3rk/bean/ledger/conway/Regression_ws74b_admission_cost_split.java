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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * WS74-B measurement harness: the per-phase base-UTxO lookup split of ONE at-cap admission in the
 * exact scenario shape of {@code Regression_at_cap_shed_oldest_is_bounded_and_incremental
 * #armedShedsTheOldestWithBoundedBaseWork} (64 held, cap 64, I6 shed-oldest armed, one fresh
 * candidate over an untouched base input), with the {@link ScriptPurposePlan} enforced at admission
 * (the L-DISJ-ENABLE default) and with it switched off (the pre-flip shape).
 *
 * <p>Each split is printed (one {@code WS74B-SPLIT} line per configuration) for the measurement
 * logs. The assertions pin only what makes the measurement trustworthy: the probe accounts for
 * every lookup the counting base saw, and the verdict and resulting pool are the ones the budget
 * test expects.
 */
final class Regression_ws74b_admission_cost_split {

  private static final long COIN = 2_000_000L;
  private static final byte[] NO_WITS = new CborWriter().writeMapHeader(0).toByteArray();

  @AfterEach
  void stopAnyMeasurement() {
    AdmissionCostProbe.stop();
  }

  @Test
  @DisplayName("(+) measure: the at-cap admission split, plan enforced (default) vs plan off")
  void atCapAdmissionSplit() {
    Map<AdmissionCostProbe.Phase, Long> planOn = measure(true);
    Map<AdmissionCostProbe.Phase, Long> planOff = measure(false);
    System.out.println("WS74B-SPLIT plan=on  total=" + total(planOn) + " " + planOn);
    System.out.println("WS74B-SPLIT plan=off total=" + total(planOff) + " " + planOff);
  }

  /** One at-cap admission's split; asserts the probe saw every base lookup. */
  private static Map<AdmissionCostProbe.Phase, Long> measure(boolean scriptPlanEnforce) {
    int held = 64;
    AtomicLong baseLookups = new AtomicLong();
    Mempool mempool = new Mempool(countingBase(baseLookups, held + 2), null, -1, 1 << 22);
    mempool.setScriptPlanEnforce(scriptPlanEnforce);
    mempool.setMaxTxCount(held);
    mempool.setAtCapShedOldest(true);
    List<byte[]> ids = new ArrayList<>();
    for (int i = 0; i < held; i++) {
      byte[] cbor = stx(baseInput(i));
      assertInstanceOf(Mempool.Accepted.class, mempool.admit(cbor, false));
      ids.add(txidOf(cbor));
    }
    assertEquals(held, mempool.size(), "pool at the cap");

    baseLookups.set(0);
    byte[] fresh = stx(baseInput(held));
    AdmissionCostProbe.start();
    Mempool.Result result = mempool.admit(fresh, false);
    Map<AdmissionCostProbe.Phase, Long> split = AdmissionCostProbe.stop();

    assertInstanceOf(Mempool.Accepted.class, result, "at-cap admit succeeds");
    assertEquals(held, mempool.size(), "the cap still pins the pool");
    assertFalse(mempool.hasTx(ids.get(0)), "the OLDEST was shed");
    assertTrue(mempool.hasTx(txidOf(fresh)), "the new tx is held");
    assertEquals(
        baseLookups.get(), total(split), "the probe accounts for every base lookup: " + split);
    return split;
  }

  private static long total(Map<AdmissionCostProbe.Phase, Long> split) {
    return split.values().stream().mapToLong(Long::longValue).sum();
  }

  // ---- helpers (the scenario shape of the I6 budget test) ---------------------------------------

  private static Transaction.Input baseInput(int i) {
    byte[] id = new byte[32];
    id[0] = (byte) i;
    id[1] = (byte) (i >> 8);
    return new Transaction.Input(id, 0);
  }

  /** An on-heap base of {@code n} outputs whose reads bump {@code lookups}. */
  private static Map<Transaction.Input, UtxoEntry> countingBase(AtomicLong lookups, int n) {
    Map<Transaction.Input, UtxoEntry> entries = new HashMap<>();
    for (int i = 0; i < n; i++) {
      entries.put(baseInput(i), UtxoEntry.ofCoin(COIN));
    }
    return new AbstractMap<>() {
      @Override
      public UtxoEntry get(Object key) {
        lookups.incrementAndGet();
        return entries.get(key);
      }

      @Override
      public boolean containsKey(Object key) {
        lookups.incrementAndGet();
        return entries.containsKey(key);
      }

      @Override
      public Set<Entry<Transaction.Input, UtxoEntry>> entrySet() {
        return entries.entrySet();
      }
    };
  }

  private static byte[] txidOf(byte[] cbor) {
    return Mempool.Tx.decode(cbor).transaction().txId();
  }

  /** A standalone Conway tx spending {@code input} into one no-credential output, fee 0. */
  private static byte[] stx(Transaction.Input input) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(input.txId())
            .writeUInt(input.index())
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.noCredential()) // no-credential output — spendable with no witness
            .writeUInt(1)
            .writeUInt(COIN)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(NO_WITS)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
