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
package com.zw3rk.bean.network.mux;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** The 8-byte SDU header encoding, verified against network-mux/Codec.hs. */
final class SduHeaderTest {

  private static byte[] hex(String s) {
    byte[] out = new byte[s.length() / 2];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
    }
    return out;
  }

  @Test
  void encodesInitiatorHeader() {
    // ts=0x01020304, protocol 2, initiator, length 5.
    assertArrayEquals(hex("0102030400020005"), new SduHeader(0x01020304, 2, false, 5).encode());
  }

  @Test
  void encodesResponderBit() {
    // protocol 3, responder => conversation id 0x8003.
    assertArrayEquals(hex("0000000080030000"), new SduHeader(0, 3, true, 0).encode());
  }

  @Test
  void decodeIsInverseOfEncode() {
    SduHeader original = new SduHeader(0xCAFEBABE, 4, true, 1234);
    SduHeader decoded = SduHeader.decode(original.encode(), 0);
    assertEquals(original, decoded);
  }

  @Test
  void decodesResponderAndProtocol() {
    SduHeader h = SduHeader.decode(hex("0000000080020010"), 0);
    assertEquals(2, h.protocolId());
    assertTrue(h.responder());
    assertEquals(16, h.length());

    SduHeader initiator = SduHeader.decode(hex("0000000000030000"), 0);
    assertEquals(3, initiator.protocolId());
    assertFalse(initiator.responder());
  }

  @Test
  void rejectsShortHeaderBuffer() {
    assertThrows(MuxException.class, () -> SduHeader.decode(hex("00000000"), 0));
  }

  @Test
  void rejectsOutOfRangeFields() {
    assertThrows(IllegalArgumentException.class, () -> new SduHeader(0, 0x8000, false, 0));
    assertThrows(IllegalArgumentException.class, () -> new SduHeader(0, 0, false, 0x10000));
  }
}
