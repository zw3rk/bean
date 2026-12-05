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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression (W49 live Musashi, magic 164, 2026-12-04): the genesis stake snapshot must freeze its
 * own pool set, as cardano-ledger's {@code resetStakeDistribution} does ({@code
 * snapShotFromInstantStake ... pState}, {@code ssStakePoolsSnapShot}).
 *
 * <p>bean seeded the genesis mark/set/go with {@code poolVrfs == null}, so {@code
 * poolDistributionForEpoch} resolved each pool's VRF key from the <em>live</em> registration map.
 * The live network retires its sole genesis pool (7fcc0a04…) in epoch 0; POOLREAP at the 0 to 1
 * boundary removed it from the live map, the epoch-1 {@code set} (still the genesis snapshot, which
 * upstream keeps for the whole epoch) then dropped the pool, and every epoch-1 header it issued
 * failed {@code HEADER_CRYPTO ... issuer absent, VRFKeyUnknown}: the follower stalled at slot 22135.
 */
final class Regression_genesis_snapshot_freezes_its_pool_set {

  private static final String POOL_ID = "7fcc0a0422c57dcde8d93d0c1046fe8f7f32222e7c6f925ade0818d6";
  private static final String POOL_VRF =
      "a1b79baa122e1507b5f6bd916e4c64e4d670f0a5bace8b5ba3878fa5f7f9f1e7";
  private static final HexFormat HEX = HexFormat.of();

  /** The live respun Musashi shelley-genesis, byte for byte (public: book.play.dev.cardano.org). */
  private static String liveGenesis() throws Exception {
    try (InputStream in =
        Regression_genesis_snapshot_freezes_its_pool_set.class.getResourceAsStream(
            "/genesis/musashi-w49/shelley-genesis-live-20261204.json")) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  private static boolean hasGenesisPool(PoolDistribution pd) {
    return pd.pools().stream().anyMatch(p -> HEX.formatHex(p.poolId()).equals(POOL_ID));
  }

  // (-) THE defect: the genesis pool retires at the 0 to 1 boundary; epoch 1 still leads from the
  // genesis snapshot, which must keep the pool with its VRF key.
  @Test
  void genesisPoolRetiredAtTheFirstBoundaryStillLeadsEpochOne() throws Exception {
    LedgerState ls = new LedgerState();
    GenesisStakeDistribution.seedInto(ls, ShelleyGenesisInjection.parse(liveGenesis()));
    ls.seedPendingRetirements(Map.of(POOL_ID, 1L));

    ls.tickEpoch(); // epoch 0 to 1: POOLREAP removes the pool from the live registration map

    assertEquals(1L, ls.currentEpoch());
    assertFalse(ls.isPoolRegistered(POOL_ID), "the retirement took effect in the live state");
    PoolDistribution pd = ls.poolDistributionForEpoch(1L).orElseThrow();
    assertTrue(hasGenesisPool(pd), "epoch-1 σ is the genesis snapshot: its frozen pool set");
    PoolDistribution.PoolStake pool =
        pd.pools().stream()
            .filter(p -> HEX.formatHex(p.poolId()).equals(POOL_ID))
            .findFirst()
            .orElseThrow();
    assertEquals(POOL_VRF, HEX.formatHex(pool.vrfKeyHash()));
    assertEquals(900_000_000L, pool.totalStake());
  }

  // (+) without a retirement the pool is in epochs 0 and 1 alike (unchanged behaviour).
  @Test
  void unretiredGenesisPoolIsInBothEpochs() throws Exception {
    LedgerState ls = new LedgerState();
    GenesisStakeDistribution.seedInto(ls, ShelleyGenesisInjection.parse(liveGenesis()));
    assertTrue(hasGenesisPool(ls.poolDistributionForEpoch(0L).orElseThrow()));
    ls.tickEpoch();
    assertTrue(ls.isPoolRegistered(POOL_ID));
    assertTrue(hasGenesisPool(ls.poolDistributionForEpoch(1L).orElseThrow()));
  }

  // (+) a genesis with no pools seeds an empty frozen set: nothing appears in epoch 0 or 1, even
  // when a pool is registered later through the live map (it cannot hold genesis stake).
  @Test
  void genesisWithoutPoolsFreezesAnEmptyDistribution() {
    LedgerState ls = new LedgerState();
    GenesisStakeDistribution.seedInto(ls, ShelleyGenesisInjection.parse("{}"));
    assertTrue(ls.poolDistributionForEpoch(0L).orElseThrow().pools().isEmpty());
  }
}
