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
 * ZD139: the snapshot metadata JSON number scanner used {@code Character.isDigit}, which accepts
 * any Unicode decimal digit, so a fullwidth {@code １２３} parsed as 123. RFC 8259 section 6 allows
 * ASCII {@code DIGIT} only. The sibling unicode-escape hex digits was fixed by T125.
 */
final class Regression_zd139_snapshot_codec_rejects_unicode_nd_numbers {

  private static byte[] metadataJson(String checksum, String codec) {
    String json =
        "{\"backend\": \"utxohd-mem\", \"checksum\": "
            + checksum
            + ", \"tablesCodecVersion\": "
            + codec
            + "}";
    return json.getBytes(StandardCharsets.UTF_8);
  }

  @Test
  void asciiNumbersDecode() {
    LedgerSnapshotCodec.Metadata meta =
        LedgerSnapshotCodec.decodeMetadata(metadataJson("123", "1"));
    assertEquals(123L, meta.checksum());
  }

  @Test
  void fullwidthDigitsInANumberAreRejected() {
    for (String bad : new String[] {"１２３", "1２3", "０"}) {
      assertThrows(
          LedgerSnapshotCodec.DecodeException.class,
          () -> LedgerSnapshotCodec.decodeMetadata(metadataJson(bad, "1")),
          "checksum " + bad);
    }
    assertThrows(
        LedgerSnapshotCodec.DecodeException.class,
        () -> LedgerSnapshotCodec.decodeMetadata(metadataJson("1", "１")));
  }
}
