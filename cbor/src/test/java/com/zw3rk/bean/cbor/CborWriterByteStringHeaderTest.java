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
package com.zw3rk.bean.cbor;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * R4/B2: the byte-string head writer. {@code writeByteStringHeader(n)} followed by the raw {@code
 * n} payload bytes encodes exactly {@code writeBytes(payload)} — the streamed tag-8 path stages
 * the section bytes elsewhere, so it needs the head alone (in canonical shortest form).
 */
final class CborWriterByteStringHeaderTest {

  private static byte[] header(long length) {
    return new CborWriter().writeByteStringHeader(length).toByteArray();
  }

  /** (+) the head is the canonical shortest form at every width boundary. */
  @Test
  void headerEncodesShortestFormAtWidthBoundaries() {
    assertArrayEquals(new byte[] {(byte) 0x40}, header(0));
    assertArrayEquals(new byte[] {(byte) 0x57}, header(23));
    assertArrayEquals(new byte[] {(byte) 0x58, 24}, header(24));
    assertArrayEquals(new byte[] {(byte) 0x58, (byte) 0xFF}, header(255));
    assertArrayEquals(new byte[] {(byte) 0x59, 0x01, 0x00}, header(256));
    assertArrayEquals(new byte[] {(byte) 0x59, (byte) 0xFF, (byte) 0xFF}, header(65535));
    assertArrayEquals(new byte[] {(byte) 0x5A, 0, 1, 0, 0}, header(65536));
    assertArrayEquals(
        new byte[] {(byte) 0x5A, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF},
        header(0xFFFF_FFFFL));
    assertArrayEquals(
        new byte[] {(byte) 0x5B, 0, 0, 0, 1, 0, 0, 0, 0}, header(0x1_0000_0000L));
  }

  /** (+) head + raw payload is exactly writeBytes(payload). */
  @Test
  void headerPlusPayloadEqualsWriteBytes() {
    for (int n : new int[] {0, 1, 23, 24, 255, 256, 1000, 70000}) {
      byte[] payload = new byte[n];
      Arrays.fill(payload, (byte) 0xAB);
      byte[] head = header(n);
      byte[] expected = new CborWriter().writeBytes(payload).toByteArray();
      byte[] actual = new byte[head.length + n];
      System.arraycopy(head, 0, actual, 0, head.length);
      System.arraycopy(payload, 0, actual, head.length, n);
      assertArrayEquals(expected, actual, "length " + n);
    }
  }

  /** (+) the full 64-bit range encodes (a streamed section may exceed array range). */
  @Test
  void fullRangeEncodes() {
    assertArrayEquals(
        new byte[] {(byte) 0x5B, 1, 2, 3, 4, 5, 6, 7, 8}, header(0x0102030405060708L));
    assertArrayEquals(
        new byte[] {(byte) 0x5B, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF,
            (byte) 0xFF, (byte) 0xFF, (byte) 0xFF},
        header(-1L));
  }
}
