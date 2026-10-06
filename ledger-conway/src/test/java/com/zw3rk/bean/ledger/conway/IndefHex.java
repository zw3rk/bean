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
package com.zw3rk.bean.ledger.conway;

import java.util.HexFormat;

/** Hand-built CBOR for the indefinite-record tests: whitespace-separated hex fragments. */
final class IndefHex {
  private IndefHex() {}

  /** Concatenate hex fragments (spaces ignored) into bytes. */
  static byte[] hex(String... fragments) {
    return HexFormat.of().parseHex(String.join("", fragments).replace(" ", ""));
  }

  /** A 32-byte hash (CBOR bytes(32)) of repeated {@code b}. */
  static String h32(String b) {
    return "5820" + b.repeat(32);
  }

  /** A 28-byte hash (CBOR bytes(28)) of repeated {@code b}. */
  static String h28(String b) {
    return "581c" + b.repeat(28);
  }

  /**
   * A body map {@code {0: inputs, 1: outputs, 2: fee 0, extra...}} (3 entries plus {@code extra}).
   */
  static String body(int extraEntries, String inputs, String outputs, String extra) {
    return String.format("%02x", 0xa0 + 3 + extraEntries)
        + "00"
        + inputs
        + "01"
        + outputs
        + "0200"
        + extra;
  }
}
