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
package com.zw3rk.bean.network.protocols.leios;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.network.protocols.ProtocolException;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Regression coverage for the current CIP-0164 Leios wire shapes. */
final class LeiosCodecTest {

  private static byte[] filled(int size, int value) {
    byte[] bytes = new byte[size];
    java.util.Arrays.fill(bytes, (byte) value);
    return bytes;
  }

  private static String hex(byte[] bytes) {
    return HexFormat.of().formatHex(bytes);
  }

  @Test
  void endorserBlockUsesOuterArrayAroundOrderedMap() {
    byte[] hash = filled(32, 0x11);
    EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(hash, 258)));

    assertEquals("81a15820" + "11".repeat(32) + "190102", hex(eb.encode()));
    assertEquals(eb, EndorserBlock.decode(eb.encode()));
    assertEquals(1, eb.referenceCount());
    assertEquals(258, eb.totalTxBytes());
  }

  @Test
  void endorserBlockPreservesRawInboundCborForHashing() {
    byte[] raw = HexFormat.of().parseHex("81a15820" + "12".repeat(32) + "1801");
    EndorserBlock decoded = EndorserBlock.decode(raw);

    assertArrayEquals(raw, decoded.encode());
    assertEquals("81a15820" + "12".repeat(32) + "01", hex(decoded.encodeCanonical()));
  }

  @Test
  void endorserBlockRejectsDuplicateTxRefsAndBadSizes() {
    byte[] hash = filled(32, 0x22);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EndorserBlock(
                List.of(new EndorserBlock.TxRef(hash, 1), new EndorserBlock.TxRef(hash, 2))));
    assertThrows(IllegalArgumentException.class, () -> new EndorserBlock.TxRef(hash, 65_536));
    assertThrows(IllegalArgumentException.class, () -> new EndorserBlock.TxRef(new byte[31], 1));
  }

  @Test
  void voteUsesCurrentAppendixBShapeWithoutPrototypeVariantTag() {
    LeiosVote vote = new LeiosVote(7, filled(32, 0x33), 9, filled(48, 0x44));

    assertEquals("84075820" + "33".repeat(32) + "095830" + "44".repeat(48), hex(vote.encode()));
    assertEquals(vote, LeiosVote.decode(vote.encode()));
    assertThrows(
        IllegalArgumentException.class, () -> new LeiosVote(7, filled(31, 0x33), 9, filled(48, 0)));
    assertThrows(
        IllegalArgumentException.class, () -> new LeiosVote(7, filled(32, 0x33), 9, filled(47, 0)));
  }

  @Test
  void certificateUsesCurrentAppendixBShape() {
    LeiosCertificate cert =
        new LeiosCertificate(
            10, filled(32, 0x55), new byte[] {(byte) 0b1010_0000}, filled(48, 0x66));

    assertEquals("840a5820" + "55".repeat(32) + "41a05830" + "66".repeat(48), hex(cert.encode()));
    assertEquals(cert, LeiosCertificate.decode(cert.encode()));
  }

  @Test
  void announceMessagesRoundTripWithCurrentFields() {
    assertEquals(
        new LeiosAnnounce.RequestNext(3),
        LeiosAnnounce.decode(new LeiosAnnounce.RequestNext(3).encode()));
    LeiosAnnounce.BlockAnnouncement announcement =
        new LeiosAnnounce.BlockAnnouncement(11, filled(32, 0x77), 12);

    assertEquals("84010b5820" + "77".repeat(32) + "0c", hex(announcement.encode()));
    assertEquals(announcement, LeiosAnnounce.decode(announcement.encode()));
    assertInstanceOf(
        LeiosAnnounce.Done.class, LeiosAnnounce.decode(new LeiosAnnounce.Done().encode()));
  }

  @Test
  void blockNotifyUsesSlotHashHeightForBothOfferKinds() {
    LeiosBlockNotify.BlockOffer blockOffer =
        new LeiosBlockNotify.BlockOffer(20, filled(32, 0x88), 21);
    LeiosBlockNotify.BlockTxsOffer txsOffer =
        new LeiosBlockNotify.BlockTxsOffer(20, filled(32, 0x88), 21);

    assertEquals("8401145820" + "88".repeat(32) + "15", hex(blockOffer.encode()));
    assertEquals("8402145820" + "88".repeat(32) + "15", hex(txsOffer.encode()));
    assertEquals(blockOffer, LeiosBlockNotify.decode(blockOffer.encode()));
    assertEquals(txsOffer, LeiosBlockNotify.decode(txsOffer.encode()));
  }

  @Test
  void fetchBlockTxsRequestCarriesOpaqueCompressedBitmapBytes() {
    LeiosFetch.BlockTxsRequest request =
        new LeiosFetch.BlockTxsRequest(filled(32, 0x99), new byte[] {1, 2, 3});

    assertEquals("83035820" + "99".repeat(32) + "43010203", hex(request.encode()));
    LeiosFetch.BlockTxsRequest decoded =
        assertInstanceOf(LeiosFetch.BlockTxsRequest.class, LeiosFetch.decode(request.encode()));
    assertArrayEquals(new byte[] {1, 2, 3}, decoded.txIndexesBitmap());
  }

  @Test
  void fetchRoundTripsEbAndTransactions() {
    EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(filled(32, 0xaa), 3)));
    LeiosFetch.Block block = new LeiosFetch.Block(eb, List.of(new byte[] {1}, new byte[] {2, 3}));
    assertEquals(
        eb, assertInstanceOf(LeiosFetch.Block.class, LeiosFetch.decode(block.encode())).eb());

    LeiosFetch.MultiBlockRequest multi =
        new LeiosFetch.MultiBlockRequest(List.of(filled(32, 0xbb), filled(32, 0xcc)));
    assertEquals(
        2,
        assertInstanceOf(LeiosFetch.MultiBlockRequest.class, LeiosFetch.decode(multi.encode()))
            .ebHashes()
            .size());
  }

  @Test
  void fetchBlockPreservesEmbeddedEndorserBlockRawCbor() {
    byte[] rawEb = HexFormat.of().parseHex("81a15820" + "13".repeat(32) + "1801");
    byte[] wire = HexFormat.of().parseHex("8301" + hex(rawEb) + "80"); // MsgLeiosBlock(rawEb, [])

    LeiosFetch.Block block = assertInstanceOf(LeiosFetch.Block.class, LeiosFetch.decode(wire));

    assertArrayEquals(rawEb, block.eb().encode());
    assertEquals("81a15820" + "13".repeat(32) + "01", hex(block.eb().encodeCanonical()));
  }

  @Test
  void rejectsMalformedProtocolMessages() {
    assertThrows(IllegalArgumentException.class, () -> new LeiosAnnounce.RequestNext(0));
    assertThrows(IllegalArgumentException.class, () -> new LeiosVotes.RequestNext(10_001));
    assertThrows(
        ProtocolException.class, () -> LeiosFetch.decode(new byte[] {(byte) 0x81, 0x18, 99}));
  }

  @Test
  void defensivelyCopiesMutableInputsAndAccessors() {
    byte[] hash = filled(32, 0xdd);
    byte[] sig = filled(48, 0xee);
    LeiosVote vote = new LeiosVote(1, hash, 2, sig);
    hash[0] = 0;
    sig[0] = 0;
    assertEquals((byte) 0xdd, vote.endorserBlockHash()[0]);
    assertEquals((byte) 0xee, vote.voteSignature()[0]);

    byte[] returned = vote.endorserBlockHash();
    returned[0] = 0;
    assertEquals((byte) 0xdd, vote.endorserBlockHash()[0]);
  }
}
