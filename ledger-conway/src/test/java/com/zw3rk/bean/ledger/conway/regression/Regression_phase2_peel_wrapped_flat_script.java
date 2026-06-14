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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

import com.zw3rk.bean.ledger.conway.Phase2Validator;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * Regression: the live phase-2 differential's dominant divergence was {@code expected LPAREN but
 * found NAME 'Y'} — a real on-chain Plutus script whose witness bytes start with {@code 0x59} (a
 * CBOR byte-string header), which {@code Phase2Validator}'s old "looks flat" heuristic mis-routed
 * to the textual UPLC parser. On-chain scripts are flat-encoded inside one or more CBOR byte-string
 * wrappers (single- and double-wrapped both occur); {@code peelToFlat} must strip them down to raw
 * flat before flat-decoding. See lode/research/plutus/phase2-live-differential.md.
 */
final class Regression_phase2_peel_wrapped_flat_script {

  private static byte[] hex(String h) {
    return HexFormat.of().parseHex(h.replace(" ", ""));
  }

  @Test
  void leavesRawFlatUntouched() {
    // 0x09 0x00 is major-type 0 (an integer), not a CBOR byte string — passthrough.
    byte[] raw = hex("09 00");
    assertArrayEquals(raw, Phase2Validator.peelToFlat(raw));
  }

  @Test
  void peelsASingleByteStringWrapper() {
    // 0x42 = byte string of length 2: [AA BB] → peel to AA BB.
    assertArrayEquals(hex("aabb"), Phase2Validator.peelToFlat(hex("42 aabb")));
  }

  @Test
  void peelsADoubleByteStringWrapper() {
    // 0x43 (len 3) wrapping 0x42 AA BB (len-2 byte string) → peel twice to AA BB.
    assertArrayEquals(hex("aabb"), Phase2Validator.peelToFlat(hex("43 42aabb")));
  }

  @Test
  void peelsA2ByteLengthWrapper() {
    // 0x59 0x0002 = byte string of length 2 (the 2-byte-length form, first byte 0x59 = 'Y', the
    // exact shape that broke the old heuristic) → peel to AA BB.
    assertArrayEquals(hex("aabb"), Phase2Validator.peelToFlat(hex("59 0002 aabb")));
  }

  @Test
  void doesNotPeelWhenTrailingBytesRemain() {
    // 0x41 AA = byte string of length 1 [AA], then a stray BB → not a pure wrapper, leave as-is
    // (peeling would corrupt the flat stream).
    byte[] notPure = hex("41 aa bb");
    assertArrayEquals(notPure, Phase2Validator.peelToFlat(notPure));
  }
}
