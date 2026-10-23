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
 * EpochSchedule#forNetwork} and {@link NetworkTarget#resolve}, so the magic-164
 * from-genesis producer crashed on boot with {@code IllegalArgumentException: unknown network:
 * leios}. The crash site is the UNCONDITIONAL {@code EpochSchedule.forNetwork(network)} the producer
 * hits when it builds its {@code LeadershipScheduleProvider} (ProducerWiring:677) — the sibling site
 * ProducerWiring:481 was already gated on {@code fromGenesis}, but :677 was not.
 *
 * <p>The named fallback now matches the current Musashi shelley genesis (2026-09-07, {@code
 * epochLength} 21600). A boot that loaded a genesis does not use this case: {@code
 * followEpochSchedule} returns {@code fromGenesis(epochLength)}, including a later respin. 86400
 * was the pre-respin table and is not this net.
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
  void leiosNamedScheduleEqualsTheCurrentMusashiEpochLength() {
    // Live Musashi shelley genesis, 2026-09-07: epochLength 21600. Slot 2222845 is epoch 102 on
    // that length and epoch 25 on the old 86400 table. Slot 86400 is epoch 4 here, not epoch 1.
    assertEquals(EpochSchedule.fromGenesis(21_600), EpochSchedule.forNetwork("leios"));
    assertEquals(102L, EpochSchedule.forNetwork("leios").epochOf(2_222_845L));
    assertEquals(4L, EpochSchedule.forNetwork("leios").epochOf(86_400L));
  }
}
