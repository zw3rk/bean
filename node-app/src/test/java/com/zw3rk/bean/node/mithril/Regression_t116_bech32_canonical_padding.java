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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.Bech32Support;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * T116 (S8-R7-C4): {@code Bech32Support.bits5to8} must enforce the BIP-173 padding rule — fewer
 * than 5 leftover bits and all zero — instead of silently dropping non-zero padding (which lets a
 * second {@code pool1...} string decode to the same 28-byte pool ID). {@code
 * PoolIdBech32.toPoolIdHex} keeps its never-throws contract by mapping that to empty.
 */
final class Regression_t116_bech32_canonical_padding {

  private static final String POOL_HEX = "ab".repeat(28); // 28 bytes

  private static String encode(int[] data) {
    StringBuilder sb = new StringBuilder("pool1");
    for (int v : data) {
      sb.append(Bech32Support.CHARSET.charAt(v));
    }
    for (int v : Bech32Support.createChecksum(Bech32Support.hrpExpand("pool"), data)) {
      sb.append(Bech32Support.CHARSET.charAt(v));
    }
    return sb.toString();
  }

  private static int[] payloadGroups(String pool1) {
    String payload = pool1.substring("pool1".length(), pool1.length() - 6);
    return payload.chars().map(c -> Bech32Support.CHARSET.indexOf(c)).toArray();
  }

  @Test
  void bits5to8RejectsNonZeroPadding() {
    byte[] canonical = Bech32Support.bits5to8(new int[] {0, 0});
    assertArrayEquals(new byte[] {0}, canonical);
    // Same high bits, lowest (padding) bit set: previously decoded to the same byte.
    assertThrows(IllegalArgumentException.class, () -> Bech32Support.bits5to8(new int[] {0, 1}));
  }

  @Test
  void nonCanonicalPoolIdDoesNotAliasTheSameHash() {
    String valid = PoolIdBech32.toBech32(POOL_HEX);
    assertEquals(Optional.of(POOL_HEX), PoolIdBech32.toPoolIdHex(valid));

    // 28 bytes = 45 five-bit groups (225 bits): the last group carries 4 payload bits and 1
    // zero padding bit. Setting that padding bit keeps the payload bytes identical — the alias
    // the padding check must close — while a recomputed checksum keeps the string well-formed.
    int[] data = payloadGroups(valid);
    assertEquals(0, data[data.length - 1] & 0x01, "canonical encodings zero the padding");
    // The canonical groups decode to the pool hash; the tampered copy below differs only in the
    // dropped padding bit, so pre-fix both decoded alike.
    assertArrayEquals(HexFormat.of().parseHex(POOL_HEX), Bech32Support.bits5to8(data));
    data[data.length - 1] |= 0x01;
    assertThrows(
        IllegalArgumentException.class,
        () -> Bech32Support.bits5to8(Arrays.copyOf(data, data.length)));
    String nonCanonical = encode(data);
    int[] full =
        nonCanonical
            .substring("pool1".length())
            .chars()
            .map(c -> Bech32Support.CHARSET.indexOf(c))
            .toArray();
    assertTrue(
        Bech32Support.verifyChecksum(Bech32Support.hrpExpand("pool"), full),
        "precondition: the tampered string still checksums");
    assertEquals(Optional.empty(), PoolIdBech32.toPoolIdHex(nonCanonical));
  }
}
