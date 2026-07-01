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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression (task #20): the ledger-accounting projection seeded a single genesis decentralisation
 * parameter {@code d} (via {@code GenesisAccounting}, {@code d = 1.0} at Shelley launch) and never
 * updated it per epoch, so a pre-Conway epoch whose real {@code d} had ramped down was rewarded
 * with the frozen {@code d = 1.0} — which forces {@code η = 1} (the {@code d ≥ 0.8} cap), draining
 * the <em>full</em> monetary expansion instead of the {@code (1 − d)}-scaled amount. This pins the
 * fix: {@link LedgerState#setDecentralisation} feeds the epoch's effective {@code d} before the
 * boundary calc, so the reward update matches the hand-computed correct value, not the frozen one.
 *
 * <p>Scenario (hand-computable): {@code epochLength = 100}, {@code slotCoeffInverse = 20} (f =
 * 0.05), {@code reserves = 1e9}, {@code ρ = 1/10}, {@code τ = 1/5}, one block made, a pool with no
 * delegated stake (pays no rewards). {@code deltaTreasury = floor(τ · floor(min(1, η) · ρ ·
 * reserves))}.
 */
final class Regression_20_decentralisation_reward_feed {

  private static final HexFormat HEX = HexFormat.of();
  private static final long RESERVES = 1_000_000_000L;
  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
  }

  private static final String POOL_A_HEX = HEX.formatHex(filled(28, 0xAA));

  /** Seeded with the frozen genesis {@code d = 1.0} — the pre-fix state the projection carried. */
  private static LedgerState frozenGenesisLedger() {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 210L); // a decentralisation-transition epoch
    ls.seedPots(new Pots(0L, RESERVES, 0L));
    ls.seedRewardParams(
        new RewardParams(Ratio.of(1, 10), Ratio.of(1, 5), Ratio.ZERO, 1L, Ratio.ONE));
    ls.seedPoolParams(
        Map.of(
            POOL_A_HEX,
            new PoolParameters(1_000L, 340L, Ratio.of(1, 50), key(0x91), List.of(key(0x77)))));
    ls.seedBlocksPrevEpoch(Map.of(POOL_A_HEX, 1L));
    return ls;
  }

  private static long deltaTreasury(LedgerState ls) {
    return ls.computeRewardUpdate(20L, 100L, MAX_SUPPLY).orElseThrow().deltaTreasury();
  }

  @Test
  void frozenGenesisDMiscreditsButThePerEpochFeedCorrectsIt() {
    LedgerState ls = frozenGenesisLedger();

    // Pre-fix: frozen d = 1.0 ⇒ η capped at 1 ⇒ incentives = ρ·reserves = 1e8 ⇒ deltaTreasury =
    // 2e7.
    long frozen = deltaTreasury(ls);
    assertEquals(20_000_000L, frozen, "the frozen genesis d = 1.0 drains the full expansion");

    // The fix: feed the epoch's real d (here d = 0 for a fully-decentralised epoch).
    ls.setDecentralisation(Ratio.ZERO);
    long corrected = deltaTreasury(ls);

    // d = 0: η = 1/5 ⇒ incentives = floor((1/5)·(1/10)·1e9) = 2e7 ⇒ deltaTreasury = floor(1/5·2e7).
    assertEquals(4_000_000L, corrected, "the per-epoch d feed matches the hand-computed reward");
    assertNotEquals(frozen, corrected, "the frozen and corrected rewards differ (the bug)");
  }
}
