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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The wire→record normalization boundary (plan §5 B.2): demo-wire types in, normalized index
 * records out, with the {@code sigValidShape} structural rule pinned down (rules 4/8).
 */
final class LeiosWireAdapterTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  // --- EB normalization (positive) ----------------------------------------------------------

  @Test
  void normalizesEndorserBlockToEbRecord() {
    byte[] ebHash = filled(32, 0x11);
    EndorserBlock eb =
        new EndorserBlock(
            List.of(
                new EndorserBlock.TxRef(filled(32, 0xA1), 100),
                new EndorserBlock.TxRef(filled(32, 0xA2), 250)));
    DemoPoint point = new DemoPoint(42, ebHash);

    EbRecord r = LeiosWireAdapter.toEbRecord(point, eb);

    assertArrayEquals(ebHash, r.ebHash());
    assertEquals(42, r.slot());
    assertEquals(2, r.refCount());
    assertEquals(350, r.totalTxBytes(), "totalTxBytes is the sum of the references' sizes");
    assertEquals(42, r.firstSeenSlot(), "firstSeenSlot is the EB's own slot at observation");
  }

  @Test
  void normalizesFetchBlockToEbRecordAndTxRefs() {
    byte[] ebHash = filled(32, 0x22);
    byte[] h1 = filled(32, 0xB1);
    byte[] h2 = filled(32, 0xB2);
    DemoLeiosFetch.Block block =
        new DemoLeiosFetch.Block(
            List.of(new DemoLeiosFetch.TxRef(h1, 11), new DemoLeiosFetch.TxRef(h2, 22)));
    DemoPoint point = new DemoPoint(7, ebHash);

    EbRecord rec = LeiosWireAdapter.toEbRecord(point, block);
    assertEquals(7, rec.slot());
    assertEquals(2, rec.refCount());
    assertEquals(33, rec.totalTxBytes());

    EbTxRefs refs = LeiosWireAdapter.toEbTxRefs(point, block);
    assertArrayEquals(ebHash, refs.ebHash());
    assertEquals(2, refs.size());
    assertArrayEquals(h1, refs.txHashes().get(0), "tx hashes preserve EB-reference order");
    assertArrayEquals(h2, refs.txHashes().get(1));
  }

  @Test
  void normalizesEndorserBlockTxRefsInOrder() {
    byte[] h0 = filled(32, 0xC0);
    byte[] h1 = filled(32, 0xC1);
    EndorserBlock eb =
        new EndorserBlock(
            List.of(new EndorserBlock.TxRef(h0, 1), new EndorserBlock.TxRef(h1, 2)));
    EbTxRefs refs = LeiosWireAdapter.toEbTxRefs(new DemoPoint(3, filled(32, 0x33)), eb);

    assertEquals(2, refs.size());
    assertArrayEquals(h0, refs.txHashes().get(0));
    assertArrayEquals(h1, refs.txHashes().get(1));
  }

  // --- vote normalization + sigValidShape (positive + negative) -----------------------------

  @Test
  void normalizesVoteWithValidShapeForA48ByteSignature() {
    byte[] ebHash = filled(32, 0x44);
    // A prototype BLS12-381 G1 signature is a 48-byte compressed point.
    byte[] sig48 = filled(VoteRecord.BLS_G1_COMPRESSED_LEN, 0x09);
    DemoLeiosNotify.Vote vote = new DemoLeiosNotify.Vote(99, ebHash, 5, sig48);

    VoteRecord r = LeiosWireAdapter.toVoteRecord(vote);

    assertArrayEquals(ebHash, r.ebHash());
    assertEquals(5, r.voterId());
    assertEquals(99, r.slot());
    assertArrayEquals(sig48, r.signature());
    assertTrue(r.sigValidShape(), "a 48-byte signature has valid G1 shape");
  }

  @Test
  void normalizesVoteWithInvalidShapeForAWrongLengthSignature() {
    // 64 bytes (an Ed25519-sized signature) is NOT a 48-byte G1 point → shape-invalid.
    byte[] sigWrong = filled(64, 0x07);
    DemoLeiosNotify.Vote vote = new DemoLeiosNotify.Vote(1, filled(32, 0x55), 2, sigWrong);

    VoteRecord r = LeiosWireAdapter.toVoteRecord(vote);

    assertFalse(r.sigValidShape(), "a non-48-byte signature fails the structural G1 shape check");
    assertArrayEquals(sigWrong, r.signature(), "the signature bytes are still recorded");
  }

  @Test
  void recordsDefensivelyCopyArraysOnTheWayOut() {
    byte[] ebHash = filled(32, 0x66);
    EbRecord r = LeiosWireAdapter.toEbRecord(new DemoPoint(1, ebHash), new EndorserBlock(List.of()));
    // Mutating the caller's array must not change the record (the record cloned on the way in).
    ebHash[0] = (byte) 0xFF;
    assertEquals(0x66, r.ebHash()[0] & 0xFF, "EbRecord defensively copied the EB hash");
  }
}
