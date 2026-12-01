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

import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * {@link GenesisStakeDistribution#seedRewards} seeds the genesis money pots so the from-genesis
 * epoch-boundary tick runs the real reward update (active stake = UTxO + rewards) rather than the
 * {@code maxSupply==0} no-reward rotation that under-counted σ (#109). The genesis reserves are
 * everything not yet circulating: {@code maxLovelaceSupply − Σ initialFunds}; treasury and fees 0.
 */
final class GenesisStakeDistributionTest {

  private static final RewardParams REWARD_PARAMS =
      new RewardParams(Ratio.of(3, 1000), Ratio.of(20, 100), Ratio.of(3, 10), 500);

  /** A CIP-19 testnet base address hex: header 0x00 ‖ 28 payment ‖ 28 stake. */
  private static String baseAddrHex(int b) {
    byte[] a = new byte[57];
    Arrays.fill(a, 1, 29, (byte) 0x11);
    Arrays.fill(a, 29, 57, (byte) b);
    return HexFormat.of().formatHex(a);
  }

  @Test
  void seedsGenesisReservesAsMaxSupplyMinusCirculating() {
    // Two funded addresses (1000 + 2000 = 3000 circulating); maxSupply 10000 ⇒ reserves 7000.
    String json =
        "{\"initialFunds\":{\""
            + baseAddrHex(0xA1)
            + "\":1000,\""
            + baseAddrHex(0xB2)
            + "\":2000}}";
    LedgerState ls = new LedgerState();
    GenesisStakeDistribution.seedRewards(
        ls, ShelleyGenesisInjection.parse(json), 10_000L, REWARD_PARAMS, 0L);
    Pots pots = ls.pots().orElseThrow();
    assertEquals(7_000L, pots.reserves(), "reserves = maxSupply − Σ initialFunds");
    assertEquals(0L, pots.treasury(), "treasury starts empty at genesis");
    assertEquals(0L, pots.fees(), "fees start empty at genesis");
  }

  @Test
  void seedsFullSupplyAsReservesWhenNoInitialFunds() {
    // Edge: a genesis with no initialFunds block ⇒ nothing circulating ⇒ reserves = maxSupply.
    LedgerState ls = new LedgerState();
    GenesisStakeDistribution.seedRewards(
        ls, ShelleyGenesisInjection.parse("{}"), 42_000_000L, REWARD_PARAMS, 0L);
    assertEquals(42_000_000L, ls.pots().orElseThrow().reserves(), "reserves = full max supply");
  }
}
