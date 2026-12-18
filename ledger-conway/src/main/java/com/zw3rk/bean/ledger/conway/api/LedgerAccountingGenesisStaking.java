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

import com.zw3rk.bean.ledger.conway.Addresses;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.api.LedgerDryRun.InputRef;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * X17 (c): the stake a Shelley genesis starts with, seeded into the accounting ledger.
 *
 * <p>Upstream registers the genesis stake pools ({@code staking.pools}, {@code sgsPools}), the
 * pre-delegated stake credentials ({@code staking.stake}, {@code sgsStake}) and the initial funds,
 * then resets the stake distribution from the instant stake of those funds, so the genesis pools
 * can lead from the first slot ({@code eras/shelley/impl/src/Cardano/Ledger/Shelley/Transition.hs}
 * {@code registerInitialStakePools}, {@code shelleyRegisterInitialAccounts}, {@code
 * resetStakeDistribution}, {@code injectStakePools}, {@code injectStakeCredentials} at {@code
 * a8202cd7f3}). The accounting seed did none of it, so a devnet or Leios genesis with a {@code
 * staking} block booted with no pool and no stake.
 *
 * <p>This is the seeding the node's from-genesis path already performs ({@code
 * GenesisStakeDistribution.seedInto} in node-app, which this module cannot depend on): the genesis
 * snapshot is {@code mark = set = go} at epoch 0, the pools' VRF key hashes and parameters are
 * registered, the delegations are live, and every initial-fund output goes through {@link
 * LedgerState#seedUtxo} under its pseudo input, so a later spend of it takes its stake back. A base
 * address contributes its coin to its embedded stake credential; other addresses have no stake.
 *
 * <p>The block is the top-level {@code staking} block, or {@code extraConfig.stakePools.data} and
 * {@code extraConfig.stakeCredentials.data} when that block is empty, as for the initial funds
 * ({@code resolveInjectionSource}, {@code Transition.hs:496-516}). A {@code "file"} source for
 * either is refused: the pools and credentials are small and a file would be silently skipped.
 */
final class LedgerAccountingGenesisStaking {

  private static final HexFormat HEX = HexFormat.of();

  private LedgerAccountingGenesisStaking() {}

  /** Whether the genesis names any pool or pre-delegated credential. */
  static boolean present(Map<String, Object> shelleyGenesis) {
    return !pools(shelleyGenesis).isEmpty() || !stake(shelleyGenesis).isEmpty();
  }

  /**
   * Seed {@code ledger} with the genesis pools, delegations and the instant stake of {@code funds}
   * (pseudo input to address and coin). A delegation to a pool the genesis does not register is
   * refused ({@code delegationInvariantMsg}, {@code Transition.hs:520-524}).
   */
  static void seedInto(
      LedgerState ledger,
      Map<String, Object> shelleyGenesis,
      Map<InputRef, byte[]> fundAddresses,
      Map<InputRef, Long> fundCoins) {
    Map<String, Object> pools = pools(shelleyGenesis);
    Map<String, Object> stake = stake(shelleyGenesis);
    Map<String, byte[]> vrfKeyHashes = new LinkedHashMap<>();
    Map<String, PoolParameters> poolParams = new LinkedHashMap<>();
    pools.forEach(
        (poolId, value) -> {
          Map<String, Object> pool =
              LedgerAccountingGenesisSeed.asObject(value, "genesis pool " + poolId);
          if (!(pool.get("vrf") instanceof String vrf)) {
            throw new IllegalArgumentException(
                "shelley-genesis: genesis pool '" + poolId + "' has no string 'vrf' key hash");
          }
          requireHash(poolId, 28, "genesis pool id");
          vrfKeyHashes.put(poolId, requireHash(vrf, 32, "genesis pool vrf"));
          poolParameters(pool, poolId).ifPresent(parameters -> poolParams.put(poolId, parameters));
        });
    Map<Credential, byte[]> delegations = new HashMap<>();
    stake.forEach(
        (credential, pool) -> {
          if (!(pool instanceof String poolId) || !vrfKeyHashes.containsKey(poolId)) {
            throw new IllegalArgumentException(
                "shelley-genesis: delegation of "
                    + credential
                    + " to an unregistered stake pool "
                    + pool);
          }
          delegations.put(
              Credential.keyHash(requireHash(credential, 28, "genesis stake credential")),
              HEX.parseHex(poolId));
        });
    Map<Credential, Long> stakeByCredential = new HashMap<>();
    fundAddresses.forEach(
        (input, address) -> {
          Credential credential = Addresses.stakeCredentialOf(address);
          if (credential != null) {
            stakeByCredential.merge(credential, fundCoins.get(input), Long::sum);
          }
        });
    // The snapshot freezes its own pool set (ssStakePoolsSnapShot, resetStakeDistribution over the
    // genesis PState). Left null, the pool VRF keys came from the live registration map, so a
    // genesis pool retired in epoch 0 vanished from epoch 1's distribution at the first POOLREAP.
    StakeSnapshot snapshot =
        new StakeSnapshot(stakeByCredential, delegations, Map.copyOf(vrfKeyHashes), poolParams);
    // Genesis operates in epoch 0; set is the snapshot that governs its leadership.
    ledger.seedSnapshots(snapshot, snapshot, snapshot, 0L);
    ledger.seedPoolVrfKeys(vrfKeyHashes);
    ledger.seedPoolParams(poolParams);
    ledger.seedCurrentPoolParams(poolParams);
    // BF-1: genesis voting keys are registered in epoch 0 (bksRegisteredIn) and age out.
    ledger.seedGenesisLeiosKeyRegistrations(poolParams, 0L);
    ledger.seedDelegations(delegations);
    fundAddresses.forEach(
        (input, address) ->
            ledger.seedUtxo(
                new Transaction.Input(input.transactionId(), input.index()),
                address,
                fundCoins.get(input)));
  }

  private static byte[] requireHash(String hex, int length, String what) {
    byte[] bytes;
    try {
      bytes = HEX.parseHex(hex);
    } catch (IllegalArgumentException notHex) {
      throw new IllegalArgumentException(
          "shelley-genesis: " + what + " is not hexadecimal: " + hex, notHex);
    }
    if (bytes.length != length) {
      throw new IllegalArgumentException(
          "shelley-genesis: " + what + " is not " + length + " bytes: " + hex);
    }
    return bytes;
  }

  /** {@code staking.pools}, or {@code extraConfig.stakePools.data} when that is empty. */
  private static Map<String, Object> pools(Map<String, Object> genesis) {
    return block(genesis, "pools", "stakePools");
  }

  /** {@code staking.stake}, or {@code extraConfig.stakeCredentials.data} when that is empty. */
  private static Map<String, Object> stake(Map<String, Object> genesis) {
    return block(genesis, "stake", "stakeCredentials");
  }

  private static Map<String, Object> block(
      Map<String, Object> genesis, String legacyKey, String extraKey) {
    Object staking = genesis.get("staking");
    Map<String, Object> legacy = Map.of();
    if (staking != null) {
      Object value =
          LedgerAccountingGenesisSeed.asObject(staking, "shelley-genesis field 'staking'")
              .get(legacyKey);
      legacy =
          value == null
              ? Map.of()
              : LedgerAccountingGenesisSeed.asObject(value, "shelley-genesis staking." + legacyKey);
    }
    Object extraConfig = genesis.get("extraConfig");
    if (extraConfig == null || !legacy.isEmpty()) {
      return new java.util.TreeMap<>(legacy);
    }
    Object injection =
        LedgerAccountingGenesisSeed.asObject(extraConfig, "shelley-genesis field 'extraConfig'")
            .get(extraKey);
    if (injection == null) {
      return new java.util.TreeMap<>(legacy);
    }
    Map<String, Object> source =
        LedgerAccountingGenesisSeed.asObject(injection, "extraConfig." + extraKey);
    if (source.get("file") != null) {
      throw new IllegalArgumentException(
          "shelley-genesis: extraConfig." + extraKey + " names a file; put it under \"data\"");
    }
    Object data = source.get("data");
    return data == null
        ? new java.util.TreeMap<>(legacy)
        : new java.util.TreeMap<>(
            LedgerAccountingGenesisSeed.asObject(data, "extraConfig." + extraKey + ".data"));
  }

  /**
   * The parameters a pool is paid by. A pool without a readable pledge, cost, margin and reward
   * account is left out, as in the node's genesis reader: it cannot be paid, and the reward
   * calculation then skips it.
   */
  private static Optional<PoolParameters> poolParameters(Map<String, Object> pool, String poolId) {
    if (!(pool.get("pledge") instanceof Long pledge)
        || !(pool.get("cost") instanceof Long cost)
        || pool.get("margin") == null) {
      return Optional.empty();
    }
    if (pledge < 0 || cost < 0) {
      throw new IllegalArgumentException(
          "shelley-genesis pool " + poolId + " has a negative pledge or cost");
    }
    var margin =
        LedgerAccountingGenesisSeed.requireUnitInterval(
            LedgerAccountingGenesisSeed.ratioField(pool, "margin"), "pool margin");
    Object account = pool.get("accountAddress");
    if (account == null) {
      account = pool.get("rewardAccount");
    }
    Optional<Credential> rewardAccount = credentialOf(account);
    if (rewardAccount.isEmpty()) {
      return Optional.empty();
    }
    List<Credential> owners = new ArrayList<>();
    if (pool.get("owners") instanceof List<?> list) {
      for (Object owner : list) {
        if (!(owner instanceof String hex)) {
          return Optional.empty();
        }
        owners.add(Credential.keyHash(requireHash(hex, 28, "genesis pool owner")));
      }
    }
    return Optional.of(
        new PoolParameters(
            pledge,
            cost,
            margin,
            rewardAccount.orElseThrow(),
            owners,
            List.of(),
            Optional.empty(),
            Optional.empty(),
            blsKeyOf(pool.get("blsKey"))));
  }

  /** {@code {credential: {keyHash | "key hash" | scriptHash | "script hash": hex}}}, else empty. */
  private static Optional<Credential> credentialOf(Object account) {
    if (!(account instanceof Map<?, ?> a) || !(a.get("credential") instanceof Map<?, ?> c)) {
      return Optional.empty();
    }
    for (String key : List.of("keyHash", "key hash")) {
      if (c.get(key) instanceof String hex) {
        return Optional.of(Credential.keyHash(requireHash(hex, 28, "pool reward account")));
      }
    }
    for (String key : List.of("scriptHash", "script hash")) {
      if (c.get(key) instanceof String hex) {
        return Optional.of(Credential.scriptHash(requireHash(hex, 28, "pool reward account")));
      }
    }
    return Optional.empty();
  }

  /** The genesis {@code blsKey} object as the on-chain slot, or empty when absent or null. */
  private static Optional<byte[]> blsKeyOf(Object blsKey) {
    if (blsKey == null) {
      return Optional.empty();
    }
    if (!(blsKey instanceof Map<?, ?> key)
        || !(key.get("blsPubKey") instanceof String pubHex)
        || !(key.get("blsPossessionProof") instanceof String proofHex)) {
      throw new IllegalArgumentException(
          "shelley-genesis: blsKey needs string blsPubKey and blsPossessionProof");
    }
    return Optional.of(
        PoolParameters.encodeGenesisBlsKey(HEX.parseHex(pubHex), HEX.parseHex(proofHex)));
  }
}
