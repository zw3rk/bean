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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.ProtocolViolation;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.Responders;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * W42 {@code MsgLeiosBlockTxs} is accepted in both consensus shapes.
 *
 * <p>Tag pin {@code [4, [* #6.24(bytes)]]}. Oracle: ouroboros-consensus {@code
 * 840e789b1cd112e161820a20d30d4546f30e6209}, {@code LeiosDemoOnlyTestFetch.hs:319-323} (definite
 * {@code [4, list]}) and {@code :364-380} (definite or indefinite, count checked before any tx),
 * and {@code LeiosDemoTypes.hs:1220-1222} {@code encodeNestedCborBytes}. Blueprint {@code 0460c5a6}
 * {@code messages.cddl} names that shape: {@code msgLeiosBlockTxs = [4, tx_list]}, {@code leios_tx
 * = #6.24(bytes)}.
 *
 * <p>Published binary {@code [4, point, bitmaps, [* bytes]]}. Oracle: {@code
 * be822b1f5650135412dcb0be870642749682ff50}, {@code LeiosDemoOnlyTestFetch.hs:322-328} and the
 * popcount check at {@code :378-385}, with plain {@code encodeBytes} at {@code
 * LeiosDemoTypes.hs:1220-1222}. {@code c1d3fb83}'s {@code #6.24} is the length-2 reply, so a tag 24
 * where that shape expects a byte string is refused.
 */
final class DemoLeiosFetchW42BlockTxsTest {

  private static final HexFormat HEX = HexFormat.of();

  private static final int MAX = 17_142;

  /** Slot 9, 32 bytes of {@code 0xAB}. Same point bytes as the W41 golden. */
  private static final String POINT_HEX = "8209" + "5820" + "ab".repeat(32);

  /**
   * {@code {_ 0 => 0xC000000000000000 }}: indices 0 and 1. {@code be822b1f} {@code encodeBitmaps}.
   */
  private static final String BITMAPS_HEX = "bf" + "00" + "1bc000000000000000" + "ff";

  /**
   * Published shape, written from {@code be822b1f} {@code LeiosDemoOnlyTestFetch.hs:322-328} and
   * plain {@code encodeBytes} at {@code LeiosDemoTypes.hs:1220-1222}: {@code [4, point, bitmaps,
   * [h'0102', h'03']]}.
   */
  private static final String PUBLISHED_HEX =
      "8404" + POINT_HEX + BITMAPS_HEX + "82" + "420102" + "4103";

  /**
   * Tag pin for the same two bodies, written from {@code 840e789b} {@code
   * LeiosDemoOnlyTestFetch.hs:319-323} and {@code encodeNestedCborBytes} at {@code
   * LeiosDemoTypes.hs:1220-1222}: {@code [4, [#6.24(h'0102'), #6.24(h'03')]]}.
   */
  private static final String TAG_PIN_HEX = "820482" + "d818420102" + "d8184103";

  private static final DemoPoint POINT = new DemoPoint(9, filled(32, 0xAB));

  private static final List<DemoLeiosFetch.ChunkBitmap> BITMAPS =
      List.of(new DemoLeiosFetch.ChunkBitmap(0, 0xC000_0000_0000_0000L));

  private static final List<byte[]> TWO_TXS = List.of(new byte[] {1, 2}, new byte[] {3});

  private static byte[] filled(int length, int value) {
    byte[] b = new byte[length];
    java.util.Arrays.fill(b, (byte) value);
    return b;
  }

  @Test
  void oneTransactionMatchesTheConsensusEncoder() {
    assertEquals(MAX, WireGeneration.W42.maxTxsPerEb());
    byte[] empty =
        new DemoLeiosFetch.BlockTxs(null, List.of(), List.of(new byte[0]))
            .encode(WireGeneration.W42);
    assertEquals("820481d81840", HEX.formatHex(empty));
    byte[] one =
        new DemoLeiosFetch.BlockTxs(null, List.of(), List.of(new byte[] {0x01}))
            .encode(WireGeneration.W42);
    assertEquals("820481d8184101", HEX.formatHex(one));
    DemoLeiosFetch.BlockTxs decoded =
        (DemoLeiosFetch.BlockTxs) DemoLeiosFetch.decode(one, WireGeneration.W42);
    assertNull(decoded.point());
    assertTrue(decoded.bitmaps().isEmpty());
    assertArrayEquals(new byte[] {0x01}, decoded.txs().get(0));
  }

  @Test
  void anIndefiniteListRoundTripsTheInnerBytes() {
    byte[] msg = message(true, -1, List.of(new byte[] {9, 8}, new byte[] {7}));
    DemoLeiosFetch.BlockTxs decoded =
        (DemoLeiosFetch.BlockTxs) DemoLeiosFetch.decode(msg, WireGeneration.W42);
    assertArrayEquals(new byte[] {9, 8}, decoded.txs().get(0));
    assertArrayEquals(new byte[] {7}, decoded.txs().get(1));
  }

  @Test
  void theCountCheckMatchesThePortedProperty() {
    assertNull(failure(message(true, 1, List.of(new byte[0]))));
    assertNull(failure(message(true, MAX, emptyTxs(MAX))));
    assertNull(failure(message(true, -1, emptyTxs(MAX))));
    assertTrue(failure(headerOnly(1L << 40)).contains("1099511627776"));
    assertTrue(failure(headerOnly(1L << 40)).contains("exceeds"));
    assertTrue(failure(message(true, MAX + 1, List.of())).contains("exceeds"));
    assertTrue(failure(message(true, -1, emptyTxs(MAX + 1))).contains("exceeds"));
  }

  @Test
  void aPlainByteStringIsNotALeiosTx() {
    byte[] msg = message(false, 1, List.of(new byte[] {1}));
    IllegalStateException e =
        assertThrows(
            IllegalStateException.class, () -> DemoLeiosFetch.decode(msg, WireGeneration.W42));
    assertTrue(e.getMessage().contains("tag"), e.getMessage());
  }

  @Test
  void bothConsensusGoldensRoundTripOnTheW42Wire() {
    byte[] published = HEX.parseHex(PUBLISHED_HEX);
    byte[] tagPin = HEX.parseHex(TAG_PIN_HEX);
    assertEquals(PUBLISHED_HEX, HEX.formatHex(publishedMessage().encode(WireGeneration.W42)));
    assertEquals(TAG_PIN_HEX, HEX.formatHex(tagPinMessage().encode(WireGeneration.W42)));
    assertEquals(PUBLISHED_HEX, HEX.formatHex(publishedMessage().encode(WireGeneration.W41)));

    DemoLeiosFetch.BlockTxs fromPublished =
        (DemoLeiosFetch.BlockTxs) DemoLeiosFetch.decode(published, WireGeneration.W42);
    assertEquals(DemoLeiosFetch.BlockTxsShape.PUBLISHED, fromPublished.shape());
    assertEquals(POINT, fromPublished.point());
    assertEquals(BITMAPS, fromPublished.bitmaps());
    assertArrayEquals(new byte[] {1, 2}, fromPublished.txs().get(0));
    assertArrayEquals(new byte[] {3}, fromPublished.txs().get(1));
    assertEquals(PUBLISHED_HEX, HEX.formatHex(fromPublished.encode(WireGeneration.W42)));

    DemoLeiosFetch.BlockTxs fromTagPin =
        (DemoLeiosFetch.BlockTxs) DemoLeiosFetch.decode(tagPin, WireGeneration.W42);
    assertEquals(DemoLeiosFetch.BlockTxsShape.TAG_PIN, fromTagPin.shape());
    assertNull(fromTagPin.point());
    assertTrue(fromTagPin.bitmaps().isEmpty());
    assertArrayEquals(new byte[] {1, 2}, fromTagPin.txs().get(0));
    assertEquals(TAG_PIN_HEX, HEX.formatHex(fromTagPin.encode(WireGeneration.W42)));

    // The server answers in the peer's shape even when it still holds the request echo.
    assertEquals(
        TAG_PIN_HEX,
        HEX.formatHex(
            new DemoLeiosFetch.BlockTxs(
                    POINT, BITMAPS, TWO_TXS, DemoLeiosFetch.BlockTxsShape.TAG_PIN)
                .encode(WireGeneration.W42)));
  }

  @Test
  void theRequestBytesDoNotSayWhichReplyToSend() {
    DemoLeiosFetch.BlockTxsRequest request = new DemoLeiosFetch.BlockTxsRequest(POINT, BITMAPS);
    String w41 = HEX.formatHex(request.encode(WireGeneration.W41));
    assertEquals(w41, HEX.formatHex(request.encode(WireGeneration.W42)));
    assertTrue(w41.startsWith("8303"), w41);
  }

  @Test
  void aPublishedReplyWhoseCountDisagreesWithItsBitmapsIsRefused() {
    // Two bits set, one plain tx. be822b1f LeiosDemoOnlyTestFetch.hs:378-385.
    String bad = "8404" + POINT_HEX + BITMAPS_HEX + "81" + "420102";
    IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () -> DemoLeiosFetch.decode(HEX.parseHex(bad), WireGeneration.W42));
    assertTrue(e.getMessage().contains("does not match"), e.getMessage());
  }

  @Test
  void cborInCborDoesNotApplyToThePublishedShape() {
    // c1d3fb83 LeiosDemoTypes.hs:1220-1222 wraps #6.24 on the length-2 reply only.
    String tagged = "8404" + POINT_HEX + BITMAPS_HEX + "82" + "d818420102" + "4103";
    IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () -> DemoLeiosFetch.decode(HEX.parseHex(tagged), WireGeneration.W42));
    assertTrue(e.getMessage().contains("byte string"), e.getMessage());
  }

  @Test
  void aW41WireStillRefusesTheTagPinAndABadLengthIsAttributed() {
    IllegalStateException onW41 =
        assertThrows(
            IllegalStateException.class,
            () -> DemoLeiosFetch.decode(HEX.parseHex(TAG_PIN_HEX), WireGeneration.W41));
    assertTrue(onW41.getMessage().contains("apparent generation is W42"), onW41.getMessage());

    IllegalStateException badLength =
        assertThrows(
            IllegalStateException.class,
            () -> DemoLeiosFetch.decode(HEX.parseHex("830400"), WireGeneration.W42));
    assertTrue(badLength.getMessage().contains("length 3"), badLength.getMessage());
    List<ProtocolViolation> seen = new ArrayList<>();
    Responders.endOnViolation(
        ProtocolViolationLog.counting(seen::add), "in /203.0.113.5:3001", "leios-fetch", badLength);
    assertEquals(1, seen.size());
    assertEquals("in /203.0.113.5:3001", seen.get(0).peer());
    assertTrue(seen.get(0).detail().contains("leios-fetch"), seen.get(0).detail());
  }

  @Test
  void theEchoedPointAndBitmapsMustMatchTheOutstandingRequest() {
    DemoLeiosFetch.BlockTxs reply =
        (DemoLeiosFetch.BlockTxs)
            DemoLeiosFetch.decode(HEX.parseHex(PUBLISHED_HEX), WireGeneration.W42);
    List<DemoLeiosFetch.TxRef> refs =
        List.of(
            new DemoLeiosFetch.TxRef(Blake2b.hash256(TWO_TXS.get(0)), 2),
            new DemoLeiosFetch.TxRef(Blake2b.hash256(TWO_TXS.get(1)), 1));
    byte[][] bodies = new byte[2][];
    assertEquals(2, LeiosEbFollower.acceptPublishedClosure(POINT, BITMAPS, reply, refs, bodies));
    assertArrayEquals(TWO_TXS.get(0), bodies[0]);
    assertArrayEquals(TWO_TXS.get(1), bodies[1]);

    byte[][] wrongPoint = new byte[2][];
    assertEquals(
        -1,
        LeiosEbFollower.acceptPublishedClosure(
            new DemoPoint(10, filled(32, 0xAB)), BITMAPS, reply, refs, wrongPoint));
    assertNull(wrongPoint[0]);

    byte[][] wrongBits = new byte[2][];
    assertEquals(
        -1,
        LeiosEbFollower.acceptPublishedClosure(
            POINT,
            List.of(new DemoLeiosFetch.ChunkBitmap(0, 0x8000_0000_0000_0000L)),
            reply,
            refs,
            wrongBits));
    assertNull(wrongBits[0]);
  }

  @Test
  void anUnseenPeerIsAnsweredWithTheTagPin() {
    LeiosFetchReplyShapes shapes = new LeiosFetchReplyShapes();
    assertEquals(
        DemoLeiosFetch.BlockTxsShape.TAG_PIN, shapes.answer("10.0.0.8:3001", "out 10.0.0.8:3001"));
    shapes.observe("out 10.0.0.8:3001", DemoLeiosFetch.BlockTxsShape.PUBLISHED);
    assertEquals(DemoLeiosFetch.BlockTxsShape.PUBLISHED, shapes.answer("10.0.0.8:3001", "?"));
    assertEquals(
        DemoLeiosFetch.BlockTxsShape.TAG_PIN, shapes.answer("other:3001", "out other:3001"));
  }

  @Test
  void aReconnectAndAnInboundFetchShareTheHostLearnedOnTheOutboundDial() {
    LeiosFetchReplyShapes shapes = new LeiosFetchReplyShapes();
    shapes.observe("out 10.0.0.8:3001", DemoLeiosFetch.BlockTxsShape.PUBLISHED);
    for (int port = 40_000; port < 41_000; port++) {
      shapes.observe("in /10.0.0.8:" + port, DemoLeiosFetch.BlockTxsShape.PUBLISHED);
      assertEquals(
          DemoLeiosFetch.BlockTxsShape.PUBLISHED,
          shapes.answer("inbound:/10.0.0.8:" + port, "in /10.0.0.8:" + port));
    }
    assertEquals(1, shapes.observedHosts());
    assertEquals(1, shapes.loggedHosts());
    assertEquals("10.0.0.8", LeiosFetchReplyShapes.hostKey("inbound:/10.0.0.8:54321"));
    assertEquals("2001:db8::1", LeiosFetchReplyShapes.hostKey("in /[2001:db8::1]:41002"));
    shapes.observe("out [2001:db8::1]:3001", DemoLeiosFetch.BlockTxsShape.PUBLISHED);
    assertEquals(
        DemoLeiosFetch.BlockTxsShape.PUBLISHED,
        shapes.answer("inbound:/[2001:db8::1]:41002", "in /[2001:db8::1]:41002"));
    assertEquals(2, shapes.observedHosts());
    // A dialled name is not looked up, so it does not meet the inbound IP.
    shapes.observe("out relay.example:3001", DemoLeiosFetch.BlockTxsShape.PUBLISHED);
    assertEquals(
        DemoLeiosFetch.BlockTxsShape.TAG_PIN,
        shapes.answer("inbound:/192.0.2.9:9", "in /192.0.2.9:9"));
  }

  @Test
  void theRelayStoreOwnsTheRegistryTheFetchServerAnswersFrom() {
    LeiosRelayStore store = new LeiosRelayStore();
    LeiosRelayStore other = new LeiosRelayStore();
    assertSame(store.replyShapes(), store.replyShapes());
    store.replyShapes().observe("out 10.1.2.3:3001", DemoLeiosFetch.BlockTxsShape.PUBLISHED);
    DemoLeiosFetchServer server = new DemoLeiosFetchServer(null, store);
    assertSame(store.replyShapes(), server.replyShapes());
    assertEquals(
        DemoLeiosFetch.BlockTxsShape.PUBLISHED,
        server.replyShapes().answer("inbound:/10.1.2.3:55555", "in /10.1.2.3:55555"));
    assertEquals(
        DemoLeiosFetch.BlockTxsShape.TAG_PIN,
        other.replyShapes().answer("inbound:/10.1.2.3:55555", "in /10.1.2.3:55555"));
  }

  @Test
  void loggingManyClientHostsStaysWithinTheCapAndDoesNotForgetAShape() {
    LeiosFetchReplyShapes shapes = new LeiosFetchReplyShapes(2);
    shapes.observe("out 10.0.0.1:3001", DemoLeiosFetch.BlockTxsShape.PUBLISHED);
    shapes.answer("10.0.0.1:3001", "out 10.0.0.1:3001");
    shapes.answer("10.0.0.2:3001", "out 10.0.0.2:3001");
    shapes.answer("10.0.0.3:3001", "out 10.0.0.3:3001");
    assertEquals(2, shapes.loggedHosts());
    assertEquals(1, shapes.observedHosts());
    assertEquals(
        DemoLeiosFetch.BlockTxsShape.PUBLISHED, shapes.answer("inbound:/10.0.0.1:60000", "?"));
  }

  private static DemoLeiosFetch.BlockTxs publishedMessage() {
    return new DemoLeiosFetch.BlockTxs(
        POINT, BITMAPS, TWO_TXS, DemoLeiosFetch.BlockTxsShape.PUBLISHED);
  }

  private static DemoLeiosFetch.BlockTxs tagPinMessage() {
    return new DemoLeiosFetch.BlockTxs(
        null, List.of(), TWO_TXS, DemoLeiosFetch.BlockTxsShape.TAG_PIN);
  }

  @Test
  void theClientPairsTheReplyWithTheHeadRequest() {
    byte[] a = new byte[] {1, 2, 3};
    byte[] b = new byte[] {4};
    List<DemoLeiosFetch.TxRef> refs =
        List.of(
            new DemoLeiosFetch.TxRef(Blake2b.hash256(a), a.length),
            new DemoLeiosFetch.TxRef(Blake2b.hash256(b), b.length));
    byte[][] bodies = new byte[2][];
    assertEquals(2, LeiosEbFollower.acceptW42Closure(List.of(0, 1), List.of(a, b), refs, bodies));
    assertArrayEquals(a, bodies[0]);
    assertArrayEquals(b, bodies[1]);

    byte[][] untouched = new byte[2][];
    assertEquals(-1, LeiosEbFollower.acceptW42Closure(List.of(0, 1), List.of(a), refs, untouched));
    assertNull(untouched[0]);
    assertEquals(
        0, LeiosEbFollower.acceptW42Closure(List.of(0), List.of(new byte[] {9}), refs, untouched));
    assertNull(untouched[0]);
  }

  private static String failure(byte[] msg) {
    try {
      DemoLeiosFetch.decode(msg, WireGeneration.W42);
      return null;
    } catch (IllegalStateException e) {
      return e.getMessage();
    }
  }

  /** A {@code [4, list]} whose list declares {@code declared} items and carries none. */
  private static byte[] headerOnly(long declared) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(4).writeArrayHeader(declared);
    return w.toByteArray();
  }

  /**
   * @param declared {@code -1} for an indefinite list; otherwise the declared count, which may
   *     differ from {@code txs.size()}
   */
  private static byte[] message(boolean tag24, int declared, List<byte[]> txs) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(4);
    if (declared < 0) {
      w.beginIndefiniteArray();
    } else {
      w.writeArrayHeader(declared);
    }
    for (byte[] tx : txs) {
      if (tag24) {
        w.writeCborInCbor(tx);
      } else {
        w.writeBytes(tx);
      }
    }
    if (declared < 0) {
      w.writeBreak();
    }
    return w.toByteArray();
  }

  private static List<byte[]> emptyTxs(int n) {
    List<byte[]> txs = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      txs.add(new byte[0]);
    }
    return txs;
  }
}
