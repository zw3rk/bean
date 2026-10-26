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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * S8-R5-C3 — keys 34/35 are {@code Word32} on the wire: an enacted out-of-range cap is refused and
 * the standing caps are left in force. Without the bound a {@code 2^64-1} reads back as {@code -1}
 * and installs the UNSET sentinel, silently disabling the governed cap (the asymmetry with {@code
 * seedBase}, which already bounds the same two fields).
 */
final class Regression_r5_refscript_cap_word32_enactment {

  @Test
  void anOutOfWord32EnactmentIsRefusedAndLeavesTheStandingCaps() {
    RefScriptCapSchedule caps = new RefScriptCapSchedule(1_048_576, 204_800);
    caps.enact(5L, List.of(update(34, 2_097_152, 35, 409_600)));
    assertEquals(List.of(5L), caps.changeEpochs());

    assertThrows(
        IllegalArgumentException.class,
        () -> caps.enact(6L, List.of(update(34, 0x1_0000_0000L))),
        "2^32 is not a Word32 cap");
    assertThrows(
        IllegalArgumentException.class,
        () -> caps.enact(6L, List.of(update(35, -1L))),
        "2^64-1 must not alias the -1 UNSET sentinel");
    assertThrows(
        IllegalArgumentException.class,
        () -> caps.enact(6L, List.of(update(34, Long.MIN_VALUE))),
        "2^63 is out of range");

    assertEquals(List.of(5L), caps.changeEpochs(), "a refused enactment leaves no trace");
    assertTrue(
        caps.describe().contains("5: perBlock=2097152,perTx=409600"),
        "the standing caps are unchanged, was: " + caps.describe());
  }

  private static byte[] update(long... keyValues) {
    CborWriter w = new CborWriter().writeMapHeader(keyValues.length / 2);
    for (int i = 0; i < keyValues.length; i += 2) {
      w.writeUInt(keyValues[i]).writeUInt(keyValues[i + 1]);
    }
    return w.toByteArray();
  }
}
