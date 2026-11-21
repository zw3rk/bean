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
package com.zw3rk.bean.network.protocols.txsubmission2;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * TxSubmission2 codec: exact CDDL bytes for the fixed-shape messages, byte-level round-trips for
 * the list-bearing ones (which carry the Cardano {@code [6, …]} / tag-24 envelopes and indefinite
 * lists), and negative cases (unknown tag, non-Conway era). Vectors per {@code
 * lode/research/ouroboros-network/tx-submission2.md}.
 */
final class TxSubmission2Test {

  private static CborReader reader(byte[] b) {
    return new CborReader(MemorySegment.ofArray(b));
  }

  private static String hex(byte[] b) {
    return HexFormat.of().formatHex(b);
  }

  /** encode(m) must equal encode(decode(encode(m))) — a byte-level inverse check. */
  private static void assertRoundTrips(TxSubmission2Message m) {
    byte[] encoded = TxSubmission2.encode(m);
    byte[] again = TxSubmission2.encode(TxSubmission2.decode(reader(encoded)));
    assertArrayEquals(encoded, again, m.getClass().getSimpleName() + " round-trips byte-for-byte");
  }

  @Test
  void fixedShapeMessagesMatchTheCddlBytes() {
    assertEquals(
        "8106", hex(TxSubmission2.encode(new TxSubmission2Message.Init())), "MsgInit = [6]");
    assertEquals(
        "8104", hex(TxSubmission2.encode(new TxSubmission2Message.Done())), "MsgDone = [4]");
    // [0, false, 0, 2] — non-blocking, ack 0, req 2
    assertEquals(
        "8400f40002",
        hex(TxSubmission2.encode(new TxSubmission2Message.RequestTxIds(false, 0, 2))));
    // [0, true, 2, 3] — blocking (0xf5), ack 2, req 3
    assertEquals(
        "8400f50203", hex(TxSubmission2.encode(new TxSubmission2Message.RequestTxIds(true, 2, 3))));
  }

  @Test
  void replyTxIdsUsesIndefiniteListAndEraWrappedTxids() {
    byte[] txid = new byte[32];
    Arrays.fill(txid, (byte) 0xab);
    byte[] e =
        TxSubmission2.encode(
            new TxSubmission2Message.ReplyTxIds(
                List.of(new TxSubmission2Message.TxIdAndSize(txid, 1234))));
    // [1, 9f [ [6, h'ab*32'], 1234 ] ff]
    assertEquals(
        "82019f8282065820" + "ab".repeat(32) + "1904d2ff",
        hex(e),
        "ReplyTxIds: indefinite outer list, definite pair, [6,bstr32] txid, word size");
    assertRoundTrips(
        new TxSubmission2Message.ReplyTxIds(
            List.of(new TxSubmission2Message.TxIdAndSize(txid, 1234))));
  }

  @Test
  void replyTxsWrapsEachTxInEraArmAndTag24() {
    byte[] tx = HexFormat.of().parseHex("840102030405"); // opaque inner conway-tx bytes (6 bytes)
    byte[] e = TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(List.of(tx)));
    // [3, 9f [6, #6.24(bstr .cbor tx)] ff] => 8203 9f 8206 d818 46 <tx> ff
    assertEquals("82039f8206d81846840102030405ff", hex(e), "ReplyTxs: [6, tag24(bstr)] per tx");
    assertRoundTrips(new TxSubmission2Message.ReplyTxs(List.of(tx, new byte[] {0x00})));
  }

  @Test
  void encodesReplyTxsWithTheDijkstraEraArmAfterTheFork() {
    // Diffusing a tx to a peer past the Conway→Dijkstra fork must tag it era 7, or that peer routes
    // it to the wrong era's mempool and rejects it as a mismatch. Same bytes as the Conway vector
    // with the era arm 06 → 07.
    byte[] tx = HexFormat.of().parseHex("840102030405");
    byte[] e =
        TxSubmission2.encode(
            new TxSubmission2Message.ReplyTxs(List.of(tx)), TxSubmission2.DIJKSTRA_ERA);
    assertEquals("82039f8207d81846840102030405ff", hex(e), "ReplyTxs Dijkstra: [7, tag24(bstr)]");
  }

  @Test
  void decodesADijkstraEraTx() {
    // A peer past the fork sends txs in era arm 7; bean must parse them (the Dijkstra tx body
    // reuses
    // the Conway layout), not reject them — diffusion spans the fork in both directions.
    byte[] dijkstraReplyTxs = HexFormat.of().parseHex("82039f8207d81846840102030405ff");
    TxSubmission2Message m = TxSubmission2.decode(reader(dijkstraReplyTxs));
    TxSubmission2Message.ReplyTxs txs = assertInstanceOf(TxSubmission2Message.ReplyTxs.class, m);
    assertArrayEquals(HexFormat.of().parseHex("840102030405"), txs.txs().get(0));
  }

  @Test
  void requestTxsRoundTripsEraWrappedTxids() {
    byte[] a = new byte[32];
    byte[] b = new byte[32];
    Arrays.fill(a, (byte) 1);
    Arrays.fill(b, (byte) 2);
    byte[] e = TxSubmission2.encode(new TxSubmission2Message.RequestTxs(List.of(a, b)));
    assertTrue(hex(e).startsWith("82029f"), "RequestTxs starts [2, 9f …");
    assertTrue(hex(e).endsWith("ff"), "… ends with break");
    assertRoundTrips(new TxSubmission2Message.RequestTxs(List.of(a, b)));

    // R49-NET1: Dijkstra and mixed-era txid announcements and requests preserve their era arms.
    byte[] dijkstraAnnounce =
        TxSubmission2.encode(
            new TxSubmission2Message.ReplyTxIds(
                List.of(new TxSubmission2Message.TxIdAndSize(a, 1234))),
            TxSubmission2.DIJKSTRA_ERA);
    TxSubmission2Message.ReplyTxIds decodedAnnounce =
        assertInstanceOf(
            TxSubmission2Message.ReplyTxIds.class, TxSubmission2.decode(reader(dijkstraAnnounce)));
    assertEquals(TxSubmission2.DIJKSTRA_ERA, decodedAnnounce.txIds().getFirst().era());
    assertArrayEquals(dijkstraAnnounce, TxSubmission2.encode(decodedAnnounce));

    TxSubmission2Message.RequestTxs mixedReq =
        new TxSubmission2Message.RequestTxs(
            List.of(a, b), List.of(TxSubmission2.CONWAY_ERA, TxSubmission2.DIJKSTRA_ERA));
    byte[] encodedMixed = TxSubmission2.encode(mixedReq);
    TxSubmission2Message.RequestTxs decodedMixed =
        assertInstanceOf(
            TxSubmission2Message.RequestTxs.class, TxSubmission2.decode(reader(encodedMixed)));
    assertEquals(TxSubmission2.CONWAY_ERA, decodedMixed.eraOf(0));
    assertEquals(TxSubmission2.DIJKSTRA_ERA, decodedMixed.eraOf(1));
    assertArrayEquals(encodedMixed, TxSubmission2.encode(decodedMixed));
  }

  @Test
  void emptyListsRoundTrip() {
    assertRoundTrips(new TxSubmission2Message.ReplyTxIds(List.of()));
    assertRoundTrips(new TxSubmission2Message.RequestTxs(List.of()));
    assertRoundTrips(new TxSubmission2Message.ReplyTxs(List.of()));
  }

  @Test
  void decodesADefiniteListToo() {
    // A peer or test that emits a *definite* outer list for RequestTxs must still decode (RFC 8949
    // §3.4) — [2, [ [6, h'01*32'] ]] with a definite 1-element list (0x81), not 0x9f…0xff.
    byte[] definite = HexFormat.of().parseHex("820281820658" + "20" + "01".repeat(32));
    TxSubmission2Message.RequestTxs req =
        assertInstanceOf(
            TxSubmission2Message.RequestTxs.class, TxSubmission2.decode(reader(definite)));
    assertEquals(1, req.txIds().size());
  }

  @Test
  void requestTxsAcceptsTheExactSemanticListLimit() {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(2)
            .writeArrayHeader(TxSubmission2.MAX_TX_ID_LIST_ITEMS);
    byte[] txId = new byte[32];
    for (int i = 0; i < TxSubmission2.MAX_TX_ID_LIST_ITEMS; i++) {
      w.writeArrayHeader(2).writeUInt(TxSubmission2.CONWAY_ERA).writeBytes(txId);
    }

    TxSubmission2Message.RequestTxs request =
        assertInstanceOf(
            TxSubmission2Message.RequestTxs.class, TxSubmission2.decode(reader(w.toByteArray())));
    assertEquals(TxSubmission2.MAX_TX_ID_LIST_ITEMS, request.txIds().size());
  }

  @Test
  void rejectsDefiniteListCountAboveTheSemanticLimitBeforeReadingItems() {
    byte[] declaredTooLarge =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(2)
            .writeArrayHeader((long) TxSubmission2.MAX_TX_ID_LIST_ITEMS + 1)
            .toByteArray();

    ProtocolException ex =
        assertThrows(ProtocolException.class, () -> TxSubmission2.decode(reader(declaredTooLarge)));
    assertTrue(ex.getMessage().contains("list item limit"), ex.getMessage());
  }

  @Test
  void rejectsIndefiniteListAboveTheSemanticLimit() {
    CborWriter w = new CborWriter().writeArrayHeader(2).writeUInt(2).beginIndefiniteArray();
    byte[] txId = new byte[32];
    for (int i = 0; i <= TxSubmission2.MAX_TX_ID_LIST_ITEMS; i++) {
      w.writeArrayHeader(2).writeUInt(TxSubmission2.CONWAY_ERA).writeBytes(txId);
    }
    w.writeBreak();

    ProtocolException ex =
        assertThrows(ProtocolException.class, () -> TxSubmission2.decode(reader(w.toByteArray())));
    assertTrue(ex.getMessage().contains("list item limit"), ex.getMessage());
  }

  @Test
  void txIdsMustBeExactly32Bytes() {
    for (int length : new int[] {31, 33}) {
      byte[] wrongLength =
          new CborWriter()
              .writeArrayHeader(2)
              .writeUInt(2)
              .writeArrayHeader(1)
              .writeArrayHeader(2)
              .writeUInt(TxSubmission2.CONWAY_ERA)
              .writeBytes(new byte[length])
              .toByteArray();
      ProtocolException ex =
          assertThrows(ProtocolException.class, () -> TxSubmission2.decode(reader(wrongLength)));
      assertTrue(ex.getMessage().contains("32 bytes"), ex.getMessage());
    }

    byte[] exact =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(2)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeUInt(TxSubmission2.CONWAY_ERA)
            .writeBytes(new byte[32])
            .toByteArray();
    TxSubmission2Message.RequestTxs request =
        assertInstanceOf(
            TxSubmission2Message.RequestTxs.class, TxSubmission2.decode(reader(exact)));
    assertEquals(32, request.txIds().getFirst().length);
  }

  @Test
  void rejectsUnknownMessageTag() {
    // [5] — tag 5 is unused in TxSubmission2.
    assertThrows(
        ProtocolException.class,
        () -> TxSubmission2.decode(reader(new byte[] {(byte) 0x81, 0x05})));
  }

  @Test
  void rejectsOverWord16RequestWindow() {
    // RequestTxIds [0, true, ack=0, req=65536]: reqNo exceeds Word16 — must reject, not truncate.
    assertThrows(
        ProtocolException.class,
        () -> TxSubmission2.decode(reader(HexFormat.of().parseHex("8400f5001a00010000"))));
    // The Word16 maximum (65535) still decodes.
    assertInstanceOf(
        TxSubmission2Message.RequestTxIds.class,
        TxSubmission2.decode(reader(HexFormat.of().parseHex("8400f50019ffff"))));
  }

  @Test
  void rejectsAnUndecodableEra() {
    // issue#1: a txid in era arm 1 (Shelley) now decodes, as upstream's decodeNS does on every
    // N2N version; only an index past Dijkstra (8) is undecodable. (Before issue#1 this test
    // asserted that the Shelley arm was refused.)
    byte[] shelleyArm = HexFormat.of().parseHex("82029f820158" + "20" + "01".repeat(32) + "ff");
    TxSubmission2Message.RequestTxs request =
        (TxSubmission2Message.RequestTxs) TxSubmission2.decode(reader(shelleyArm));
    assertEquals(1, request.eraOf(0));
    byte[] pastDijkstra = HexFormat.of().parseHex("82029f820858" + "20" + "01".repeat(32) + "ff");
    assertThrows(ProtocolException.class, () -> TxSubmission2.decode(reader(pastDijkstra)));
  }
}
