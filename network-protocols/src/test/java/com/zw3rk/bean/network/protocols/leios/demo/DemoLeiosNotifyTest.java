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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import java.io.ByteArrayOutputStream;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Round-trip + leniency tests for the testnet LeiosNotify demo codec. The leniency test is the
 * important one: the testnet's cborg encodes ints fixed-width (non-canonical), which bean's strict
 * reader rejects — {@link DemoCbor} must accept them.
 */
final class DemoLeiosNotifyTest {

  private static byte[] h(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed + i);
    }
    return b;
  }

  /** A 48-byte signature-shaped filler (the respin vote signature is a fixed 48-byte G1 point). */
  private static byte[] sig(int seed) {
    byte[] b = new byte[48];
    for (int i = 0; i < 48; i++) {
      b[i] = (byte) (seed * 7 + i);
    }
    b[0] |= (byte) 0x80; // the vote decoder requires the compressed-G1 flag
    return b;
  }

  @Test
  void requestNextAndDoneRoundTrip() {
    assertInstanceOf(
        DemoLeiosNotify.RequestNext.class,
        DemoLeiosNotify.decode(new DemoLeiosNotify.RequestNext().encode()));
    assertInstanceOf(
        DemoLeiosNotify.Done.class, DemoLeiosNotify.decode(new DemoLeiosNotify.Done().encode()));
  }

  @Test
  void announcementRoundTrips() {
    var msg = new DemoLeiosNotify.BlockAnnouncement(new DemoLeiosNotify.Announcement(h(1), 9999));
    var back =
        assertInstanceOf(
            DemoLeiosNotify.BlockAnnouncement.class, DemoLeiosNotify.decode(msg.encode()));
    assertArrayEquals(h(1), back.announcement().ebHash());
    assertEquals(9999, back.announcement().ebSize());
  }

  @Test
  void blockOfferAndTxsOfferRoundTrip() {
    var offer = new DemoLeiosNotify.BlockOffer(new DemoPoint(42, h(2)), 1_234_567);
    var back =
        assertInstanceOf(DemoLeiosNotify.BlockOffer.class, DemoLeiosNotify.decode(offer.encode()));
    assertEquals(42, back.point().slot());
    assertEquals(1_234_567, back.ebSize());
    assertArrayEquals(h(2), back.point().ebHash());

    var txs = new DemoLeiosNotify.BlockTxsOffer(new DemoPoint(7, h(3)));
    var back2 =
        assertInstanceOf(DemoLeiosNotify.BlockTxsOffer.class, DemoLeiosNotify.decode(txs.encode()));
    assertEquals(7, back2.point().slot());
  }

  @Test
  void votesRoundTrip() {
    // Respin (PR #2086): leios_vote = [announcing_rb_hash(32), word16 voter_id, sig48].
    var msg =
        new DemoLeiosNotify.Votes(
            List.of(
                new DemoLeiosNotify.Vote(h(4), 1, sig(1)),
                new DemoLeiosNotify.Vote(h(5), 65535, sig(9))));
    var back = assertInstanceOf(DemoLeiosNotify.Votes.class, DemoLeiosNotify.decode(msg.encode()));
    assertEquals(2, back.votes().size());
    assertEquals(65535, back.votes().get(1).voterId()); // word16 max
    assertArrayEquals(h(4), back.votes().get(0).rbHash());
    assertArrayEquals(sig(9), back.votes().get(1).signature());
  }

  @Test
  void singleVoteEncodeIsSelfDescribingArray() {
    // Vote.encode() writes the verbatim per-vote array [rbHash, word16 voterId, sig48] — the same
    // per-vote shape carried inside a Votes message; the index keeps it as rawBytes (#164).
    var vote = new DemoLeiosNotify.Vote(h(7), 65535, sig(3));
    DemoCbor r = new DemoCbor(vote.encode());
    assertEquals(3L, r.readArrayLen());
    assertArrayEquals(h(7), r.readBytes());
    assertEquals(65535L, r.readUInt());
    assertArrayEquals(sig(3), r.readBytes());
  }

  @Test
  void voteEncodingMatchesHandComputedGoldenBytes() {
    // Hand-computed CBOR golden for the respin vote wire: rbHash = 32×0xAB, voterId = 7, sig =
    // 48×0x01. leios_vote = [bytes32, uint, bytes48]:
    //   83                       array(3)
    //   58 20 AB×32              bytes(32)  announcing_rb_hash
    //   07                       uint 7     voter_id
    //   58 30 01×48              bytes(48)  signature
    byte[] rb = new byte[32];
    java.util.Arrays.fill(rb, (byte) 0xAB);
    byte[] sg = new byte[48];
    java.util.Arrays.fill(sg, (byte) 0x01);
    byte[] expectedVote = new byte[1 + 2 + 32 + 1 + 2 + 48];
    int i = 0;
    expectedVote[i++] = (byte) 0x83;
    expectedVote[i++] = (byte) 0x58;
    expectedVote[i++] = (byte) 0x20;
    System.arraycopy(rb, 0, expectedVote, i, 32);
    i += 32;
    expectedVote[i++] = 0x07;
    expectedVote[i++] = (byte) 0x58;
    expectedVote[i++] = (byte) 0x30;
    System.arraycopy(sg, 0, expectedVote, i, 48);
    var vote = new DemoLeiosNotify.Vote(rb, 7, sg);
    assertArrayEquals(expectedVote, vote.encode());

    // And the enclosing MsgLeiosVotes singleton: [4, [vote]] = 82 04 81 ‖ vote.
    byte[] expectedMsg = new byte[3 + expectedVote.length];
    expectedMsg[0] = (byte) 0x82;
    expectedMsg[1] = 0x04;
    expectedMsg[2] = (byte) 0x81;
    System.arraycopy(expectedVote, 0, expectedMsg, 3, expectedVote.length);
    assertArrayEquals(expectedMsg, new DemoLeiosNotify.Votes(List.of(vote)).encode());
  }

  @Test
  void decodesNonCanonicalFixedWidthIntsFromCborg() throws Exception {
    // Hand-build a BlockOffer exactly as cborg would: the size as a fixed-width word32 (0x1a) even
    // though it is small — the form bean's strict CborReader rejects but the testnet emits.
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    o.write(0x83); // array(3)
    o.write(0x02); // key 2 = BlockOffer
    o.write(0x82); // point array(2)
    o.write(0x00); // slot 0
    o.write(0x58);
    o.write(0x20); // bytes(32)
    o.write(h(6));
    o.write(new byte[] {(byte) 0x1a, 0x00, 0x00, 0x00, 0x05}); // word32 size = 5 (non-canonical)
    var msg =
        assertInstanceOf(DemoLeiosNotify.BlockOffer.class, DemoLeiosNotify.decode(o.toByteArray()));
    assertEquals(0, msg.point().slot());
    assertEquals(5, msg.ebSize());
    assertArrayEquals(h(6), msg.point().ebHash());
  }
}
