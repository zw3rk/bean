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
package com.zw3rk.bean.wallet.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

final class CoinSelectorTest {

  @Test
  void emptyUtxoListReturnsEmpty() {
    var result = CoinSelector.largestFirst(java.util.List.of(), 1000, 44);
    assertTrue(result.isEmpty());
  }

  @Test
  void insufficientFundsReturnsEmpty() {
    var utxos =
        java.util.List.of(
            new CoinSelector.Utxo(new byte[32], 0, 500, null),
            new CoinSelector.Utxo(new byte[32], 1, 400, null));
    var result = CoinSelector.largestFirst(utxos, 1_000_000, 44);
    assertTrue(result.isEmpty());
  }

  @Test
  void exactMatchSelectsAll() {
    var utxos = java.util.List.of(new CoinSelector.Utxo(new byte[32], 0, 2_000_000, null));
    var result = CoinSelector.largestFirst(utxos, 1_000_000, 44);
    assertTrue(result.isPresent());
    assertEquals(1, result.get().inputs().size());
    assertTrue(result.get().change() >= 0);
  }

  @Test
  void selectsLargestFirst() {
    var utxos =
        java.util.List.of(
            new CoinSelector.Utxo(new byte[32], 0, 100, null),
            new CoinSelector.Utxo(new byte[32], 1, 1_000_000, null),
            new CoinSelector.Utxo(new byte[32], 2, 200, null));
    var result = CoinSelector.largestFirst(utxos, 500_000, 44);
    assertTrue(result.isPresent());
    assertEquals(1, result.get().inputs().size());
    assertEquals(1_000_000, result.get().totalLovelace());
  }

  @Test
  void selectionHasNonNegativeChange() {
    var utxos =
        java.util.List.of(
            new CoinSelector.Utxo(new byte[32], 0, 2_000_000, null),
            new CoinSelector.Utxo(new byte[32], 1, 3_000_000, null));
    var result = CoinSelector.largestFirst(utxos, 1_000_000, 44);
    assertTrue(result.isPresent());
    assertTrue(result.get().change() >= 0, "change must be >= 0, got " + result.get().change());
  }
}
