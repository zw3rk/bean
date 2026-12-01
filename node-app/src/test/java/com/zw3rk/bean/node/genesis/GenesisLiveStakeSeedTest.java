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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import java.util.HexFormat;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression for the live 2-bean devnet finding (T1.5 #51): a producer seeded from a real {@code
 * create-testnet-data shelley-genesis.json} logged {@code [σ-watch] pool …… liveStake=0
 * delegators=0 registered=true} — its VRF was seeded but its <em>live</em> stake distribution was
 * empty, so it never won leadership and never forged.
 *
 * <p>Root cause: {@link GenesisStakeDistribution#seedInto} seeded only the <em>frozen</em>
 * mark/set/go snapshots (good for epoch 0/1 leadership) and the pool VRF keys, but never populated
 * the <b>live</b> delegation + UTxO-stake maps. Two consequences, one cause:
 *
 * <ul>
 *   <li>The σ-watch heartbeat reads the live views ({@code liveDelegatedStake} / {@code
 *       liveDelegatorCount}) — which were 0 from the first slot (the reported symptom).
 *   <li>{@code LedgerState.freezeLiveSnapshot} (the per-boundary freeze) iterates the live
 *       delegation map; with it empty, the self-frozen {@code mark} is empty, so leadership σ
 *       collapses to 0 from epoch 2 onward — the snapshot path avoids this by calling {@code
 *       seedDelegations} + {@code seedUtxo} (FullNodeMain), which the genesis path omitted.
 * </ul>
 *
 * <p>The fixtures mirror the exact {@code create-testnet-data} shape: header-{@code 0x00} base
 * {@code initialFunds} whose stake-half (bytes [29,57)) equals the {@code staking.stake} key-hash
 * credential, plus header-{@code 0x60} enterprise outputs that must contribute no pool stake, and a
 * {@code staking.pools} entry carrying the pool's {@code vrf}.
 */
final class GenesisLiveStakeSeedTest {

  private static final HexFormat HEX = HexFormat.of();

  // Two pools, each with one delegator — the real `create-testnet-data --pools 2 --stake-delegators
  // 2` shape, captured verbatim (only the clock/protocolParams scalars are elided as σ-irrelevant).
  private static final String POOL_A = "1b7868e7e90e92331f6ab816579ad00aece08a2840ff4077409430e3";
  private static final String POOL_B = "ccae9a52f4ddd5f64e60998a791340c367be0fa8837d4a1925d3eb30";
  private static final String VRF_A =
      "0accdc31f0b7b4b77b7c672b1be4aa441f16e70ac765a446b0165648b9fdc253";
  private static final String VRF_B =
      "c056b36bf8d56709932277e03188958a786bd1b72c10fbcf8845931195417f8b";
  private static final long DELEGATED_PER_POOL = 810_000_000_000L; // delegated-supply / pools

  /**
   * A faithful {@code create-testnet-data} genesis slice: the {@code initialFunds} (two base
   * outputs whose stake-half is the delegator, two enterprise outputs that back no pool) plus the
   * {@code staking} block (two pools + the cred→pool delegation map). Cred A delegates to POOL_B
   * and cred B to POOL_A — exactly as the real generator paired them (the delegator hash sorts
   * independently of its pool).
   */
  private static String genesisJson() {
    // Base address (57 bytes): header 0x00 + payment(28) + stake(28). The stake-half is the
    // delegator credential; the payment-half is arbitrary. Hex strings taken from a real genesis.
    String credA = "26f299ab1c1e1a7dcc9bedd363ca57d17515c20b3f51cc9a2991967f"; // -> POOL_A
    String credB = "4296e3e58aec973b05359875a31c68849073ff4920e5fdab18d29f6c"; // -> POOL_B
    String baseForA = "00" + "f3bd8660e860f351d4b3d12b1fd39ccde70136077aa0afe0dadaab95" + credA;
    String baseForB = "00" + "d844572ca5818f023e63c08fc2d02c6dca669e71a7405c76456a8a8d" + credB;
    // Enterprise outputs (29 bytes): header 0x60 — no inline stake credential, back no pool.
    String entA = "605980c67c465ea9f9e285da9d930be189a1690406f7244249aaee2d8d";
    String entB = "60671bfeb123a0fd18c96299d06c12d72247b107422d535adecdab6675";
    return "{"
        + "\"initialFunds\": {"
        + "\""
        + baseForA
        + "\": "
        + DELEGATED_PER_POOL
        + ","
        + "\""
        + baseForB
        + "\": "
        + DELEGATED_PER_POOL
        + ","
        + "\""
        + entA
        + "\": 90000000000,"
        + "\""
        + entB
        + "\": 90000000000"
        + "},"
        + "\"staking\": {"
        + "\"pools\": {"
        + "\""
        + POOL_A
        + "\": {\"vrf\": \""
        + VRF_A
        + "\", \"cost\": 0, \"margin\": 0,"
        + " \"pledge\": 0, \"owners\": [], \"relays\": [], \"metadata\": null},"
        + "\""
        + POOL_B
        + "\": {\"vrf\": \""
        + VRF_B
        + "\", \"cost\": 0, \"margin\": 0,"
        + " \"pledge\": 0, \"owners\": [], \"relays\": [], \"metadata\": null}"
        + "},"
        + "\"stake\": {"
        + "\""
        + credA
        + "\": \""
        + POOL_A
        + "\","
        + "\""
        + credB
        + "\": \""
        + POOL_B
        + "\""
        + "}"
        + "}"
        + "}";
  }

  private static long stakeOfPool(LedgerState ls, long epoch, String poolHex) {
    return ls.poolDistributionForEpoch(epoch).orElseThrow().pools().stream()
        .filter(p -> HEX.formatHex(p.poolId()).equals(poolHex))
        .findFirst()
        .map(PoolDistribution.PoolStake::totalStake)
        .orElse(0L);
  }

  // (+) The σ-watch live views must reflect the genesis delegation: each pool's live delegated
  // stake and delegator count are non-zero (was 0 → the reported `liveStake=0 delegators=0` log).
  @Test
  void liveDelegatedStakeAndCountSeededFromGenesis() {
    LedgerState ls = new LedgerState();
    GenesisStakeDistribution.seedInto(ls, ShelleyGenesisInjection.parse(genesisJson()));

    assertTrue(ls.isPoolRegistered(POOL_A), "pool A VRF is seeded");
    assertTrue(ls.isPoolRegistered(POOL_B), "pool B VRF is seeded");

    assertEquals(
        DELEGATED_PER_POOL,
        ls.liveDelegatedStake(POOL_A),
        "pool A's live delegated stake = its delegator's genesis coin");
    assertEquals(
        DELEGATED_PER_POOL,
        ls.liveDelegatedStake(POOL_B),
        "pool B's live delegated stake = its delegator's genesis coin");
    assertEquals(1, ls.liveDelegatorCount(POOL_A), "pool A has one live delegator");
    assertEquals(1, ls.liveDelegatorCount(POOL_B), "pool B has one live delegator");
  }

  // (+) σ must SURVIVE epoch boundaries: the genesis path's self-frozen mark (freezeLiveSnapshot)
  // must carry the delegated stake forward, else leadership collapses to σ=0 from epoch 2 (the
  // self-frozen mark is empty). Tick two boundaries and assert each pool's σ stays > 0.
  @Test
  void sigmaSurvivesEpochBoundaries() {
    LedgerState ls = new LedgerState();
    GenesisStakeDistribution.seedInto(ls, ShelleyGenesisInjection.parse(genesisJson()));

    // Epoch 0 + 1 come straight from the seeded set/mark — those already worked.
    assertEquals(DELEGATED_PER_POOL, stakeOfPool(ls, 0L, POOL_A), "epoch 0 σ from seeded set");
    assertEquals(DELEGATED_PER_POOL, stakeOfPool(ls, 1L, POOL_A), "epoch 1 σ from seeded mark");

    // First boundary: freezeLiveSnapshot must reproduce the genesis delegation, so epoch 2's mark
    // (and thereafter) still carries σ.
    ls.tickEpoch();
    assertEquals(1L, ls.currentEpoch());
    assertEquals(
        DELEGATED_PER_POOL, stakeOfPool(ls, 2L, POOL_A), "epoch 2 σ from the self-frozen mark");

    // Second boundary: the set snapshot is now itself self-frozen — still non-zero.
    ls.tickEpoch();
    assertEquals(2L, ls.currentEpoch());
    Optional<PoolDistribution> pd = ls.poolDistributionForEpoch(2L);
    assertTrue(pd.isPresent(), "a distribution is available for the current epoch");
    assertEquals(
        DELEGATED_PER_POOL, stakeOfPool(ls, 2L, POOL_A), "epoch 2 σ from the self-frozen set");
    assertEquals(DELEGATED_PER_POOL, stakeOfPool(ls, 2L, POOL_B), "pool B σ survives too");
    assertTrue(
        stakeOfPool(ls, 2L, POOL_A) > 0 && stakeOfPool(ls, 2L, POOL_B) > 0,
        "both genesis pools still lead past two boundaries");
  }
}
