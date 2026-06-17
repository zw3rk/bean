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
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * SHA3-256 (FIPS-202, Keccak permutation) — distinct from Keccak-256. Byron's address hash is
 * {@code Blake2b224(SHA3-256(·))}, so genesis sync (M8.8) needs this primitive. Golden values are
 * the canonical NIST FIPS-202 examples (empty string and "abc").
 */
final class Sha3Test {

  private static String hex(byte[] b) {
    return HexFormat.of().formatHex(b);
  }

  @Test
  void emptyStringNistVector() {
    assertEquals(
        "a7ffc6f8bf1ed76651c14756a061d662f580ff4de43b49fa82d80a4b80f8434a",
        hex(Sha3.hash256(new byte[0])));
  }

  @Test
  void abcNistVector() {
    assertEquals(
        "3a985da74fe225b2045c172d6bd390bd855f086e3e9d525b46bfe24511431532",
        hex(Sha3.hash256("abc".getBytes(StandardCharsets.US_ASCII))));
  }

  @Test
  void outputIsThirtyTwoBytesAndDeterministic() {
    byte[] data = "the quick brown fox".getBytes(StandardCharsets.US_ASCII);
    byte[] a = Sha3.hash256(data);
    byte[] b = Sha3.hash256(data);
    assertEquals(32, a.length);
    assertArrayEquals(a, b);
  }
}
