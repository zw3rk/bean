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
package com.zw3rk.bean.node.genesis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The genesis funding total counts every genesis UTxO entry, AVVM vouchers included. Haskell: the
 * initial reserves are {@code maxLovelaceSupply - sumCoinUTxO initialUtxo}
 * (eras/shelley/impl/src/Cardano/Ledger/Shelley/Transition.hs:466 at the pin a8202cd7f3, :379 in
 * the relays' conway-1.22.1.0), and {@code initialUtxo} holds the AVVM outputs too.
 */
final class ByronGenesisTotalTest {

  @Test
  void totalIncludesAvvmDistr() {
    ByronGenesis g = new ByronGenesis(1, 0, Map.of("a", 10L), Map.of("v", 5L));
    assertEquals(15L, g.totalGenesisLovelace());
  }

  @Test
  void emptyAvvmLeavesTotalUnchanged() {
    ByronGenesis g = new ByronGenesis(1, 0, Map.of("a", 10L, "b", 7L), Map.of());
    assertEquals(17L, g.totalGenesisLovelace());
  }

  @Test
  void overflowIsRefusedNotWrapped() {
    ByronGenesis g = new ByronGenesis(1, 0, Map.of("a", Long.MAX_VALUE), Map.of("v", 1L));
    assertThrows(ArithmeticException.class, g::totalGenesisLovelace);
  }
}
