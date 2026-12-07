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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * C28: the transaction bytes a fetch peer serves under an Endorser Block must be the bytes the EB
 * references. The EB id commits only to the reference map, so the client binds each served entry to
 * its reference: Blake2b-256 of the served bytes is the reference hash and their length is the
 * reference size.
 *
 * <p>Rule: ouroboros-consensus {@code 7db3f7c0}, {@code LeiosDemoLogic.hs:1217-1248} ({@code
 * checkJobSize} refuses a byte-size mismatch, {@code ingestJob} a hash mismatch), with {@code
 * hashLeiosTx} ({@code LeiosDemoTypes.hs:985-987}) hashing the served bytes.
 */
final class LeiosFetchClientBindingTest {

  private static EndorserBlock ebFor(List<byte[]> txs) {
    return new EndorserBlock(
        txs.stream().map(t -> new EndorserBlock.TxRef(Blake2b.hash256(t), t.length)).toList());
  }

  private static List<LeiosFetch.Block> fetch(LeiosFetch.Block served) throws Exception {
    Consumer<MuxChannel> replies =
        ch -> {
          ch.send(served.encode());
          ch.send(new LeiosFetch.NoMoreBlocks().encode());
        };
    try (LoopbackMuxes muxes = new LoopbackMuxes()) {
      MuxChannel server = muxes.server.responderChannel(MiniProtocolId.LEIOS_FETCH);
      Thread.ofVirtual()
          .start(
              () -> {
                server.receive(LeiosFetch::decode);
                replies.accept(server);
              });
      return new LeiosFetchClient(muxes.client.channel(MiniProtocolId.LEIOS_FETCH), 5_000_000_000L)
          .fetchBlocks(List.of(served.eb().id()));
    }
  }

  private static final List<byte[]> TXS = List.of(new byte[] {1, 2, 3}, new byte[] {4, 5, 6, 7});

  @Test
  @Timeout(30)
  void substitutedTxBytesAreRejected() {
    EndorserBlock eb = ebFor(TXS);
    // Same length as the referenced tx, different content: only the hash check can catch it.
    List<byte[]> served = List.of(TXS.get(0), new byte[] {9, 9, 9, 9});
    assertThrows(ProtocolException.class, () -> fetch(new LeiosFetch.Block(eb, served)));
  }

  @Test
  @Timeout(30)
  void aTxOfTheWrongSizeIsRejected() {
    // The reference claims 3 bytes for the hash of {1,2,3}; the peer serves 4 bytes.
    EndorserBlock eb =
        new EndorserBlock(
            List.of(new EndorserBlock.TxRef(Blake2b.hash256(new byte[] {1, 2, 3, 0}), 3)));
    assertThrows(
        ProtocolException.class,
        () -> fetch(new LeiosFetch.Block(eb, List.of(new byte[] {1, 2, 3, 0}))));
  }

  @Test
  @Timeout(30)
  void matchingTxsAreAccepted() throws Exception {
    List<LeiosFetch.Block> got = fetch(new LeiosFetch.Block(ebFor(TXS), TXS));
    assertEquals(1, got.size());
    assertEquals(2, got.get(0).txs().size());
    assertArrayEquals(TXS.get(1), got.get(0).txs().get(1));
  }

  @Test
  @Timeout(30)
  void aMatchingPrefixOfTheTxsIsAccepted() throws Exception {
    List<LeiosFetch.Block> got = fetch(new LeiosFetch.Block(ebFor(TXS), List.of(TXS.get(0))));
    assertEquals(1, got.get(0).txs().size());
  }

  private static List<byte[]> fetchTxs(List<byte[]> served, List<Integer> indices)
      throws Exception {
    try (LoopbackMuxes muxes = new LoopbackMuxes()) {
      MuxChannel server = muxes.server.responderChannel(MiniProtocolId.LEIOS_FETCH);
      Thread.ofVirtual()
          .start(
              () -> {
                server.receive(LeiosFetch::decode);
                server.send(new LeiosFetch.BlockTxs(served).encode());
              });
      return new LeiosFetchClient(muxes.client.channel(MiniProtocolId.LEIOS_FETCH), 5_000_000_000L)
          .fetchTxs(new byte[32], indices);
    }
  }

  // AD107 (+): a reply with as many (or fewer) txs as requested is returned.
  @Test
  @Timeout(30)
  void fetchTxsWithinTheRequestedCountIsAccepted() throws Exception {
    assertEquals(2, fetchTxs(TXS, List.of(0, 1)).size());
    assertEquals(1, fetchTxs(List.of(TXS.get(0)), List.of(0, 1)).size());
  }

  // AD107 (-) and regression: more txs than indices requested is a protocol fault.
  @Test
  @Timeout(30)
  void fetchTxsBeyondTheRequestedCountIsRejected() {
    assertThrows(ProtocolException.class, () -> fetchTxs(TXS, List.of(0)));
  }
}
