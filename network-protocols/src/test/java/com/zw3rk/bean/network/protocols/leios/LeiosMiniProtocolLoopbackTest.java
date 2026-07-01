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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Loopback coverage for the provisional Leios N2N mini-protocol ids 16..19. */
final class LeiosMiniProtocolLoopbackTest {

  private Mux clientMux;
  private Mux serverMux;

  private void connect() throws IOException {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux =
        new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)), 0, Mux.N2N_PROTOCOLS);
    serverMux =
        new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)), 0, Mux.N2N_PROTOCOLS);
    clientMux.start();
    serverMux.start();
  }

  @AfterEach
  void tearDown() {
    if (clientMux != null) {
      clientMux.close();
    }
    if (serverMux != null) {
      serverMux.close();
    }
  }

  @Test
  @Timeout(15)
  void leiosAnnounceStreamsAnnouncementsOverMux() throws IOException {
    connect();
    ArrayDeque<LeiosAnnounce.BlockAnnouncement> announcements =
        new ArrayDeque<>(
            List.of(
                new LeiosAnnounce.BlockAnnouncement(10, filled(32, 0x10), 20),
                new LeiosAnnounce.BlockAnnouncement(11, filled(32, 0x11), 21)));
    Thread.ofVirtual()
        .start(
            new LeiosAnnounceServer(
                    serverMux.responderChannel(MiniProtocolId.LEIOS_ANNOUNCE),
                    () -> Optional.ofNullable(announcements.pollFirst()))
                ::run);

    List<LeiosAnnounce.BlockAnnouncement> received = new CopyOnWriteArrayList<>();
    new LeiosAnnounceClient(clientMux.channel(MiniProtocolId.LEIOS_ANNOUNCE), 1).run(received::add);

    assertEquals(2, received.size());
    assertArrayEquals(filled(32, 0x11), received.get(1).ebHash());
  }

  @Test
  @Timeout(15)
  void leiosVotesStreamsVotesOverMux() throws IOException {
    connect();
    LeiosVote v1 = new LeiosVote(100, filled(32, 0x20), 1, filled(48, 0x21));
    LeiosVote v2 = new LeiosVote(101, filled(32, 0x22), 2, filled(48, 0x23));
    ArrayDeque<LeiosVote> votes = new ArrayDeque<>(List.of(v1, v2));
    Thread.ofVirtual()
        .start(
            new LeiosVotesServer(
                    serverMux.responderChannel(MiniProtocolId.LEIOS_VOTES),
                    () -> Optional.ofNullable(votes.pollFirst()))
                ::run);

    List<LeiosVote> received = new CopyOnWriteArrayList<>();
    new LeiosVotesClient(clientMux.channel(MiniProtocolId.LEIOS_VOTES), 2).run(received::add);

    assertEquals(List.of(v1, v2), received);
  }

  @Test
  @Timeout(15)
  void leiosVotesClientRejectsPeerRequestNext() throws IOException {
    connect();
    Thread.ofVirtual()
        .start(
            () ->
                serverMux
                    .responderChannel(MiniProtocolId.LEIOS_VOTES)
                    .send(new LeiosVotes.RequestNext(1).encode()));

    ProtocolException ex =
        assertThrows(
            ProtocolException.class,
            () ->
                new LeiosVotesClient(clientMux.channel(MiniProtocolId.LEIOS_VOTES), 1)
                    .run(ignored -> {}));

    assertEquals("LeiosVotes client received RequestNext", ex.getMessage());
  }

  @Test
  @Timeout(15)
  void leiosBlockNotifyStreamsBothOfferKindsOverMux() throws IOException {
    connect();
    LeiosBlockNotify.BlockOffer ebOffer =
        new LeiosBlockNotify.BlockOffer(200, filled(32, 0x30), 300);
    LeiosBlockNotify.BlockTxsOffer txsOffer =
        new LeiosBlockNotify.BlockTxsOffer(201, filled(32, 0x31), 301);
    ArrayDeque<LeiosBlockNotify> offers = new ArrayDeque<>(List.of(ebOffer, txsOffer));
    Thread.ofVirtual()
        .start(
            new LeiosBlockNotifyServer(
                    serverMux.responderChannel(MiniProtocolId.LEIOS_BLOCK_NOTIFY),
                    () -> Optional.ofNullable(offers.pollFirst()))
                ::run);

    List<LeiosBlockNotify> received = new CopyOnWriteArrayList<>();
    new LeiosBlockNotifyClient(clientMux.channel(MiniProtocolId.LEIOS_BLOCK_NOTIFY), 1)
        .run(received::add);

    assertEquals(List.of(ebOffer, txsOffer), received);
  }

  @Test
  @Timeout(15)
  void leiosFetchServesBlocksAndBitmapSelectedTxsOverMux() throws IOException {
    connect();
    EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(filled(32, 0x40), 4)));
    LeiosFetch.Block block = new LeiosFetch.Block(eb, List.of(new byte[] {1}, new byte[] {2}));
    byte[] knownHash = eb.id();
    Thread.ofVirtual()
        .start(
            new LeiosFetchServer(
                    serverMux.responderChannel(MiniProtocolId.LEIOS_FETCH),
                    new LeiosFetchServer.Responder() {
                      @Override
                      public Optional<LeiosFetch.Block> block(byte[] ebHash) {
                        return Arrays.equals(knownHash, ebHash)
                            ? Optional.of(block)
                            : Optional.empty();
                      }

                      @Override
                      public List<byte[]> txs(byte[] ebHash, byte[] txIndexesBitmap) {
                        return Arrays.equals(knownHash, ebHash)
                                && Arrays.equals(new byte[] {(byte) 0b1010_0000}, txIndexesBitmap)
                            ? List.of(new byte[] {9}, new byte[] {8})
                            : List.of();
                      }
                    })
                ::run);

    LeiosFetchClient client = new LeiosFetchClient(clientMux.channel(MiniProtocolId.LEIOS_FETCH));
    List<LeiosFetch.Block> blocks = client.blocks(List.of(knownHash, filled(32, 0x41)));
    List<byte[]> txs = client.txs(knownHash, new byte[] {(byte) 0b1010_0000});
    client.done();

    assertEquals(1, blocks.size());
    assertEquals(eb, blocks.get(0).eb());
    assertEquals(2, txs.size());
    assertArrayEquals(new byte[] {9}, txs.get(0));
    assertArrayEquals(new byte[] {8}, txs.get(1));
  }

  @Test
  @Timeout(15)
  void leiosFetchRejectsMoreBlocksThanRequestedHashes() throws IOException {
    connect();
    LeiosFetch.Block block =
        new LeiosFetch.Block(
            new EndorserBlock(List.of(new EndorserBlock.TxRef(filled(32, 0x44), 3))),
            List.of(new byte[] {1}));
    Thread.ofVirtual()
        .start(
            () -> {
              var fetchChannel = serverMux.responderChannel(MiniProtocolId.LEIOS_FETCH);
              // consume request then reply with two blocks before NoMoreBlocks.
              fetchChannel.receive(LeiosFetch::decode);
              fetchChannel.send(block.encode());
              fetchChannel.send(block.encode());
              fetchChannel.send(new LeiosFetch.NoMoreBlocks().encode());
            });

    LeiosFetchClient client = new LeiosFetchClient(clientMux.channel(MiniProtocolId.LEIOS_FETCH));
    ProtocolException ex =
        assertThrows(
            ProtocolException.class, () -> client.blocks(List.of(filled(32, 0x55))));

    assertEquals(
        "peer returned more LeiosFetch.Block messages than requested hashes (1): 2>1",
        ex.getMessage());
  }

  @Test
  @Timeout(15)
  void leiosFetchBlocksUsesResponseDeadline() throws IOException {
    connect();
    LeiosFetchClient client =
        new LeiosFetchClient(
            clientMux.channel(MiniProtocolId.LEIOS_FETCH), Duration.ofMillis(5));

    MuxException ex =
        assertThrows(MuxException.class, () -> client.blocks(List.of(filled(32, 0x56))));

    assertTrue(ex.getMessage().contains("receive timed out"), ex.getMessage());
  }

  private static byte[] filled(int size, int value) {
    byte[] bytes = new byte[size];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }
}
