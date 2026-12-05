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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch.Block;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch.BlockRequest;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch.BlockTxs;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch.BlockTxsRequest;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch.ChunkBitmap;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch.Done;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch.TxRef;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The W49 serve path end to end over a loopback mux: a {@code MsgLeiosBlockTxsRequest} carrying
 * the frozen sparse bitmap is answered with the tag-pin {@code MsgLeiosBlockTxs} holding exactly
 * the requested transactions in requested order, and a {@code MsgLeiosBlockRequest} with the
 * CBOR-in-CBOR {@code MsgLeiosBlock} (leiosfetch.cddl; consensus #2541).
 */
final class DemoLeiosFetchW49ServeTest {

  private Mux clientMux;
  private Mux serverMux;

  @AfterEach
  void tearDown() {
    if (clientMux != null) {
      clientMux.close();
    }
    if (serverMux != null) {
      serverMux.close();
    }
  }

  private static byte[] filled(int length, int value) {
    byte[] b = new byte[length];
    java.util.Arrays.fill(b, (byte) value);
    return b;
  }

  @Test
  @Timeout(15)
  void w49RequestIsServedWithTheFrozenShapes() throws Exception {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();

    DemoPoint point = new DemoPoint(9, filled(32, 0xAB));
    List<byte[]> bodies = List.of(new byte[] {1, 2}, new byte[] {3}, new byte[] {4, 5, 6});
    Block eb =
        new Block(
            List.of(
                new TxRef(filled(32, 0x01), 2),
                new TxRef(filled(32, 0x02), 1),
                new TxRef(filled(32, 0x03), 3)));
    DemoLeiosFetchServer.Store store =
        new DemoLeiosFetchServer.Store() {
          @Override
          public Optional<Block> block(DemoPoint p) {
            return p.equals(point) ? Optional.of(eb) : Optional.empty();
          }

          @Override
          public List<byte[]> txs(DemoPoint p, List<ChunkBitmap> bitmaps) {
            if (!p.equals(point)) {
              return List.of();
            }
            return DemoLeiosFetch.selectedIndices(bitmaps).stream().map(bodies::get).toList();
          }
        };

    AtomicReference<Throwable> serverFailure = new AtomicReference<>();
    Thread server =
        Thread.ofVirtual()
            .start(
                () -> {
                  try {
                    new DemoLeiosFetchServer(
                            serverMux.responderChannel(MiniProtocolId.LEIOS_FETCH),
                            store,
                            "test",
                            ProtocolViolationLog.shared(),
                            WireGeneration.W49)
                        .serve(() -> true);
                  } catch (Throwable t) {
                    serverFailure.set(t);
                  }
                });

    MuxChannel client = clientMux.channel(MiniProtocolId.LEIOS_FETCH);
    // Request txs 0 and 2 (bitmap 0xA0…): the reply must hold exactly those two, in order.
    List<ChunkBitmap> bitmaps = List.of(new ChunkBitmap(0, 0xA000_0000_0000_0000L));
    client.send(new BlockRequest(point).encode(WireGeneration.W49));
    Block servedEb =
        assertInstanceOf(
            Block.class,
            DemoLeiosFetch.decode(client.receiveItem(), WireGeneration.W49));
    assertArrayEquals(eb.ebBytes(), servedEb.ebBytes(), "served verbatim, tag-24 framed");
    assertEquals(eb.references(), servedEb.references());

    client.send(new BlockTxsRequest(point, bitmaps).encode(WireGeneration.W49));
    BlockTxs served =
        assertInstanceOf(
            BlockTxs.class,
            DemoLeiosFetch.decode(client.receiveItem(), WireGeneration.W49));
    assertEquals(2, served.txs().size());
    assertArrayEquals(new byte[] {1, 2}, served.txs().get(0));
    assertArrayEquals(new byte[] {4, 5, 6}, served.txs().get(1));
    assertEquals(
        DemoLeiosFetch.BlockTxsShape.TAG_PIN, served.shape(), "W49 serves the tag pin only");

    client.send(new Done().encode(WireGeneration.W49));
    server.join(10_000);
    if (serverFailure.get() != null) {
      throw new AssertionError("serve thread failed", serverFailure.get());
    }
  }
}
