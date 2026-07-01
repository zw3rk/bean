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
package com.zw3rk.bean.network.protocols.blockfetch;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.chainsync.ChainSync;
import com.zw3rk.bean.network.protocols.era.Era;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** BlockFetch message encoding/decoding and the era-tagged block view. */
final class BlockFetchCodecTest {

  private static byte[] hex(String s) {
    byte[] out = new byte[s.length() / 2];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
    }
    return out;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static CborReader reader(byte[] bytes) {
    return new CborReader(MemorySegment.ofArray(bytes));
  }

  /** A minimal but well-formed Conway block [7, [header, [], [], {}, []]]. */
  private static byte[] conwayBlock(long blockNo, long slot, long bodySize) {
    byte[] header =
        new CborWriter()
            .writeArrayHeader(2) // header
            .writeArrayHeader(10) // header_body
            .writeUInt(blockNo)
            .writeUInt(slot)
            .writeNull()
            .writeBytes(filled(32, 0x11))
            .writeBytes(filled(32, 0x22))
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0x33))
            .writeBytes(filled(80, 0x44))
            .writeUInt(bodySize)
            .writeBytes(filled(32, 0x55))
            .writeArrayHeader(4)
            .writeBytes(filled(32, 0x66))
            .writeUInt(0)
            .writeUInt(0)
            .writeBytes(filled(64, 0x77))
            .writeArrayHeader(2)
            .writeUInt(9)
            .writeUInt(0)
            .writeBytes(filled(448, 0x88)) // body_signature
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK) // cardanoBlock = [7, conway.block]
        .writeArrayHeader(5)
        .writeEncoded(header)
        .writeArrayHeader(0) // transaction_bodies
        .writeArrayHeader(0) // transaction_witness_sets
        .writeMapHeader(0) // auxiliary_data_set
        .writeArrayHeader(0) // invalid_transactions
        .toByteArray();
  }

  private static byte[] dijkstraBlock(long blockNo, long slot) {
    List<byte[]> segments =
        List.of(
            new CborWriter().writeArrayHeader(0).toByteArray(), // transaction_bodies
            new CborWriter().writeArrayHeader(0).toByteArray(), // transaction_witness_sets
            new CborWriter().writeMapHeader(0).toByteArray(), // auxiliary_data_set
            new CborWriter().writeArrayHeader(0).toByteArray(), // invalid_transactions
            new CborWriter().writeArrayHeader(1).writeUInt(1).toByteArray(), // leios cert
            new CborWriter().writeNull().toByteArray()); // peras cert absent
    byte[] header =
        new CborWriter()
            .writeArrayHeader(2) // header
            .writeArrayHeader(10) // Praos header_body
            .writeUInt(blockNo)
            .writeUInt(slot)
            .writeNull()
            .writeBytes(filled(32, 0x11))
            .writeBytes(filled(32, 0x22))
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0x33))
            .writeBytes(filled(80, 0x44))
            .writeUInt(segments.stream().mapToInt(s -> s.length).sum())
            .writeBytes(bodyHash(segments))
            .writeArrayHeader(4)
            .writeBytes(filled(32, 0x66))
            .writeUInt(0)
            .writeUInt(0)
            .writeBytes(filled(64, 0x77))
            .writeArrayHeader(2)
            .writeUInt(12)
            .writeUInt(0)
            .writeBytes(filled(448, 0x88))
            .toByteArray();
    CborWriter block =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(Era.DIJKSTRA.blockArm())
            .writeArrayHeader(7)
            .writeEncoded(header);
    for (byte[] segment : segments) {
      block.writeEncoded(segment);
    }
    return block.toByteArray();
  }

  private static byte[] bodyHash(List<byte[]> segments) {
    byte[] concat = new byte[segments.size() * 32];
    int offset = 0;
    for (byte[] segment : segments) {
      byte[] hash = Blake2b.hash256(segment);
      System.arraycopy(hash, 0, concat, offset, 32);
      offset += 32;
    }
    return Blake2b.hash256(concat);
  }

  @Test
  void encodesRequestRangeAndClientDone() {
    byte[] enc = BlockFetch.requestRange(Point.ORIGIN, Point.at(100, filled(32, 0xAB)));
    CborReader r = reader(enc);
    assertEquals(3, r.readArrayHeader());
    assertEquals(0, r.readUInt()); // MsgRequestRange tag
    assertTrue(ChainSync.readPoint(r).isOrigin());
    Point to = ChainSync.readPoint(r);
    assertEquals(100, to.slotNo());
    assertArrayEquals(filled(32, 0xAB), to.hash());

    assertArrayEquals(hex("8101"), BlockFetch.clientDone());
  }

  @Test
  void decodesControlMessages() {
    assertInstanceOf(BlockFetchMessage.StartBatch.class, BlockFetch.decode(reader(hex("8102"))));
    assertInstanceOf(BlockFetchMessage.NoBlocks.class, BlockFetch.decode(reader(hex("8103"))));
    assertInstanceOf(BlockFetchMessage.BatchDone.class, BlockFetch.decode(reader(hex("8105"))));
  }

  @Test
  void decodesBlockPreservingBytes() {
    byte[] block = conwayBlock(10, 20, 0);
    byte[] msg =
        new CborWriter().writeArrayHeader(2).writeUInt(4).writeEncoded(block).toByteArray();
    BlockFetchMessage.Block decoded =
        assertInstanceOf(BlockFetchMessage.Block.class, BlockFetch.decode(reader(msg)));
    assertArrayEquals(block, decoded.raw());
  }

  @Test
  void rejectsUnknownTag() {
    assertThrows(ProtocolException.class, () -> BlockFetch.decode(reader(hex("8109"))));
  }

  @Test
  void decodesConwayBlockView() {
    BlockView view = BlockView.decode(conwayBlock(4356576L, 114146716L, 4L));
    assertTrue(view.isConway());
    assertEquals(BlockView.CONWAY_BLOCK, view.eraIndex());
    assertEquals(4356576L, view.header().blockNo());
    assertEquals(114146716L, view.header().slot());
    assertEquals(4, view.bodySegments().size()); // tx_bodies, tx_wits, aux, invalid
    assertEquals(32, view.headerHash().length);
    assertEquals(32, view.computedBodyHash().length);
  }

  @Test
  void decodesDijkstraRankingBlockViewAndNamesIt() {
    BlockView view = BlockView.decode(dijkstraBlock(123, 456));
    assertFalse(view.isConway());
    assertTrue(view.isDijkstra());
    assertTrue(view.isPraosRankingBlock());
    assertEquals(8, view.eraIndex());
    assertEquals(123, view.header().blockNo());
    assertEquals(456, view.header().slot());
    assertEquals(6, view.bodySegments().size());
    assertEquals(Optional.of(Era.DIJKSTRA), view.era());
    IllegalStateException ex = assertThrows(IllegalStateException.class, view::requireConway);
    assertTrue(ex.getMessage().contains("Dijkstra"), ex.getMessage());
    assertEquals(32, view.headerHash().length);
    assertArrayEquals(view.header().bodyHash(), view.computedBodyHash());
  }
}
