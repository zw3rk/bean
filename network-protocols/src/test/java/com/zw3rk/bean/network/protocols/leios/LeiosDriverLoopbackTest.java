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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * End-to-end loopback (TCP socket pair) for the LeiosVotes, LeiosBlockNotify and LeiosFetch
 * client/server drivers over the real mux — proving all four Leios mini-protocols are wired
 * (consumer + producer), no live peer required.
 */
final class LeiosDriverLoopbackTest {

  private static byte[] h(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed + i);
    }
    return b;
  }

  /**
   * A finite blocking notify source: hands out {@code offers} once, then ends (awaitNext empty).
   */
  private static LeiosBlockNotifyServer.Source finiteOffers(List<LeiosBlockNotify> offers) {
    Deque<LeiosBlockNotify> q = new ArrayDeque<>(offers);
    return () -> Optional.ofNullable(q.pollFirst());
  }

  /** A finite blocking votes source: hands out {@code votes} once, then ends (awaitNext empty). */
  private static LeiosVotesServer.Source finiteVotes(List<LeiosVote> votes) {
    Deque<LeiosVote> q = new ArrayDeque<>(votes);
    return () -> Optional.ofNullable(q.pollFirst());
  }

  @Test
  @Timeout(20)
  void votesDriverDrainsEveryVote() throws IOException, InterruptedException {
    int n = 3;
    var votes = new java.util.ArrayList<LeiosVote>();
    for (int i = 0; i < n; i++) {
      votes.add(new LeiosVote.Persistent(new byte[8], i, h(1), new byte[48]));
    }
    LeiosVotesServer.Source source = finiteVotes(votes);
    List<LeiosVote> received = new CopyOnWriteArrayList<>();
    CountDownLatch done = new CountDownLatch(n);
    try (LoopbackMuxes muxes = new LoopbackMuxes()) {
      Thread.ofVirtual()
          .start(
              new LeiosVotesServer(
                      muxes.server.responderChannel(MiniProtocolId.LEIOS_VOTES), source)
                  ::run);
      Thread.ofVirtual()
          .start(
              () ->
                  new LeiosVotesClient(muxes.client.channel(MiniProtocolId.LEIOS_VOTES), 16)
                      .run(
                          v -> {
                            received.add(v);
                            done.countDown();
                          }));
      assertTrue(done.await(10, TimeUnit.SECONDS), "all votes drained");
    }
    assertEquals(n, received.size());
    assertEquals(0, ((LeiosVote.Persistent) received.get(0)).persistentVoterId());
  }

  @Test
  @Timeout(20)
  void blockNotifyDriverDrainsBothOfferKinds() throws IOException, InterruptedException {
    List<LeiosBlockNotify> offers =
        List.of(
            new LeiosBlockNotify.BlockOffer(70, h(2), 1_000_000L),
            new LeiosBlockNotify.BlockTxsOffer(h(2), 42));
    LeiosBlockNotifyServer.Source source = finiteOffers(offers);
    List<LeiosBlockNotify> received = new CopyOnWriteArrayList<>();
    CountDownLatch done = new CountDownLatch(2);
    try (LoopbackMuxes muxes = new LoopbackMuxes()) {
      Thread.ofVirtual()
          .start(
              new LeiosBlockNotifyServer(
                      muxes.server.responderChannel(MiniProtocolId.LEIOS_BLOCK_NOTIFY), source)
                  ::run);
      Thread.ofVirtual()
          .start(
              () ->
                  new LeiosBlockNotifyClient(
                          muxes.client.channel(MiniProtocolId.LEIOS_BLOCK_NOTIFY), 16)
                      .run(
                          o -> {
                            received.add(o);
                            done.countDown();
                          }));
      assertTrue(done.await(10, TimeUnit.SECONDS), "both offers drained");
    }
    assertEquals(2, received.size());
    assertTrue(received.get(0) instanceof LeiosBlockNotify.BlockOffer);
    assertTrue(received.get(1) instanceof LeiosBlockNotify.BlockTxsOffer);
  }

  @Test
  @Timeout(20)
  void fetchDriverPullsBlocksAndTxs() throws IOException, InterruptedException {
    EndorserBlock eb =
        new EndorserBlock(
            List.of(
                new EndorserBlock.TxRef(
                    com.zw3rk.bean.crypto.Blake2b.hash256(new byte[] {1, 1}), 2),
                new EndorserBlock.TxRef(
                    com.zw3rk.bean.crypto.Blake2b.hash256(new byte[] {2, 2}), 2)));
    byte[] ebHash = eb.id(); // served under its real id (N-W3 rejects unrequested blocks)
    LeiosFetch.Block block =
        new LeiosFetch.Block(eb, List.of(new byte[] {1, 1}, new byte[] {2, 2}));
    LeiosFetchServer.Responder responder =
        new LeiosFetchServer.Responder() {
          @Override
          public Optional<LeiosFetch.Block> block(byte[] hash) {
            return java.util.Arrays.equals(hash, ebHash) ? Optional.of(block) : Optional.empty();
          }

          @Override
          public List<byte[]> txs(byte[] hash, List<Integer> indices) {
            return List.of(new byte[] {9, 9});
          }
        };
    try (LoopbackMuxes muxes = new LoopbackMuxes()) {
      Thread.ofVirtual()
          .start(
              new LeiosFetchServer(
                      muxes.server.responderChannel(MiniProtocolId.LEIOS_FETCH), responder)
                  ::run);

      LeiosFetchClient client =
          new LeiosFetchClient(muxes.client.channel(MiniProtocolId.LEIOS_FETCH));
      List<LeiosFetch.Block> blocks = client.fetchBlocks(List.of(ebHash));
      assertEquals(1, blocks.size());
      assertEquals(eb, blocks.get(0).eb());
      assertEquals(2, blocks.get(0).txs().size());

      List<byte[]> txs = client.fetchTxs(ebHash, List.of(0, 1));
      assertEquals(1, txs.size());
      assertArrayEquals(new byte[] {9, 9}, txs.get(0));
      client.done();
    }
  }
}
