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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.PraosHeader;
import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.crypto.Blake2b;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Q30: {@link ChainIntegrity#verify} accepts a Dijkstra block body whose header commits EITHER
 * Haskell rule (owner rule 2026-10-13, accept what either accepts).
 *
 * <ul>
 *   <li>Pin cardano-ledger a8202cd7f3, {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/
 *       BlockBody/Internal.hs:118}: {@code hashBlockBody (MkDijkstraBlockBody m) = extractHash $
 *       getMemoBytesHash m}, one Blake2b-256 of the single block_body (no second hash).
 *   <li>Relays cardano-ledger-conway-1.22.1.0 tree, same file {@code :112, :213-239}: {@code
 *       hashBlockBody = dbbHash}, {@code hashDijkstraSegWits} hashes each of four or five segments
 *       and hashes their concatenation.
 * </ul>
 */
final class ChainIntegrityDijkstraBodyHashTest {

  private static final byte[] EMPTY_BODY = {
    (byte) 0x84, (byte) 0xf6, (byte) 0x80, (byte) 0xf6, (byte) 0xf6
  };

  /**
   * An arm-8 block [8, [header, parts...]] whose header (from a real Conway block) commits hash.
   */
  private static byte[] dijkstraBlock(byte[] committedHash, byte[]... parts) throws IOException {
    byte[] conway;
    try (InputStream in =
        ChainIntegrityDijkstraBodyHashTest.class.getResourceAsStream(
            "/block/preview-conway-block.cbor")) {
      conway = in.readAllBytes();
    }
    byte[] header = SegwitBlock.decode(conway).header();
    byte[] old = PraosHeader.decode(header).blockBodyHash();
    int at = indexOf(header, old);
    byte[] patched = header.clone();
    System.arraycopy(committedHash, 0, patched, at, 32);
    CborWriter w = new CborWriter().writeArrayHeader(2).writeUInt(8);
    w.writeArrayHeader(1 + parts.length).writeEncoded(patched);
    for (byte[] p : parts) {
      w.writeEncoded(p);
    }
    return w.toByteArray();
  }

  private static int indexOf(byte[] hay, byte[] needle) {
    for (int i = 0; i + needle.length <= hay.length; i++) {
      if (Arrays.equals(Arrays.copyOfRange(hay, i, i + needle.length), needle)) {
        return i;
      }
    }
    throw new IllegalStateException("hash not in header");
  }

  @Test
  void aOneSegmentBodyCommittedByASingleHashVerifies() throws IOException {
    byte[] block = dijkstraBlock(Blake2b.hash256(EMPTY_BODY), EMPTY_BODY);
    assertEquals(1, ChainIntegrity.verify(List.of(block)).blocksVerified());
  }

  @Test
  void aOneSegmentBodyCommittedByADifferentHashIsRefused() throws IOException {
    byte[] block = dijkstraBlock(Blake2b.hash256(new byte[] {1, 2, 3}), EMPTY_BODY);
    assertThrows(IllegalStateException.class, () -> ChainIntegrity.verify(List.of(block)));
  }

  @Test
  void aFourSegmentBodyCommittedByTheSegmentMerkleVerifies() throws IOException {
    byte[][] segs = {{(byte) 0x80}, {(byte) 0x80}, {(byte) 0xa0}, {(byte) 0x80}};
    byte[] concat = new byte[4 * 32];
    for (int i = 0; i < 4; i++) {
      System.arraycopy(Blake2b.hash256(segs[i]), 0, concat, i * 32, 32);
    }
    byte[] block = dijkstraBlock(Blake2b.hash256(concat), segs);
    assertEquals(1, ChainIntegrity.verify(List.of(block)).blocksVerified());
  }
}
