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
package com.zw3rk.bean.index.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/** RFC 6455 framing hardening: masking (W5), fragmentation (W6), control frames (W7), RSV. */
final class WebSocketFramingTest {

  private static InputStream bytes(int... b) {
    byte[] a = new byte[b.length];
    for (int i = 0; i < b.length; i++) {
      a[i] = (byte) b[i];
    }
    return new ByteArrayInputStream(a);
  }

  @Test
  void rejectsUnmaskedClientFrame() {
    // 0x81 = FIN+text; 0x01 = length 1, mask bit NOT set → §5.1 violation, close 1002.
    WebSocketFraming.ProtocolViolation ex =
        assertThrows(
            WebSocketFraming.ProtocolViolation.class,
            () -> WebSocketFraming.readFrame(bytes(0x81, 0x01, 0x41)));
    assertEquals(1002, ex.closeCode);
  }

  @Test
  void rejectsOversizedControlFrame() {
    // 0x89 = FIN+ping; 0xFE = masked + 16-bit length; length 200 (>125) → §5.5 violation.
    WebSocketFraming.ProtocolViolation ex =
        assertThrows(
            WebSocketFraming.ProtocolViolation.class,
            () -> WebSocketFraming.readFrame(bytes(0x89, 0xFE, 0x00, 0xC8)));
    assertEquals(1002, ex.closeCode);
  }

  @Test
  void rejectsNonZeroRsvBits() {
    // 0xC1 = FIN + RSV1 + text → §5.2 violation.
    assertThrows(
        WebSocketFraming.ProtocolViolation.class,
        () -> WebSocketFraming.readFrame(bytes(0xC1, 0x81, 0, 0, 0, 0, 0x41)));
  }

  @Test
  void reassemblesFragmentedTextMessage() throws Exception {
    // text FIN=0 "ab", then continuation FIN=1 "cd" — masked with a zero mask (payload ==
    // plaintext).
    WebSocketFraming.Frame f =
        WebSocketFraming.readFrame(
            bytes(
                0x01, 0x82, 0, 0, 0, 0, 'a', 'b', // text, FIN=0, masked len 2
                0x80, 0x82, 0, 0, 0, 0, 'c', 'd')); // continuation, FIN=1, masked len 2
    assertEquals(WebSocketFraming.OP_TEXT, f.opcode());
    assertEquals("abcd", new String(f.payload(), StandardCharsets.UTF_8));
  }
}
