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
package com.zw3rk.bean.sentry.protocol;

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
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Deterministic S3/S4 capture over a real socket: the fake peer serves one real Conway block (the
 * ported {@code preview-conway-block.cbor} fixture) over ChainSync + BlockFetch. The sentry follows
 * from the tip, and when the block is revealed it emits {@code block_header_seen} (with the real
 * header fields) and {@code block_body_seen} with the body hash verified at the edge (OK).
 */
final class SentryBlockCaptureTest {

  @Test
  @Timeout(30)
  void capturesHeaderAndBodyWithVerifiedBodyHash() throws InterruptedException {
    byte[] fixture = readFixture();
    BlockView view = BlockView.decode(fixture);
    FixtureChain chain = new FixtureChain(fixture);
    long magic = Network.PREVIEW.magic();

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
      AtomicBoolean running = new AtomicBoolean(true);
      SentryFollower follower =
          new SentryFollower(
              Network.PREVIEW,
              sink,
              new byte[] {1, 2, 3},
              "k",
              SentryConnector.tcp(5_000),
              CaptureState.create(1000, 1000),
              CaptureConfig.lightBody());
      Thread.ofVirtual().start(() -> follower.follow(peer.address(), running::get));

      try {
        Thread.sleep(1_200); // let the sentry position at the synthetic tip, then reveal the block
        chain.reveal();

        SentryPayload.BlockBodySeen body = null;
        for (int i = 0; i < 300 && body == null; i++) {
          body =
              (SentryPayload.BlockBodySeen)
                  sink.payloads.stream()
                      .filter(p -> p instanceof SentryPayload.BlockBodySeen)
                      .findFirst()
                      .orElse(null);
          Thread.sleep(50);
        }
        assertTrue(
            sink.payloads.stream().anyMatch(p -> p instanceof SentryPayload.BlockHeaderSeen),
            "the sentry must capture the block header");
        assertTrue(body != null, "the sentry must capture the block body");
        assertEquals(
            SentryPayload.VerifyStatus.OK,
            body.bodyHashVerified(),
            "the edge verifies the body hashes to the header's committed body hash");
        assertEquals(view.header().slot(), body.slotNo());
      } finally {
        running.set(false);
      }
    }
  }

  private static byte[] readFixture() {
    try (var in = SentryBlockCaptureTest.class.getResourceAsStream("/block/preview-conway-block.cbor")) {
      return in.readAllBytes();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Wrap a bare Conway header in the ns8 envelope ChainSync's RollForward carries. */
  private static byte[] ns8(int eraIndex, byte[] innerHeader) {
    return new CborWriter().writeArrayHeader(2).writeUInt(eraIndex).writeCborInCbor(innerHeader).toByteArray();
  }

  /**
   * A one-block chain that reveals the fixture only after {@link #reveal()} — so the sentry first
   * positions at a synthetic tip (never decoded), then rolls forward to the real block. Avoids the
   * race where the sentry would position directly at the fixture (its tip) and skip it.
   */
  private static final class FixtureChain implements ChainReader {
    private final Point tipPoint;
    private final byte[] tipHeader;
    private final Point fixturePoint;
    private final byte[] fixtureNs8Header;
    private final byte[] fixtureBlock;
    private volatile boolean revealed = false;

    FixtureChain(byte[] fixtureBlock) {
      this.fixtureBlock = fixtureBlock;
      BlockView view = BlockView.decode(fixtureBlock);
      this.fixturePoint = Point.at(view.header().slot(), view.headerHash());
      this.fixtureNs8Header = ns8(BlockHeader.CONWAY_ERA, view.headerCbor());
      byte[] h0 = new byte[32];
      h0[31] = 1;
      this.tipPoint = Point.at(Math.max(0, view.header().slot() - 1), h0);
      this.tipHeader = new CborWriter().writeBytes("synthetic-tip".getBytes()).toByteArray();
    }

    void reveal() {
      revealed = true;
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
      return Optional.empty();
    }

    @Override
    public Optional<byte[]> block(Point point) {
      return point.equals(fixturePoint) ? Optional.of(fixtureBlock) : Optional.empty();
    }
  }
}
