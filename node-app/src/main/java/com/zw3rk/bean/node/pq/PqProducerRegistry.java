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
package com.zw3rk.bean.node.pq;

import java.util.HexFormat;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The PQ producer pools loaded at boot (producer wiring), keyed by pool-id hex: keys, LaV leader
 * schedule (with its proof cache) and block forger per pool. Populated only while {@link
 * PqNodeGate#enabled()}; the classical consolidated producer loop is untouched either way — on a
 * PQ network the {@link PqBlockForger} is the forge path for these pools.
 */
public final class PqProducerRegistry {

  /**
   * One PQ pool's producer material. {@code schedule} is null on the IOG profile (its forger
   * proves the classical VRF inline; see {@link PqBlockForger#leadsIog}).
   */
  public record PqPool(
      PqPoolKeys keys, PqLeaderSchedule schedule, PqBlockForger forger, PqOpCertTracker tracker) {}

  private static final ConcurrentHashMap<String, PqPool> POOLS = new ConcurrentHashMap<>();

  private PqProducerRegistry() {}

  /** Build and register one pool's PQ producer material from its loaded keys. */
  public static PqPool register(PqPoolKeys keys, long slotsPerKesPeriod) {
    PqOpCertTracker tracker = new PqOpCertTracker();
    PqLeaderSchedule schedule =
        PqNodeGate.iogProfile()
            ? null
            : new PqLeaderSchedule(
                PqNodeGate.config(), keys.lavSigningSeed(), keys.lavVkeyObject());
    PqBlockForger forger =
        new PqBlockForger(PqNodeGate.config(), keys, schedule, tracker, slotsPerKesPeriod);
    PqPool pool = new PqPool(keys, schedule, forger, tracker);
    POOLS.put(HexFormat.of().formatHex(keys.poolId()), pool);
    return pool;
  }

  /** The registered PQ pool by its 28-byte pool id, if loaded. */
  public static Optional<PqPool> pool(byte[] poolId) {
    return Optional.ofNullable(POOLS.get(HexFormat.of().formatHex(poolId)));
  }

  /** Every registered PQ pool. */
  public static java.util.Collection<PqPool> pools() {
    return java.util.List.copyOf(POOLS.values());
  }

  /** Drop every registration (tests, key rotation). */
  public static void clear() {
    POOLS.clear();
  }
}
