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
package com.zw3rk.bean.network.protocols.leios.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Regression (L-EBMEM, adversarial review 2026-09-21) — <b>the relay EB store retained by COUNT
 * only</b>.
 *
 * <p>{@code MAX_RETAINED_EBS = 8192} bounded how many points the store keeps, but each point holds
 * an EB body plus its whole transaction closure, and both are sized by the peer that offers them —
 * up to 1 MB on magic-164 and 12 MB under devnet params. A count bound is not a memory bound when
 * the counted thing is unbounded in size: the worst case was on the order of 8 GB of heap, driven
 * entirely by upstream offers, on nodes that run at {@code -Xmx3g}.
 *
 * <p>The producer-side map already carried both halves of the bound ({@code
 * LeiosProducerService.EB_RETENTION} + {@code EB_RETENTION_BYTES}, BEAN-AR-20260818-17). This is the
 * same budget on the relay store, with the same two rules: oldest-first eviction, and the newest
 * entry is never the one evicted, so an oversized closure is retained alone rather than turning the
 * budget into "retain nothing".
 *
 * <p>The mechanics are driven through the package-private byte-budget seam so the assertions can
 * push a store genuinely past its limit without allocating the production budget of heap in a test
 * worker. {@link #theDefaultStoreIsConstructedWithTheProductionByteBudget()} pins that the default
 * constructor arms that same mechanism with the production number — without it the seam tests could
 * pass over a store that is unbounded in production.
 */
final class Regression_l_ebmem_retention_byte_budget {

  /** A small budget so the eviction path is driven for real, not simulated. */
  private static final long TEST_BUDGET_BYTES = 64 * 1024;

  private static DemoLeiosFetch.Block ebOf(List<byte[]> bodies) {
    List<DemoLeiosFetch.TxRef> refs = new ArrayList<>(bodies.size());
    for (byte[] tx : bodies) {
      refs.add(new DemoLeiosFetch.TxRef(Blake2b.hash256(tx), tx.length));
    }
    return new DemoLeiosFetch.Block(refs);
  }

  /** One transaction of {@code size} bytes, made distinct by {@code tag}. */
  private static List<byte[]> oneTx(int size, int tag) {
    byte[] tx = new byte[size];
    tx[0] = (byte) tag;
    tx[size - 1] = (byte) ~tag;
    return List.of(tx);
  }

  /**
   * <b>−</b> Offers whose closures together exceed the byte budget must evict the oldest, although
   * the COUNT is nowhere near {@code MAX_RETAINED_EBS}. Before the fix nothing was evicted: the
   * store grew to whatever the peers sent.
   */
  @Test
  @DisplayName("L-EBMEM: closures past the byte budget evict oldest-first, far below the count cap")
  void closuresPastTheByteBudgetEvictOldestFirst() {
    LeiosRelayStore store = new LeiosRelayStore(System::currentTimeMillis, TEST_BUDGET_BYTES);

    // Eight 16 KiB closures = 128 KiB, twice the budget, on eight points — three orders of
    // magnitude below the 8192-entry count cap, so only the byte bound can evict anything.
    List<DemoPoint> points = new ArrayList<>();
    for (int i = 0; i < 8; i++) {
      List<byte[]> bodies = oneTx(16 * 1024, i);
      DemoLeiosFetch.Block eb = ebOf(bodies);
      DemoPoint point = new DemoPoint(9_000_000 + i, eb.computeEbHash());
      points.add(point);
      store.putEb(point, eb);
      store.putTxs(point, bodies);
      assertTrue(
          store.retainedBytesForTest() <= TEST_BUDGET_BYTES,
          "the retained byte total must never exceed the budget; after "
              + (i + 1)
              + " offers it was "
              + store.retainedBytesForTest());
    }

    // The bound BINDS: the oldest points are gone and the newest are held. Asserting only the
    // total would pass vacuously on a store that dropped everything.
    assertFalse(
        store.block(points.get(0)).isPresent(),
        "the oldest EB must be evicted once the byte budget is exceeded");
    assertFalse(
        store.hasTxs(points.get(0)), "the oldest EB's closure must be evicted with its body");
    assertTrue(store.block(points.get(7)).isPresent(), "the newest EB must still be held");
    assertTrue(store.hasTxs(points.get(7)), "the newest EB's closure must still be held");

    // 64 KiB of budget over 16 KiB closures holds a handful, not one and not all eight — proof the
    // eviction is metered by bytes rather than being an all-or-nothing wipe.
    int held = 0;
    for (DemoPoint p : points) {
      if (store.block(p).isPresent()) {
        held++;
      }
    }
    assertTrue(held >= 2 && held <= 5, "expected a byte-metered residue, held " + held + " of 8");
  }

  /**
   * <b>+</b> A single closure larger than the whole budget is retained ALONE rather than dropped on
   * arrival — the producer-side rule, so the budget can never degrade into "retain nothing".
   */
  @Test
  @DisplayName("L-EBMEM: a closure bigger than the whole budget is still retained, alone")
  void anOversizedClosureIsRetainedAlone() {
    LeiosRelayStore store = new LeiosRelayStore(System::currentTimeMillis, TEST_BUDGET_BYTES);

    List<byte[]> small = oneTx(1024, 0x11);
    DemoLeiosFetch.Block smallEb = ebOf(small);
    DemoPoint smallPoint = new DemoPoint(9_100_000, smallEb.computeEbHash());
    store.putEb(smallPoint, smallEb);
    store.putTxs(smallPoint, small);

    List<byte[]> huge = oneTx((int) TEST_BUDGET_BYTES * 4, 0x22);
    DemoLeiosFetch.Block hugeEb = ebOf(huge);
    DemoPoint hugePoint = new DemoPoint(9_100_001, hugeEb.computeEbHash());
    store.putEb(hugePoint, hugeEb);
    store.putTxs(hugePoint, huge);

    assertTrue(store.block(hugePoint).isPresent(), "the newest entry is never the one evicted");
    assertTrue(store.hasTxs(hugePoint), "its closure is retained with it");
    assertFalse(
        store.block(smallPoint).isPresent(),
        "everything older than the oversized newest entry is evicted to make room");
  }

  /**
   * A closure re-deposited for the same point must not double-count: the second {@code putTxs}
   * replaces the first, so the accounting has to replace its weight too. Without this the budget
   * would drift upward and start evicting live EBs on an honest net.
   */
  @Test
  @DisplayName("L-EBMEM: re-depositing a closure replaces its weight rather than adding to it")
  void reDepositingAClosureDoesNotDoubleCount() {
    LeiosRelayStore store = new LeiosRelayStore(System::currentTimeMillis, TEST_BUDGET_BYTES);
    List<byte[]> bodies = oneTx(4096, 0x33);
    DemoLeiosFetch.Block eb = ebOf(bodies);
    DemoPoint point = new DemoPoint(9_200_000, eb.computeEbHash());
    store.putEb(point, eb);
    store.putTxs(point, bodies);
    long once = store.retainedBytesForTest();
    store.putTxs(point, bodies);
    assertEquals(once, store.retainedBytesForTest(), "a repeat closure deposit must not add weight");
  }

  /**
   * The seam tests above would all pass over a store that is unbounded in production, so pin that
   * the default constructor arms the same mechanism with the production budget.
   */
  @Test
  @DisplayName("L-EBMEM: the default store is armed with the production byte budget")
  void theDefaultStoreIsConstructedWithTheProductionByteBudget() {
    assertEquals(
        LeiosRelayStore.MAX_RETAINED_EB_BYTES,
        new LeiosRelayStore().retainedByteBudgetForTest(),
        "the default constructor must arm the production byte budget, not an unbounded one");
    assertTrue(
        LeiosRelayStore.MAX_RETAINED_EB_BYTES > 0
            && LeiosRelayStore.MAX_RETAINED_EB_BYTES < Long.MAX_VALUE,
        "the production budget must be a real bound");
  }
}
