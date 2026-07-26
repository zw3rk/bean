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
package com.zw3rk.bean.diagnostics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.HexFormat;
import org.junit.jupiter.api.Test;

final class BlockDiagnosticsTest {

  private static final HexFormat HEX = HexFormat.of();

  @Test
  void hashesARealByronEbbThroughTheLedgerDecoder() {
    byte[] bareBlock =
        HEX.parseHex(
            "82008385015820d4b8de7a11d929a323373cbab6c1a9bdc931beffff11db111cf9d57356ee"
                + "19375820afc0da64183bf2664f3d4eec7238d524ba607faeeab24fc100eb861dba69971b"
                + "8200810081a09fff81a0");

    assertEquals(
        "9ad7ff320c9cf74e0f5ee78d22a85ce42bb0a487d0506bf60cfb5a91ea4497d2",
        HEX.formatHex(BlockDiagnostics.byronBlockHash(bareBlock)));
  }

  @Test
  void rejectsMalformedAndNonByronBlocks() {
    assertThrows(
        IllegalArgumentException.class, () -> BlockDiagnostics.byronBlockHash(new byte[0]));
    assertThrows(
        IllegalArgumentException.class,
        () -> BlockDiagnostics.byronBlockHash(new byte[] {(byte) 0x82, 0x07, (byte) 0x80}));
  }
}
