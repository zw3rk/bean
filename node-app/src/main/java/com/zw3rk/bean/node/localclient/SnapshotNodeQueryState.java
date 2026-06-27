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
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.StakeSnapshots;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Tip;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * A {@link NodeQueryState} backed by a loaded Conway snapshot (and the followed chain): {@code
 * query protocol-parameters} returns the snapshot's <b>real</b> protocol parameters (re-served
 * verbatim from {@link SnapshotLoader#rawProtocolParams}, so a {@code cardano-cli} reads the
 * network's true deposits / min-pool-cost / fees), {@code query tip} the real {@link
 * ChainReader#tip() chain tip}, and {@code query utxo} the snapshot's UTxO (via {@link
 * SnapshotUtxo}, scanning the {@code tables} file and re-encoding matches to Conway CBOR).
 *
 * <p>The UTxO is the snapshot's — at the snapshot's slot. Outputs created after the snapshot (a
 * faucet payment) appear only once the snapshot's UTxO is kept current by applying the blocks bean
 * follows (a validating LedgerDb) — the next increment. So {@code transaction build} works against
 * funds present at the snapshot; for newer funds, re-snapshot after funding or use {@code
 * build-raw}.
 */
public final class SnapshotNodeQueryState implements NodeQueryState {

  private static final HexFormat HEX = HexFormat.of();

  // The served protocol parameters. Volatile because the follow thread enacts updates (a protocol
  // version bump observed in a header, or a ratified ParameterChange) while N2C query threads read
  // them — the reference is replaced atomically, so a reader sees a complete old-or-new blob.
  private volatile byte[] rawPParams;
  private final ChainReader reader;
  private final SnapshotUtxoView utxo; // null when no UTxO table was supplied

  // The network id (0 testnet / 1 mainnet) that fixes the reward-account address header in the
  // GetStakePoolParams/GetPoolState replies. Defaults to testnet (Preview/Preprod); FullNodeMain
  // sets it from the followed network. Effectively final after construction-time setup.
  private int networkId;

  // A read handle onto the live staking ledger, supplying the source for the staking LSQ queries
  // (GetStakePools / Delegations+Rewards / StakeDelegDeposits). Late-bound and volatile because the
  // LedgerStateTracker is built after this query-state is constructed in FullNodeMain; null until
  // bound, or on a node that does not track the ledger (then the staking queries answer empty). The
  // supplier returns the tracker's synchronized current LedgerState — the same read path the
  // producer uses for leader-election σ — so a query thread reads a consistent snapshot of the
  // reference while the follow thread folds blocks.
  private volatile Supplier<LedgerState> ledgerStateSource;

  // A read handle onto the live vote-delegation state (the GovernanceTracker's VoteDelegationState),
  // supplying the staker → DRep map for GetFilteredVoteDelegatees (28). Late-bound + volatile for the
  // same reason as ledgerStateSource (built after this query-state in FullNodeMain); null until
  // bound, or on a node that does not track governance (then tag 28 answers the empty map). The
  // supplier returns the tracker's synchronized current state.
  private volatile Supplier<VoteDelegationState> voteDelegationSource;

  // The snapshot's verbatim GovActionState CBOR keyed by gasId, in proposalsActions order — the
  // byte-exact source for GetProposals (31). Set once at bootstrap (the snapshot proposals are
  // static). Empty/absent ⇒ tag 31 answers the empty Seq.
  private volatile Map<GovActionId, byte[]> snapshotProposalsRaw;

  // A supplier of the gov-action ids still live-tabled (the GovernanceTracker's GovState), so a
  // snapshot proposal the live fold has since enacted/expired is dropped from the reply. Null ⇒ no
  // filtering (serve every snapshot proposal).
  private volatile Supplier<Set<GovActionId>> liveTabledIdsSource;

  /** Without a UTxO — pparams + tip only (e.g. when only the {@code state} file is given). */
  public SnapshotNodeQueryState(byte[] snapshotState, ChainReader reader) {
    this(snapshotState, null, reader);
  }

  /**
   * @param snapshotState the snapshot {@code state} bytes (for protocol parameters)
   * @param utxo the node's live UTxO (snapshot + applied blocks) — either {@link SnapshotUtxo} or
   *     {@link SnapshotUtxoLsm}, the <em>same</em> instance the follow loop applies blocks into, so
   *     {@code query utxo} stays current; or {@code null} to serve none
   * @param reader the followed chain (for the tip)
   */
  public SnapshotNodeQueryState(byte[] snapshotState, SnapshotUtxoView utxo, ChainReader reader) {
    this(SnapshotLoader.rawProtocolParams(snapshotState), utxo, reader, true);
  }

  /**
   * The shared constructor. {@code rawProtocolParams} is the served PParams positional-array CBOR
   * (already extracted from the snapshot). The trailing {@code marker} disambiguates this from the
   * public {@code (snapshotState, utxo, reader)} overload at the byte-array level; package-private
   * so tests can build a query-state from a bare pparams array without a full snapshot.
   */
  SnapshotNodeQueryState(
      byte[] rawProtocolParams, SnapshotUtxoView utxo, ChainReader reader, boolean marker) {
    this.rawPParams = rawProtocolParams;
    this.reader = reader;
    this.utxo = utxo;
  }

  @Override
  public Optional<Tip> tip() {
    Tip tip = reader.tip();
    return tip.point().isOrigin() ? Optional.empty() : Optional.of(tip);
  }

  @Override
  public byte[] protocolParametersCbor() {
    return rawPParams;
  }

  /**
   * Replace the served protocol parameters with the result of an enactment (e.g. {@link
   * com.zw3rk.bean.ledger.conway.Enact#applyHardFork} for an observed protocol-version bump,
   * or {@code applyParameterChange} for a ratified change). The new bytes must be the full Conway
   * {@code PParams} positional-array CBOR, as served. Called from the follow thread; the volatile
   * field makes it visible to query threads.
   */
  public void enact(byte[] newProtocolParams) {
    this.rawPParams = newProtocolParams.clone();
  }

  @Override
  public byte[] utxoByTxInCbor(byte[] txInSetCbor) {
    return utxo != null ? utxo.byTxIn(txInSetCbor) : null;
  }

  @Override
  public byte[] utxoByAddressCbor(byte[] addressSetCbor) {
    return utxo != null ? utxo.byAddress(addressSetCbor) : null;
  }

  /**
   * Bind the read handle onto the live staking ledger (the {@link
   * com.zw3rk.bean.node.LedgerStateTracker}'s {@code ledgerState}), enabling the staking LSQ
   * queries. Called once from {@code FullNodeMain} after the tracker is built; idempotent for a
   * {@code null} source (leaves the queries answering empty).
   */
  public void bindLedgerState(Supplier<LedgerState> source) {
    this.ledgerStateSource = source;
  }

  /**
   * Bind the read handle onto the live vote-delegation state (the {@link
   * com.zw3rk.bean.node.GovernanceTracker}'s {@code delegationState}), enabling {@code
   * GetFilteredVoteDelegatees} (28). Called once from {@code FullNodeMain}; a {@code null} source
   * leaves the query answering the empty map.
   */
  public void bindVoteDelegation(Supplier<VoteDelegationState> source) {
    this.voteDelegationSource = source;
  }

  /**
   * Bind the byte-exact source for {@code GetProposals} (31): the snapshot's verbatim {@code
   * GovActionState} CBOR (keyed by gasId, in proposalsActions order — {@link
   * com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader#loadProposalGovActionStatesRaw}) and a
   * supplier of the gov-action ids still live-tabled (so a snapshot proposal the followed chain has
   * since enacted/expired is dropped). Called once from {@code FullNodeMain}; either argument {@code
   * null} leaves the query answering the empty Seq.
   */
  public void bindProposals(
      Map<GovActionId, byte[]> snapshotProposalsRaw, Supplier<Set<GovActionId>> liveTabledIds) {
    this.snapshotProposalsRaw = snapshotProposalsRaw;
    this.liveTabledIdsSource = liveTabledIds;
  }

  /**
   * Set the network id (0 testnet / 1 mainnet) used to build the reward-account address header in
   * the pool-params replies. Called once from {@code FullNodeMain} alongside {@link
   * #bindLedgerState}; the default (0) suits Preview/Preprod.
   */
  public void setNetworkId(int networkId) {
    this.networkId = networkId;
  }

  /** The current live ledger state, or {@code null} when no source is bound (unsynced). */
  private LedgerState ledger() {
    Supplier<LedgerState> src = ledgerStateSource;
    return src == null ? null : src.get();
  }

  @Override
  public byte[] stakePoolsCbor() {
    LedgerState ls = ledger();
    if (ls == null) {
      return null; // unsynced → empty set
    }
    // registeredPoolIds() returns the pool ids as hex strings; the wire wants the raw 28-byte key
    // hashes (sorted by StakingQueryCodec). A defensive copy of each is taken by the parse below.
    Set<byte[]> poolKeyHashes = new LinkedHashSet<>();
    for (String poolIdHex : ls.registeredPoolIds()) {
      poolKeyHashes.add(HEX.parseHex(poolIdHex));
    }
    return StakingQueryCodec.encodePoolKeyHashSet(poolKeyHashes);
  }

  @Override
  public byte[] delegationsAndRewardsCbor(byte[] stakeCredSetCbor) {
    LedgerState ls = ledger();
    if (ls == null) {
      return null; // unsynced → [{}, {}]
    }
    Set<Credential> queried = StakingQueryCodec.decodeCredentialSet(stakeCredSetCbor);
    // Match cardano-ledger filterStakePoolDelegsAndRewards: a cred is in the delegations map iff it
    // delegates to a pool, and in the rewards map iff it is a registered staking credential. An
    // unregistered queried cred is in neither (so `transaction build` learns it is unregistered).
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

  @Override
  public byte[] stakeDelegDepositsCbor(byte[] stakeCredSetCbor) {
    LedgerState ls = ledger();
    if (ls == null) {
      return null; // unsynced → {}
    }
    Set<Credential> queried = StakingQueryCodec.decodeCredentialSet(stakeCredSetCbor);
    // The deposit a registered cred would have refunded on de-registration — what cardano-ledger's
    // lookupDepositDState returns. For a cred bean registered via a Conway reg cert, that is the
    // ACTUAL deposit it paid (retained at registration, byte-exact even after a governance change to
    // keyDeposit). For a cred registered BEFORE the snapshot point (whose cert bean never folded),
    // it is the deposit recorded in the snapshot's DState, seeded into the LedgerState bootstrap
    // deposits map — also byte-exact (residual 1 closed). Only a deprecated tag-0 stake_registration
    // (no deposit field) — absent from BOTH maps — falls back to the current keyDeposit pparam
    // (exact while unchanged since registration). An unregistered cred is omitted, matching
    // lookupDepositDState returning Nothing.
    long keyDeposit = keyDeposit();
    Map<Credential, Long> deposits = new LinkedHashMap<>();
    for (Credential c : queried) {
      if (ls.isRegistered(c)) {
        deposits.put(c, ls.stakeDepositOf(c).orElse(keyDeposit));
      }
    }
    return StakingQueryCodec.encodeDeposits(deposits);
  }

  // ---- I3: GetStakePoolParams (17) + GetPoolState (19, GetCBOR) --------------------------------

  @Override
  public byte[] poolParamsCbor(byte[] poolIdSetCbor) {
    LedgerState ls = ledger();
    if (ls == null) {
      return null; // unsynced → {}
    }
    Set<String> queried = StakingQueryCodec.decodePoolIdSet(poolIdSetCbor);
    return StakingQueryCodec.encodePoolParamsMap(collectPoolParams(ls, queried));
  }

  @Override
  public byte[] poolStateCbor(byte[] maybePoolIdSetCbor) {
    LedgerState ls = ledger();
    if (ls == null) {
      return null; // unsynced → wrapped empty struct
    }
    // Maybe(set<poolId>): null filter ⇒ all registered pools, else the queried subset.
    Set<String> filter = StakingQueryCodec.decodeMaybePoolIdSet(maybePoolIdSetCbor);
    Set<String> ids = filter == null ? ls.registeredPoolIds() : filter;
    List<StakingQueryCodec.StakePoolParam> registered = collectPoolParams(ls, ids);

    // retiring: poolId → the epoch the pending retirement takes effect (filtered to the queried
    // set).
    Map<byte[], Long> retiring = new LinkedHashMap<>();
    long poolDeposit = poolDeposit();
    Map<byte[], Long> deposits = new LinkedHashMap<>();
    Map<String, Long> pending = ls.pendingRetirements();
    for (StakingQueryCodec.StakePoolParam p : registered) {
      String hex = HEX.formatHex(p.poolId());
      Long epoch = pending.get(hex);
      if (epoch != null) {
        retiring.put(p.poolId(), epoch);
      }
      // deposits: the pool deposit per registered pool. bean does not retain the historical
      // per-pool deposit, so it answers the current poolDeposit pparam (exact while unchanged since
      // registration — the common case), mirroring the keyDeposit treatment for stake deposits.
      deposits.put(p.poolId(), poolDeposit);
    }
    byte[] inner = StakingQueryCodec.encodePoolState(registered, retiring, deposits);
    return StakingQueryCodec.wrapCbor(inner);
  }

  /**
   * Build the {@link StakingQueryCodec.StakePoolParam} list for the given pool ids that are
   * registered (have both reward-relevant params and a VRF key). A queried id that is not
   * registered is skipped — cardano-ledger domain-restricts the reply to the known pools.
   */
  private List<StakingQueryCodec.StakePoolParam> collectPoolParams(
      LedgerState ls, Set<String> ids) {
    List<StakingQueryCodec.StakePoolParam> out = new java.util.ArrayList<>();
    for (String hex : ids) {
      var paramsOpt = ls.poolParametersOf(hex);
      var vrfOpt = ls.poolVrfKeyHash(hex);
      if (paramsOpt.isPresent() && vrfOpt.isPresent()) {
        out.add(
            new StakingQueryCodec.StakePoolParam(
                HEX.parseHex(hex), vrfOpt.get(), paramsOpt.get(), networkId));
      }
    }
    return out;
  }

  // ---- I4: GetStakeSnapshots (20, GetCBOR) + GetStakeDistribution2 (37) ------------------------

  @Override
  public byte[] stakeSnapshotsCbor(byte[] maybePoolIdSetCbor) {
    LedgerState ls = ledger();
    if (ls == null) {
      return null; // unsynced → wrapped empty struct
    }
    var snapsOpt = ls.stakeSnapshots();
    if (snapsOpt.isEmpty()) {
      return null; // snapshots not seeded → empty maps + 0 totals
    }
    StakeSnapshots snaps = snapsOpt.get();
    Map<String, Long> mark = snaps.mark().stakeByPool();
    Map<String, Long> set = snaps.set().stakeByPool();
    Map<String, Long> go = snaps.go().stakeByPool();
    Set<String> filter = StakingQueryCodec.decodeMaybePoolIdSet(maybePoolIdSetCbor);

    // Union of all pools that appear in any of the three snapshots (intersected with the filter).
    Set<String> pools = new LinkedHashSet<>();
    pools.addAll(mark.keySet());
    pools.addAll(set.keySet());
    pools.addAll(go.keySet());
    if (filter != null) {
      pools.retainAll(filter);
    }
    Map<byte[], long[]> perPool = new LinkedHashMap<>();
    for (String hex : pools) {
      perPool.put(
          HEX.parseHex(hex),
          new long[] {
            mark.getOrDefault(hex, 0L), set.getOrDefault(hex, 0L), go.getOrDefault(hex, 0L)
          });
    }
    long markTotal = sum(mark.values());
    long setTotal = sum(set.values());
    long goTotal = sum(go.values());
    byte[] inner = StakingQueryCodec.encodeStakeSnapshots(perPool, markTotal, setTotal, goTotal);
    return StakingQueryCodec.wrapCbor(inner);
  }

  @Override
  public byte[] stakeDistributionCbor() {
    LedgerState ls = ledger();
    if (ls == null) {
      return null; // unsynced → [{}, 0]
    }
    var distrOpt = ls.poolDistributionForEpoch(ls.currentEpoch());
    if (distrOpt.isEmpty()) {
      return null; // no distribution for the current epoch → empty
    }
    PoolDistribution distr = distrOpt.get();
    List<StakingQueryCodec.IndividualPoolStake> pools = new java.util.ArrayList<>();
    for (PoolDistribution.PoolStake p : distr.pools()) {
      pools.add(
          new StakingQueryCodec.IndividualPoolStake(
              p.poolId(),
              p.stakeNumerator(),
              p.stakeDenominator(),
              p.totalStake(),
              p.vrfKeyHash()));
    }
    return StakingQueryCodec.encodePoolDistr(pools, distr.totalActiveStake());
  }

  // ---- I5: GetFilteredVoteDelegatees (28) -----------------------------------------------------

  @Override
  public byte[] voteDelegateesCbor(byte[] stakeCredSetCbor) {
    Supplier<VoteDelegationState> src = voteDelegationSource;
    if (src == null) {
      return null; // no governance tracking bound → empty map
    }
    VoteDelegationState vds = src.get();
    Set<Credential> queried = StakingQueryCodec.decodeCredentialSet(stakeCredSetCbor);
    // cardano-ledger's GetFilteredVoteDelegatees domain-restricts the reply to the queried creds that
    // HAVE a vote delegation; a cred with none is simply absent (matching Map.restrictKeys ∩ dom).
    Map<Credential, DRep> delegatees = new LinkedHashMap<>();
    for (Credential c : queried) {
      vds.delegationOf(c).ifPresent(drep -> delegatees.put(c, drep));
    }
    return StakingQueryCodec.encodeVoteDelegatees(delegatees);
  }

  // ---- I5: GetProposals (31) ------------------------------------------------------------------

  @Override
  public byte[] proposalsCbor(byte[] govActionIdSetCbor) {
    Map<GovActionId, byte[]> snap = snapshotProposalsRaw;
    if (snap == null || snap.isEmpty()) {
      return null; // no snapshot proposals → empty Seq (dispatcher emits [])
    }
    // Serve the snapshot's verbatim GovActionStates, dropping any the live fold has since
    // enacted/expired (so a stale proposal is not reported). Proposals tabled by a followed block
    // AFTER the snapshot are NOT included — bean's live GovState fold does not retain
    // gasProposedIn/gasExpiresAfter, so it cannot reconstruct a byte-exact GovActionState for them
    // (see NodeQueryState#proposalsCbor; flagged for the live cross-check). The query argument (a
    // gov-action-id filter; cardano-cli sends the empty set = "all") is ignored — cardano-ledger's
    // GetProposals returns proposalsActions (all tabled), and the cli filters client-side.
    Supplier<Set<GovActionId>> liveSrc = liveTabledIdsSource;
    Set<GovActionId> live = liveSrc == null ? null : liveSrc.get();
    List<byte[]> ordered = new java.util.ArrayList<>(snap.size());
    for (Map.Entry<GovActionId, byte[]> e : snap.entrySet()) {
      if (live == null || live.contains(e.getKey())) {
        ordered.add(e.getValue());
      }
    }
    return StakingQueryCodec.encodeProposals(ordered);
  }

  private static long sum(java.util.Collection<Long> values) {
    long total = 0;
    for (long v : values) {
      total += v;
    }
    return total;
  }

  /** The keyDeposit pparam from the currently-served protocol parameters. */
  private long keyDeposit() {
    ProtocolParams pp = SnapshotLoader.protocolParamsFromArray(rawPParams);
    return pp.keyDeposit();
  }

  /** The poolDeposit pparam from the currently-served protocol parameters. */
  private long poolDeposit() {
    ProtocolParams pp = SnapshotLoader.protocolParamsFromArray(rawPParams);
    return pp.poolDeposit();
  }
}
