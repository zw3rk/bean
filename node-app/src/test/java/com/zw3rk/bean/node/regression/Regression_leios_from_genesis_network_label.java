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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.node.NetworkTarget;
import org.junit.jupiter.api.Test;

/**
 * Regression: the leios-m8 B3 refactor dropped the {@code "leios"} case from {@link
 * EpochSchedule#forNetwork} and {@link NetworkTarget#resolve}, so the magic-164 ("Musashi Dojo")
 * from-genesis producer crashed on boot with {@code IllegalArgumentException: unknown network:
 * leios}. The crash site is the UNCONDITIONAL {@code EpochSchedule.forNetwork(network)} the producer
 * hits when it builds its {@code LeadershipScheduleProvider} (ProducerWiring:677) — the sibling site
 * ProducerWiring:481 was already gated on {@code fromGenesis}, but :677 was not.
 *
 * <p>magic-164 is a first-class named net: no Byron, 86400-slot epochs from genesis (its
 * shelley-genesis {@code epochLength} is 86400), so the restored named schedule must be byte-exact
 * with {@code fromGenesis(86400)} — that equivalence is what makes the named case correct rather
 * than a hard-coded guess.
 */
final class Regression_leios_from_genesis_network_label {

  @Test
  void forNetworkLeiosDoesNotThrow() {
    assertDoesNotThrow(
        () -> EpochSchedule.forNetwork("leios"),
        "the from-genesis producer's forNetwork(network) must not blow up on --network leios");
  }

  @Test
  void resolveLeiosDoesNotThrow() {
    assertDoesNotThrow(() -> NetworkTarget.resolve("leios"));
    assertEquals(164L, NetworkTarget.resolve("leios").magic());
  }

  @Test
  void leiosNamedScheduleEqualsItsGenesisEpochLength() {
    // The shipped magic-164 shelley-genesis has epochLength 86400 — the named schedule the producer
    // path uses (forNetwork) must equal the ledger schedule the fold uses (fromGenesis), or the two
    // disagree on epoch boundaries.
    assertEquals(EpochSchedule.fromGenesis(86_400), EpochSchedule.forNetwork("leios"));
  }
}
