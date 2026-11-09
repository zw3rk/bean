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
package com.zw3rk.bean.network.protocols.peerselection;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.peerselection.LedgerPeers.PoolRelays;
import java.util.List;
import java.util.NavigableMap;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * ZD49: the cumulative-stake map is keyed by cumulative stake, so a zero-stake pool right after a
 * real pool reused its key and (TreeMap.put replaces) took over the real pool's whole sampling
 * probability; the real pool was never drawn.
 */
final class Regression_zd49_zero_stake_pool_keeps_its_neighbour {

  private static final RelayAccessPoint REAL = new RelayAccessPoint.Domain("real.example", 3001);
  private static final RelayAccessPoint ZERO = new RelayAccessPoint.Domain("zero.example", 3001);

  private static List<PoolRelays> pools() {
    return List.of(
        new PoolRelays(Rational.of(1), List.of(REAL)),
        new PoolRelays(Rational.ZERO, List.of(ZERO)));
  }

  @Test
  void allLedgerMapKeepsOnlyTheStakedPool() {
    NavigableMap<Rational, PoolRelays> map = LedgerPeers.accumulatedAll(pools());
    assertEquals(1, map.size());
    assertEquals(List.of(REAL), map.firstEntry().getValue().relays());
  }

  @Test
  void bigLedgerMapKeepsOnlyTheStakedPool() {
    NavigableMap<Rational, PoolRelays> map = LedgerPeers.accumulatedBig(pools());
    assertEquals(1, map.size());
    assertEquals(List.of(REAL), map.firstEntry().getValue().relays());
  }

  @Test
  void theStakedPoolIsDrawnAndTheZeroStakePoolNever() {
    List<RelayAccessPoint> drawn = LedgerPeers.selectAll(new Random(1), pools(), 200);
    assertFalse(drawn.isEmpty());
    assertTrue(drawn.stream().allMatch(REAL::equals));
    List<RelayAccessPoint> big = LedgerPeers.selectBig(new Random(2), pools(), 200);
    assertTrue(big.stream().allMatch(REAL::equals));
  }
}
