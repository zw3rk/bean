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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.io.InputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import org.junit.jupiter.api.Test;

/**
 * {@link BlockView#blockBytes()} (NDC-13): the era block {@code [header, segment...]} as a definite
 * array over the retained header and segments, without the {@code cardanoBlock} era wrapper. The
 * fixtures are real, repository-owned blocks; the expected bytes are cut from them by the reader
 * and not produced by the method under test.
 */
final class BlockViewBlockBytesTest {

  private static byte[] resource(String name) throws Exception {
    try (InputStream in = BlockViewBlockBytesTest.class.getResourceAsStream("/leios/" + name)) {
      return in.readAllBytes();
    }
  }

  /** The inner {@code eraBlock} item of a bare {@code [era, eraBlock]}, sliced by a reader. */
  private static byte[] innerOf(byte[] bare) {
    CborReader r = new CborReader(MemorySegment.ofArray(bare));
    assertEquals(2L, r.readArrayHeader());
    r.readUInt();
    return r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
  }

  private static void assertSliceEquals(String fixture) throws Exception {
    byte[] bare = BlockView.unwrapFetchedBlock(resource(fixture));
    BlockView view = BlockView.decode(bare);
    assertArrayEquals(innerOf(bare), view.blockBytes(), fixture);
  }

  @Test
  void aConwayBlockIsTheInnerItemOfItsBytes() throws Exception {
    assertSliceEquals("blk-17246-conway.cbor");
    BlockView v = BlockView.decode(BlockView.unwrapFetchedBlock(resource("blk-17246-conway.cbor")));
    assertEquals(0x85, v.blockBytes()[0] & 0xff, "a definite five-element record");
  }

  @Test
  void aSegregatedDijkstraRankingBlockIsTheInnerItemOfItsBytes() throws Exception {
    assertSliceEquals("rb-81117-dijkstra.cbor");
  }

  @Test
  void aNonSegregatedDijkstraBlockIsTheInnerItemOfItsBytes() throws Exception {
    assertSliceEquals("rb-17247-dijkstra-nonseg.cbor");
    BlockView v =
        BlockView.decode(BlockView.unwrapFetchedBlock(resource("rb-17247-dijkstra-nonseg.cbor")));
    assertTrue(v.isNonSegregatedDijkstra());
    assertEquals(0x82, v.blockBytes()[0] & 0xff, "[header, block_body]");
  }

  @Test
  void anIndefiniteOuterArrayComesOutDefiniteOverTheSameParts() throws Exception {
    byte[] bare = BlockView.unwrapFetchedBlock(resource("blk-17246-conway.cbor"));
    BlockView def = BlockView.decode(bare);
    CborWriter outer = new CborWriter().writeEncoded(new byte[] {(byte) 0x9f});
    outer.writeEncoded(def.headerCbor());
    for (byte[] segment : def.bodySegments()) {
      outer.writeEncoded(segment);
    }
    outer.writeEncoded(new byte[] {(byte) 0xff});
    byte[] indefinite =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(def.eraIndex())
            .writeEncoded(outer.toByteArray())
            .toByteArray();
    BlockView indef = BlockView.decode(indefinite);
    assertEquals(0x9f, innerOf(indefinite)[0] & 0xff, "the input outer array is indefinite");
    assertArrayEquals(def.blockBytes(), indef.blockBytes());
    assertFalse(
        java.util.Arrays.equals(innerOf(indefinite), indef.blockBytes()),
        "the outer framing is written fresh, not echoed");
  }

  @Test
  void aChangedSegmentChangesTheBytes() throws Exception {
    BlockView v = BlockView.decode(BlockView.unwrapFetchedBlock(resource("blk-17246-conway.cbor")));
    java.util.List<byte[]> changed = new java.util.ArrayList<>(v.bodySegments());
    changed.set(0, new byte[] {(byte) 0x82, 0x00, 0x00});
    assertFalse(java.util.Arrays.equals(changed.get(0), v.bodySegments().get(0)));
    BlockView other = new BlockView(v.eraIndex(), v.header(), v.headerCbor(), changed, v.raw());
    assertFalse(java.util.Arrays.equals(v.blockBytes(), other.blockBytes()));
  }

  @Test
  void anUnparsedEraHasNoBlockBytes() {
    // [1, ...]: a Byron-era arm is the skip sentinel, not a block bean can write
    BlockView sentinel = BlockView.decode(new byte[] {(byte) 0x82, 0x01, (byte) 0x80});
    assertThrows(IllegalStateException.class, sentinel::blockBytes);
  }
}
