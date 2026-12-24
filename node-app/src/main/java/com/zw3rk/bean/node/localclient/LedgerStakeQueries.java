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
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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
      String hex = HEX.formatHex(p.poolId());
      pools.add(
          new StakingQueryCodec.IndividualPoolStake(
              p.poolId(),
              p.activeStake(),
              p.vrfKeyHash(),
              p.rawBlsKey(),
              blsStateOf(ls, hex)));
    }
    return StakingQueryCodec.encodePoolDistr(
        pools, circulationOpt.get(), dijkstra, sumStake(pools), blsKeyStateForm(ls));
  }

  /**
   * {@code GetPoolDistr2} (GetCBOR inner tag 36) — {@code querySetSnapshotStakePoolDistr} for {@code
   * query leadership-schedule --current} (cardano-ledger {@code a8202cd7f3} {@code
   * Api/State/Query.hs:825-833}): the {@code nesPd} the VRF leader check consumes, i.e. bean's
   * {@link LedgerState#poolDistributionForEpoch} for the current epoch (the {@code set} snapshot's
   * pool distribution — upstream's {@code ssStakeMarkPoolDistr}, frozen one boundary back and
   * rotated into {@code set} at the boundary, {@code Shelley/Rules/NewEpoch.hs:170-194}; the epoch
   * and the snapshot advance together in one {@code StakeSnapshots#rotate}, so reading both inside
   * one {@code LedgerReadGate#read} hold is the boundary-moment {@code nesPd} too).
   *
   * <p>Each row's ratio is {@code poolStake / totalActiveStake} of the <em>set</em> snapshot (the
   * σ {@code checkLeaderNatValue} consumes — NOT live stake over circulation, which is tag 37's
   * {@link #stakeDistribution} source), {@code individualTotalPoolStake} is the pool's snapshot
   * stake, and the trailing total is the snapshot's {@code totalActiveStake}. Restricted to {@code
   * filter} ({@code null} or empty ⇒ all pools, like upstream's {@code Set.null poolIds ⇒ nesPd}
   * rule): requested pools absent from the distribution are omitted (upstream's {@code
   * Map.restrictKeys}), while the trailing total stays the <em>full</em> snapshot total. {@code
   * null} when no ledger is bound or the snapshots are not seeded; the dispatcher then emits the
   * empty {@code PoolDistr} ({@code [{}, 1]}).
   *
   * @param dijkstra selects the row encoding version: {@code false} (Conway, version 9) drops the
   *     BLS field; {@code true} (Dijkstra, version 12) always writes it — the snapshot-frozen key
   *     wrapped, or {@code 80} ({@code SNothing}) for a keyless pool
   */
  static byte[] poolDistr2(LedgerState ls, boolean dijkstra, Set<String> filter) {
    PoolDistrRows rows = poolDistrRows(ls, filter, dijkstra);
    if (rows == null) {
      return null;
    }
    return StakingQueryCodec.encodePoolDistr(
        rows.pools(), rows.total(), dijkstra, rows.total(), blsKeyStateForm(ls));
  }

  /**
   * {@code GetPoolDistr} (GetCBOR inner tag 21) — {@code queryPoolDistribution} for {@code query
   * leadership-schedule --current} on cardano-cli 10.x (cardano-api {@code 10.17} {@code
   * Query/Internal/Type/QueryInMode.hs:614}: {@code QueryPoolDistribution poolIds -> GetCBOR
   * (Consensus.GetPoolDistr ...)}; decoded client-side as {@code Consensus.PoolDistr}). Upstream
   * answers it by delegating to {@code GetPoolDistr2} and converting ({@code ouroboros-consensus
   * Shelley/Ledger/Query.hs:450-451}: {@code GetPoolDistr mPoolIds -> fromLedgerPoolDistr $
   * GetPoolDistr2 mPoolIds}), so the source is the same set-snapshot distribution as {@link
   * #poolDistr2} and the filter rule is the same ({@code null}/empty ⇒ all pools; absent pools
   * omitted). The result is the consensus-copy {@code PoolDistr} (a BARE map {@code poolId →
   * [individualPoolStake, individualPoolStakeVrf]}, no trailing total — {@link
   * StakingQueryCodec#encodeLegacyPoolDistr}), i.e. {@code fromLedgerPoolDistr} drops the ledger
   * total and the per-row coin, keeping each row's ratio (against the snapshot's {@code
   * totalActiveStake}) and VRF key hash. The BLS key plays no role (the copy predates it). {@code
   * null} under the same conditions as {@link #poolDistr2}; the dispatcher wraps the empty bare
   * map in the same tag-24 framing.
   */
  static byte[] poolDistr1(LedgerState ls, Set<String> filter) {
    PoolDistrRows rows = poolDistrRows(ls, filter, false);
    if (rows == null) {
      return null;
    }
    return StakingQueryCodec.encodeLegacyPoolDistr(rows.pools(), rows.total());
  }

  /**
   * The shared set-snapshot distribution rows for {@link #poolDistr2} (tag 36) and {@link
   * #poolDistr1} (tag 21): bean's {@link LedgerState#poolDistributionForEpoch} for the current
   * epoch, restricted to {@code filter} ({@code null} or empty ⇒ all pools). {@code null} when no
   * ledger is bound or the snapshots are not seeded.
   */
  private record PoolDistrRows(List<StakingQueryCodec.IndividualPoolStake> pools, long total) {}

  private static PoolDistrRows poolDistrRows(LedgerState ls, Set<String> filter, boolean dijkstra) {
    if (ls == null) {
      return null;
    }
    long current = ls.currentEpoch();
    if (current < 0) {
      return null; // snapshots not seeded yet
    }
    var distrOpt = ls.poolDistributionForEpoch(current);
    if (distrOpt.isEmpty()) {
      return null;
    }
    PoolDistribution distr = distrOpt.get();
    long total = distr.totalActiveStake();
    // Upstream's `maybe Set.empty id` rule: Nothing AND Just ∅ both mean "all pools".
    Set<String> wanted = (filter == null || filter.isEmpty()) ? null : filter;
    List<StakingQueryCodec.IndividualPoolStake> pools = new ArrayList<>(distr.pools().size());
    for (PoolDistribution.PoolStake p : distr.pools()) {
      String hex = HEX.formatHex(p.poolId());
      if (wanted != null && !wanted.contains(hex)) {
        continue;
      }
      // The BLS key upstream reads is the snapshot-frozen one (`spssBlsKey`); bean's frozen pool
      // params (`setSnapshotPoolParametersOf`) hold exactly that. Only a legacy snapshot without
      // frozen params falls back to the current registration (documented best-effort: keys change
      // only on re-registration). Conway drops the field entirely.
      var bls = dijkstra ? snapshotBlsKey(ls, hex) : java.util.Optional.<byte[]>empty();
      pools.add(
          new StakingQueryCodec.IndividualPoolStake(
              p.poolId(),
              p.stakeNumerator(),
              p.vrfKeyHash(),
              bls,
              dijkstra ? snapshotBlsStateOf(ls, hex) : java.util.Optional.empty()));
    }
    return new PoolDistrRows(pools, total);
  }

  /**
   * The snapshot-frozen BLS/Leios key of pool {@code poolHex} for a tag-36 Dijkstra row: the
   * frozen registration when the snapshot carries it, else the current registration (legacy
   * snapshots predate frozen params), else empty ({@code SNothing} → {@code 80}).
   */
  private static java.util.Optional<byte[]> snapshotBlsKey(LedgerState ls, String poolHex) {
    var frozen = ls.setSnapshotPoolParametersOf(poolHex);
    if (frozen.frozen()) {
      return frozen.params().flatMap(com.zw3rk.bean.ledger.conway.PoolParameters::rawLeiosKey);
    }
    return ls.currentPoolParametersOf(poolHex)
        .flatMap(com.zw3rk.bean.ledger.conway.PoolParameters::rawLeiosKey);
  }

  private static long sumStake(List<StakingQueryCodec.IndividualPoolStake> pools) {
    long total = 0;
    for (StakingQueryCodec.IndividualPoolStake p : pools) {
      total += p.activeStake();
    }
    return total;
  }

  /**
   * Whether this ledger speaks the released 12.0.0 {@code BlsKeyState} form (its own prototype,
   * not the process's). {@code atLeast(V12_0)} only — NOT {@link
   * com.zw3rk.bean.ledger.conway.LeiosPrototype#selectsLeiosCommitteeFromPoolDistr()}, whose
   * NONE-is-released reading governs the committee CANDIDATE set: an unarmed ledger still
   * serves the pre-#6381 bare key, and only an armed V12_0 fold (a booted flagless follower
   * arms V12_0, so its ledger reads V12_0 here) takes the strict form.
   */
  static boolean blsKeyStateForm(LedgerState ls) {
    return ls.leiosPrototype().atLeast(com.zw3rk.bean.ledger.conway.LeiosPrototype.V12_0);
  }

  /**
   * The #6381 {@code BlsKeyState} of a pool under {@code V12_0}: its registered 192-byte key with
   * the epoch that registration was adopted in (the live W42 stamp, else the latest registration
   * stamp at or before the coming committee epoch — {@link W42LedgerQueries}' tag-40 rule, reused).
   * This is the LIVE ({@code GetStakeDistribution2}, tag 37) form, so the live stamp is correct
   * here; the frozen set-snapshot form is {@link #snapshotBlsStateOf}. Empty below {@code V12_0}
   * (by this ledger's own prototype), for a keyless pool, or when no registration epoch is
   * retained — the {@code V12_0} encoder then refuses rather than emitting the bare key (see
   * {@link StakingQueryCodec}).
   */
  private static java.util.Optional<StakingQueryCodec.BlsKeyState> blsStateOf(
      LedgerState ls, String poolHex) {
    return blsStateOf(
        ls,
        poolHex,
        ls.currentPoolParametersOf(poolHex),
        ls.w42BlsStamp(poolHex)
            .map(s -> s.registeredIn())
            .orElseGet(
                () ->
                    ls.leiosKeyStampFor(poolHex, Math.max(0L, ls.currentEpoch() + 1))
                        .orElse(-1L)));
  }

  /**
   * The frozen set-snapshot {@code BlsKeyState} for {@code GetPoolDistr2} (tag 36): the frozen
   * key paired with the registration epoch the set snapshot froze — the latest stamp at or before
   * {@code currentEpoch - 1} ({@code leiosKeyStampFor(poolHex, currentEpoch)}), matching {@code
   * LeiosLedgerCertVerifier.frozenKeyLookup} and {@code DebugEpochStateSplice.floorStampFor}. The
   * live stamp must NOT be used here: a pool that rotated its key after the snapshot froze would
   * otherwise report the frozen key with the new registration's epoch.
   */
  private static java.util.Optional<StakingQueryCodec.BlsKeyState> snapshotBlsStateOf(
      LedgerState ls, String poolHex) {
    var frozen = ls.setSnapshotPoolParametersOf(poolHex);
    long epoch = ls.leiosKeyStampFor(poolHex, ls.currentEpoch()).orElse(-1L);
    return blsStateOf(
        ls, poolHex, frozen.frozen() ? frozen.params() : ls.currentPoolParametersOf(poolHex), epoch);
  }

  private static java.util.Optional<StakingQueryCodec.BlsKeyState> blsStateOf(
      LedgerState ls,
      String poolHex,
      java.util.Optional<PoolParameters> params,
      long registeredIn) {
    if (!blsKeyStateForm(ls) || params.isEmpty() || registeredIn < 0) {
      return java.util.Optional.empty();
    }
    Optional<PoolParameters.BlsKey> key = params.get().blsKey();
    if (key.isEmpty() || key.get().publicKey().length != 192) {
      return java.util.Optional.empty();
    }
    return java.util.Optional.of(
        new StakingQueryCodec.BlsKeyState(key.get().publicKey(), registeredIn));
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
