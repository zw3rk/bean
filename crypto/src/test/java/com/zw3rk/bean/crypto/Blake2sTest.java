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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * Blake2s-256 known-answer tests (RFC 7693 + the Blake2 reference vectors). Distinct from Blake2b;
 * used by the Mithril cardano-database Merkle Mountain Range node combine.
 */
final class Blake2sTest {

  private static byte[] hex(String h) {
    return HexFormat.of().parseHex(h);
  }

  @Test
  void emptyInput() {
    assertArrayEquals(
        hex("69217a3079908094e11121d042354a7c1f55b6482ca1a51e1b250dfd1ed0eef9"),
        Blake2s.hash256(new byte[0]));
  }

  @Test
  void abc() {
    // RFC 7693 Appendix B: BLAKE2s-256("abc").
    assertArrayEquals(
        hex("508c5e8c327c14e2e1a72ba34eeb452f37458b209ed63a294d999b4c86675982"),
        Blake2s.hash256("abc".getBytes(StandardCharsets.US_ASCII)));
  }

  @Test
  void twoArgConcatMatchesManualConcat() {
    byte[] left = "golden-1".getBytes(StandardCharsets.UTF_8);
    byte[] right = "golden-2".getBytes(StandardCharsets.UTF_8);
    byte[] joined = new byte[left.length + right.length];
    System.arraycopy(left, 0, joined, 0, left.length);
    System.arraycopy(right, 0, joined, left.length, right.length);
    assertArrayEquals(Blake2s.hash256(joined), Blake2s.hash256(left, right));
  }
}
