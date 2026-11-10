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

import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * ZD104 follow-up: upstream reads {@code epochLength} from the Shelley genesis; the per-magic table
 * in {@link NetworkTarget#epochLengthSlots} is only the fallback. A devnet genesis with {@code
 * epochLength} 600 seals and retains on 600, whatever the magic's table entry says.
 */
final class Regression_zd104_followup_retention_epoch_length_from_genesis {

  private static final NetworkTarget DEVNET = new NetworkTarget("localhost", 3001, 42L);

  @Test
  void aGenesisEpochLengthDrivesTheSealPolicyAndTheEpochRetention() {
    OptionalLong genesis = OptionalLong.of(600);
    assertEquals(600, HistoryRetention.sealPolicy(null, DEVNET, genesis).epochAlignSlots());
    assertEquals(2L * 600, HistoryRetention.sealPolicy("2epochs", DEVNET, genesis).spanSlots());
    assertEquals(
        OptionalLong.of(3L * 600),
        HistoryRetention.policy("3epochs", DEVNET, genesis).windowSlots());
  }

  @Test
  void withoutAGenesisTheTargetTableIsTheFallback() {
    assertEquals(86_400, HistoryRetention.sealPolicy(null, DEVNET).epochAlignSlots());
    assertEquals(
        86_400,
        HistoryRetention.sealPolicy(null, DEVNET, OptionalLong.empty()).epochAlignSlots());
    assertEquals(
        432_000,
        HistoryRetention.sealPolicy(null, NetworkTarget.resolve("mainnet")).epochAlignSlots());
  }

  @Test
  void aNonPositiveGenesisValueFallsBackToTheTable() {
    assertEquals(
        86_400, HistoryRetention.sealPolicy(null, DEVNET, OptionalLong.of(0)).epochAlignSlots());
  }

  @Test
  void theGenesisWinsOverTheTableEntryOfAKnownMagic() {
    NetworkTarget leios = new NetworkTarget("localhost", 3001, 164L);
    assertEquals(21_600, HistoryRetention.sealPolicy(null, leios).epochAlignSlots());
    assertEquals(
        7_200, HistoryRetention.sealPolicy(null, leios, OptionalLong.of(7_200)).epochAlignSlots());
  }
}
