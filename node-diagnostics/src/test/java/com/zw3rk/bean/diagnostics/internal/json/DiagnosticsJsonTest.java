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
package com.zw3rk.bean.diagnostics.internal.json;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * {@link DiagnosticsJson} — the minimal JSON reader for snapshot artifacts. Since it parses
 * UNTRUSTED input, it must reject pathologically-nested blobs with a clean exception rather than a
 * {@code StackOverflowError} (DoS).
 */
final class DiagnosticsJsonTest {

  @Test
  @SuppressWarnings("unchecked")
  void parsesObjectsArraysAndScalars() {
    Object root = DiagnosticsJson.parse("{\"a\":{\"b\":[1,2,3]},\"c\":\"x\",\"d\":true,\"e\":null}");
    Map<String, Object> obj = assertInstanceOf(Map.class, root);
    Map<String, Object> a = (Map<String, Object>) obj.get("a");
    List<Object> b = (List<Object>) a.get("b");
    assertEquals(3, b.size());
    assertEquals(2L, b.get(1)); // integral → Long
    assertEquals("x", obj.get("c"));
    assertEquals(Boolean.TRUE, obj.get("d"));
  }

  @Test
  void keepsLargeIntegralStakesExactAsLong() {
    // Mithril carries integral lovelace stakes (per-signer + the AVK total_stake) that the verifier
    // consumes as `long` — Lottery.isWon over exact BigInteger and the AVK stake_be64. This is the
    // one boundary where a double would first round, so it must keep them EXACT past 2^53
    // (9_007_199_254_740_992) — registered Mithril stake is ~4.4e15 today but can grow past it.
    long aboveTwo53 = 9_007_199_254_740_993L; // 2^53 + 1
    long viaDouble = (long) (double) aboveTwo53; // what a double-based parse would yield…
    assertEquals(9_007_199_254_740_992L, viaDouble, "…rounding the +1 away");
    assertEquals(aboveTwo53, (long) (Long) DiagnosticsJson.parse("9007199254740993"));
    assertEquals(22_000_000_000_000_000L, (long) (Long) DiagnosticsJson.parse("22000000000000000"));
    assertEquals(Long.MAX_VALUE, (long) (Long) DiagnosticsJson.parse("9223372036854775807"));
    // Beyond Long.MAX the parser documents a Double fallback (no Mithril field is ever this large).
    assertInstanceOf(Double.class, DiagnosticsJson.parse("99999999999999999999999999"));
  }

  @Test
  void rejectsPathologicalNestingInsteadOfStackOverflow() {
    // 5000-deep nesting would StackOverflow a naive recursive descent; the depth cap (1024) must
    // turn it into a clean IllegalArgumentException well before that.
    String deepArray = "[".repeat(5000) + "]".repeat(5000);
    assertThrows(IllegalArgumentException.class, () -> DiagnosticsJson.parse(deepArray));
    String deepObject = "{\"a\":".repeat(5000) + "1" + "}".repeat(5000);
    assertThrows(IllegalArgumentException.class, () -> DiagnosticsJson.parse(deepObject));
  }
}
