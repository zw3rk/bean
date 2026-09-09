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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The store-and-forward backing for bean as a Leios relay: holds the EBs / EB-tx bodies / votes it
 * has, serves them by {@link DemoPoint} (honouring the requested {@code TxBitmaps} selection), and
 * exposes a notification queue so the {@link DemoLeiosNotifyServer} can push offers/votes onward.
 */
final class LeiosRelayStoreTest {

  private static byte[] h(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed + i);
    }
    return b;
  }

  @Test
  void selectedIndicesAreMsbFirstAcrossChunks() {
    // MSB-first (upstream LeiosDemoLogic.hs Bits.bit (63-r) / popLeftmostOffset): tx index
    // chunk*64+j is bit 63-j. chunk 0 bits {63,61} → indices 0,2; chunk 1 bit {61} → index 66.
    List<Integer> idx =
        DemoLeiosFetch.selectedIndices(
            List.of(
                new DemoLeiosFetch.ChunkBitmap(0, (1L << 63) | (1L << 61)),
                new DemoLeiosFetch.ChunkBitmap(1, 1L << 61)));
    assertEquals(List.of(0, 2, 66), idx);
  }

  @Test
  void servesEbBodyAndTxsBySelection() {
    LeiosRelayStore store = new LeiosRelayStore();
    DemoLeiosFetch.Block eb =
        new DemoLeiosFetch.Block(
            List.of(
                new DemoLeiosFetch.TxRef(h(1), 3),
                new DemoLeiosFetch.TxRef(h(2), 2),
                new DemoLeiosFetch.TxRef(h(3), 4)));
    DemoPoint point = new DemoPoint(7, eb.computeEbHash());
    byte[] t0 = {1, 2, 3};
    byte[] t1 = {4, 5};
    byte[] t2 = {6, 7, 8, 9};
    store.putEb(point, eb);
    store.putTxs(point, List.of(t0, t1, t2));

    assertTrue(store.block(point).isPresent());
    assertEquals(3, store.block(point).orElseThrow().references().size());

    // selectFirst(2) → first two txs; a single high-index bit → just that tx.
    List<byte[]> first2 = store.txs(point, DemoLeiosFetch.selectFirst(2));
    assertEquals(2, first2.size());
    assertArrayEquals(t0, first2.get(0));
    assertArrayEquals(t1, first2.get(1));

    List<byte[]> justThird =
        store.txs(point, List.of(new DemoLeiosFetch.ChunkBitmap(0, 1L << 61))); // bit 61 = index 2
    assertEquals(1, justThird.size());
    assertArrayEquals(t2, justThird.get(0));
  }

  @Test
  void unknownPointServesNothing() {
    LeiosRelayStore store = new LeiosRelayStore();
    DemoPoint unknown = new DemoPoint(1, h(9));
    assertFalse(store.block(unknown).isPresent());
    assertTrue(store.txs(unknown, DemoLeiosFetch.selectFirst(4)).isEmpty());
  }

  @Test
  void aLateSubscriberIsSeededWithOffersForHeldEbs() throws Exception {
    LeiosRelayStore store = new LeiosRelayStore();
    DemoLeiosFetch.Block eb = new DemoLeiosFetch.Block(List.of(new DemoLeiosFetch.TxRef(h(1), 5)));
    DemoPoint point = new DemoPoint(9, eb.computeEbHash());
    store.putEb(point, eb);
    store.putTxs(point, List.of(new byte[] {1}));

    // Subscribing AFTER the puts still yields offers for what the relay already holds.
    DemoLeiosNotifyServer.Source source = store.notificationSource();
    assertEquals(DemoLeiosNotify.BlockOffer.class, source.next().getClass());
    assertEquals(DemoLeiosNotify.BlockTxsOffer.class, source.next().getClass());
  }

  @Test
  void liveNotificationsFanOutToEverySubscriber() throws Exception {
    LeiosRelayStore store = new LeiosRelayStore();
    // Two downstream peers subscribe first; both must get the full stream (not split between them).
    DemoLeiosNotifyServer.Source a = store.notificationSource();
    DemoLeiosNotifyServer.Source b = store.notificationSource();

    DemoLeiosFetch.Block eb = new DemoLeiosFetch.Block(List.of(new DemoLeiosFetch.TxRef(h(1), 5)));
    DemoPoint point = new DemoPoint(9, eb.computeEbHash());
    store.putEb(point, eb);
    store.putTxs(point, List.of(new byte[] {1}));
    store.putVotes(List.of(new DemoLeiosNotify.Vote(point.ebHash(), 0, new byte[48])));

    for (DemoLeiosNotifyServer.Source s : List.of(a, b)) {
      assertEquals(DemoLeiosNotify.BlockOffer.class, s.next().getClass());
      assertEquals(DemoLeiosNotify.BlockTxsOffer.class, s.next().getClass());
      assertEquals(DemoLeiosNotify.Votes.class, s.next().getClass());
    }
  }

  @Test
  void reStoringAHeldEbOffersItOnlyOnce() throws Exception {
    // The dedup used to guard only `ebOrder`, so a second putEb of a point already held still
    // appended a second BlockOffer. Since the in-window ladder RACES several sources for the same
    // point, the losers routinely arrive with a body the winner already deposited — and every
    // redundant offer is a wire round trip each downstream subscriber pays before it reaches the
    // votes that are only useful inside a four-slot window.
    LeiosRelayStore store = new LeiosRelayStore();
    DemoLeiosNotifyServer.Source subscriber = store.notificationSource();
    DemoLeiosFetch.Block eb = new DemoLeiosFetch.Block(List.of(new DemoLeiosFetch.TxRef(h(1), 5)));
    DemoPoint point = new DemoPoint(11, eb.computeEbHash());

    store.putEb(point, eb);
    store.putEb(point, eb); // the racing loser
    store.putEb(point, eb); // and another
    store.putVotes(List.of(new DemoLeiosNotify.Vote(point.ebHash(), 0, new byte[48])));

    assertEquals(DemoLeiosNotify.BlockOffer.class, subscriber.next().getClass());
    assertEquals(
        DemoLeiosNotify.Votes.class,
        subscriber.next().getClass(),
        "the re-stores must not put two more BlockOffers in front of the votes");
  }
}
