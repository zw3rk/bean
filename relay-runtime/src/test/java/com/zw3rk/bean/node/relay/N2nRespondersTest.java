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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.txsubmission2.TxConsumer;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Stage 0 (lode/plan/n2n-multipeer-diffusion.md): {@link N2nResponders} started on a mux must let a
 * peer <b>sync our chain and fetch our blocks</b> — the keystone of block diffusion. Drives the
 * real {@link ChainSyncClient} + {@link BlockFetchClient} against the bundle over two muxes wired
 * back-to-back: the peer rolls forward over every header (the latest of which is "our forged
 * block") then fetches the bodies. Models {@code ChainSyncServerTest}/{@code BlockFetchServerTest}.
 */
final class N2nRespondersTest {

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

  @Test
  void publicApiExposesOnlyTheReviewedResponderSeams() {
    List<Method> publicMethods =
        Arrays.stream(N2nResponders.class.getDeclaredMethods())
            .filter(method -> Modifier.isPublic(method.getModifiers()))
            .toList();

    assertEquals(
        4, publicMethods.size(), "node/internal behavior must not leak into the relay API");
    assertTrue(
        publicMethods.stream()
            .anyMatch(
                method ->
                    method.getName().equals("start")
                        && Arrays.equals(
                            method.getParameterTypes(),
                            new Class<?>[] {Mux.class, ChainReader.class, TxConsumer.class})));
    assertTrue(
        publicMethods.stream()
            .anyMatch(
                method ->
                    method.getName().equals("startKeepAlive")
                        && Arrays.equals(method.getParameterTypes(), new Class<?>[] {Mux.class})));
    assertTrue(
        publicMethods.stream().anyMatch(method -> method.getName().equals("endOnViolation")));
  }

  @Test
  @Timeout(15)
  void aPeerSyncsOurChainAndFetchesOurBlocksOverTheResponderBundle()
      throws IOException, InterruptedException {
    int n = 4; // the chain we serve; block n-1 stands in for "our just-forged tip"
    InMemoryChain chain = new InMemoryChain(n);

    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();

    // The whole responder bundle on the (outbound-style) server mux. null mempool ⇒ chain diffusion
    // only; the tx-consumer is covered by TxSubmission2LoopbackTest.
    N2nResponders.start(serverMux, chain, null);

    // The peer's ChainSync rolls forward over our whole chain.
    ChainSyncClient chainSync = new ChainSyncClient(clientMux.channel(MiniProtocolId.CHAIN_SYNC));
    assertInstanceOf(
        ChainSyncMessage.IntersectFound.class, chainSync.findIntersect(List.of(Point.ORIGIN)));
    assertInstanceOf(ChainSyncMessage.RollBackward.class, chainSync.requestNext()); // to the origin
    for (int i = 0; i < n; i++) {
      ChainSyncMessage.RollForward fwd =
          assertInstanceOf(ChainSyncMessage.RollForward.class, chainSync.requestNext());
      assertArrayEquals(chain.headers.get(i), fwd.header(), "header " + i + " served");
      assertEquals(n - 1, fwd.tip().blockNo(), "tip is our latest (forged) block");
    }

    // And the peer fetches the bodies — including our tip block.
    BlockFetchClient blockFetch =
        new BlockFetchClient(clientMux.channel(MiniProtocolId.BLOCK_FETCH));
    List<byte[]> fetched = blockFetch.fetchRange(chain.points.get(0), chain.points.get(n - 1));
    assertEquals(n, fetched.size(), "the peer fetched our whole chain");
    assertArrayEquals(
        new CborWriter().writeCborInCbor(chain.blocks.get(n - 1)).toByteArray(),
        fetched.get(n - 1),
        "our tip (forged) block diffused to the peer");
  }

  /** A small in-memory chain of {@code n} blocks (mirrors ChainSyncServerTest's). */
  private static final class InMemoryChain implements ChainReader {
    private final List<Point> points = new ArrayList<>();
    private final List<byte[]> headers = new ArrayList<>();
    private final List<byte[]> blocks = new ArrayList<>();

    InMemoryChain(int n) {
      for (int i = 0; i < n; i++) {
        byte[] hash = new byte[32];
        hash[31] = (byte) i;
        points.add(Point.at(100L * i, hash));
        headers.add(new CborWriter().writeBytes(("hdr" + i).getBytes()).toByteArray());
        blocks.add(new CborWriter().writeBytes(("blk" + i).getBytes()).toByteArray());
      }
    }

    @Override
    public Tip tip() {
      return new Tip(points.get(points.size() - 1), points.size() - 1);
    }

    @Override
    public Optional<Point> findIntersect(List<Point> candidates) {
      Point best = null;
      int bestIdx = -1;
      for (Point candidate : candidates) {
        if (candidate.isOrigin() && bestIdx < 0) {
          best = Point.ORIGIN;
        }
        int idx = points.indexOf(candidate);
        if (idx > bestIdx) {
          bestIdx = idx;
          best = candidate;
        }
      }
      return Optional.ofNullable(best);
    }

    @Override
    public Optional<ServedHeader> nextHeader(Point cursor) {
      int idx = cursor.isOrigin() ? -1 : points.indexOf(cursor);
      int next = idx + 1;
      if (idx < -1 || next >= points.size()) {
        return Optional.empty();
      }
      return Optional.of(new ServedHeader(points.get(next), headers.get(next)));
    }

    @Override
    public Optional<byte[]> block(Point point) {
      int idx = points.indexOf(point);
      return idx < 0 ? Optional.empty() : Optional.of(blocks.get(idx));
    }
  }
}
