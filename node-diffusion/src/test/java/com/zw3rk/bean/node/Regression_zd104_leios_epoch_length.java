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

import org.junit.jupiter.api.Test;

/** ZD104: the epoch length of each known network, notably the 6-hour Leios testnet epoch. */
final class Regression_zd104_leios_epoch_length {

  /** (-) The Leios testnet (magic 164) runs 21 600-slot epochs, not the 86 400 default. */
  @Test
  void leiosTestnetEpochIsSixHours() {
    assertEquals(21_600L, new NetworkTarget("h", 3003, 164L).epochLengthSlots());
  }

  /** (+) The other networks keep their lengths. */
  @Test
  void otherNetworksAreUnchanged() {
    assertEquals(432_000L, new NetworkTarget("h", 3001, 764824073L).epochLengthSlots());
    assertEquals(432_000L, new NetworkTarget("h", 3001, 1L).epochLengthSlots());
    assertEquals(86_400L, new NetworkTarget("h", 3001, 2L).epochLengthSlots());
  }
}
