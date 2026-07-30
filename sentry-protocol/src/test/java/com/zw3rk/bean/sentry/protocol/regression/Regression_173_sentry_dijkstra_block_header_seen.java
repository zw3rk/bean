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
package com.zw3rk.bean.sentry.protocol.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchServer;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncServer;
import com.zw3rk.bean.network.protocols.handshake.HandshakeServer;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveServer;
import com.zw3rk.bean.sentry.event.SentryPayload;
import com.zw3rk.bean.sentry.protocol.CaptureConfig;
import com.zw3rk.bean.sentry.protocol.CaptureState;
import com.zw3rk.bean.sentry.protocol.CollectingSentryEventSink;
import com.zw3rk.bean.sentry.protocol.LoopbackServer;
import com.zw3rk.bean.sentry.protocol.Network;
import com.zw3rk.bean.sentry.protocol.PeerSelectionOutbound;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression for #173: on the magic-164 (Leios) testnet the followed tip is <b>Dijkstra</b>. The
 * sentry's outbound capture path gated header emission on {@code !header.isConway()} — so every
 * Dijkstra roll-forward fell through the guard and {@code block_header_seen} was <b>never</b>
 * emitted for the Leios chain. The observatory therefore showed no leios blocks (empty {@code
 * /v1/chain?network=leios}).
 *
 * <p>This is the same bug CLASS as #133 (a Dijkstra header wrongly skipped behind an {@code
 * isConway()}-only gate). The fix opens the gate to {@link BlockHeader#isParsed()} (Conway
 * <em>or</em> Dijkstra — both carry the 10-field Praos header a follower reads), so a current
 * Dijkstra tip is captured like any Conway one.
 *
 * <p>The test drives the retained provider-backed production path ({@link PeerSelectionOutbound})
 * over a real loopback socket: a fake peer serves a genuine captured Dijkstra ranking-block header
 * (rb-81117) over ChainSync, and the sentry must emit {@code block_header_seen} for it. Pre-fix
 * this asserts <em>nothing</em> is emitted (the header is skipped); post-fix the Dijkstra header's
 * {@code block_header_seen} appears with the header's real slot.
 */
final class Regression_173_sentry_dijkstra_block_header_seen {

  @Test
  @Timeout(30)
  void followingADijkstraTipEmitsBlockHeaderSeen() throws InterruptedException {
    byte[] rawDijkstraBlock = readFixture("/leios/rb-81117-dijkstra.cbor");
    BlockView view = BlockView.decode(rawDijkstraBlock);
    // Sanity: the fixture really is a Dijkstra (Leios) block, not a Conway one — otherwise the test
    // would pass even against the buggy isConway()-only gate and prove nothing.
    assertTrue(view.isDijkstra(), "fixture must be a Dijkstra ranking block");
    assertTrue(view.header().isDijkstra(), "its header must decode as Dijkstra (era index)");

    DijkstraChain chain = new DijkstraChain(rawDijkstraBlock);
    long magic = 164L; // Leios/Musashi network magic

    try (LoopbackServer peer =
        LoopbackServer.start(
            serverMux -> {
              Thread.ofVirtual()
                  .start(
                      () -> {
                        try {
                          HandshakeServer.respond(
                              serverMux.responderChannel(MiniProtocolId.HANDSHAKE), magic);
                        } catch (RuntimeException ignored) {
                          // torn down at end of test
                        }
                      });
              Thread.ofVirtual()
                  .start(
                      new KeepAliveServer(serverMux.responderChannel(MiniProtocolId.KEEP_ALIVE))
                          ::run);
              Thread.ofVirtual()
                  .start(
                      new ChainSyncServer(
                              serverMux.responderChannel(MiniProtocolId.CHAIN_SYNC), chain)
                          ::run);
              Thread.ofVirtual()
                  .start(
                      new BlockFetchServer(
                              serverMux.responderChannel(MiniProtocolId.BLOCK_FETCH), chain)
                          ::run);
            })) {

      CollectingSentryEventSink sink = new CollectingSentryEventSink();
      try (PeerSelectionOutbound outbound =
          new PeerSelectionOutbound(
              Network.of("leios", magic),
              List.of(peer.address()),
              /* targetPeers= */ 1,
              5_000,
              60_000,
              /* peerSharing= */ false,
              new byte[] {1, 2, 3},
              "k",
              sink,
              CaptureState.create(1000, 1000),
              CaptureConfig.lightId(),
              /* knownSet= */ null,
              /* bodyCoordinator= */ null,
              List.of())) {
        outbound.start();

        awaitTrue(
            () -> sink.firstOfKind("peer_handshake_complete").isPresent(),
            "the provider peer must complete its owner-visible handshake");
        assertTrue(
            chain.awaitPositioned(),
            "the provider must park at the synthetic tip before the fixture is revealed");
        awaitTrue(
            () -> outbound.activePeers() == 1,
            "the positioned provider peer must become active before the fixture is revealed");
        chain.reveal();

        SentryPayload.BlockHeaderSeen seen = null;
        for (int i = 0; i < 300 && seen == null; i++) {
          seen = (SentryPayload.BlockHeaderSeen) sink.firstOfKind("block_header_seen").orElse(null);
          if (seen == null) {
            Thread.sleep(50);
          }
        }
        assertTrue(
            seen != null,
            "a Dijkstra header must not be skipped — the sentry must emit block_header_seen");
        assertEquals(
            view.header().slot(),
            seen.slotNo(),
            "the emitted header-seen is the captured Dijkstra header (its real slot)");
      }
    }
  }

  private static byte[] readFixture(String path) {
    try (var in =
        Regression_173_sentry_dijkstra_block_header_seen.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IOException("missing fixture: " + path);
      }
      return in.readAllBytes();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static void awaitTrue(BooleanSupplier condition, String message)
      throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
      Thread.sleep(25);
    }
    assertTrue(condition.getAsBoolean(), message);
  }

  /**
   * A one-block {@link ChainReader} that reveals a real captured Dijkstra ranking block only after
   * {@link #reveal()} — so the follower first positions at a synthetic tip (never decoded), then
   * rolls forward to the Dijkstra block. Mirrors the shared Conway {@code FixtureChain}, but wraps
   * the Dijkstra header in the {@code ns8} envelope with the Dijkstra era index.
   */
  private static final class DijkstraChain implements ChainReader {
    private final Point tipPoint;
    private final byte[] tipHeader;
    private final Point fixturePoint;
    private final byte[] fixtureNs8Header;
    private final byte[] fixtureBlock;
    private final CountDownLatch positionedAtSyntheticTip = new CountDownLatch(1);
    private volatile boolean revealed = false;

    DijkstraChain(byte[] fixtureBlock) {
      this.fixtureBlock = fixtureBlock;
      BlockView v = BlockView.decode(fixtureBlock);
      this.fixturePoint = Point.at(v.header().slot(), v.headerHash());
      this.fixtureNs8Header = ns8(BlockHeader.DIJKSTRA_ERA, v.headerCbor());
      byte[] h0 = new byte[32];
      h0[31] = 1;
      this.tipPoint = Point.at(Math.max(0, v.header().slot() - 1), h0);
      this.tipHeader = new CborWriter().writeBytes("synthetic-tip".getBytes()).toByteArray();
    }

    /** Wrap a bare Dijkstra header in the ns8 envelope ChainSync's RollForward carries. */
    private static byte[] ns8(int eraIndex, byte[] innerHeader) {
      return new CborWriter()
          .writeArrayHeader(2)
          .writeUInt(eraIndex)
          .writeCborInCbor(innerHeader)
          .toByteArray();
    }

    void reveal() {
      revealed = true;
    }

    boolean awaitPositioned() throws InterruptedException {
      return positionedAtSyntheticTip.await(10, TimeUnit.SECONDS);
    }

    @Override
    public Tip tip() {
      return revealed ? new Tip(fixturePoint, 2) : new Tip(tipPoint, 1);
    }

    @Override
    public Optional<Point> findIntersect(List<Point> candidates) {
      for (Point c : candidates) {
        if (c.equals(tipPoint) || (revealed && c.equals(fixturePoint))) {
          return Optional.of(c);
        }
      }
      for (Point c : candidates) {
        if (c.isOrigin()) {
          return Optional.of(Point.ORIGIN);
        }
      }
      return Optional.empty();
    }

    @Override
    public Optional<ServedHeader> nextHeader(Point cursor) {
      if (cursor.isOrigin()) {
        return Optional.of(new ServedHeader(tipPoint, tipHeader));
      }
      if (cursor.equals(tipPoint) && revealed) {
        return Optional.of(new ServedHeader(fixturePoint, fixtureNs8Header));
      }
      if (cursor.equals(tipPoint)) {
        positionedAtSyntheticTip.countDown();
      }
      return Optional.empty();
    }

    @Override
    public Optional<byte[]> block(Point point) {
      return point.equals(fixturePoint) ? Optional.of(fixtureBlock) : Optional.empty();
    }
  }
}
