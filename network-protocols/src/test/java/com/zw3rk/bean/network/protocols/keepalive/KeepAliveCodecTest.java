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
package com.zw3rk.bean.network.protocols.keepalive;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.lang.foreign.MemorySegment;
import org.junit.jupiter.api.Test;

/** KeepAlive message encoding/decoding against KeepAlive/Codec.hs. */
final class KeepAliveCodecTest {

  private static byte[] hex(String s) {
    byte[] out = new byte[s.length() / 2];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
    }
    return out;
  }

  @Test
  void encodesKeepAliveAndDone() {
    assertArrayEquals(hex("8200182a"), KeepAlive.keepAlive(42)); // [0, 42]
    assertArrayEquals(hex("8102"), KeepAlive.done()); // [2]
  }

  @Test
  void decodesResponseCookie() {
    // [1, 42]
    int cookie = KeepAlive.decodeResponse(new CborReader(MemorySegment.ofArray(hex("8201182a"))));
    assertEquals(42, cookie);
  }

  @Test
  void rejectsNonResponse() {
    // [0, 42] is a request, not a response.
    assertThrows(
        ProtocolException.class,
        () -> KeepAlive.decodeResponse(new CborReader(MemorySegment.ofArray(hex("8200182a")))));
  }
}
