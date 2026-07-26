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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.node.relay.RelayChainFixtures.Blk;
import java.lang.foreign.MemorySegment;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * SW-2 (#172) trusted block-push — codec + ingest + feed unit tests (rules 4/8: positive AND
 * negative before the wire/end-to-end regression). Proves the wire round-trips, the relay ingest is
 * EXTEND-ONLY and byte-identical to the pull path, the feed is event-driven latest-wins, and the
 * flag defaults OFF.
 */
final class RelayBlockPushTest {

  private static RelayBlockPush.Request decode(byte[] msg) {
    return RelayBlockPush.decodeRequest(new CborReader(MemorySegment.ofArray(msg)));
  }

  private static boolean decodeAck(byte[] msg) {
    return RelayBlockPush.decodeAck(new CborReader(MemorySegment.ofArray(msg)));
  }

  // ---- codec: positive round-trips --------------------------------------------------------------

  @Test
  void pushBlockRoundTripsHeaderAndBodyBytes() {
    Blk blk = RelayChainFixtures.chain(1).get(0);
    RelayBlockPush.Request req = decode(RelayBlockPush.pushBlock(blk.ns8Header(), blk.body()));
    RelayBlockPush.Request.Push push =
        assertInstanceOf(RelayBlockPush.Request.Push.class, req, "tag 0 decodes to a Push");
    assertArrayEquals(blk.ns8Header(), push.header(), "the ns8Header round-trips verbatim");
    assertArrayEquals(blk.body(), push.block(), "the cardanoBlock body round-trips verbatim");
  }

  @Test
  void doneAndAckRoundTrip() {
    assertInstanceOf(RelayBlockPush.Request.Done.class, decode(RelayBlockPush.done()));
    assertTrue(decodeAck(RelayBlockPush.ack(true)), "accepted=true round-trips");
    assertFalse(decodeAck(RelayBlockPush.ack(false)), "accepted=false round-trips");
  }

  // ---- codec: negative (malformed frames rejected) ----------------------------------------------

  @Test
  void malformedPushArityIsRejected() {
    // [0, header] — arity 2, missing the block string.
    byte[] shortPush =
        new com.zw3rk.bean.cbor.CborWriter()
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(new byte[] {1, 2, 3})
            .toByteArray();
    assertThrows(ProtocolException.class, () -> decode(shortPush));
  }

  @Test
  void unknownRequestTagIsRejected() {
    byte[] bogus =
        new com.zw3rk.bean.cbor.CborWriter().writeArrayHeader(1).writeUInt(7).toByteArray();
    assertThrows(ProtocolException.class, () -> decode(bogus));
  }

  @Test
  void wrongAckTagIsRejected() {
    // A push (tag 0) is not an ack — the initiator must reject it.
    byte[] notAck = RelayBlockPush.pushBlock(new byte[] {1}, new byte[] {2});
    assertThrows(ProtocolException.class, () -> decodeAck(notAck));
  }

  // ---- ingest: extend-only + byte-identical to the pull path ------------------------------------

  @Test
  void ingestLinksTheTipAndServesTheExactBytes() {
    List<Blk> chain = RelayChainFixtures.chain(3);
    WindowedChainReader window = new WindowedChainReader(1024, 1024);

    for (Blk blk : chain) {
      assertTrue(
          RelayBlockPushServer.ingest(window, blk.ns8Header(), blk.body()),
          "a linking push is accepted (extends the tip)");
    }
    assertEquals(3, window.headerCount());
    assertEquals(chain.get(2).point(), window.tip().point(), "the tip advanced to the last push");

    // Byte-identical: the pushed window serves the exact ns8Header + body a pull would have stored.
    for (Blk blk : chain) {
      assertArrayEquals(
          blk.body(), window.block(blk.point()).orElseThrow(), "body served verbatim after push");
    }
    // The header is re-served verbatim to a consumer walking the chain from the parent cursor.
    assertArrayEquals(
        chain.get(1).ns8Header(), window.nextHeader(chain.get(0).point()).orElseThrow().header());
  }

  @Test
  void nonLinkingPushIsRefusedAndLeavesTheWindowUntouched() {
    List<Blk> chain = RelayChainFixtures.chain(3);
    WindowedChainReader window = new WindowedChainReader(1024, 1024);
    assertTrue(RelayBlockPushServer.ingest(window, chain.get(0).ns8Header(), chain.get(0).body()));

    // Push block 2 (parent = block 1) onto a window whose tip is block 0 — does NOT link the tip.
    // Extend-only: refused (accepted=false), the window is unchanged; the relay's pull follow is
    // the
    // backstop that closes the gap.
    assertFalse(
        RelayBlockPushServer.ingest(window, chain.get(2).ns8Header(), chain.get(2).body()),
        "a push that does not link the tip is refused");
    assertEquals(1, window.headerCount(), "the refused push did not mutate the window");
    assertEquals(chain.get(0).point(), window.tip().point());
  }

  @Test
  void ingestIsByteIdenticalToTheEquivalentPullIngest() {
    List<Blk> chain = RelayChainFixtures.chain(4);
    WindowedChainReader pushWindow = new WindowedChainReader(1024, 1024);
    WindowedChainReader pullWindow = new WindowedChainReader(1024, 1024);

    for (Blk blk : chain) {
      // PUSH path: the server re-derives (blockNo, slot, hash, prevHash) from the header alone.
      assertTrue(RelayBlockPushServer.ingest(pushWindow, blk.ns8Header(), blk.body()));
      // PULL path: exactly what N2nFollowEngine.flushBatch builds and window.addBlock stores.
      assertTrue(pullWindow.addBlock(blk.followBlock()));
    }
    // Whichever path filled the window, the served chain is byte-identical.
    assertEquals(pullWindow.tip().point(), pushWindow.tip().point());
    com.zw3rk.bean.network.protocols.Point parent =
        com.zw3rk.bean.network.protocols.Point.ORIGIN;
    for (Blk blk : chain) {
      assertArrayEquals(
          pullWindow.block(blk.point()).orElseThrow(),
          pushWindow.block(blk.point()).orElseThrow(),
          "block " + blk.blockNo() + " body identical push-vs-pull");
      assertArrayEquals(
          pullWindow.nextHeader(parent).orElseThrow().header(),
          pushWindow.nextHeader(parent).orElseThrow().header(),
          "block " + blk.blockNo() + " header identical push-vs-pull");
      parent = blk.point();
    }
  }

  // ---- feed: event-driven latest-wins ----------------------------------------------------------

  @Test
  void feedDeliversTheLatestForgeToAWaitingClient() {
    RelayBlockPushFeed feed = new RelayBlockPushFeed();
    List<Blk> chain = RelayChainFixtures.chain(2);
    assertEquals(0, feed.currentVersion());
    assertTrue(feed.awaitNext(0, Duration.ofMillis(1)).isEmpty(), "nothing offered yet ⇒ empty");

    feed.offer(chain.get(0).ns8Header(), chain.get(0).body());
    Optional<RelayBlockPushClient.BlockSource.Next> next = feed.awaitNext(0, Duration.ofMillis(1));
    assertTrue(next.isPresent(), "an offered forge is delivered");
    assertArrayEquals(chain.get(0).ns8Header(), next.get().header());
    assertArrayEquals(chain.get(0).body(), next.get().block());
    assertEquals(1, next.get().version());

    // Latest-wins: two offers before a drain ⇒ the client only sees the latest (the pull backstops
    // the skipped one).
    feed.offer(chain.get(0).ns8Header(), chain.get(0).body());
    feed.offer(chain.get(1).ns8Header(), chain.get(1).body());
    RelayBlockPushClient.BlockSource.Next latest =
        feed.awaitNext(next.get().version(), Duration.ofMillis(1)).orElseThrow();
    assertArrayEquals(chain.get(1).ns8Header(), latest.header(), "only the latest forge is served");
    assertEquals(3, latest.version());
  }

  // ---- flag: default OFF -----------------------------------------------------------------------

  @Test
  void blockPushIsDisabledByDefault() {
    // No -Dbean.relay.blockPush / BEAN_RELAY_BLOCK_PUSH set in the test JVM ⇒ the SW-2 fast path is
    // off, so the producer↔relay duplex behaves byte-for-byte as the pure pull path.
    assertFalse(RelayBlockPush.enabled(), "SW-2 push is default-OFF");
  }
}
