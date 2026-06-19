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
package com.zw3rk.bean.index.cnt;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** CIP-67 asset-name label format + CRC-8 (ADR-0011; rules 4/8). */
final class Cip67Test {

  private static final HexFormat HEX = HexFormat.of();

  @Test
  void confirmedPrefixesFromRegistry() {
    // The two CIP-67 prefixes quoted verbatim in the spec / registry.json.
    assertEquals("000643b0", HEX.formatHex(Cip67.prefix(Cip67.LABEL_REFERENCE_NFT))); // 100
    assertEquals("000de140", HEX.formatHex(Cip67.prefix(Cip67.LABEL_NFT))); // 222
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 100, 222, 333, 444, 1, 65535})
  void roundTripsLabelAndName(int label) {
    byte[] name = "MyToken".getBytes(StandardCharsets.UTF_8);
    byte[] labelled = Cip67.withLabel(label, name);
    assertTrue(Cip67.isLabelled(labelled));
    assertEquals(label, Cip67.labelOf(labelled).orElseThrow());
    assertArrayEquals(name, Cip67.nameWithoutLabel(labelled));
  }

  @Test
  void unlabelledNamesReturnEmpty() {
    assertTrue(Cip67.labelOf("BEAN".getBytes(StandardCharsets.UTF_8)).isEmpty(), "high pad nibble nonzero");
    assertTrue(Cip67.labelOf(new byte[] {0x00}).isEmpty(), "too short");
    assertFalse(Cip67.isLabelled(new byte[0]));
  }

  @Test
  void rejectsBadChecksum() {
    byte[] good = Cip67.prefix(Cip67.LABEL_NFT); // 00 0d e1 40, checksum nibble = 0x14
    byte[] bad = good.clone();
    bad[3] = 0x50; // flip the checksum's low nibble (padding stays zero) -> CRC mismatch
    assertTrue(Cip67.labelOf(bad).isEmpty());
  }

  @Test
  void rejectsBadArguments() {
    assertThrows(IllegalArgumentException.class, () -> Cip67.prefix(-1));
    assertThrows(IllegalArgumentException.class, () -> Cip67.prefix(65536));
    assertThrows(
        IllegalArgumentException.class,
        () -> Cip67.nameWithoutLabel("plain".getBytes(StandardCharsets.UTF_8)));
  }
}
