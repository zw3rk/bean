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
package com.zw3rk.bean.network.protocols.chainsync;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/** ChainSync message encoding/decoding against chain-sync.cddl. */
final class ChainSyncCodecTest {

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

  @Test
  void encodesRequestAndIntersectAndDone() {
    assertArrayEquals(hex("8100"), ChainSync.requestNext());
    assertArrayEquals(hex("8107"), ChainSync.done());
    // findIntersect([origin]) = [4, [_ [] ]] — CN109: indefinite list when non-empty, as the
    // reference's encodeList (was the definite 82048180).
    assertArrayEquals(hex("82049f80ff"), ChainSync.findIntersect(List.of(Point.ORIGIN)));
  }

  @Test
  void pointRoundTrips() {
    Point p = Point.at(12345, filled(32, 0xAB));
    CborWriter w = new CborWriter();
    ChainSync.writePoint(w, p);
    assertEquals(p, ChainSync.readPoint(reader(w.toByteArray())));

    CborWriter o = new CborWriter();
    ChainSync.writePoint(o, Point.ORIGIN);
    assertTrue(ChainSync.readPoint(reader(o.toByteArray())).isOrigin());
  }

  @Test
  void decodesIntersectFound() {
    byte[] h = filled(32, 0xAB);
    byte[] tipHash = filled(32, 0xCD);
    byte[] msg =
        new CborWriter()
            .writeArrayHeader(3)
            .writeUInt(5)
            .writeArrayHeader(2)
            .writeUInt(100)
            .writeBytes(h) // point [100, h]
            .writeArrayHeader(2)
            .writeArrayHeader(2)
            .writeUInt(200)
            .writeBytes(tipHash)
            .writeUInt(42) // tip [[200, tipHash], 42]
            .toByteArray();
    ChainSyncMessage.IntersectFound found =
        assertInstanceOf(ChainSyncMessage.IntersectFound.class, ChainSync.decode(reader(msg)));
    assertEquals(100, found.point().slotNo());
    assertArrayEquals(h, found.point().hash());
    assertEquals(200, found.tip().point().slotNo());
    assertEquals(42, found.tip().blockNo());
  }

  @Test
  void decodesRollForwardPreservingHeaderBytes() {
    byte[] header =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(6)
            .writeCborInCbor(new byte[] {1, 2, 3})
            .toByteArray();
    byte[] msg =
        new CborWriter()
            .writeArrayHeader(3)
            .writeUInt(2)
            .writeEncoded(header) // header element is a bare item (live wire form)
            .writeArrayHeader(2)
            .writeArrayHeader(0)
            .writeUInt(7) // tip [origin, 7]
            .toByteArray();
    ChainSyncMessage.RollForward rf =
        assertInstanceOf(ChainSyncMessage.RollForward.class, ChainSync.decode(reader(msg)));
    assertArrayEquals(header, rf.header());
    assertEquals(7, rf.tip().blockNo());
    assertTrue(rf.tip().point().isOrigin());
  }

  @Test
  void rejectsAnOversizedRollForwardHeader() {
    // CONS-9: a followed header above the 16 kB DoS cap (a real Conway header is ~1 kB) is rejected
    // before it is materialised. Here the header item is a >16 kB byte string.
    byte[] bigHeader = new CborWriter().writeBytes(new byte[16 * 1024 + 1]).toByteArray();
    byte[] msg =
        new CborWriter()
            .writeArrayHeader(3)
            .writeUInt(2)
            .writeEncoded(bigHeader)
            .writeArrayHeader(2)
            .writeArrayHeader(0)
            .writeUInt(7) // tip [origin, 7]
            .toByteArray();
    assertThrows(ProtocolException.class, () -> ChainSync.decode(reader(msg)));
  }

  @Test
  void rejectsTooManyIntersectPoints() {
    // N2N-PTS-1: FindIntersect [4, array(1001 points)] — over the 1000 cap → rejected at the array
    // header (before reading the points). A legitimate sparse checkpoint list is a few dozen.
    byte[] over =
        new CborWriter().writeArrayHeader(2).writeUInt(4).writeArrayHeader(1001).toByteArray();
    assertThrows(ProtocolException.class, () -> ChainSync.decodeRequest(reader(over)));
    // A normal FindIntersect [4, [ [] ]] (one origin point) still decodes.
    byte[] ok =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(4)
            .writeArrayHeader(1)
            .writeArrayHeader(0)
            .toByteArray();
    assertInstanceOf(ChainSyncRequest.FindIntersect.class, ChainSync.decodeRequest(reader(ok)));
  }

  @Test
  void decodesAwaitReplyAndRollBackward() {
    assertInstanceOf(ChainSyncMessage.AwaitReply.class, ChainSync.decode(reader(hex("8101"))));
    byte[] rollback =
        new CborWriter()
            .writeArrayHeader(3)
            .writeUInt(3)
            .writeArrayHeader(0) // rollback to origin
            .writeArrayHeader(2)
            .writeArrayHeader(0)
            .writeUInt(0)
            .toByteArray();
    assertInstanceOf(ChainSyncMessage.RollBackward.class, ChainSync.decode(reader(rollback)));
  }

  @Test
  void rejectsInitiatorOrUnknownTag() {
    // tag 0 = requestNext is ours, not a server message.
    assertThrows(ProtocolException.class, () -> ChainSync.decode(reader(hex("8100"))));
    assertThrows(ProtocolException.class, () -> ChainSync.decode(reader(hex("8109"))));
  }
}
