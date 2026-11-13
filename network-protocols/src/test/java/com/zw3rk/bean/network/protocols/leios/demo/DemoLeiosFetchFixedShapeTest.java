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

import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * E32 nit: a store that states no {@code MsgLeiosBlockTxs} layout ({@link
 * DemoLeiosFetchServer.Store#fixedBlockTxsShape()} empty) falls back to the per-host registry; a
 * store that states one applies it to every peer, whatever the registry learned.
 */
final class DemoLeiosFetchFixedShapeTest {

  private static final DemoPoint POINT = new DemoPoint(9, new byte[32]);
  private static final List<DemoLeiosFetch.ChunkBitmap> BITMAPS =
      List.of(new DemoLeiosFetch.ChunkBitmap(0, 0x8000_0000_0000_0000L));

  private static final class FixedStore implements DemoLeiosFetchServer.Store {
    private final Optional<DemoLeiosFetch.BlockTxsShape> fixed;

    FixedStore(Optional<DemoLeiosFetch.BlockTxsShape> fixed) {
      this.fixed = fixed;
    }

    @Override
    public Optional<DemoLeiosFetch.Block> block(DemoPoint point) {
      return Optional.empty();
    }

    @Override
    public List<byte[]> txs(DemoPoint point, List<DemoLeiosFetch.ChunkBitmap> bitmaps) {
      return List.of(new byte[] {1, 2});
    }

    @Override
    public Optional<DemoLeiosFetch.BlockTxsShape> fixedBlockTxsShape() {
      return fixed;
    }
  }

  /** Serve one BlockTxs request from a store whose registry learned PUBLISHED for the peer. */
  private static DemoLeiosFetch.BlockTxsShape shapeServed(
      Optional<DemoLeiosFetch.BlockTxsShape> fixed) throws Exception {
    InetAddress lo = InetAddress.getLoopbackAddress();
    try (ServerSocket listener = new ServerSocket(0, 1, lo);
        Socket client = new Socket(lo, listener.getLocalPort());
        Socket server = listener.accept()) {
      Mux clientMux = new Mux(new StreamBearer(client.getInputStream(), client.getOutputStream()));
      Mux serverMux = new Mux(new StreamBearer(server.getInputStream(), server.getOutputStream()));
      clientMux.start();
      serverMux.start();
      AtomicBoolean running = new AtomicBoolean(true);
      try {
        MuxChannel responder = serverMux.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID);
        DemoLeiosFetchServer srv =
            new DemoLeiosFetchServer(
                responder,
                new FixedStore(fixed),
                "10.0.0.8:3001",
                ProtocolViolationLog.shared(),
                WireGeneration.W42);
        srv.replyShapes().observe("out 10.0.0.8:3001", DemoLeiosFetch.BlockTxsShape.PUBLISHED);
        Thread.ofVirtual().start(() -> srv.serve(running::get));
        MuxChannel fetch = clientMux.channel(DemoLeiosFetch.MINI_PROTOCOL_ID);
        fetch.send(new DemoLeiosFetch.BlockTxsRequest(POINT, BITMAPS).encode(WireGeneration.W42));
        return assertInstanceOf(
                DemoLeiosFetch.BlockTxs.class,
                DemoLeiosFetch.decode(fetch.receiveItem(), WireGeneration.W42))
            .shape();
      } finally {
        running.set(false);
        clientMux.close();
        serverMux.close();
      }
    }
  }

  @Test
  @Timeout(30)
  void aStoreThatStatesNoShapeFallsBackToTheRegistry() throws Exception {
    assertEquals(DemoLeiosFetch.BlockTxsShape.PUBLISHED, shapeServed(Optional.empty()));
  }

  @Test
  @Timeout(30)
  void aStoreThatStatesAShapeAppliesItListenerWide() throws Exception {
    assertEquals(
        DemoLeiosFetch.BlockTxsShape.TAG_PIN,
        shapeServed(Optional.of(DemoLeiosFetch.BlockTxsShape.TAG_PIN)));
  }
}
