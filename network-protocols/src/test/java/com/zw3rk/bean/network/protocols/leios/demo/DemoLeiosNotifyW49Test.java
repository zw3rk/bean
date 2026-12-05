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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * W49 LeiosNotify (ouroboros-consensus {@code b7e5a9447}, leiosnotify.cddl): the W41 tag table
 * with the frozen {@code MsgLeiosVotes} gate — {@code [7, [1*16 vote]]}. Every other message keeps
 * its W41 shape and golden; the empty batch and batches over 16 are refused on decode and on
 * encode. No upstream golden CBOR exists for these messages; each golden below is hand-built from
 * the cited CDDL/encoder lines and checked by round-trip.
 */
final class DemoLeiosNotifyW49Test {

  private static final HexFormat HEX = HexFormat.of();
  private static final WireGeneration W49 = WireGeneration.W49;

  private static byte[] filled(int length, int value) {
    byte[] b = new byte[length];
    java.util.Arrays.fill(b, (byte) value);
    return b;
  }

  private static final DemoPoint POINT = new DemoPoint(9, filled(32, 0xAB));

  private static final String HEADER_HEX =
      "8207" + "d818" + "5834" + "82" + "8c" + "00".repeat(11) + "82" + "5820" + "cd".repeat(32)
          + "19b4ff" + "40";

  private static DemoLeiosNotify.Vote vote(int seed) {
    byte[] rbHash = filled(32, seed);
    byte[] sig = filled(48, 0xA2); // A2: the compression flag is set
    sig[47] = (byte) seed;
    return new DemoLeiosNotify.Vote(rbHash, seed, sig);
  }

  private static DemoLeiosNotify announcement() {
    return new DemoLeiosNotify.BlockAnnouncement(
        new DemoLeiosNotify.Announcement(filled(32, 0xCD), 46_335), HEX.parseHex(HEADER_HEX));
  }

  @Test
  void everyMessageRoundTripsOnTheFrozenTable() {
    List<DemoLeiosNotify> messages =
        List.of(
            new DemoLeiosNotify.Done(),
            new DemoLeiosNotify.Quit(),
            new DemoLeiosNotify.Canceled(),
            new DemoLeiosNotify.RequestNext(),
            announcement(),
            new DemoLeiosNotify.BlockOffer(POINT, 46_335),
            new DemoLeiosNotify.BlockTxsOffer(POINT),
            new DemoLeiosNotify.Votes(List.of(vote(1))));
    for (DemoLeiosNotify m : messages) {
      byte[] bytes = m.encode(W49);
      DemoLeiosNotify back = DemoLeiosNotify.decode(bytes, W49);
      assertArrayEquals(bytes, back.encode(W49), m.getClass().getSimpleName());
    }
  }

  @Test
  void tagsMatchTheFrozenCddl() {
    // leiosnotify.cddl: msgDone = 0, msgQuit = 1, msgCanceled = 2, msgRequestNext = 3,
    // msgLeiosBlockAnnouncement = 4, msgLeiosBlockOffer = 5, msgLeiosBlockTxsOffer = 6,
    // msgLeiosVotes = 7.
    assertEquals("8100", hex(new DemoLeiosNotify.Done().encode(W49)));
    assertEquals("8101", hex(new DemoLeiosNotify.Quit().encode(W49)));
    assertEquals("8102", hex(new DemoLeiosNotify.Canceled().encode(W49)));
    assertEquals("8103", hex(new DemoLeiosNotify.RequestNext().encode(W49)));
    assertTrue(hex(announcement().encode(W49)).startsWith("8204"), "announcement tag 4");
    assertTrue(
        hex(new DemoLeiosNotify.BlockOffer(POINT, 1).encode(W49)).startsWith("8305"),
        "offer tag 5");
    assertTrue(
        hex(new DemoLeiosNotify.BlockTxsOffer(POINT).encode(W49)).startsWith("8206"),
        "txs-offer tag 6");
    assertTrue(
        hex(new DemoLeiosNotify.Votes(List.of(vote(1))).encode(W49)).startsWith("8207"),
        "votes tag 7");
  }

  @Test
  void sixteenVotesDecodeAndRoundTrip() {
    List<DemoLeiosNotify.Vote> sixteen = new ArrayList<>();
    for (int i = 0; i < 16; i++) {
      sixteen.add(vote(i));
    }
    byte[] bytes = new DemoLeiosNotify.Votes(sixteen).encode(W49);
    DemoLeiosNotify.Votes back =
        (DemoLeiosNotify.Votes) DemoLeiosNotify.decode(bytes, W49);
    assertEquals(16, back.votes().size());
    assertArrayEquals(bytes, back.encode(W49));
  }

  @Test
  void emptyAndOversizedBatchesAreRefused() {
    // Decode: [7, []] and [7, [17 votes]].
    assertThrows(
        IllegalStateException.class,
        () -> DemoLeiosNotify.decode(HEX.parseHex("82078100"), W49));
    List<DemoLeiosNotify.Vote> seventeen = new ArrayList<>();
    for (int i = 0; i < 17; i++) {
      seventeen.add(vote(i));
    }
    byte[] over = new DemoLeiosNotify.Votes(seventeen).encode(WireGeneration.W42);
    assertThrows(IllegalStateException.class, () -> DemoLeiosNotify.decode(over, W49));
    // Encode: the W49 wire refuses both.
    assertThrows(
        IllegalArgumentException.class,
        () -> new DemoLeiosNotify.Votes(List.of()).encode(W49));
    assertThrows(
        IllegalArgumentException.class, () -> new DemoLeiosNotify.Votes(seventeen).encode(W49));
  }

  @Test
  void thePreW32AnnouncementPairHasNoW49Decoding() {
    // [4, [ebHash32, ebSize]]: the pre-w32 pair the W41 table already refused.
    String pair = "8204" + "82" + "5820" + "cd".repeat(32) + "19b4ff";
    assertThrows(
        IllegalStateException.class, () -> DemoLeiosNotify.decode(HEX.parseHex(pair), W49));
  }

  @Test
  void w36TagsAreRefusedOnW49() {
    // W36 MsgVotes is [4, [vote…]]; on W49 tag 4 is the announcement [4, [eraIdx, #6.24(hdr)]],
    // so the vote triple fails where the era index is expected — never a Votes.
    String w36votes = "8204" + "81" + "83" + "5820" + "11".repeat(32) + "07" + "5830"
        + "a2".repeat(48);
    assertThrows(
        IllegalStateException.class, () -> DemoLeiosNotify.decode(HEX.parseHex(w36votes), W49));
  }

  private static String hex(byte[] bytes) {
    return HEX.formatHex(bytes);
  }
}
