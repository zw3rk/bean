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
package com.zw3rk.bean.consensus.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/**
 * CON-15 — the leadership-settlement window is {@code ceil(3k/f)} from the genesis Praos
 * parameters, not the {@code 3/10 · epochLength} identity (which assumes {@code epochLength ==
 * 10k/f} and, on a custom devnet, settles leadership hundreds of slots early — judging σ from a
 * mark snapshot a reorg can still re-freeze).
 */
final class Regression_sec_con15_settlement_window {

  @Test
  void theWindowIsThreeKOverF() {
    // A custom devnet: epochLength 600, k = 108, f = 0.05 (1/f = 20). The legacy identity gives
    // 180 slots; the ledger rule (cardano-ledger NewEpoch.hs: 3k/f) gives 6_480.
    assertEquals(
        6_480L,
        LedgerStateTracker.stabilityWindowSlots(600, 108, 20),
        "ceil(3k/f) on the custom devnet");
  }

  @Test
  void theTwoFormulasAgreeOnTenKOverFNetworks() {
    // Preview (epochLength 86_400, k 432, f 1/20): 25_920 both ways — wiring k changes nothing
    // on standard networks, so existing behaviour there is byte-identical.
    assertEquals(25_920L, LedgerStateTracker.stabilityWindowSlots(86_400, 432, 20));
    // Mainnet (epochLength 432_000, k 2_160, f 1/20): 129_600 both ways.
    assertEquals(129_600L, LedgerStateTracker.stabilityWindowSlots(432_000, 2_160, 20));
  }

  @Test
  void leadershipSettlesLateOnACustomDevnet() {
    long firstSlot = 1_000_000L;
    // 1_000 slots into the epoch: legacy (180) calls it settled, 3k/f (6_480) does not.
    assertEquals(
        5L,
        LedgerStateTracker.settledEpoch(5, firstSlot + 1_000, firstSlot, 600, 108, 20),
        "1000 slots is not settled under a 6_480-slot window");
    assertEquals(
        6L,
        LedgerStateTracker.settledEpoch(5, firstSlot + 6_480, firstSlot, 600, 108, 20),
        "the window bound itself settles");
  }

  @Test
  void unknownParametersKeepTheLegacyApproximation() {
    // Callers/tests without genesis parameters keep byte-identical behaviour.
    assertEquals(
        180L, LedgerStateTracker.stabilityWindowSlots(600, -1, 0), "unknown k/f falls back");
    assertEquals(
        5L,
        LedgerStateTracker.settledEpoch(5, 1_000_179L, 1_000_000L, 600, -1, 0),
        "the 4-arg legacy path still settles at 3/10 epochLength");
  }
}
