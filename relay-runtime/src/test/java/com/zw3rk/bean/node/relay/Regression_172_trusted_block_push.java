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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.node.relay.RelayChainFixtures.Blk;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression #172 (SW-2) — the trusted forge-time producer&rarr;relay block PUSH. The producer's
 * pull-based first hop (RollForward-announce + BlockFetch pull, ~70&ndash;335 ms) is cut to a
 * ~one-way push over the ALREADY-authenticated relay-auth duplex: the instant a block is forged
 * bean pushes header+body down the {@link MiniProtocolId#RELAY_BLOCK_PUSH} channel, and the relay
 * (which trusts bean on the auth channel) ingests it straight into its served window and fans it
 * out — no pull round trip. Composes with #169 (the {@code PendingHeaderBuffer}/feed already holds
 * the forged header+body at forge-time).
 *
 * <p>Drives the real {@link RelayBlockPushServer} + {@link RelayBlockPushClient} over an in-process
 * loopback mux (deterministic, no live network). Asserts:
 *
 * <ul>
 *   <li>(a) a pushed block is ingested into the relay's served window with NO ChainSync/BlockFetch
 *       round trip;
 *   <li>(b) the ingested block is byte-identical to the pulled version (same {@code ns8Header} +
 *       {@code cardanoBlock} bytes the pull path stores);
 *   <li>(c) the pull ingest still works and interoperates on the same served window (the public
 *       fan-out reads it unchanged);
 *   <li>(d) the SW-2 flag is default-OFF, so with it off the window is filled purely by pull,
 *       byte-for-byte as before.
 * </ul>
 */
final class Regression_172_trusted_block_push {

  /** Both ends must admit the bean-custom push id (0x5250) — outside the default ≤10 mux range. */
  private static final Set<Integer> PUSH_PROTOCOLS =
      Set.of(MiniProtocolId.RELAY_BLOCK_PUSH.number());

  private Mux producerMux; // the producer (initiator) side of the authenticated duplex
  private Mux relayMux; // the relay (responder) side
  private final AtomicBoolean running = new AtomicBoolean(true);

  @AfterEach
  void tearDown() {
    running.set(false);
    if (producerMux != null) {
      producerMux.close();
    }
    if (relayMux != null) {
      relayMux.close();
    }
  }

  /**
   * A fresh in-process duplex mux pair, both admitting RELAY_BLOCK_PUSH (as the auth duplex does).
   */
  private void connectLoopback() throws IOException {
    PipedInputStream producerIn = new PipedInputStream(1 << 20);
    PipedInputStream relayIn = new PipedInputStream(1 << 20);
    producerMux =
        new Mux(
            new StreamBearer(producerIn, new PipedOutputStream(relayIn)),
            Mux.DEFAULT_WRITE_TIMEOUT_MILLIS,
            PUSH_PROTOCOLS);
    relayMux =
        new Mux(
            new StreamBearer(relayIn, new PipedOutputStream(producerIn)),
            Mux.DEFAULT_WRITE_TIMEOUT_MILLIS,
            PUSH_PROTOCOLS);
    producerMux.start();
    relayMux.start();
  }

  /** Start the relay's push responder ingesting into {@code window} on its own virtual thread. */
  private void startRelayPushServer(WindowedChainReader window) {
    Thread.ofVirtual()
        .start(
            new RelayBlockPushServer(
                    relayMux.responderChannel(MiniProtocolId.RELAY_BLOCK_PUSH), window)
                ::run);
  }

  // ---- (a) + (b): push ingests into the served window, byte-identical, no pull round trip -------

  @Test
  @Timeout(15)
  void pushedBlockIsIngestedWithoutAPullRoundTripAndIsByteIdentical() throws IOException {
    connectLoopback();
    List<Blk> chain = RelayChainFixtures.chain(3);
    WindowedChainReader relayWindow = new WindowedChainReader(1024, 1024);
    WindowedChainReader pullReference = new WindowedChainReader(1024, 1024); // filled via PULL
    startRelayPushServer(relayWindow);

    MuxChannel push = producerMux.channel(MiniProtocolId.RELAY_BLOCK_PUSH);
    for (Blk blk : chain) {
      // (a) ONE push message carries the whole block — the relay ingests it with no RollForward /
      // BlockFetch exchange. The ack is the addBlock verdict (block is already fannable by now).
      push.send(RelayBlockPush.pushBlock(blk.ns8Header(), blk.body()));
      assertTrue(
          push.receive(RelayBlockPush::decodeAck, Duration.ofSeconds(5).toNanos()),
          "the relay accepted the linking push");
      // The reference window is filled by the equivalent PULL ingest (what N2nFollowEngine builds).
      assertTrue(pullReference.addBlock(blk.followBlock()));
    }

    assertEquals(3, relayWindow.headerCount(), "all three pushes ingested");
    assertEquals(chain.get(2).point(), relayWindow.tip().point(), "the served tip advanced");

    // (b) byte-identical to the pull: the pushed window serves the exact ns8Header + body bytes the
    // pull path would, for every block.
    Point parent = Point.ORIGIN;
    for (Blk blk : chain) {
      assertArrayEquals(
          pullReference.block(blk.point()).orElseThrow(),
          relayWindow.block(blk.point()).orElseThrow(),
          "block " + blk.blockNo() + " body identical push-vs-pull");
      assertArrayEquals(
          pullReference.nextHeader(parent).orElseThrow().header(),
          relayWindow.nextHeader(parent).orElseThrow().header(),
          "block " + blk.blockNo() + " served header identical push-vs-pull");
      parent = blk.point();
    }
  }

  // ---- feed-driven client: the forge-time push wiring end-to-end --------------------------------

  @Test
  @Timeout(15)
  void forgeTimeFeedDrivesTheAuthenticatedPushIntoTheRelayWindow() throws IOException {
    connectLoopback();
    List<Blk> chain = RelayChainFixtures.chain(3);
    WindowedChainReader relayWindow = new WindowedChainReader(1024, 1024);
    startRelayPushServer(relayWindow);

    // The producer side: the forge feeds a RelayBlockPushFeed (as ForgeLoop would at forge-time),
    // and a RelayBlockPushClient drains it onto the authenticated duplex.
    RelayBlockPushFeed feed = new RelayBlockPushFeed();
    RelayBlockPushClient client =
        new RelayBlockPushClient(
            producerMux.channel(MiniProtocolId.RELAY_BLOCK_PUSH), feed, running::get);
    Thread.ofVirtual().start(client::run);

    // "The instant a block is forged" — offer each block, paced so each links before the next
    // (rapid-fire coalescing is a legitimate latest-wins skip, backstopped by pull; here we assert
    // the clean forge cadence).
    for (Blk blk : chain) {
      feed.offer(blk.ns8Header(), blk.body());
      // Await this block's ingest BEFORE offering the next — pace by the tip POINT (an empty window
      // reports tip blockNo 0, so a blockNo await would not actually wait for block 0). This drives
      // the clean forge cadence; rapid-fire offers are a legitimate latest-wins skip (pull
      // backstop).
      awaitTipPoint(relayWindow, blk.point());
    }
    assertEquals(chain.get(2).point(), relayWindow.tip().point(), "the feed drove the full chain");
    feed.close();
  }

  // ---- (c): the pull ingest still works + interoperates on the same served window ---------------

  @Test
  @Timeout(15)
  void pullIngestStillWorksAndInteroperatesWithPush() throws IOException {
    connectLoopback();
    List<Blk> chain = RelayChainFixtures.chain(4);
    WindowedChainReader window = new WindowedChainReader(1024, 1024);
    startRelayPushServer(window);

    // Push the first two blocks over the trusted channel...
    MuxChannel push = producerMux.channel(MiniProtocolId.RELAY_BLOCK_PUSH);
    for (int i = 0; i < 2; i++) {
      push.send(RelayBlockPush.pushBlock(chain.get(i).ns8Header(), chain.get(i).body()));
      assertTrue(push.receive(RelayBlockPush::decodeAck, Duration.ofSeconds(5).toNanos()));
    }
    awaitTip(window, 1);

    // ...then the PULL path (window.addBlock, exactly what N2nFollowEngine does for a followed
    // block) links the rest onto the push-filled window — the two ingest paths interoperate, and
    // the
    // pull path is entirely unchanged.
    assertTrue(
        window.addBlock(chain.get(2).followBlock()), "pull addBlock links onto a push-filled tip");
    assertTrue(window.addBlock(chain.get(3).followBlock()));
    assertEquals(4, window.headerCount());

    // The public fan-out / non-auth peer read surface (findIntersect / nextHeader / block — the
    // ChainReader a RelayServer serves) is unaffected by how the window was filled: it serves the
    // single linked chain.
    assertEquals(chain.get(3).point(), window.tip().point());
    assertEquals(
        chain.get(1).point(), window.findIntersect(List.of(chain.get(1).point())).orElseThrow());
    Point cursor = Point.ORIGIN;
    for (Blk blk : chain) {
      assertArrayEquals(blk.ns8Header(), window.nextHeader(cursor).orElseThrow().header());
      assertArrayEquals(blk.body(), window.block(blk.point()).orElseThrow());
      cursor = blk.point();
    }
  }

  // ---- (d): flag default-OFF ⇒ pull behaviour byte-for-byte -------------------------------------

  @Test
  void flagOffKeepsThePurePullBehaviourByteForByte() {
    // Default (no -Dbean.relay.blockPush): the push is OFF, so RelayUpstreamClient never starts a
    // push client and RelayUpstreamListener never starts a push responder — the duplex is the pure
    // pull path. A window filled ONLY by pull is the reference the fast path must byte-match.
    assertFalse(RelayBlockPush.enabled(), "SW-2 push is default-OFF");

    List<Blk> chain = RelayChainFixtures.chain(3);
    WindowedChainReader pullOnly = new WindowedChainReader(1024, 1024);
    WindowedChainReader pushFilled = new WindowedChainReader(1024, 1024);
    for (Blk blk : chain) {
      assertTrue(pullOnly.addBlock(blk.followBlock())); // the flag-off path: pull only
      assertTrue(RelayBlockPushServer.ingest(pushFilled, blk.ns8Header(), blk.body()));
    }
    Point cursor = Point.ORIGIN;
    for (Blk blk : chain) {
      assertArrayEquals(
          pullOnly.block(blk.point()).orElseThrow(),
          pushFilled.block(blk.point()).orElseThrow(),
          "flag-off pull window byte-identical to the pushed window");
      assertArrayEquals(
          pullOnly.nextHeader(cursor).orElseThrow().header(),
          pushFilled.nextHeader(cursor).orElseThrow().header());
      cursor = blk.point();
    }
  }

  /**
   * Poll the window until its tip reaches {@code blockNo} (bounded by the test {@code @Timeout}).
   */
  private static void awaitTip(WindowedChainReader window, long blockNo) {
    while (window.tip().blockNo() < blockNo) {
      sleep2();
    }
  }

  /**
   * Poll the window until its tip point equals {@code point} (bounded by the test {@code @Timeout})
   * — unlike {@link #awaitTip}, this actually waits for block 0 (an empty window reports tip
   * blockNo 0).
   */
  private static void awaitTipPoint(WindowedChainReader window, Point point) {
    while (!window.tip().point().equals(point)) {
      sleep2();
    }
  }

  private static void sleep2() {
    try {
      Thread.sleep(2);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }
}
