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
package com.zw3rk.bean.ledger.conway.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Twin of the node-app regression for the accounting fold's genesis seed
 * ({@link LedgerAccountingGenesisStaking}): the genesis stake snapshot must freeze its own pool set
 * (upstream {@code resetStakeDistribution}, {@code ssStakePoolsSnapShot}). The live respun Musashi
 * retires its sole genesis pool 7fcc0a04... in epoch 0; with {@code poolVrfs == null} the pool left
 * epoch 1's distribution at the first POOLREAP, though epoch 1 still leads from the genesis snapshot.
 */
final class Regression_genesis_fold_snapshot_freezes_its_pool_set {

  private static final LedgerAccountingProvider.EpochSchedule NO_BYRON_PREFIX =
      new LedgerAccountingProvider.EpochSchedule(0L, 0L, 86_400L, 86_400L);

  private static final String POOL_ID = "7fcc0a0422c57dcde8d93d0c1046fe8f7f32222e7c6f925ade0818d6";
  private static final HexFormat HEX = HexFormat.of();

  /** The live genesis's {@code extraConfig} object, copied verbatim out of the fixture. */
  private static String liveExtraConfig() throws Exception {
    String json;
    try (InputStream in =
        Regression_genesis_fold_snapshot_freezes_its_pool_set.class.getResourceAsStream(
            "/genesis-real/leios-164-w49-shelley-genesis-live-20261204.json")) {
      json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
    int start = json.indexOf('{', json.indexOf("\"extraConfig\""));
    int depth = 0;
    for (int i = start; i < json.length(); i++) {
      char c = json.charAt(i);
      depth += c == '{' ? 1 : c == '}' ? -1 : 0;
      if (depth == 0) {
        return json.substring(start, i + 1);
      }
    }
    throw new IllegalStateException("unterminated extraConfig");
  }

  /** Seed through the fold's real entry point from the live funds, pools and credentials. */
  private static LedgerState seeded() throws Exception {
    LedgerAccountingProvider.GenesisInputs base =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(NO_BYRON_PREFIX);
    String fixture = base.shelleyJson();
    String shelley =
        fixture.replace(
            "\"updateQuorum\": 5,",
            "\"updateQuorum\": 5, \"initialFunds\": {}, \"staking\": {\"pools\": {},"
                + " \"stake\": {}}, \"extraConfig\": "
                + liveExtraConfig()
                + ",");
    assertNotEquals(fixture, shelley, "the insertion was made");
    return LedgerAccountingGenesisSeed.seed(
            "BYRON",
            base.byronJson(),
            shelley,
            base.alonzoJson(),
            base.conwayJson(),
            LedgerAccountingProvider.RequiresNetworkMagic.REQUIRES_NO_MAGIC,
            LedgerAccountingGenesisSeedCodecTest.providerConfiguration(7),
            new LedgerAccountingPreConwayState.EpochSchedule(0L, 0L, 86_400L, 86_400L),
            null,
            false)
        .ledger();
  }

  private static boolean hasPool(PoolDistribution pd) {
    return pd.pools().stream().anyMatch(p -> HEX.formatHex(p.poolId()).equals(POOL_ID));
  }

  // (-) THE defect, fold path: retire at the 0 to 1 boundary, epoch 1 must still hold the pool.
  @Test
  void retiredGenesisPoolStillLeadsEpochOne() throws Exception {
    LedgerState ledger = seeded();
    ledger.seedPendingRetirements(Map.of(POOL_ID, 1L));
    ledger.tickEpoch();
    assertEquals(1L, ledger.currentEpoch());
    assertFalse(ledger.isPoolRegistered(POOL_ID), "the retirement took effect in the live state");
    assertTrue(hasPool(ledger.poolDistributionForEpoch(1L).orElseThrow()));
  }

  // (+) without a retirement the pool is in epochs 0 and 1.
  @Test
  void unretiredGenesisPoolIsInBothEpochs() throws Exception {
    LedgerState ledger = seeded();
    assertTrue(hasPool(ledger.poolDistributionForEpoch(0L).orElseThrow()));
    ledger.tickEpoch();
    assertTrue(hasPool(ledger.poolDistributionForEpoch(1L).orElseThrow()));
  }
}
