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
package com.zw3rk.bean.network.protocols.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import java.net.Socket;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The public inbound listener's body half: a {@link InboundN2nListener.LeiosVoteSource} that
 * implements {@code block}/{@code txs} gets its EB body and closure fetched by a W42 client, in
 * the {@code MsgLeiosBlockTxs} layout the source names; a source that does not keeps the empty
 * hold byte for byte.
 */
final class InboundN2nListenerLeiosBodySeamTest {

  private static final byte[] TX0 = {1, 2, 3};
  private static final byte[] TX1 = {4, 5};
  private static final DemoLeiosFetch.Block EB =
      new DemoLeiosFetch.Block(
          List.of(
              new DemoLeiosFetch.TxRef(Blake2b.hash256(TX0), TX0.length),
              new DemoLeiosFetch.TxRef(Blake2b.hash256(TX1), TX1.length)));
  private static final long SLOT = 77;

  /** Parks the notify half; serves {@link #EB} and its two transactions. */
  private static class BodySource implements InboundN2nListener.LeiosVoteSource {
    final AtomicReference<long[][]> lastBitmaps = new AtomicReference<>();

    @Override
    public RawSource newSubscription() {
      Object park = new Object();
      return () -> {
        synchronized (park) {
          park.wait();
        }
        throw new IllegalStateException("unreachable");
      };
    }

    @Override
    public Optional<byte[]> block(long slot, byte[] ebHash) {
      return slot == SLOT && java.util.Arrays.equals(ebHash, EB.computeEbHash())
          ? Optional.of(EB.encode(WireGeneration.W42))
          : Optional.empty();
    }

    @Override
    public List<byte[]> txs(long slot, byte[] ebHash, long[][] chunkBitmaps) {
      lastBitmaps.set(chunkBitmaps);
      return List.of(TX0, TX1);
    }
  }

  private static final class PublishedSource extends BodySource {
    @Override
    public Optional<BlockTxsShape> blockTxsShape() {
      return Optional.of(BlockTxsShape.PUBLISHED);
    }
  }

  private static final class VotesOnly implements InboundN2nListener.LeiosVoteSource {
    @Override
    public RawSource newSubscription() {
      return new BodySource().newSubscription();
    }
  }

  /** A broken source: both body calls throw. */
  private static final class FaultySource implements InboundN2nListener.LeiosVoteSource {
    @Override
    public RawSource newSubscription() {
      return new BodySource().newSubscription();
    }

    @Override
    public Optional<byte[]> block(long slot, byte[] ebHash) {
      throw new IllegalStateException("source fault");
    }

    @Override
    public List<byte[]> txs(long slot, byte[] ebHash, long[][] chunkBitmaps) {
      throw new IllegalStateException("source fault");
    }
  }

  private static final DemoLeiosFetch.ChunkBitmap CHUNK0 =
      new DemoLeiosFetch.ChunkBitmap(0, 0xC000_0000_0000_0000L);

  private static void withFetchChannel(
      InboundN2nListener.LeiosVoteSource source, ThrowingConsumer body) throws Exception {
    InboundN2nListener.Settings settings =
        new InboundN2nListener.Settings(
                0, 2, 1, false, false, false, true, 32, false, List.of(), false,
                Optional.empty(), Optional.of(source))
            .withLeiosWire(InboundN2nListener.LeiosWire.W42);
    try (N2nResponderSession listener =
        InboundN2nListener.open(settings, InboundN2nListenerLeiosLayerTestChain.empty())) {
      listener.start();
      try (Socket socket = new Socket("localhost", listener.port())) {
        Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        try {
          mux.start();
          assertInstanceOf(
              HandshakeResult.Accepted.class,
              HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), 2));
          body.accept(mux.channel(DemoLeiosFetch.MINI_PROTOCOL_ID));
        } finally {
          mux.close();
        }
      }
    }
  }

  private interface ThrowingConsumer {
    void accept(MuxChannel channel) throws Exception;
  }

  @Test
  @Timeout(30)
  void aW42ClientFetchesBodyAndClosureInTheTagPinShapeByDefault() throws Exception {
    BodySource source = new BodySource();
    withFetchChannel(
        source,
        ch -> {
          var point = new DemoPoint(SLOT, EB.computeEbHash());
          ch.send(new DemoLeiosFetch.BlockRequest(point).encode(WireGeneration.W42));
          var block =
              assertInstanceOf(
                  DemoLeiosFetch.Block.class,
                  DemoLeiosFetch.decode(ch.receiveItem(), WireGeneration.W42));
          assertArrayEquals(EB.computeEbHash(), block.computeEbHash());

          ch.send(
              new DemoLeiosFetch.BlockTxsRequest(point, List.of(CHUNK0))
                  .encode(WireGeneration.W42));
          var txs =
              assertInstanceOf(
                  DemoLeiosFetch.BlockTxs.class,
                  DemoLeiosFetch.decode(ch.receiveItem(), WireGeneration.W42));
          assertEquals(DemoLeiosFetch.BlockTxsShape.TAG_PIN, txs.shape());
          assertNull(txs.point());
          assertArrayEquals(TX0, txs.txs().get(0));
          assertArrayEquals(TX1, txs.txs().get(1));
        });
    assertArrayEquals(new long[] {0, 0xC000_0000_0000_0000L}, source.lastBitmaps.get()[0]);
  }

  @Test
  @Timeout(30)
  void aSourceNamingThePublishedShapeEchoesPointAndBitmaps() throws Exception {
    withFetchChannel(
        new PublishedSource(),
        ch -> {
          var point = new DemoPoint(SLOT, EB.computeEbHash());
          ch.send(
              new DemoLeiosFetch.BlockTxsRequest(point, List.of(CHUNK0))
                  .encode(WireGeneration.W42));
          var txs =
              assertInstanceOf(
                  DemoLeiosFetch.BlockTxs.class,
                  DemoLeiosFetch.decode(ch.receiveItem(), WireGeneration.W42));
          assertEquals(DemoLeiosFetch.BlockTxsShape.PUBLISHED, txs.shape());
          assertArrayEquals(EB.computeEbHash(), txs.point().ebHash());
          assertEquals(List.of(CHUNK0), txs.bitmaps());
          assertArrayEquals(TX1, txs.txs().get(1));
        });
  }

  @Test
  @Timeout(30)
  void aVotesOnlySourceKeepsTheEmptyBodyHalf() throws Exception {
    withFetchChannel(
        new VotesOnly(),
        ch -> {
          var point = new DemoPoint(SLOT, EB.computeEbHash());
          // A miss is skipped (no reply); the stream stays alive for the next request.
          ch.send(new DemoLeiosFetch.BlockRequest(point).encode(WireGeneration.W42));
          MuxException timedOut =
              assertThrows(
                  MuxException.class, () -> ch.receiveItem(Duration.ofMillis(400).toNanos()));
          assertTrue(timedOut.getMessage().contains("timed out"), timedOut.getMessage());
          ch.send(
              new DemoLeiosFetch.BlockTxsRequest(point, List.of(CHUNK0))
                  .encode(WireGeneration.W42));
          var txs =
              assertInstanceOf(
                  DemoLeiosFetch.BlockTxs.class,
                  DemoLeiosFetch.decode(ch.receiveItem(), WireGeneration.W42));
          assertTrue(txs.txs().isEmpty());
        });
  }

  @Test
  @Timeout(30)
  void aSourceFaultIsAMissNotAViolationChargedToThePeer() throws Exception {
    withFetchChannel(
        new FaultySource(),
        ch -> {
          var point = new DemoPoint(SLOT, EB.computeEbHash());
          ch.send(new DemoLeiosFetch.BlockRequest(point).encode(WireGeneration.W42));
          MuxException timedOut =
              assertThrows(
                  MuxException.class, () -> ch.receiveItem(Duration.ofMillis(400).toNanos()));
          assertTrue(timedOut.getMessage().contains("timed out"), timedOut.getMessage());
          // The fetch stream survived the faulting block() and answers the next request.
          ch.send(
              new DemoLeiosFetch.BlockTxsRequest(point, List.of(CHUNK0))
                  .encode(WireGeneration.W42));
          var txs =
              assertInstanceOf(
                  DemoLeiosFetch.BlockTxs.class,
                  DemoLeiosFetch.decode(ch.receiveItem(), WireGeneration.W42));
          assertTrue(txs.txs().isEmpty());
        });
  }
}
