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
package com.zw3rk.bean.index.leios;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosAnnounce;
import com.zw3rk.bean.network.protocols.leios.LeiosBlockNotify;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

final class LeiosWireAdapterTest {

  @Test
  void announcementToEbVerifiesHashAndPreservesRawCbor() {
    byte[] rawEb = HexFormat.of().parseHex("81a15820" + "11".repeat(32) + "1801");
    EndorserBlock eb = EndorserBlock.decode(rawEb);
    LeiosAnnounce.BlockAnnouncement announcement =
        new LeiosAnnounce.BlockAnnouncement(101, eb.id(), 900);

    LeiosEb indexed = LeiosWireAdapter.toEb(announcement, eb);

    assertArrayEquals(eb.id(), indexed.ebHash());
    assertEquals(101, indexed.slot());
    assertEquals(101, indexed.firstSeenSlot());
    assertEquals(1, indexed.txRefCount());
    assertEquals(1, indexed.totalTxBytes());
    assertArrayEquals(rawEb, indexed.rawBytes());
  }

  @Test
  void blockNotifyOffersMapToEbWithAdvertisedSlot() {
    EndorserBlock eb =
        new EndorserBlock(List.of(new EndorserBlock.TxRef(filled(32, 0x21), 258)));
    LeiosBlockNotify.BlockOffer offer = new LeiosBlockNotify.BlockOffer(33, eb.id(), 99);
    LeiosBlockNotify.BlockTxsOffer txsOffer = new LeiosBlockNotify.BlockTxsOffer(34, eb.id(), 99);

    assertEquals(33, LeiosWireAdapter.toEb(offer, eb).slot());
    assertEquals(34, LeiosWireAdapter.toEb(txsOffer, eb).slot());
    assertEquals(258, LeiosWireAdapter.toEb(offer, eb).totalTxBytes());
  }

  @Test
  void ebHashMismatchIsRejectedBeforeIndexing() {
    EndorserBlock eb =
        new EndorserBlock(List.of(new EndorserBlock.TxRef(filled(32, 0x31), 1)));
    LeiosAnnounce.BlockAnnouncement announcement =
        new LeiosAnnounce.BlockAnnouncement(10, filled(32, 0x32), 11);

    assertThrows(IllegalArgumentException.class, () -> LeiosWireAdapter.toEb(announcement, eb));
  }

  @Test
  void txRefsPreserveEbOrderAndDefensivelyCopy() {
    byte[] tx1 = filled(32, 0x42);
    byte[] tx2 = filled(32, 0x41);
    EndorserBlock eb =
        new EndorserBlock(
            List.of(new EndorserBlock.TxRef(tx1, 1), new EndorserBlock.TxRef(tx2, 2)));
    LeiosEbTxRefs refs = LeiosWireAdapter.toEbTxRefs(eb);

    assertArrayEquals(eb.id(), refs.ebHash());
    assertArrayEquals(tx1, refs.txHashes().get(0));
    assertArrayEquals(tx2, refs.txHashes().get(1));

    tx1[0] = 0;
    byte[] returned = refs.txHashes().get(0);
    returned[0] = 0;
    assertArrayEquals(filled(32, 0x42), refs.txHashes().get(0));
  }

  @Test
  void voteConversionUsesStableVoterKeyAndRawWireBytes() {
    byte[] ebHash = filled(32, 0x51);
    byte[] signature = filled(48, 0x52);
    com.zw3rk.bean.network.protocols.leios.LeiosVote wireVote =
        new com.zw3rk.bean.network.protocols.leios.LeiosVote(
            77, ebHash, 0x0102_0304_0506_0708L, signature);

    LeiosVote indexed = LeiosWireAdapter.toVote(wireVote);

    assertArrayEquals(ebHash, indexed.ebHash());
    assertArrayEquals(
        new byte[] {1, 2, 3, 4, 5, 6, 7, 8},
        indexed.voter(),
        "numeric voter id is stored as an 8-byte big-endian key");
    assertEquals(77, indexed.slot());
    assertArrayEquals(signature, indexed.signature());
    assertArrayEquals(wireVote.encode(), indexed.rawBytes());

    ebHash[0] = 0;
    signature[0] = 0;
    byte[] returned = indexed.voter();
    returned[0] = 0;
    assertArrayEquals(filled(32, 0x51), indexed.ebHash());
    assertArrayEquals(filled(48, 0x52), indexed.signature());
    assertArrayEquals(new byte[] {1, 2, 3, 4, 5, 6, 7, 8}, indexed.voter());
  }

  @Test
  void decodeRateValidationIsRetainedAtAdapterBoundary() {
    byte[] ebHash = filled(32, 0x61);

    assertEquals(new LeiosDecodeRate(ebHash, 2, 3), LeiosWireAdapter.toDecodeRate(ebHash, 2, 3));
    assertThrows(IllegalArgumentException.class, () -> LeiosWireAdapter.toDecodeRate(ebHash, 4, 3));
  }

  private static byte[] filled(int len, int value) {
    byte[] out = new byte[len];
    java.util.Arrays.fill(out, (byte) value);
    return out;
  }
}
