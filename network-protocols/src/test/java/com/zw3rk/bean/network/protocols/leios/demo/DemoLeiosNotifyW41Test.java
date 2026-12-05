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

import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * LF4 (w41 batch 2): the LeiosNotify tag table per wire generation.
 *
 * <p>The rule. rc-2026w41 renumbers every LeiosNotify message from 0 and adds {@code MsgQuit} and
 * {@code MsgCanceled}: ouroboros-consensus {@code 5cc95f4c}, {@code
 * ouroboros-consensus/src/ouroboros-consensus/LeiosDemoOnlyTestNotify.hs}, encoder {@code :297-336}
 * ({@code MsgDone [0]}, {@code MsgQuit [1]}, {@code MsgCanceled [2]}, {@code RequestNext [3]},
 * {@code BlockAnnouncement [4, a]}, {@code BlockOffer [5, p, word32]}, {@code BlockTxsOffer [6,
 * p]}, {@code Votes [7, [* v]]}); decoder {@code :353-396}, which keys on {@code (state, list
 * length, tag)} and fails on any other pair. The W36 table is the one bean speaks today:
 * ouroboros-consensus {@code 7db3f7c0} = {@code cbd10033}, same file, encoder {@code :257-290}
 * ({@code RequestNext [0]}, {@code Announcement [1]}, {@code Offer [2]}, {@code TxsOffer [3]},
 * {@code Votes [4]}, {@code Done [5]}), decoder {@code :307-344}. The ledger trees the remediation
 * pins (cardano-ledger {@code a8202cd7f3}, and {@code cardano-ledger-conway-1.22.1.0} on the
 * relays) carry no Leios mini-protocol at all; these wires exist only under {@code --leios}.
 *
 * <p>No upstream golden exists for these messages. Each golden below is written by hand from the
 * cited encoder lines (list length, then {@code encodeWord tag}, then the payload) and checked by a
 * second route: the decoder of the same generation must read it back to the same message. The
 * payload integers use bean's canonical (minimal-width) heads, which the upstream decoders accept;
 * the payloads are the same at both generations ({@code leios-w41-delta.md} 2.1).
 */
final class DemoLeiosNotifyW41Test {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] filled(int length, int value) {
    byte[] b = new byte[length];
    java.util.Arrays.fill(b, (byte) value);
    return b;
  }

  /** {@code [9, h'AB…AB']}: LeiosPoint {@code [slot, bytes .size 32]}. */
  private static final DemoPoint POINT = new DemoPoint(9, filled(32, 0xAB));

  private static final String POINT_HEX = "8209" + "5820" + "ab".repeat(32);

  /**
   * The announcing RB header as the era-tagged {@code [7, #6.24(header)]} item: a 12-field Dijkstra
   * {@code header_body} whose field 11 announces EB {@code 32×CD} of 46,335 bytes, and an empty
   * signature. Inner header {@code [body, sig]} is 52 = 0x34 bytes.
   */
  private static final String HEADER_HEX =
      "8207"
          + "d818"
          + "5834"
          + "82"
          + "8c"
          + "00".repeat(11)
          + "82"
          + "5820"
          + "cd".repeat(32)
          + "19b4ff"
          + "40";

  private static final DemoLeiosNotify.Vote VOTE =
      new DemoLeiosNotify.Vote(filled(32, 0x11), 7, filled(48, 0xA2)); // A2: the flag is set

  private static final String VOTE_HEX =
      "83" + "5820" + "11".repeat(32) + "07" + "5830" + "a2".repeat(48);

  private static DemoLeiosNotify.BlockAnnouncement announcement() {
    return new DemoLeiosNotify.BlockAnnouncement(
        new DemoLeiosNotify.Announcement(filled(32, 0xCD), 46_335), HEX.parseHex(HEADER_HEX));
  }

  /** Every message the two generations share, with its W36 golden (cbd10033 :257-290). */
  private static Map<DemoLeiosNotify, String> w36Goldens() {
    Map<DemoLeiosNotify, String> m = new LinkedHashMap<>();
    m.put(new DemoLeiosNotify.RequestNext(), "8100");
    m.put(announcement(), "8201" + HEADER_HEX);
    m.put(new DemoLeiosNotify.BlockOffer(POINT, 46_335), "8302" + POINT_HEX + "19b4ff");
    m.put(new DemoLeiosNotify.BlockTxsOffer(POINT), "8203" + POINT_HEX);
    m.put(new DemoLeiosNotify.Votes(List.of(VOTE)), "8204" + "81" + VOTE_HEX);
    m.put(new DemoLeiosNotify.Done(), "8105");
    return m;
  }

  /** Every W41 message with its golden (5cc95f4c :297-336). */
  private static Map<DemoLeiosNotify, String> w41Goldens() {
    Map<DemoLeiosNotify, String> m = new LinkedHashMap<>();
    m.put(new DemoLeiosNotify.Done(), "8100");
    m.put(new DemoLeiosNotify.Quit(), "8101");
    m.put(new DemoLeiosNotify.Canceled(), "8102");
    m.put(new DemoLeiosNotify.RequestNext(), "8103");
    m.put(announcement(), "8204" + HEADER_HEX);
    m.put(new DemoLeiosNotify.BlockOffer(POINT, 46_335), "8305" + POINT_HEX + "19b4ff");
    m.put(new DemoLeiosNotify.BlockTxsOffer(POINT), "8206" + POINT_HEX);
    m.put(new DemoLeiosNotify.Votes(List.of(VOTE)), "8207" + "81" + VOTE_HEX);
    return m;
  }

  @Test
  @DisplayName("(+) W36: every message encodes to its golden, today's bytes, and decodes back")
  void everyMessageMatchesItsW36GoldenAndTodaysBytes() {
    for (var e : w36Goldens().entrySet()) {
      DemoLeiosNotify msg = e.getKey();
      String golden = e.getValue();
      assertEquals(golden, HEX.formatHex(msg.encode(WireGeneration.W36)), msg.toString());
      assertEquals(golden, HEX.formatHex(msg.encode()), "today's encoder: " + msg);
      assertEquals(msg, DemoLeiosNotify.decode(HEX.parseHex(golden), WireGeneration.W36));
      assertEquals(msg, DemoLeiosNotify.decode(HEX.parseHex(golden)), "today's decoder: " + msg);
    }
  }

  @Test
  @DisplayName("(-) W41: every message encodes to the rc-2026w41 golden and decodes back")
  void everyMessageMatchesItsW41Golden() {
    for (var e : w41Goldens().entrySet()) {
      DemoLeiosNotify msg = e.getKey();
      String golden = e.getValue();
      assertEquals(golden, HEX.formatHex(msg.encode(WireGeneration.W41)), msg.toString());
      assertEquals(msg, DemoLeiosNotify.decode(HEX.parseHex(golden), WireGeneration.W41));
    }
  }

  @Test
  @DisplayName("(-) MsgQuit and MsgCanceled have no W36 encoding")
  void quitAndCanceledHaveNoW36Encoding() {
    for (DemoLeiosNotify msg :
        List.of(new DemoLeiosNotify.Quit(), new DemoLeiosNotify.Canceled())) {
      assertThrows(IllegalArgumentException.class, () -> msg.encode(WireGeneration.W36));
      assertThrows(IllegalArgumentException.class, msg::encode);
    }
  }

  @Test
  @DisplayName("(+) W41 keeps decoding the empty vote batch the pre-freeze wire always decoded")
  void w41DecoderStillAcceptsTheEmptyVoteBatch() {
    // [7, []]: the frozen W49 wire refuses this (leiosnotify.cddl [1*16 vote]); W41 does not.
    assertEquals(
        new DemoLeiosNotify.Votes(List.of()),
        DemoLeiosNotify.decode(HEX.parseHex("8207" + "80"), WireGeneration.W41));
  }

  @Test
  @DisplayName("(-) W41: the decoder refuses a (tag, length) pair the table does not have")
  void w41DecoderRefusesAWrongTagLengthPair() {
    for (String bad :
        List.of(
            "820300", // RequestNext [3] with a second element
            "8205" + POINT_HEX, // BlockOffer without its size
            "8104", // BlockAnnouncement without its header
            "8306" + POINT_HEX + "00", // BlockTxsOffer with a third element
            "8107", // Votes without the list
            "820000", // Done with a second element
            "8105", // the W36 Done tag read on a W41 link
            "8108", // no tag 8
            "9f03ff")) { // an indefinite-length message list
      assertThrows(
          IllegalStateException.class,
          () -> DemoLeiosNotify.decode(HEX.parseHex(bad), WireGeneration.W41),
          bad);
    }
  }

  @Test
  @DisplayName("(-) W41: the pre-w32 [ebHash, ebSize] announcement is not a W41 shape")
  void w41RefusesThePreW32AnnouncementPair() {
    String pair = "82" + "5820" + "cd".repeat(32) + "19b4ff";
    assertThrows(
        IllegalStateException.class,
        () -> DemoLeiosNotify.decode(HEX.parseHex("8204" + pair), WireGeneration.W41));
    DemoLeiosNotify.BlockAnnouncement bare =
        new DemoLeiosNotify.BlockAnnouncement(
            new DemoLeiosNotify.Announcement(filled(32, 0xCD), 46_335));
    assertThrows(IllegalArgumentException.class, () -> bare.encode(WireGeneration.W41));

    // W36 keeps reading and writing the pair form, as it always did.
    assertArrayEquals(HEX.parseHex("8201" + pair), bare.encode(WireGeneration.W36));
    assertEquals(bare, DemoLeiosNotify.decode(HEX.parseHex("8201" + pair), WireGeneration.W36));
  }
}
