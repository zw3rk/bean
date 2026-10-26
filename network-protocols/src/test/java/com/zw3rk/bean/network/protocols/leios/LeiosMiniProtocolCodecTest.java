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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Round-trip + malformed-input tests for the four Leios mini-protocol codecs (M8.1) and the
 * RB-header field codec. Self-consistency only (encode∘decode = id); the wire formats are
 * pre-freeze (PIN-AT-BUILD), so byte-exactness is asserted later via golden vectors at the CDDL
 * freeze.
 */
final class LeiosMiniProtocolCodecTest {

  private static byte[] h(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed + i);
    }
    return b;
  }

  // ---- LeiosAnnounce --------------------------------------------------------

  @Test
  void announceRoundTrips() {
    assertEquals(
        new LeiosAnnounce.RequestNext(7),
        LeiosAnnounce.decode(new LeiosAnnounce.RequestNext(7).encode()));
    assertEquals(new LeiosAnnounce.Done(), LeiosAnnounce.decode(new LeiosAnnounce.Done().encode()));

    var ann = new LeiosAnnounce.BlockAnnouncement(42, h(1), 99);
    var back =
        assertInstanceOf(LeiosAnnounce.BlockAnnouncement.class, LeiosAnnounce.decode(ann.encode()));
    assertEquals(42, back.slot());
    assertEquals(99, back.height());
    assertArrayEquals(h(1), back.ebHash());
  }

  @Test
  void announceRejectsBadTag() {
    byte[] bad = new CborWriter().writeArrayHeader(1).writeUInt(9).toByteArray();
    assertThrows(RuntimeException.class, () -> LeiosAnnounce.decode(bad));
  }

  // ---- LeiosVotes -----------------------------------------------------------

  @Test
  void votesRoundTrip() {
    LeiosVote vote = new LeiosVote.Persistent(new byte[8], 3, h(2), new byte[48]);
    var back =
        assertInstanceOf(
            LeiosVotes.Vote.class, LeiosVotes.decode(new LeiosVotes.Vote(vote).encode()));
    assertEquals(vote, back.vote());
    assertEquals(
        new LeiosVotes.RequestNext(4), LeiosVotes.decode(new LeiosVotes.RequestNext(4).encode()));
    assertEquals(new LeiosVotes.Done(), LeiosVotes.decode(new LeiosVotes.Done().encode()));
  }

  // ---- LeiosBlockNotify -----------------------------------------------------

  @Test
  void blockNotifyRoundTrips() {
    assertEquals(
        new LeiosBlockNotify.RequestNext(2),
        LeiosBlockNotify.decode(new LeiosBlockNotify.RequestNext(2).encode()));

    var offer = new LeiosBlockNotify.BlockOffer(7, h(3), 10_000_000L);
    var o =
        assertInstanceOf(
            LeiosBlockNotify.BlockOffer.class, LeiosBlockNotify.decode(offer.encode()));
    assertEquals(7, o.slot());
    assertEquals(10_000_000L, o.ebSize());
    assertArrayEquals(h(3), o.ebHash());

    var txsOffer = new LeiosBlockNotify.BlockTxsOffer(h(4), 500);
    var t =
        assertInstanceOf(
            LeiosBlockNotify.BlockTxsOffer.class, LeiosBlockNotify.decode(txsOffer.encode()));
    assertEquals(500, t.txCount());
    assertArrayEquals(h(4), t.ebHash());

    assertEquals(
        new LeiosBlockNotify.Done(), LeiosBlockNotify.decode(new LeiosBlockNotify.Done().encode()));
  }

  // ---- LeiosFetch -----------------------------------------------------------

  @Test
  void fetchMultiBlockRoundTrips() {
    var req = new LeiosFetch.MultiBlockRequest(List.of(h(1), h(2)));
    var r = assertInstanceOf(LeiosFetch.MultiBlockRequest.class, LeiosFetch.decode(req.encode()));
    assertEquals(2, r.ebHashes().size());
    assertArrayEquals(h(2), r.ebHashes().get(1));

    EndorserBlock eb =
        new EndorserBlock(
            List.of(new EndorserBlock.TxRef(h(5), 100), new EndorserBlock.TxRef(h(6), 200)));
    var block = new LeiosFetch.Block(eb, List.of(new byte[] {9, 8, 7}, new byte[] {1}));
    var b = assertInstanceOf(LeiosFetch.Block.class, LeiosFetch.decode(block.encode()));
    assertEquals(eb, b.eb());
    assertEquals(2, b.txs().size());
    assertArrayEquals(new byte[] {9, 8, 7}, b.txs().get(0));

    assertInstanceOf(
        LeiosFetch.NoMoreBlocks.class, LeiosFetch.decode(new LeiosFetch.NoMoreBlocks().encode()));
  }

  @Test
  void fetchBlockTxsRoundTrips() {
    var req = new LeiosFetch.BlockTxsRequest(h(7), List.of(0, 3, 1000));
    var r = assertInstanceOf(LeiosFetch.BlockTxsRequest.class, LeiosFetch.decode(req.encode()));
    assertEquals(List.of(0, 3, 1000), r.indices());
    assertArrayEquals(h(7), r.ebHash());

    var txs = new LeiosFetch.BlockTxs(List.of(new byte[] {1, 2}, new byte[] {3, 4, 5}));
    var t = assertInstanceOf(LeiosFetch.BlockTxs.class, LeiosFetch.decode(txs.encode()));
    assertEquals(2, t.txs().size());
    assertArrayEquals(new byte[] {3, 4, 5}, t.txs().get(1));

    assertInstanceOf(LeiosFetch.Done.class, LeiosFetch.decode(new LeiosFetch.Done().encode()));
  }

  @Test
  void fetchRejectsBadTag() {
    byte[] bad = new CborWriter().writeArrayHeader(1).writeUInt(42).toByteArray();
    assertThrows(RuntimeException.class, () -> LeiosFetch.decode(bad));
  }

  @Test
  void allMiniProtocolCodecsRejectWideTagsWithoutLow32BitAliasing() {
    byte[] wideDoneAlias =
        new CborWriter().writeArrayHeader(1).writeUInt((1L << 32) + 2L).toByteArray();
    assertThrows(ProtocolException.class, () -> LeiosVotes.decode(wideDoneAlias));
    assertThrows(ProtocolException.class, () -> LeiosAnnounce.decode(wideDoneAlias));
    assertThrows(ProtocolException.class, () -> LeiosFetch.decode(wideDoneAlias));

    byte[] wideNotifyDoneAlias =
        new CborWriter().writeArrayHeader(1).writeUInt((1L << 32) + 3L).toByteArray();
    assertThrows(ProtocolException.class, () -> LeiosBlockNotify.decode(wideNotifyDoneAlias));
  }

  // ---- LeiosRbFields (header recognition) -----------------------------------

  @Test
  void rbFieldsCodecRoundTrips() {
    LeiosRbFields announcing = LeiosRbFields.announcing(h(8), 1_234_567L, true);
    assertEquals(announcing, LeiosRbFields.decode(announcing.encode()));

    LeiosRbFields none = LeiosRbFields.none();
    LeiosRbFields back = LeiosRbFields.decode(none.encode());
    assertEquals(none, back);
    org.junit.jupiter.api.Assertions.assertEquals(false, back.announcesEb());
  }
}
