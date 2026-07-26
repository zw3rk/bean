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
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.diagnostics.internal.json.DiagnosticsJson;
import com.zw3rk.bean.node.replay.GenesisUtxo;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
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
 * three slots with the same genesis snapshot is the one-time init for epoch 0 and 1.
 *
 * <p><b>The same delegation + UTxO stake is also seeded into the LIVE ledger state</b> (the live
 * delegation map and the incremental UTxO stake), mirroring the snapshot bootstrap path. This is
 * essential: the live freeze/rotation path freezes a fresh {@code mark} at each epoch boundary by
 * iterating the live delegation map, so seeding only the frozen snapshots left the self-frozen
 * {@code mark} empty and leadership σ collapsed to 0 from epoch 2 on (and the σ-watch live views
 * read 0 from the first slot — the live 2-bean devnet finding). With the live state seeded, σ
 * survives boundaries and the live freeze/rotation evolution takes over correctly from genesis.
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
   * distribution at epoch 0 (the {@link StakeSnapshot} as {@code mark = set = go}), every
   * registered pool's VRF key hash, <b>and the live delegation + UTxO-stake maps</b>. After this
   * {@code ledgerState.poolDistributionForEpoch(0)} yields the per-pool σ for leader election, and
   * that σ <em>survives epoch boundaries</em>.
   *
   * <p>Seeding the live state is what the snapshot bootstrap path already does ({@code
   * FullNodeMain} — {@link LedgerState#seedDelegations}/{@link LedgerState#seedUtxo}) and the
   * genesis path previously omitted, with two symptoms from one cause:
   *
   * <ul>
   *   <li>The σ-drift heartbeat reads the live views ({@link LedgerState#liveDelegatedStake}/{@link
   *       LedgerState#liveDelegatorCount}); without the live seed they were 0 from the first slot —
   *       the live 2-bean devnet's {@code [σ-watch] liveStake=0 delegators=0 registered=true}.
   *   <li>{@link LedgerState#tickEpoch} freezes a fresh {@code mark} by iterating the live
   *       delegation map ({@code freezeLiveSnapshot}); with it empty, the self-frozen {@code mark}
   *       is empty and leadership σ collapses to 0 from epoch 2 on (the seeded set/mark only cover
   *       epoch 0 and 1). The producer leads epoch 0/1 from the seeded snapshots, then nothing.
   * </ul>
   *
   * <p>The live UTxO stake is seeded by replaying the genesis {@code initialFunds} outputs through
   * {@link LedgerState#seedUtxo} under their {@code initialFundsPseudoTxIn} ({@link
   * GenesisUtxo#fromShelleyInitialFunds}) — the same refs the live UTxO uses — so when those funds
   * are later spent the live stake is decremented correctly (enterprise outputs carry no inline
   * stake credential and so contribute to no pool, matching the frozen snapshot built from the base
   * addresses' stake halves).
   */
  public static void seedInto(LedgerState ledgerState, String shelleyGenesisJson) {
    GenesisStaking staking = parse(shelleyGenesisJson);
    StakeSnapshot snapshot = new StakeSnapshot(staking.stakeByCredential, staking.delegations);
    // Genesis operates in epoch 0; set == the genesis snapshot governs this epoch's leadership.
    ledgerState.seedSnapshots(snapshot, snapshot, snapshot, 0L);
    // Register each pool's VRF key so distributionOf keeps it (a pool with no known VRF key — and
    // hence not leader-validatable — would be dropped from the distribution).
    ledgerState.seedPoolVrfKeys(staking.poolVrfKeyHash);
    // Seed the LIVE delegation map (cred → pool) and register the delegating credentials, so the
    // per-boundary freeze (freezeLiveSnapshot) reproduces the genesis delegation rather than an
    // empty one — and so the σ-watch live views are non-zero. Mirrors the snapshot path's
    // seedDelegations(loadAccounts → poolDelegation).
    ledgerState.seedDelegations(staking.delegations);
    // Seed the LIVE UTxO stake by replaying the genesis initialFunds outputs through the same
    // incremental-stake primitive the snapshot path uses (seedUtxo), keyed by each output's
    // initialFundsPseudoTxIn so a later spend of those funds subtracts the right stake.
    for (GenesisUtxo.ShelleyEntry entry :
        GenesisUtxo.fromShelleyInitialFunds(staking.initialFunds)) {
      ledgerState.seedUtxo(entry.input(), entry.address(), entry.lovelace());
    }
  }

  /**
   * Seed the genesis money pots + reward parameters so the from-genesis epoch-boundary tick runs the
   * <b>real reward update</b> (each credential's active stake = UTxO + accrued rewards), not the
   * {@code maxSupply==0} no-reward rotation. At genesis treasury and fees are 0 and the reserves hold
   * everything not yet in circulation: {@code reserves = maxLovelaceSupply − Σ initialFunds} (the
   * Shelley analogue of {@code GenesisStakingReplayMain}'s {@code maxSupply − byron.totalGenesisLovelace}).
   * Without this the from-genesis σ omits the reward half, drifting below the node's byte-exact σ.
   */
  public static void seedRewards(
      LedgerState ledgerState,
      String shelleyGenesisJson,
      long maxLovelaceSupply,
      RewardParams rewardParams) {
    long circulating =
        parse(shelleyGenesisJson).initialFunds.values().stream().mapToLong(Long::longValue).sum();
    ledgerState.seedRewardParams(rewardParams);
    ledgerState.seedPots(new Pots(0L, maxLovelaceSupply - circulating, 0L));
  }

  /** The genesis staking inputs assembled from the JSON, ready to build the snapshot. */
  private record GenesisStaking(
      Map<Credential, Long> stakeByCredential,
      Map<Credential, byte[]> delegations,
      Map<String, byte[]> poolVrfKeyHash,
      Map<String, Long> initialFunds) {}

  /**
   * Assemble the genesis staking inputs from the parsed JSON: the per-credential stake (from {@code
   * initialFunds} base addresses), the delegation map (from {@code staking.stake}), and the pool
   * VRF key hashes (from {@code staking.pools}). Only credentials present in {@code staking.stake}
   * carry a delegation; only their stake counts toward a pool's σ.
   */
  private static GenesisStaking parse(String shelleyGenesisJson) {
    Object root = DiagnosticsJson.parse(shelleyGenesisJson);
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
    // credential and so contribute to no pool's σ (their UTxO stake is undelegated). The raw
    // address→coin map is also retained (insertion order) to seed the live UTxO stake.
    Map<Credential, Long> stakeByCred = new HashMap<>();
    Map<String, Long> rawInitialFunds = new LinkedHashMap<>();
    Map<?, ?> initialFunds = asObjectOrEmpty(m.get("initialFunds"));
    for (Map.Entry<?, ?> e : initialFunds.entrySet()) {
      if (!(e.getValue() instanceof Number coin)) {
        continue;
      }
      String addrHex = String.valueOf(e.getKey());
      rawInitialFunds.put(addrHex, coin.longValue());
      byte[] address = HEX.parseHex(addrHex);
      Credential stakeCred = Addresses.stakeCredentialOf(address);
      if (stakeCred == null) {
        continue; // not a base address: no inline stake credential to delegate from
      }
      stakeByCred.merge(stakeCred, coin.longValue(), Long::sum);
    }

    return new GenesisStaking(stakeByCred, delegations, poolVrf, rawInitialFunds);
  }

  /** A JSON object, or an empty map for absent/null/non-object (so a missing block is harmless). */
  private static Map<?, ?> asObjectOrEmpty(Object v) {
    return v instanceof Map<?, ?> mm ? mm : Map.of();
  }
}
