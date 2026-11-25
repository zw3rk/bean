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
package com.zw3rk.bean.node.localclient;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.FutureStakePool;
import com.zw3rk.bean.ledger.conway.LedgerState;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The {@link LedgerState}-backed staking-LSQ answer logic, factored out of {@link
 * SnapshotNodeQueryState} so <b>both</b> query-state paths reuse the byte-identical encoding: the
 * snapshot path ({@link SnapshotNodeQueryState}) and the snapshot-less from-genesis / magic-164
 * path ({@link ChainNodeQueryState}). P1-a: the reward /
 * delegation / pool state already lives in the live {@code LedgerStateTracker}'s {@link
 * LedgerState} on both paths — this helper is the shared seam that serves it, so a {@code query
 * stake-address-info} / {@code query stake-pools} / {@code query pool-params} on a from-genesis net
 * reads the true value instead of the empty default.
 *
 * <p>Every method takes the current {@link LedgerState} and returns the <em>inner</em> result item
 * CBOR the {@link LocalStateQueryDispatcher} wraps, or {@code null} when no ledger is bound (an
 * unsynced node) — the dispatcher then emits the era-correct empty form. The byte shapes are pinned
 * by {@code StakingQueryCodecTest}.
 *
 * <p><b>Threading (A-MED-24).</b> These are plain reads of the live, in-place-mutated {@link
 * LedgerState}, which documents that "confinement and locking are the caller's responsibility". They
 * inherit that contract: every method here must be called <em>inside</em> a {@link
 * LedgerReadGate#read}, so the whole projection observes one fold position. Calling them on a raw
 * {@link LedgerState} while a follow thread folds can report a registered credential as
 * unregistered, or walk a map being rehashed.
 */
final class LedgerStakeQueries {

  private static final HexFormat HEX = HexFormat.of();

  private LedgerStakeQueries() {}

  /**
   * {@code GetStakePools} (16) — the registered pool key hashes as {@code set<bytes28>}. {@code
   * registeredPoolIds()} yields hex strings; the wire wants the raw 28-byte hashes (sorted by
   * {@link StakingQueryCodec}). {@code null} when no ledger is bound → the dispatcher emits the
   * empty set.
   */
  static byte[] stakePools(LedgerState ls) {
    if (ls == null) {
      return null; // unsynced → empty set
    }
    Set<byte[]> poolKeyHashes = new LinkedHashSet<>();
    for (String poolIdHex : ls.registeredPoolIds()) {
      poolKeyHashes.add(HEX.parseHex(poolIdHex));
    }
    return StakingQueryCodec.encodePoolKeyHashSet(poolKeyHashes);
  }

  /**
   * {@code GetFilteredDelegationsAndRewardAccounts} (10) — {@code [delegations, rewardAccounts]}
   * for the queried stake credentials. Mirrors cardano-ledger {@code
   * filterStakePoolDelegsAndRewards}: a cred is in the delegations map iff it delegates to a pool,
   * and in the rewards map iff it is a registered staking credential (its real reward balance). An
   * unregistered queried cred is in neither. {@code null} when no ledger is bound.
   */
  static byte[] delegationsAndRewards(LedgerState ls, byte[] stakeCredSetCbor) {
    if (ls == null) {
      return null; // unsynced → [{}, {}]
    }
    Set<Credential> queried = StakingQueryCodec.decodeCredentialSet(stakeCredSetCbor);
    Map<Credential, byte[]> delegations = new LinkedHashMap<>();
    Map<Credential, Long> rewards = new LinkedHashMap<>();
    for (Credential c : queried) {
      ls.delegatedPool(c).ifPresent(poolHex -> delegations.put(c, HEX.parseHex(poolHex)));
      if (ls.isRegistered(c)) {
        rewards.put(c, ls.rewardBalanceOf(c));
      }
    }
    return StakingQueryCodec.encodeDelegationsAndRewards(delegations, rewards);
  }

  /**
   * {@code GetStakePoolParams} (17) — {@code map<poolId, StakePoolParams>} for the queried,
   * registered pools (the current registration params: owners/pledge/cost/margin/relays/metadata +
   * the VRF key). {@code networkId} (0 testnet / 1 mainnet) fixes the reward-account address
   * header. {@code null} when no ledger is bound.
   */
  static byte[] poolParams(LedgerState ls, byte[] poolIdSetCbor, int networkId) {
    if (ls == null) {
      return null; // unsynced → {}
    }
    Set<String> queried = StakingQueryCodec.decodePoolIdSet(poolIdSetCbor);
    return StakingQueryCodec.encodePoolParamsMap(collectPoolParams(ls, queried, networkId));
  }

  /**
   * Build the {@link StakingQueryCodec.StakePoolParam} list for the given pool ids that are
   * registered (have both reward-relevant params and a VRF key). A queried id that is not
   * registered is skipped — cardano-ledger domain-restricts the reply to the known pools. Shared by
   * {@link #poolParams} (tag 17) and {@link SnapshotNodeQueryState#poolStateCbor} (GetPoolState).
   */
  static List<StakingQueryCodec.StakePoolParam> collectPoolParams(
      LedgerState ls, Set<String> ids, int networkId) {
    List<StakingQueryCodec.StakePoolParam> out = new ArrayList<>();
    for (String hex : ids) {
      // GetStakePoolParams/GetPoolState serve the CURRENT registration (psStakePoolParams), not the
      // frozen go-snapshot reward-state params — current owners/pledge/cost/margin/relays/metadata.
      var paramsOpt = ls.currentPoolParametersOf(hex);
      var vrfOpt = ls.poolVrfKeyHash(hex);
      if (paramsOpt.isPresent() && vrfOpt.isPresent()) {
        out.add(
            new StakingQueryCodec.StakePoolParam(
                HEX.parseHex(hex), vrfOpt.get(), paramsOpt.get(), networkId));
      }
    }
    return out;
  }

  /**
   * {@code GetPoolState} (19) field 1 — {@code map<poolId, StakePoolParams>} of each queried pool's
   * <b>pending re-registration</b> (upstream {@code psFutureStakePoolParams}, cardano-ledger {@code
   * a8202cd7f3} {@code CertState.hs:235-239}), staged until the next POOLREAP activates it ({@link
   * LedgerState#futureStakePools()}, WS40). A queried id with no pending row is skipped, exactly as
   * {@link #collectPoolParams} skips an unregistered one.
   */
  static List<StakingQueryCodec.StakePoolParam> collectFutureStakePoolParams(
      LedgerState ls, Set<String> ids, int networkId) {
    List<StakingQueryCodec.StakePoolParam> out = new ArrayList<>();
    Map<String, FutureStakePool> future = ls.futureStakePools();
    for (String hex : ids) {
      FutureStakePool f = future.get(hex);
      if (f != null) {
        out.add(
            new StakingQueryCodec.StakePoolParam(
                HEX.parseHex(hex), f.vrfKeyHash(), f.params(), networkId));
      }
    }
    return out;
  }

  /**
   * {@code GetStakeDistribution2} (37) — {@code poolsByTotalStakeFraction}. The relative stake is
   * {@code activeStake / circulation} ({@code circulation = maxLovelaceSupply − reserves}). {@code
   * null} when no ledger is bound, the pots are unseeded, or no pool has an active delegator: the
   * dispatcher then emits the empty {@code PoolDistr} ({@code [{}, 1]}, a {@code NonZero} total).
   * {@code dijkstra} selects the 9df9f98c BLS-key shape (present key → 4 fields, absent → 3).
   */
  static byte[] stakeDistribution(LedgerState ls, long maxLovelaceSupply, boolean dijkstra) {
    if (ls == null) {
      return null;
    }
    var circulationOpt = ls.circulation(maxLovelaceSupply);
    if (circulationOpt.isEmpty()) {
      return null;
    }
    List<LedgerState.TotalStakePool> distr = ls.totalStakeFractionDistribution();
    if (distr.isEmpty()) {
      return null;
    }
    List<StakingQueryCodec.IndividualPoolStake> pools = new ArrayList<>(distr.size());
    for (LedgerState.TotalStakePool p : distr) {
      pools.add(
          new StakingQueryCodec.IndividualPoolStake(
              p.poolId(), p.activeStake(), p.vrfKeyHash(), p.rawBlsKey()));
    }
    return StakingQueryCodec.encodePoolDistr(pools, circulationOpt.get(), dijkstra);
  }

  /**
   * {@code GetPoolDistr2} (GetCBOR inner tag 36) — {@code querySetSnapshotStakePoolDistr} for {@code
   * query leadership-schedule --current} (cardano-ledger {@code a8202cd7f3} {@code
   * Api/State/Query.hs:825-833}). Same pools and circulation as {@link #stakeDistribution}, but
   * restricted to {@code filter} ({@code null} or empty ⇒ all pools, like upstream's {@code
   * Set.null poolIds ⇒ nesPd} rule): requested pools absent from the tracked distribution are omitted (upstream's
   * {@code Map.restrictKeys}), while the trailing total stays the <em>full</em> summed active
   * stake and per-pool ratios stay computed against the unfiltered circulation. {@code null} under
   * the same conditions as {@link #stakeDistribution}; the dispatcher then emits the empty {@code
   * PoolDistr} ({@code [{}, 1]}).
   */
  static byte[] poolDistr2(
      LedgerState ls, long maxLovelaceSupply, boolean dijkstra, Set<String> filter) {
    if (ls == null) {
      return null;
    }
    var circulationOpt = ls.circulation(maxLovelaceSupply);
    if (circulationOpt.isEmpty()) {
      return null;
    }
    List<LedgerState.TotalStakePool> distr = ls.totalStakeFractionDistribution();
    if (distr.isEmpty()) {
      return null;
    }
    long fullTotal = 0;
    for (LedgerState.TotalStakePool p : distr) {
      fullTotal += p.activeStake();
    }
    // Upstream's `maybe Set.empty id` rule: Nothing AND Just ∅ both mean "all pools".
    Set<String> wanted = (filter == null || filter.isEmpty()) ? null : filter;
    List<StakingQueryCodec.IndividualPoolStake> pools = new ArrayList<>(distr.size());
    for (LedgerState.TotalStakePool p : distr) {
      if (wanted != null && !wanted.contains(HEX.formatHex(p.poolId()))) {
        continue;
      }
      pools.add(
          new StakingQueryCodec.IndividualPoolStake(
              p.poolId(), p.activeStake(), p.vrfKeyHash(), p.rawBlsKey()));
    }
    return StakingQueryCodec.encodePoolDistr(pools, circulationOpt.get(), dijkstra, fullTotal);
  }

  /**
   * The deprecated {@code GetStakeDistribution} (tag 5) rows: the same pools and circulation as
   * {@link #stakeDistribution}, encoded with the consensus-copy {@code PoolDistr} codec (bare map,
   * 2-field values, no total — {@link StakingQueryCodec#encodeLegacyPoolDistr}). {@code null} under
   * the same conditions; the dispatcher then emits the empty legacy form (the bare empty map).
   */
  static byte[] stakeDistributionLegacy(LedgerState ls, long maxLovelaceSupply) {
    if (ls == null) {
      return null;
    }
    var circulationOpt = ls.circulation(maxLovelaceSupply);
    if (circulationOpt.isEmpty()) {
      return null;
    }
    List<LedgerState.TotalStakePool> distr = ls.totalStakeFractionDistribution();
    if (distr.isEmpty()) {
      return null;
    }
    List<StakingQueryCodec.IndividualPoolStake> pools = new ArrayList<>(distr.size());
    for (LedgerState.TotalStakePool p : distr) {
      pools.add(
          new StakingQueryCodec.IndividualPoolStake(
              p.poolId(), p.activeStake(), p.vrfKeyHash(), p.rawBlsKey()));
    }
    return StakingQueryCodec.encodeLegacyPoolDistr(pools, circulationOpt.get());
  }
}
