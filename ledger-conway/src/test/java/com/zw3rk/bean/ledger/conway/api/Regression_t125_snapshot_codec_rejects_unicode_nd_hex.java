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
package com.zw3rk.bean.ledger.conway.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * T125: the snapshot metadata JSON reader must accept only ASCII hex digits in string escapes.
 * {@code Character.digit} accepts any Unicode decimal digit, so fullwidth {@code ０}–{@code ９}
 * decoded as nibbles; JSON RFC 8259 section 7 requires ASCII HEXDIG.
 */
final class Regression_t125_snapshot_codec_rejects_unicode_nd_hex {

  private static byte[] metadataJson(String backendValue) {
    String json =
        "{\"backend\": \"" + backendValue + "\", \"checksum\": 1, \"tablesCodecVersion\": 1}";
    return json.getBytes(StandardCharsets.UTF_8);
  }

  @Test
  void asciiHexEscapeDecodes() {
    LedgerSnapshotCodec.Metadata meta = LedgerSnapshotCodec.decodeMetadata(metadataJson("A"));
    assertEquals("A", meta.backend());
  }

  @Test
  void fullwidthDigitsAreRejected() {
    // JSON text backslash-u followed by four fullwidth digits: not ASCII HEXDIG.
    String fullwidth = "００４１";
    assertThrows(
        LedgerSnapshotCodec.DecodeException.class,
        () -> LedgerSnapshotCodec.decodeMetadata(metadataJson("\\" + "u" + fullwidth)));
  }

  @Test
  void signedHexIsRejected() {
    assertThrows(
        LedgerSnapshotCodec.DecodeException.class,
        () -> LedgerSnapshotCodec.decodeMetadata(metadataJson("\\" + "u+041")));
  }
}
