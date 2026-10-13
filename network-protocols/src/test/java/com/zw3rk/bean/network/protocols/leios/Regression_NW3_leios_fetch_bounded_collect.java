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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * N-W3 (2026-09-18 review): the CIP {@link LeiosFetchClient#fetchBlocks} collected every {@code
 * Block} until {@code NoMoreBlocks}, so a peer could stream an unbounded decoded list into the
 * consumer (each reply also restarted the per-message timeout). The collect is now bounded by the
 * request: at most one block per requested hash, no duplicates, no more transactions than the EB
 * references.
 */
final class Regression_NW3_leios_fetch_bounded_collect {

  private static EndorserBlock eb(int seed) {
    // The reference is bound to the served tx bytes (C28): hash and length of {seed}.
    byte[] tx = new byte[] {(byte) seed};
    return new EndorserBlock(
        List.of(new EndorserBlock.TxRef(com.zw3rk.bean.crypto.Blake2b.hash256(tx), 1)));
  }

  private static LeiosFetch.Block block(int seed) {
    return new LeiosFetch.Block(eb(seed), List.of(new byte[] {(byte) seed}));
  }

  /**
   * Run a scripted (possibly hostile) producer: read the request, then send {@code replies}.
   * Returns the client's result.
   */
  private static List<LeiosFetch.Block> fetchAgainst(
      List<byte[]> request, Consumer<MuxChannel> replies) throws Exception {
    try (LoopbackMuxes muxes = new LoopbackMuxes()) {
      MuxChannel server = muxes.server.responderChannel(MiniProtocolId.LEIOS_FETCH);
      Thread.ofVirtual()
          .start(
              () -> {
                server.receive(LeiosFetch::decode);
                replies.accept(server);
              });
      return new LeiosFetchClient(muxes.client.channel(MiniProtocolId.LEIOS_FETCH), 5_000_000_000L)
          .fetchBlocks(request);
    }
  }

  @Test
  @Timeout(30)
  void extraBlocksBeyondTheRequestAreRejected() {
    // A flood of 1000 blocks for a 1-hash request: the pre-fix client returned all 1000.
    assertThrows(
        ProtocolException.class,
        () ->
            fetchAgainst(
                List.of(eb(0).id()),
                ch -> {
                  for (int i = 0; i < 1000; i++) {
                    ch.send(block(i % 250).encode());
                  }
                  ch.send(new LeiosFetch.NoMoreBlocks().encode());
                }));
  }

  @Test
  @Timeout(30)
  void duplicateBlockIsRejected() {
    assertThrows(
        ProtocolException.class,
        () ->
            fetchAgainst(
                List.of(eb(1).id(), eb(2).id()),
                ch -> {
                  ch.send(block(1).encode());
                  ch.send(block(1).encode());
                  ch.send(new LeiosFetch.NoMoreBlocks().encode());
                }));
  }

  @Test
  @Timeout(30)
  void aBlockThatWasNotRequestedIsRejected() {
    // Owner-approved stricter check: a block whose id matches no requested hash is a violation,
    // even inside the count bound.
    assertThrows(
        ProtocolException.class,
        () ->
            fetchAgainst(
                List.of(eb(9).id()),
                ch -> {
                  ch.send(block(10).encode());
                  ch.send(new LeiosFetch.NoMoreBlocks().encode());
                }));
  }

  @Test
  @Timeout(30)
  void moreTxsThanTheEbReferencesIsRejected() {
    List<byte[]> txs = new ArrayList<>();
    for (int i = 0; i < 10_000; i++) {
      txs.add(new byte[] {1});
    }
    assertThrows(
        ProtocolException.class,
        () ->
            fetchAgainst(
                List.of(eb(3).id()),
                ch -> {
                  ch.send(new LeiosFetch.Block(eb(3), txs).encode());
                  ch.send(new LeiosFetch.NoMoreBlocks().encode());
                }));
  }

  @Test
  @Timeout(30)
  void exactlyTheRequestedBlocksAreAccepted() throws Exception {
    List<LeiosFetch.Block> got =
        fetchAgainst(
            List.of(eb(4).id(), eb(5).id(), eb(6).id()),
            ch -> {
              ch.send(block(4).encode());
              ch.send(block(5).encode());
              ch.send(block(6).encode());
              ch.send(new LeiosFetch.NoMoreBlocks().encode());
            });
    assertEquals(3, got.size());
    assertArrayEquals(eb(4).id(), got.get(0).eb().id());
    assertArrayEquals(eb(6).id(), got.get(2).eb().id());
  }

  @Test
  @Timeout(30)
  void aProducerMissingSomeBlocksIsNotAnError() throws Exception {
    // LeiosFetchServer skips hashes it does not hold; fewer blocks than requested is honest.
    List<LeiosFetch.Block> got =
        fetchAgainst(
            List.of(eb(7).id(), eb(8).id()),
            ch -> {
              ch.send(block(8).encode());
              ch.send(new LeiosFetch.NoMoreBlocks().encode());
            });
    assertEquals(1, got.size());
  }
}
