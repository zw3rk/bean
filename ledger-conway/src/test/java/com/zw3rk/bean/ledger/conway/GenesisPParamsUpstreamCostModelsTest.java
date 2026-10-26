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

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The length threshold of upstream's cost-model encoding (cardano-ledger 9df9f98c {@code
 * Encoder.hs:397-407, 443, 499-508}): definite up to 23 entries, indefinite above; an empty vector
 * is {@code 80}. The Haskell node's epoch-33 reply is the oracle for the real vectors.
 */
final class GenesisPParamsUpstreamCostModelsTest {

  private static long[] ones(int n) {
    long[] v = new long[n];
    java.util.Arrays.fill(v, 1);
    return v;
  }

  private static String hex(Map<Integer, long[]> m) {
    return HexFormat.of().formatHex(GenesisPParams.upstreamCostModels(m));
  }

  @Test
  void aVectorOf23IsDefinite() {
    assertEquals("a100" + "97" + "01".repeat(23), hex(Map.of(0, ones(23))));
  }

  @Test
  void aVectorOf24IsIndefinite() {
    assertEquals("a100" + "9f" + "01".repeat(24) + "ff", hex(Map.of(0, ones(24))));
  }

  @Test
  void anEmptyVectorIsEighty() {
    assertEquals("a10080", hex(Map.of(0, new long[0])));
  }

  @Test
  void aMapOfFourLanguagesIsA4AndKeysAscend() {
    Map<Integer, long[]> m = new LinkedHashMap<>();
    m.put(3, ones(1));
    m.put(1, ones(1));
    m.put(2, ones(1));
    m.put(0, ones(1));
    assertEquals("a4" + "008101" + "018101" + "028101" + "038101", hex(m));
  }

  @Test
  void aMapOf24IsIndefinite() {
    Map<Integer, long[]> m = new LinkedHashMap<>();
    for (int i = 0; i < 24; i++) {
      m.put(i, new long[0]);
    }
    String h = hex(m);
    assertEquals("bf", h.substring(0, 2));
    assertEquals("ff", h.substring(h.length() - 2));
  }
}
