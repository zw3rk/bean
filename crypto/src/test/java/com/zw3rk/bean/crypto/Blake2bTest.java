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
package com.zw3rk.bean.crypto;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/** Blake2b against published test vectors. */
final class Blake2bTest {

  private static String hex(byte[] b) {
    return HexFormat.of().formatHex(b);
  }

  private static byte[] ascii(String s) {
    return s.getBytes(StandardCharsets.US_ASCII);
  }

  @Test
  void blake2b256Vectors() {
    assertEquals(
        "0e5751c026e543b2e8ab2eb06099daa1d1e5df47778f7787faab45cdf12fe3a8",
        hex(Blake2b.hash256(new byte[0])));
    assertEquals(
        "bddd813c634239723171ef3fee98579b94964e3bb1cb3e427262c8c068d52319",
        hex(Blake2b.hash256(ascii("abc"))));
  }

  @Test
  void blake2b224Vector() {
    assertEquals(
        "836cc68931c2e4e3e838602eca1902591d216837bafddfe6f0c8cb07",
        hex(Blake2b.hash224(new byte[0])));
  }

  @Test
  void digestSizesAreCorrect() {
    assertEquals(32, Blake2b.hash256(ascii("x")).length);
    assertEquals(28, Blake2b.hash224(ascii("x")).length);
  }
}
