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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.lang.foreign.MemorySegment;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * NET-10: ChainSync point hashes from the wire are capped at 32 bytes. Without the fix any
 * byte-string that fit the frame (up to the 462 kB cap) was accepted as a block hash. Shorter
 * hashes stay decodable: the loopback suites drive the codecs with short fake points, so exact-32
 * would break those contracts (and turn foreign-point answers into responder-side tears the client
 * hangs on instead of a clean NoIntersect).
 */
final class Regression_net10_chainsync_point_hash_length {

  private static CborReader reader(byte[] bytes) {
    return new CborReader(MemorySegment.ofArray(bytes));
  }

  private static byte[] pointBytes(long slot, int hashLen) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(slot)
        .writeBytes(new byte[hashLen])
        .toByteArray();
  }

  @Test
  void pointHashOfThirtyTwoBytesDecodes() {
    Point p = ChainSync.readPoint(reader(pointBytes(100, 32)));
    assertArrayEquals(new byte[32], p.hash());
  }

  @Test
  void pointHashLongerThanThirtyTwoBytesIsRejected() {
    for (int len : new int[] {33, 64, 1024}) {
      byte[] bad = pointBytes(100, len);
      assertThrows(
          ProtocolException.class,
          () -> ChainSync.readPoint(reader(bad)),
          "a " + len + "-byte point hash must be rejected at the codec boundary");
    }
  }

  @Test
  void shortPointHashStillDecodes() {
    // Loopback-compat: the suites drive the codecs with short fake points.
    assertEquals(1, ChainSync.readPoint(reader(pointBytes(100, 1))).hash().length);
    assertEquals(31, ChainSync.readPoint(reader(pointBytes(100, 31))).hash().length);
  }

  @Test
  void findIntersectWithLongHashIsRejected() {
    // A FindIntersect carrying a 64-byte point hash: encodable (Point carries any bytes),
    // but undecodable. Decoded with the request decoder (FindIntersect is client agency —
    // the message decoder would reject its tag before ever reading the point).
    byte[] msg = ChainSync.findIntersect(List.of(Point.at(7, new byte[64])));
    assertThrows(ProtocolException.class, () -> ChainSync.decodeRequest(reader(msg)));
  }
}
