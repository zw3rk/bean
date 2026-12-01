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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.LeaderElection;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.math.BigInteger;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * T1.5 (#51) — from-genesis producer seeding. Given a {@code create-testnet-data} proto-devnet
 * {@code shelley-genesis.json} (the magic-164 Leios devnet params: epochLength 432000, slotLength
 * 1, f 0.05, k 2160) whose {@code staking} delegates stake to a registered pool, the producer must
 * seed its consensus state from genesis: derive the per-pool σ from {@code staking.pools}/{@code
 * staking.stake}/{@code initialFunds}, the system-start + epoch-schedule from the genesis clock,
 * and η as the genesis neutral nonce — so leader election can be evaluated with σ&gt;0 on a
 * snapshot-less net. Today the snapshot-only path silently disables production there.
 */
final class GenesisProducerSeedTest {

  private static final HexFormat HEX = HexFormat.of();

  // ---- proto-devnet genesis params (lode/plan/multi-bean-devnet-recipe.md §A.2) ----
  private static final long EPOCH_LENGTH = 432_000L;
  private static final long SLOT_LENGTH = 1L;
  private static final double ACTIVE_SLOTS_COEFF = 0.05;
  private static final long SECURITY_PARAM = 2160L;
  private static final long MAGIC = 164L;

  // One registered pool's cold-key hash (= pool id, 28 bytes) and VRF key hash (32 bytes).
  private static final String POOL_ID = "00112233445566778899aabbccddeeff00112233445566778899aabb";
  private static final String POOL_VRF_HASH =
      "deadbeefdeadbeefdeadbeefdeadbeefdeadbeefdeadbeefdeadbeefdeadbeef";
  // The staking credential (28 bytes) that delegates its stake to the pool above.
  private static final String STAKE_CRED =
      "abcdef0123456789abcdef0123456789abcdef0123456789abcdef01";
  private static final long DELEGATED_COIN = 1_000_000_000_000L; // 1M ADA backing the pool

  /**
   * A minimal but faithful proto-devnet {@code shelley-genesis.json}: the clock/consensus scalars
   * plus a {@code staking} block (one pool with delegated stake) and an {@code initialFunds} base
   * address whose embedded stake credential is the delegator. {@code genDelegs} empty + {@code
   * decentralisationParam 0} ⇒ every block is Praos-elected from the registered pools.
   */
  private static String genesisJson() {
    // A CIP-19 base address (57 bytes): header(1) + payment cred(28) + stake cred(28). Network
    // testnet (low nibble 0). The stake cred half is STAKE_CRED — the credential the pool's stake
    // flows from. Payment half is arbitrary (it does not affect σ).
    byte[] base = new byte[57];
    base[0] = 0x00; // base addr, key payment + key stake, testnet
    // payment cred [1,29): arbitrary
    for (int i = 0; i < 28; i++) {
      base[1 + i] = (byte) (0x40 + i);
    }
    byte[] stakeCred = HEX.parseHex(STAKE_CRED);
    System.arraycopy(stakeCred, 0, base, 29, 28);
    String baseAddrHex = HEX.formatHex(base);
    return "{"
        + "\"networkMagic\": "
        + MAGIC
        + ", \"networkId\": \"Testnet\""
        + ", \"epochLength\": "
        + EPOCH_LENGTH
        + ", \"slotLength\": "
        + SLOT_LENGTH
        + ", \"activeSlotsCoeff\": "
        + ACTIVE_SLOTS_COEFF
        + ", \"securityParam\": "
        + SECURITY_PARAM
        + ", \"slotsPerKESPeriod\": 129600"
        + ", \"maxKESEvolutions\": 62"
        + ", \"updateQuorum\": 1"
        + ", \"maxLovelaceSupply\": 2000000000000"
        + ", \"systemStart\": \"2024-01-01T00:00:00Z\""
        + ", \"protocolParams\": {"
        + "    \"protocolVersion\": {\"major\": 10, \"minor\": 0}"
        + "  , \"decentralisationParam\": 0"
        + "  , \"rho\": 0.003, \"tau\": 0.2, \"a0\": 0.3, \"nOpt\": 150"
        + "  , \"minFeeA\": 44, \"minFeeB\": 155381, \"maxBlockBodySize\": 90112"
        + "  , \"maxTxSize\": 16384, \"maxBlockHeaderSize\": 1100, \"keyDeposit\": 2000000"
        + "  , \"poolDeposit\": 500000000, \"minPoolCost\": 0"
        + "  }"
        + ", \"genDelegs\": {}"
        + ", \"initialFunds\": {\""
        + baseAddrHex
        + "\": "
        + DELEGATED_COIN
        + "}"
        + ", \"staking\": {"
        + "    \"pools\": {\""
        + POOL_ID
        + "\": {\"publicKey\": \""
        + POOL_ID
        + "\", \"vrf\": \""
        + POOL_VRF_HASH
        + "\", \"pledge\": 0, \"cost\": 0, \"margin\": 0, \"rewardAccount\": \"\","
        + " \"owners\": [], \"relays\": []}}"
        + "  , \"stake\": {\""
        + STAKE_CRED
        + "\": \""
        + POOL_ID
        + "\"}"
        + "  }"
        + "}";
  }

  // (+) system start is read FROM the genesis (not the hard-coded magic 1/2 table).
  @Test
  void systemStartReadFromGenesis() {
    ShelleyGenesis g = ShelleyGenesis.parse(genesisJson());
    assertEquals(Instant.parse("2024-01-01T00:00:00Z"), g.systemStartInstant());
    assertEquals(MAGIC, g.networkMagic());
  }

  // (+) epochLength/slotLength derived FROM the genesis (not the hard-coded per-magic table).
  @Test
  void epochScheduleDerivedFromGenesis() {
    ShelleyGenesis g = ShelleyGenesis.parse(genesisJson());
    assertEquals(EPOCH_LENGTH, g.epochLength());
    assertEquals(SLOT_LENGTH, g.slotLengthSeconds());
    EpochSchedule schedule = EpochSchedule.fromGenesis(g.epochLength());
    // No Byron prefix, no Shelley offset: epoch = slot / epochLength.
    assertEquals(0L, schedule.epochOf(0L));
    assertEquals(0L, schedule.epochOf(EPOCH_LENGTH - 1));
    assertEquals(1L, schedule.epochOf(EPOCH_LENGTH));
    assertFalse(schedule.hasByronPrefix());
  }

  // (+) σ derived from staking.pools/staking.stake/initialFunds gives the pool σ>0, and the
  // genesis-seeded LedgerState serves a PoolDistribution carrying the pool's VRF key.
  @Test
  void derivesNonZeroSigmaForRegisteredPool() {
    String json = genesisJson();
    LedgerState ls = new LedgerState();
    GenesisStakeDistribution.seedInto(ls, ShelleyGenesisInjection.parse(json));

    // Genesis operates in epoch 0; the set snapshot (== the genesis snapshot) governs leadership.
    assertEquals(0L, ls.currentEpoch());
    Optional<PoolDistribution> pd = ls.poolDistributionForEpoch(0L);
    assertTrue(pd.isPresent(), "a genesis-seeded distribution must be available for epoch 0");

    Optional<PoolDistribution.PoolStake> pool =
        pd.get().pools().stream()
            .filter(p -> HEX.formatHex(p.poolId()).equals(POOL_ID))
            .findFirst();
    assertTrue(pool.isPresent(), "the registered genesis pool must appear in the distribution");
    PoolDistribution.PoolStake p = pool.get();
    assertEquals(DELEGATED_COIN, p.totalStake(), "the pool's absolute stake = the delegated coin");
    assertEquals(POOL_VRF_HASH, HEX.formatHex(p.vrfKeyHash()), "the pool's VRF key hash is seeded");

    Ratio sigma = Ratio.of(p.stakeNumerator(), p.stakeDenominator());
    assertTrue(sigma.numerator().signum() > 0, "σ must be strictly positive: " + sigma);
    // Single pool gets all the active stake ⇒ σ = 1.
    assertEquals(Ratio.ONE, sigma, "the sole genesis pool holds the entire active stake");
  }

  // (+) leader election is EVALUABLE from the genesis seed (σ>0 + a genesis neutral η). A pool with
  // σ = 1 (the entire stake) and f = 0.05 leads with overwhelming probability, so even a near-max
  // leaderValue must elect it — the producer is not silently disabled on a snapshot-less net.
  @Test
  void leaderElectionEvaluableFromGenesisSeed() {
    String json = genesisJson();
    LedgerState ls = new LedgerState();
    GenesisStakeDistribution.seedInto(ls, ShelleyGenesisInjection.parse(json));
    PoolDistribution.PoolStake p =
        ls.poolDistributionForEpoch(0L).orElseThrow().pools().stream()
            .filter(pp -> HEX.formatHex(pp.poolId()).equals(POOL_ID))
            .findFirst()
            .orElseThrow();
    Ratio sigma = Ratio.of(p.stakeNumerator(), p.stakeDenominator());
    Ratio f = Ratio.fromDouble(ACTIVE_SLOTS_COEFF);

    // η at genesis is the neutral nonce (proto-devnet extraEntropy NeutralNonce). The VRF input is
    // computed from (slot, η) — here we drive isLeader directly with a representative leaderValue.
    byte[] eta = Nonce.NEUTRAL.value();
    assertNotNull(LeaderElection.vrfInput(0L, eta), "vrfInput evaluable with a genesis η");

    // σ = 1, f = 0.05 ⇒ leadership probability 1−(1−f)^σ = 0.05 per slot is the WRONG framing for
    // σ=1: with all stake, the threshold 1−(1−f)^1 = f, so a small leaderValue leads. A tiny
    // leaderValue (well below f·2^256) must elect the sole-stake pool.
    BigInteger tinyLeaderValue = BigInteger.ONE;
    assertTrue(
        LeaderElection.isLeader(tinyLeaderValue, sigma, f),
        "the sole-stake pool leads a slot with a tiny leaderValue");
  }

  // (-) the genesis seed must not NPE/throw when the genesis carries an EMPTY staking block (a
  // snapshot-less net with no pre-delegated stake): it yields an empty-but-present distribution,
  // never a null/exception that would crash the producer wiring.
  @Test
  void emptyStakingDoesNotThrow() {
    String json =
        "{\"networkMagic\": 164, \"networkId\": \"Testnet\", \"epochLength\": 432000,"
            + " \"slotLength\": 1, \"activeSlotsCoeff\": 0.05, \"securityParam\": 2160,"
            + " \"slotsPerKESPeriod\": 129600, \"maxKESEvolutions\": 62, \"updateQuorum\": 1,"
            + " \"maxLovelaceSupply\": 2000000000000, \"systemStart\": \"2024-01-01T00:00:00Z\","
            + " \"protocolParams\": {\"protocolVersion\": {\"major\": 10, \"minor\": 0},"
            + " \"decentralisationParam\": 0, \"rho\": 0.003, \"tau\": 0.2, \"a0\": 0.3, \"nOpt\":"
            + " 150, \"minFeeA\": 44, \"minFeeB\": 155381, \"maxBlockBodySize\": 90112,"
            + " \"maxTxSize\": 16384, \"maxBlockHeaderSize\": 1100, \"keyDeposit\": 2000000,"
            + " \"poolDeposit\": 500000000, \"minPoolCost\": 0}, \"genDelegs\": {},"
            + " \"initialFunds\": {}, \"staking\": {\"pools\": {}, \"stake\": {}}}";
    LedgerState ls = new LedgerState();
    assertDoesNotThrow(() -> GenesisStakeDistribution.seedInto(ls, ShelleyGenesisInjection.parse(json)));
    Optional<PoolDistribution> pd = ls.poolDistributionForEpoch(0L);
    assertTrue(pd.isPresent(), "an empty-staking genesis still seeds a (empty) distribution");
    assertTrue(pd.get().pools().isEmpty(), "no pools when staking is empty");
  }
}
