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
package com.zw3rk.bean.network.protocols.handshake;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import org.junit.jupiter.api.Test;

/** CN67: networkMagic is a Word32 on the wire; the responder-side decode refuses anything wider. */
final class Regression_cn67_handshake_magic_word32 {

  /** A MsgProposeVersions offering v14 with the given magic. */
  private static byte[] propose(long magic) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(0);
    w.writeMapHeader(1).writeUInt(14);
    w.writeArrayHeader(4).writeUInt(magic).writeBool(true).writeUInt(0).writeBool(false);
    return w.toByteArray();
  }

  /** Whether the responder keeps the offered v14 data as undecodable (answered by a decode error). */
  private static boolean malformed(long magic) {
    return Handshake.decodeOffers(new CborReader(MemorySegment.ofArray(propose(magic))))
        .get(14)
        .malformed();
  }

  /** CN67 (+): the Word32 boundaries are accepted. */
  @Test
  void word32BoundariesAreAccepted() {
    assertFalse(malformed(0L));
    assertFalse(malformed(764824073L));
    assertFalse(malformed(4294967295L));
  }

  /** CN67 (-, regression): 2^32 and a uint at or above 2^63 are refused. */
  @Test
  void magicOutsideWord32IsRefused() {
    assertTrue(malformed(4294967296L));
    assertTrue(malformed(Long.MIN_VALUE)); // 2^63 as unsigned
    assertTrue(malformed(-1L)); // 2^64 - 1 as unsigned
  }
}
