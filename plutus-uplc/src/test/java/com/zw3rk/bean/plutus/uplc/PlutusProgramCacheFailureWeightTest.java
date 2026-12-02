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
package com.zw3rk.bean.plutus.uplc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.zw3rk.bean.crypto.BytesKey;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

final class PlutusProgramCacheFailureWeightTest {
  @BeforeEach
  @AfterEach
  void clearCache() {
    PlutusProgramCache.clear();
  }

  private static ProgramKey key(int id) {
    byte[] hash = new byte[28];
    hash[0] = (byte) id;
    return new ProgramKey(
        BytesKey.of(hash),
        CostModelParamOrder.PlutusLanguage.PLUTUS_V3,
        12,
        PlutusRules.DIJKSTRA_1_71);
  }

  private static long budget() {
    long budget = PlutusProgramCache.budgetBytes();
    // Keep fixtures bounded if the test runner overrides the production budget.
    assumeTrue(budget >= 1024 && budget <= 16L * 1024 * 1024);
    return budget;
  }

  private static PlutusProgramCache.Entry failure(byte[] flat, boolean scope) {
    return scope
        ? new PlutusProgramCache.ScopeFailed(
            flat, UplcParser.parse("(program 1.1.0 1)"), "free variable")
        : new PlutusProgramCache.DecodeFailed(flat, "invalid flat");
  }

  @Test
  void largeDecodeFailuresEvictToBudget() {
    checkEviction(false);
  }

  @Test
  void largeScopeFailuresIncludeAstRetentionAndEvictToBudget() {
    checkEviction(true);
  }

  private static void checkEviction(boolean scope) {
    long budget = budget();
    int multiplier = scope ? PlutusProgramCache.WEIGHT_PER_BYTE : 1;
    byte[] flat = new byte[(int) (budget / 2 / multiplier)];
    long weight = (long) flat.length * multiplier + PlutusProgramCache.FAILURE_WEIGHT;
    PlutusProgramCache.Entry first = failure(flat, scope);
    assertSame(first, PlutusProgramCache.install(key(1), first));
    assertEquals(weight, PlutusProgramCache.weightBytes());
    assertSame(first, PlutusProgramCache.lookup(key(1), flat));
    PlutusProgramCache.Entry second = failure(flat, scope);
    PlutusProgramCache.install(key(2), second);
    assertTrue(PlutusProgramCache.weightBytes() <= budget);
    assertEquals(1, PlutusProgramCache.size());
    // The first entry had a second chance; the new entry is evicted.
    assertSame(first, PlutusProgramCache.lookup(key(1), flat));
    assertNull(PlutusProgramCache.lookup(key(2), flat));
  }

  @Test
  void individuallyOversizedFailuresAreNeverCachedOrAllowedToEvictResidents() {
    long budget = budget();
    byte[] small = {1};
    PlutusProgramCache.Entry resident = failure(small, false);
    PlutusProgramCache.install(key(0), resident);
    long residentWeight = PlutusProgramCache.weightBytes();
    for (boolean scope : new boolean[] {false, true}) {
      int multiplier = scope ? PlutusProgramCache.WEIGHT_PER_BYTE : 1;
      byte[] flat = new byte[(int) (budget / multiplier) + 1];
      PlutusProgramCache.Entry oversized = failure(flat, scope);
      assertSame(oversized, PlutusProgramCache.install(key(1), oversized));
      assertNull(PlutusProgramCache.lookup(key(1), flat));
      assertSame(resident, PlutusProgramCache.lookup(key(0), small));
      assertEquals(1, PlutusProgramCache.size());
      assertEquals(residentWeight, PlutusProgramCache.weightBytes());
    }
  }
}
