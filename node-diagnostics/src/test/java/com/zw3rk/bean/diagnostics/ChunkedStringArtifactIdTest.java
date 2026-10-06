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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.crypto.Blake2b;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * {@link Phase2Diagnostics.TransactionArtifact} names no era: it reads the artifact at decoder
 * version 9 and retries at 12. A chunked byte string is refused at 9 with a plain {@code
 * CborException}, not a {@code TxPartGrammar.Refused}, and is valid at 12 (a Dijkstra transaction),
 * so the retry must cover it. Every input is hand-built.
 */
final class ChunkedStringArtifactIdTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final String TX_ID_HALF = "22".repeat(16);

  /** A body with one input whose transaction id is chunked (two 16-byte chunks) or definite. */
  private static String body(boolean chunked) {
    String id =
        chunked ? "5f50" + TX_ID_HALF + "50" + TX_ID_HALF + "ff" : "5820" + TX_ID_HALF.repeat(2);
    return "a10081" + "82" + id + "00";
  }

  /** {@code [body, witnesses, null]}. */
  private static byte[] tx(boolean chunked) {
    return HEX.parseHex("83" + body(chunked) + "a0" + "f6");
  }

  private static String idOf(boolean chunked) {
    return HEX.formatHex(Blake2b.hash256(HEX.parseHex(body(chunked))));
  }

  /** Plus: the chunked artifact (valid at 12) gets its id, and so does its definite twin. */
  @Test
  void aChunkedArtifactIsReadAtDecoderVersion12() {
    assertDoesNotThrow(() -> new Phase2Diagnostics.TransactionArtifact(idOf(true), tx(true)));
    assertDoesNotThrow(() -> new Phase2Diagnostics.TransactionArtifact(idOf(false), tx(false)));
    assertEquals(
        idOf(true),
        new Phase2Diagnostics.TransactionArtifact(idOf(true), tx(true)).transactionId());
  }

  /** Minus: a truncated artifact stays refused (the retry at 12 fails too). */
  @Test
  void aTruncatedArtifactStaysRefused() {
    byte[] whole = tx(true);
    byte[] truncated = java.util.Arrays.copyOf(whole, whole.length - 6);
    assertThrows(
        IllegalArgumentException.class,
        () -> new Phase2Diagnostics.TransactionArtifact(idOf(true), truncated));
  }
}
