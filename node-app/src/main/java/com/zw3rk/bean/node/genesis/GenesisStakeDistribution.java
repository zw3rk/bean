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

import com.zw3rk.bean.ledger.conway.Addresses;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.node.mithril.MithrilJson;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;

/**
 * Derive the initial stake-pool distribution (σ) from a {@code create-testnet-data} {@code
 * shelley-genesis.json}'s {@code staking} block, and seed it into a {@link LedgerState} so a
 * <b>snapshot-less</b> block producer has σ from the very first slot (T1.5 #51 — the magic-164
 * Leios proto-devnet, where production was previously snapshot-only and silently disabled).
 *
 * <p>The genesis describes pre-delegated stake with two maps and the funding outputs:
 *
 * <ul>
 *   <li>{@code staking.pools} — {@code {poolIdHex => PoolParams}}; the {@code vrf} field is the
 *       pool's VRF key hash (Blake2b-256 of its VRF vkey), needed so {@code StakeSnapshots
 *       .distributionOf} keeps the pool (a pool with no known VRF key is dropped from leader
 *       election). The map key is the pool id ({@code Blake2b-224(cold vkey)}).
 *   <li>{@code staking.stake} — {@code {stakeCredHashHex => poolIdHex}}; each staking <em>key</em>
 *       hash credential delegates its stake to a pool (cardano-ledger {@code sgsStake}: raw key
 *       hashes only, no script/pointer credentials).
 *   <li>{@code initialFunds} — {@code {addressHex => coin}}; the funding UTxO. A <em>base</em>
 *       address embeds a stake credential (bytes [29,57)); summing each base address's coin under
 *       its embedded stake credential gives the per-credential active stake. An enterprise address
 *       (no stake half) contributes to no pool — exactly the ledger's view (its UTxO stake is
 *       undelegated). This mirrors the recipe (§B): base addresses embed the staking cred = the
 *       stake backing the pool.
 * </ul>
 *
 * <p>The resulting {@link StakeSnapshot} (credential → coin, credential → pool) is seeded as the
 * genesis {@code mark = set = go} at epoch 0, so {@link LedgerState#poolDistributionForEpoch}{@code
 * (0)} aggregates it into the {@link com.zw3rk.bean.ledger.conway.PoolDistribution} the VRF
 * leader check consumes — the relative stake {@code poolStake / totalActiveStake} is σ. Seeding all
 * three slots with the same genesis snapshot is the one-time init; the live freeze/rotation path
 * (the σ-drift-sensitive evolution) is untouched — it takes over from the first epoch boundary the
 * follower crosses.
 *
 * <p>Pure, side-effect-confined: the only mutation is the {@code seedXxx} calls on the supplied
 * {@link LedgerState}. Builds an empty-but-present distribution when {@code staking} is absent or
 * empty (never null/throws), so the producer wiring does not crash on a snapshot-less net with no
 * pre-delegated stake.
 */
public final class GenesisStakeDistribution {

  private GenesisStakeDistribution() {}

  private static final HexFormat HEX = HexFormat.of();

  /**
   * Parse {@code shelleyGenesisJson} and seed {@code ledgerState} with the genesis stake-pool
   * distribution at epoch 0 (the {@link StakeSnapshot} as {@code mark = set = go}) plus every
   * registered pool's VRF key hash. After this {@code ledgerState.poolDistributionForEpoch(0)}
   * yields the per-pool σ for leader election.
   */
  public static void seedInto(LedgerState ledgerState, String shelleyGenesisJson) {
    GenesisStaking staking = parse(shelleyGenesisJson);
    StakeSnapshot snapshot = new StakeSnapshot(staking.stakeByCredential, staking.delegations);
    // Genesis operates in epoch 0; set == the genesis snapshot governs this epoch's leadership.
    ledgerState.seedSnapshots(snapshot, snapshot, snapshot, 0L);
    // Register each pool's VRF key so distributionOf keeps it (a pool with no known VRF key — and
    // hence not leader-validatable — would be dropped from the distribution).
    ledgerState.seedPoolVrfKeys(staking.poolVrfKeyHash);
  }

  /** The genesis staking inputs assembled from the JSON, ready to build the snapshot. */
  private record GenesisStaking(
      Map<Credential, Long> stakeByCredential,
      Map<Credential, byte[]> delegations,
      Map<String, byte[]> poolVrfKeyHash) {}

  /**
   * Assemble the genesis staking inputs from the parsed JSON: the per-credential stake (from {@code
   * initialFunds} base addresses), the delegation map (from {@code staking.stake}), and the pool
   * VRF key hashes (from {@code staking.pools}). Only credentials present in {@code staking.stake}
   * carry a delegation; only their stake counts toward a pool's σ.
   */
  private static GenesisStaking parse(String shelleyGenesisJson) {
    Object root = MithrilJson.parse(shelleyGenesisJson);
    if (!(root instanceof Map<?, ?> m)) {
      throw new IllegalArgumentException("shelley-genesis must be a JSON object");
    }

    // staking.pools: poolIdHex -> VRF key hash bytes (the `vrf` field).
    Map<String, byte[]> poolVrf = new HashMap<>();
    Map<?, ?> staking = asObjectOrEmpty(m.get("staking"));
    Map<?, ?> pools = asObjectOrEmpty(staking.get("pools"));
    for (Map.Entry<?, ?> e : pools.entrySet()) {
      String poolIdHex = String.valueOf(e.getKey());
      if (e.getValue() instanceof Map<?, ?> params && params.get("vrf") instanceof String vrfHex) {
        poolVrf.put(poolIdHex, HEX.parseHex(vrfHex));
      }
    }

    // staking.stake: stakeCredHashHex -> poolIdHex. The key is a raw staking KEY hash (sgsStake
    // forbids script/pointer credentials), so the credential is a key-hash credential.
    Map<Credential, byte[]> delegations = new HashMap<>();
    Map<?, ?> stake = asObjectOrEmpty(staking.get("stake"));
    for (Map.Entry<?, ?> e : stake.entrySet()) {
      Credential cred = Credential.keyHash(HEX.parseHex(String.valueOf(e.getKey())));
      byte[] poolId = HEX.parseHex(String.valueOf(e.getValue()));
      delegations.put(cred, poolId);
    }

    // initialFunds: addressHex -> coin. Sum each BASE address's coin under its embedded stake
    // credential; non-base addresses (enterprise/pointer/reward/Byron) have no inline stake
    // credential and so contribute to no pool's σ (their UTxO stake is undelegated).
    Map<Credential, Long> stakeByCred = new HashMap<>();
    Map<?, ?> initialFunds = asObjectOrEmpty(m.get("initialFunds"));
    for (Map.Entry<?, ?> e : initialFunds.entrySet()) {
      if (!(e.getValue() instanceof Number coin)) {
        continue;
      }
      byte[] address = HEX.parseHex(String.valueOf(e.getKey()));
      Credential stakeCred = Addresses.stakeCredentialOf(address);
      if (stakeCred == null) {
        continue; // not a base address: no inline stake credential to delegate from
      }
      stakeByCred.merge(stakeCred, coin.longValue(), Long::sum);
    }

    return new GenesisStaking(stakeByCred, delegations, poolVrf);
  }

  /** A JSON object, or an empty map for absent/null/non-object (so a missing block is harmless). */
  private static Map<?, ?> asObjectOrEmpty(Object v) {
    return v instanceof Map<?, ?> mm ? mm : Map.of();
  }
}
