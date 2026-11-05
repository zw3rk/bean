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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.Map;
import org.junit.jupiter.api.Test;

final class ValidationCostProbeTest {
  @Test
  void recordsOnlyExplicitSessionWork() {
    assertEquals(0, ValidationCostProbe.startTimer());
    assertTrue(MultiAsset.EMPTY.isEmpty()); // initialize the shared empty value outside the sample
    AssetId a = new AssetId(new byte[28], new byte[] {1});
    AssetId b = new AssetId(new byte[28], new byte[] {1});
    try (ValidationCostProbe.Session session = ValidationCostProbe.begin()) {
      a.hashCode();
      assertTrue(a.equals(b));
      new MultiAsset(Map.of(a, BigInteger.ONE));
      assertTrue(session.counts().get(ValidationCostProbe.Work.ASSET_HASH) >= 1);
      assertTrue(session.counts().get(ValidationCostProbe.Work.ASSET_EQUAL) >= 1);
      assertEquals(1, session.counts().get(ValidationCostProbe.Work.ASSET_COPY));
    }
    assertEquals(0, ValidationCostProbe.startTimer());
  }
}
