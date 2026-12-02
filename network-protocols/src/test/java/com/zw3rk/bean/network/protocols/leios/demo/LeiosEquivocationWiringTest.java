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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.leios.LeiosEquivocationGuard;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * 1A wiring: {@link LeiosRelayStore} screens EB bodies through {@link LeiosEquivocationGuard}
 * (CIP-0164 §8) before diffusion.
 */
final class LeiosEquivocationWiringTest {

  private static byte[] h(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed + i);
    }
    return b;
  }

  private static DemoLeiosFetch.Block eb(int seed) {
    return new DemoLeiosFetch.Block(List.of(new DemoLeiosFetch.TxRef(h(seed), 5 + seed)));
  }

  @Test
  @Timeout(30)
  void distinctSlotsDiffuseAndSameHashIsIdempotent() throws Exception {
    LeiosRelayStore store = new LeiosRelayStore();
    DemoLeiosNotifyServer.Source subscriber = store.notificationSource();

    DemoLeiosFetch.Block eb1 = eb(1);
    DemoLeiosFetch.Block eb2 = eb(2);
    DemoPoint p1 = new DemoPoint(100, eb1.computeEbHash());
    DemoPoint p2 = new DemoPoint(101, eb2.computeEbHash());

    store.putEb(p1, eb1);
    store.putEb(p2, eb2);
    store.putEb(p1, eb1); // same hash again: idempotent, no second offer

    assertTrue(store.block(p1).isPresent());
    assertTrue(store.block(p2).isPresent());
    assertEquals(0, store.equivocationRefusals());
    assertEquals(2, store.equivocationTrackedSlotsForTest());

    store.putVotes(List.of(new DemoLeiosNotify.Vote(p1.ebHash(), 0, new byte[48])));

    DemoLeiosNotify first = subscriber.next();
    DemoLeiosNotify second = subscriber.next();
    assertInstanceOf(DemoLeiosNotify.BlockOffer.class, first);
    assertInstanceOf(DemoLeiosNotify.BlockOffer.class, second);
    assertEquals(p1, ((DemoLeiosNotify.BlockOffer) first).point());
    assertEquals(p2, ((DemoLeiosNotify.BlockOffer) second).point());
    assertInstanceOf(
        DemoLeiosNotify.Votes.class,
        subscriber.next(),
        "the idempotent re-store must not insert a duplicate BlockOffer before the votes");
  }

  @Test
  @Timeout(30)
  void secondDistinctHashForSlotIsRefusedAndNeverDiffused() throws Exception {
    LeiosRelayStore store = new LeiosRelayStore();
    DemoLeiosNotifyServer.Source subscriber = store.notificationSource();

    DemoLeiosFetch.Block ebA = eb(10);
    DemoLeiosFetch.Block ebB = eb(11);
    DemoPoint pointA = new DemoPoint(200, ebA.computeEbHash());
    DemoPoint pointB = new DemoPoint(200, ebB.computeEbHash());

    store.putEb(pointA, ebA);
    store.putEb(pointB, ebB); // equivocation: refused from diffusion

    assertTrue(store.block(pointA).isPresent(), "the first EB must stay stored");
    assertTrue(store.block(pointB).isEmpty(), "the equivocating EB must never be stored");
    assertEquals(1, store.equivocationRefusals());
    assertEquals(1, store.equivocationTrackedSlotsForTest());

    store.putVotes(List.of(new DemoLeiosNotify.Vote(pointA.ebHash(), 0, new byte[48])));

    DemoLeiosNotify first = subscriber.next();
    assertInstanceOf(DemoLeiosNotify.BlockOffer.class, first);
    assertEquals(pointA, ((DemoLeiosNotify.BlockOffer) first).point());
    assertInstanceOf(
        DemoLeiosNotify.Votes.class,
        subscriber.next(),
        "the refused EB must never be offered: votes follow the single honest offer");
  }

  @Test
  @Timeout(120)
  void guardRetentionStaysBoundedAcrossManySlots() {
    LeiosRelayStore store = new LeiosRelayStore();
    int total = LeiosEquivocationGuard.MAX_RETAINED_SLOTS + 512;
    for (int i = 0; i < total; i++) {
      // Vary the size per slot so every EB hash is distinct even when the seed byte wraps.
      DemoLeiosFetch.Block sized =
          new DemoLeiosFetch.Block(List.of(new DemoLeiosFetch.TxRef(h(1000 + i), 5 + i)));
      DemoPoint point = new DemoPoint(10_000L + i, sized.computeEbHash());
      store.putEb(point, sized);
    }

    assertEquals(0, store.equivocationRefusals(), "distinct slots are never equivocation");
    assertEquals(
        LeiosEquivocationGuard.MAX_RETAINED_SLOTS,
        store.equivocationTrackedSlotsForTest(),
        "the guard must evict the oldest slots past its cap");
  }
}
