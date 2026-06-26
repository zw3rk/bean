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
package com.zw3rk.bean.network.protocols.leios;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * T2.3 — {@link LeiosProducerStore}: the CIP-faithful producer-side shared store that a forging node
 * publishes its EBs/votes into and the Leios responders ({@link LeiosBlockNotifyServer}, {@link
 * LeiosFetchServer}, {@link LeiosVotesServer}) serve from. Loopback (no live peer): a follower opens
 * the notify + fetch protocols and receives a byte-identical EB body.
 */
final class LeiosProducerStoreTest {

  private static byte[] tx(int seed, int len) {
    byte[] b = new byte[len];
    for (int i = 0; i < len; i++) {
      b[i] = (byte) (seed * 7 + i);
    }
    return b;
  }

  private static EndorserBlock ebFor(List<byte[]> txs) {
    List<EndorserBlock.TxRef> refs = new ArrayList<>();
    for (byte[] t : txs) {
      refs.add(new EndorserBlock.TxRef(com.zw3rk.bean.crypto.Blake2b.hash256(t), t.length));
    }
    return new EndorserBlock(refs);
  }

  @Test
  void publishedEbIsServedAndOfferedThenFinishes() {
    LeiosProducerStore store = new LeiosProducerStore();
    List<byte[]> txs = List.of(tx(1, 40), tx(2, 60));
    EndorserBlock eb = ebFor(txs);
    store.publishEb(100L, eb, txs);

    // The offer for the announced EB is available, then the stream finishes.
    List<LeiosBlockNotify> offers = store.poll(10);
    assertEquals(1, offers.size(), "one block offer for the published EB");
    assertTrue(offers.get(0) instanceof LeiosBlockNotify.BlockOffer);
    LeiosBlockNotify.BlockOffer offer = (LeiosBlockNotify.BlockOffer) offers.get(0);
    assertArrayEquals(eb.id(), offer.ebHash());
    assertEquals(100L, offer.slot());

    // Fetch serves the EB body byte-identically and the tx bodies in reference order.
    Optional<LeiosFetch.Block> served = store.block(eb.id());
    assertTrue(served.isPresent());
    assertArrayEquals(eb.encode(), served.get().eb().encode(), "EB body byte-identical");
    List<byte[]> servedTxs = store.txs(eb.id(), List.of(0, 1));
    assertEquals(2, servedTxs.size());
    assertArrayEquals(txs.get(0), servedTxs.get(0));
    assertArrayEquals(txs.get(1), servedTxs.get(1));
  }

  @Test
  void votesArePolledAndFinish() {
    LeiosProducerStore store = new LeiosProducerStore();
    LeiosVote v = new LeiosVote.Persistent(new byte[8], 0, new byte[32], new byte[48]);
    store.publishVote(v);
    List<LeiosVote> drained = store.pollVotes(10);
    assertEquals(1, drained.size());
    assertEquals(v, drained.get(0));
    // A second poll without new votes yields none.
    store.markComplete();
    assertTrue(store.pollVotes(10).isEmpty());
    assertTrue(store.finished());
  }

  @Test
  void unknownEbIsNotServed() {
    LeiosProducerStore store = new LeiosProducerStore();
    assertTrue(store.block(new byte[32]).isEmpty());
    assertTrue(store.txs(new byte[32], List.of(0)).isEmpty());
  }

  @Test
  @Timeout(20)
  void followerReceivesAnnouncementAndFetchesEbBodyOverLoopback()
      throws IOException, InterruptedException {
    LeiosProducerStore store = new LeiosProducerStore();
    List<byte[]> txs = List.of(tx(3, 50), tx(4, 70), tx(5, 90));
    EndorserBlock eb = ebFor(txs);
    store.publishEb(200L, eb, txs);
    store.markComplete(); // bounded test: no further offers after this EB

    try (LoopbackMuxes muxes = new LoopbackMuxes()) {
      // Producer side: serve notify + fetch from the store.
      CountDownLatch served = new CountDownLatch(2);
      Thread.ofVirtual()
          .start(
              () -> {
                new LeiosBlockNotifyServer(
                        muxes.server.responderChannel(MiniProtocolId.LEIOS_BLOCK_NOTIFY), store)
                    .run();
                served.countDown();
              });
      Thread.ofVirtual()
          .start(
              () -> {
                new LeiosFetchServer(muxes.server.responderChannel(MiniProtocolId.LEIOS_FETCH), store)
                    .run();
                served.countDown();
              });

      // Follower side: drain the announcement, then fetch the EB body.
      List<byte[]> announced = new ArrayList<>();
      new LeiosBlockNotifyClient(muxes.client.channel(MiniProtocolId.LEIOS_BLOCK_NOTIFY), 8)
          .run(
              offer -> {
                if (offer instanceof LeiosBlockNotify.BlockOffer o) {
                  announced.add(o.ebHash());
                }
              });
      assertEquals(1, announced.size(), "follower received the EB announcement");
      assertArrayEquals(eb.id(), announced.get(0));

      LeiosFetchClient fetch = new LeiosFetchClient(muxes.client.channel(MiniProtocolId.LEIOS_FETCH));
      List<LeiosFetch.Block> blocks = fetch.fetchBlocks(List.of(eb.id()));
      assertEquals(1, blocks.size(), "follower fetched the EB");
      assertArrayEquals(eb.encode(), blocks.get(0).eb().encode(), "EB body byte-identical");
      assertFalse(blocks.get(0).txs().isEmpty(), "EB carries its referenced tx bodies");
      fetch.done();

      assertTrue(served.await(15, TimeUnit.SECONDS), "both servers terminated");
    }
  }
}
