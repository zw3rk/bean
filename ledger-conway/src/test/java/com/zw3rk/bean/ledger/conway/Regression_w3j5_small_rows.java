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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader.SnapshotGovState;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Wave 3 J5: small ledger-conway rows (AD82, AD83, AD90). */
final class Regression_w3j5_small_rows {

  /** AD82 (+): a non-empty horizon reports its last slot; (-) a zero-length one refuses. */
  @Test
  void ad82_lastValidSlotOfAZeroLengthHorizon() {
    ForecastHorizon h = ForecastHorizon.ofEndSlot(10);
    assertEquals(9, h.lastValidSlot());
    assertTrue(h.isWithinHorizon(h.lastValidSlot()));
    ForecastHorizon empty = ForecastHorizon.ofEndSlot(0);
    assertThrows(IllegalStateException.class, empty::lastValidSlot);
  }

  /** AD83 (+) a real hash prints hex; (-) a null hash no longer NPEs. */
  @Test
  void ad83_toStringToleratesANullHash() {
    assertEquals("7:0102", new LedgerPoint(7, new byte[] {1, 2}).toString());
    assertEquals("7:null", new LedgerPoint(7, null).toString());
  }

  private static SnapshotGovState seedWithPoolStakes(long a, long b) {
    Map<Credential, Long> pools = new LinkedHashMap<>();
    pools.put(Credential.keyHash(new byte[28]), a);
    byte[] h2 = new byte[28];
    h2[0] = 1;
    pools.put(Credential.keyHash(h2), b);
    return new SnapshotGovState(
        GovState.EMPTY,
        new LinkedHashMap<>(),
        Ratio.of(1, 2),
        Map.of(),
        List.of(),
        new DRepStakeDistribution(Map.of()),
        new LinkedHashMap<>(),
        pools,
        false);
  }

  /** AD90 (+): ordinary pool stakes sum; (-) a sum past 2^63 throws instead of wrapping. */
  @Test
  void ad90_poolStakeSumOverflowFailsInsteadOfWrapping() {
    SnapshotGovStateLoader.buildInputs(seedWithPoolStakes(10, 20), Map.of(), 5, 0, 0);
    SnapshotGovState evil = seedWithPoolStakes(Long.MAX_VALUE, 1);
    assertThrows(
        ArithmeticException.class,
        () -> SnapshotGovStateLoader.buildInputs(evil, Map.of(), 5, 0, 0));
  }
}
