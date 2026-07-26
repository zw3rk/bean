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

import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

final class BlockDiagnosticsTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final byte[] REAL_BYRON_EBB =
      HEX.parseHex(
          "82008385015820d4b8de7a11d929a323373cbab6c1a9bdc931beffff11db111cf9d57356ee"
              + "19375820afc0da64183bf2664f3d4eec7238d524ba607faeeab24fc100eb861dba69971b"
              + "8200810081a09fff81a0");

  @Test
  void hashesARealByronEbbThroughTheLedgerDecoder() {
    assertEquals(
        "9ad7ff320c9cf74e0f5ee78d22a85ce42bb0a487d0506bf60cfb5a91ea4497d2",
        HEX.formatHex(BlockDiagnostics.byronBlockHash(REAL_BYRON_EBB)));
  }

  @Test
  void rejectsMalformedAndNonByronBlocks() {
    assertThrows(
        IllegalArgumentException.class, () -> BlockDiagnostics.byronBlockHash(new byte[0]));
    assertThrows(
        IllegalArgumentException.class,
        () -> BlockDiagnostics.byronBlockHash(new byte[] {(byte) 0x82, 0x07, (byte) 0x80}));
  }

  @Test
  void rejectsHeaderOnlyByronInnerArray() {
    // The real EBB ends in a two-byte body (9f ff) and two-byte extra field (81 a0).
    byte[] headerOnly = Arrays.copyOf(REAL_BYRON_EBB, REAL_BYRON_EBB.length - 4);
    headerOnly[2] = (byte) 0x81;

    assertThrows(IllegalArgumentException.class, () -> BlockDiagnostics.byronBlockHash(headerOnly));
  }

  @Test
  void rejectsTrailingGarbageAfterAValidByronBlock() {
    byte[] withTrailingGarbage = Arrays.copyOf(REAL_BYRON_EBB, REAL_BYRON_EBB.length + 1);
    withTrailingGarbage[withTrailingGarbage.length - 1] = 0x00;

    assertThrows(
        IllegalArgumentException.class, () -> BlockDiagnostics.byronBlockHash(withTrailingGarbage));
  }
}
