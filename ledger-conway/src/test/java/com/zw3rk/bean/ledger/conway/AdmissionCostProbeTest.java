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
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * WS74-B: the {@link AdmissionCostProbe} is off by default (records nothing, changes nothing) and,
 * when started, attributes every base-UTxO lookup of an admission to a phase — on the measuring
 * thread only.
 */
final class AdmissionCostProbeTest {

  private static final long COIN = 2_000_000L;
  private static final byte[] NO_WITS = new CborWriter().writeMapHeader(0).toByteArray();

  @AfterEach
  void stopAnyMeasurement() {
    AdmissionCostProbe.stop();
  }

  @Test
  @DisplayName("(-) off by default: an admission records nothing and is accepted as before")
  void offByDefaultRecordsNothing() {
    assertFalse(AdmissionCostProbe.recording(), "no recorder is installed by default");
    AtomicLong lookups = new AtomicLong();
    Mempool mempool = atCapPool(lookups, 4);

    lookups.set(0);
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(stx(baseInput(4)), false));
    assertTrue(lookups.get() > 0, "the admission did read the base");
    assertEquals(AdmissionCostProbe.Phase.UNMARKED, AdmissionCostProbe.currentPhase());
    assertTrue(AdmissionCostProbe.stop().isEmpty(), "nothing was attributed while off");
  }

  @Test
  @DisplayName("(+) on: every base lookup of an at-cap admission is attributed to a phase")
  void onAttributesEveryBaseLookup() {
    AtomicLong lookups = new AtomicLong();
    Mempool mempool = atCapPool(lookups, 4);

    lookups.set(0);
    AdmissionCostProbe.start();
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(stx(baseInput(4)), false));
    Map<AdmissionCostProbe.Phase, Long> split = AdmissionCostProbe.stop();

    assertEquals(
        lookups.get(),
        split.values().stream().mapToLong(Long::longValue).sum(),
        "the split accounts for every base lookup: " + split);
    assertFalse(
        split.containsKey(AdmissionCostProbe.Phase.UNMARKED),
        "no lookup escapes a phase: " + split);
    assertTrue(
        split.getOrDefault(AdmissionCostProbe.Phase.SHED_UNDO, 0L) > 0,
        "the I6 undo reads the base: " + split);
    assertTrue(
        split.getOrDefault(AdmissionCostProbe.Phase.INPUTS, 0L) > 0,
        "the inputs-exist rule reads the base: " + split);
    assertFalse(AdmissionCostProbe.recording(), "stop() uninstalls the recorder");
  }

  @Test
  @DisplayName("(+) on: another thread's admission is not attributed to this measurement")
  void onIgnoresOtherThreads() throws InterruptedException {
    AtomicLong lookups = new AtomicLong();
    Mempool mempool = atCapPool(lookups, 4);

    lookups.set(0);
    AdmissionCostProbe.start();
    AtomicReference<Mempool.Result> result = new AtomicReference<>();
    Thread other = new Thread(() -> result.set(mempool.admit(stx(baseInput(4)), false)));
    other.start();
    other.join();
    Map<AdmissionCostProbe.Phase, Long> split = AdmissionCostProbe.stop();

    assertInstanceOf(Mempool.Accepted.class, result.get());
    assertTrue(lookups.get() > 0, "the other thread did read the base");
    assertTrue(split.isEmpty(), "only the measuring thread is attributed: " + split);
  }

  // ---- helpers ----------------------------------------------------------------------------------

  /** A full-validation pool of {@code held} txs at its cap, with I6 at-cap shed-oldest armed. */
  private static Mempool atCapPool(AtomicLong lookups, int held) {
    Mempool mempool = new Mempool(countingBase(lookups, held + 1), null, -1, 1 << 22);
    mempool.setMaxTxCount(held);
    mempool.setAtCapShedOldest(true);
    for (int i = 0; i < held; i++) {
      assertInstanceOf(Mempool.Accepted.class, mempool.admit(stx(baseInput(i)), false));
    }
    return mempool;
  }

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
