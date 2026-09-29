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

import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoView;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.LedgerState;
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
  // sets it from the followed network. Effectively final after construction-time setup. Volatile
  // because that setup runs on the boot thread while N2C query threads read it: a non-volatile
  // write could stay invisible to a query that has already seen the (volatile) ledger binding, and
  // `query pool-params` would then emit a testnet-flagged reward address (header 0xE0 instead of
  // 0xE1) on mainnet. The remaining boot window — a query landing between the bind and this set —
  // is closed by setting the network id BEFORE binding the ledger.
  private volatile int networkId;

  // The network's maxLovelaceSupply protocol constant, the basis of the circulation
  // (maxLovelaceSupply − reserves) that denominates every GetStakeDistribution2 ratio. 45e15 for
  // Preview/Preprod/Mainnet (settable via setMaxLovelaceSupply from the Shelley genesis for
  // completeness). Effectively final after construction-time setup.
  private long maxLovelaceSupply = 45_000_000_000_000_000L;

  // A SERIALIZED read handle onto the live staking ledger, supplying the source for the staking LSQ
  // queries (tags 10/16/17/19/20/22/37). Late-bound and volatile because the LedgerStateTracker is
  // built after this query-state is constructed in FullNodeMain; null until bound, or on a node that
  // does not track the ledger (then the staking queries answer empty). Every query runs its WHOLE
  // projection inside one LedgerReadGate#read, i.e. one hold of the fold's monitor — the live
  // LedgerState/StakeSnapshots are mutated in place and document that locking is the caller's
  // responsibility, so reading them from a per-connection virtual thread without that hold returned
  // torn mark/set/go triples and could throw ConcurrentModificationException (A-MED-24).
  private volatile LedgerReadGate ledgerGate;

  // A read handle onto the live vote-delegation state (the GovernanceTracker's
  // VoteDelegationState),
  // supplying the staker → DRep map for GetFilteredVoteDelegatees (28). Late-bound + volatile for
  // the
  // same reason as ledgerGate (built after this query-state in FullNodeMain); null until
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

  // A supplier of the live GovState — the source of proposals tabled by a FOLLOWED block after the
  // snapshot, which carry byte-exact GovActionState meta (gasProposedIn/gasExpiresAfter + the
  // verbatim procedure). GetProposals appends these after the snapshot proposals, byte-exact —
  // closing residual 2. Null (or no meta-carrying proposals) ⇒ only the snapshot proposals are
  // served (the prior subset behaviour).
  private volatile Supplier<com.zw3rk.bean.ledger.conway.GovState> liveGovStateSource;

  // A read handle onto the real, live per-issuer op-cert counters (the multi-peer follow's
  // SettledNonceCheckpointer, seeded from the snapshot's own PraosState.ocertCounters and advanced
  // by every settled header since) — the source for GetCBOR(DebugChainDepState)'s ocertCounters
  // field (`query kes-period-info` / `query leadership-schedule`). Late-bound + volatile for the
  // same reason as ledgerGate (built after this query-state in FullNodeMain); null until
  // bound (then the query answers the empty map, as an unsynced node does).
  private volatile Supplier<Map<String, Long>> ocertCountersSource;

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
    // snapshotState is null in the from-genesis path (no ledger state): serve utxo + tip, but no
    // protocol parameters (query protocol-parameters returns null — build txs with build-raw).
    this(
        snapshotState != null ? SnapshotLoader.rawProtocolParams(snapshotState) : null,
        utxo,
        reader,
        true);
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
   * com.zw3rk.bean.consensus.runtime.LedgerStateTracker}'s {@code ledgerState}), enabling the staking LSQ
   * queries. Called once from {@code FullNodeMain} after the tracker is built; idempotent for a
   * {@code null} source (leaves the queries answering empty).
   *
   * <p><b>Confined form.</b> A bare {@link Supplier} carries no lock, so reads through it are
   * <em>not</em> serialized against the follow thread's fold (A-MED-24). This overload is for
   * single-threaded fixtures, tests and replay tools that own the {@link LedgerState}; a node that
   * folds concurrently must bind {@link #bindLedgerState(LedgerReadGate)} with {@link
   * LedgerReadGate#over}.
   */
  public void bindLedgerState(Supplier<LedgerState> source) {
    this.ledgerGate = source == null ? null : LedgerReadGate.confined(source);
  }

  /**
   * Bind the <b>serialized</b> read handle onto the live staking ledger — the production form. The
   * gate runs each query's whole projection under the monitor the fold holds, so a reply is derived
   * from exactly one fold position (A-MED-24). Called once from {@code FullNodeMain} after the
   * tracker is built, <em>after</em> {@link #setNetworkId} so no query can observe the default
   * network id; a {@code null} gate leaves the queries answering empty.
   */
  public void bindLedgerState(LedgerReadGate gate) {
    this.ledgerGate = gate;
  }

  /**
   * Bind the read handle onto the live vote-delegation state (the {@link
   * com.zw3rk.bean.consensus.runtime.GovernanceTracker}'s {@code delegationState}), enabling {@code
   * GetFilteredVoteDelegatees} (28). Called once from {@code FullNodeMain}; a {@code null} source
   * leaves the query answering the empty map.
   */
  public void bindVoteDelegation(Supplier<VoteDelegationState> source) {
    this.voteDelegationSource = source;
  }

  /**
   * Bind the byte-exact source for {@code GetProposals} (31): the snapshot's verbatim {@code
   * GovActionState} CBOR (keyed by gasId, in proposalsActions order — {@link
   * com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader#loadProposalGovActionStatesRaw}) and
   * a supplier of the gov-action ids still live-tabled (so a snapshot proposal the followed chain
   * has since enacted/expired is dropped). Called once from {@code FullNodeMain}; either argument
   * {@code null} leaves the query answering the empty Seq.
   */
  public void bindProposals(
      Map<GovActionId, byte[]> snapshotProposalsRaw, Supplier<Set<GovActionId>> liveTabledIds) {
    bindProposals(snapshotProposalsRaw, liveTabledIds, null);
  }

  /**
   * As {@link #bindProposals(Map, Supplier)}, also binding the live {@link
   * com.zw3rk.bean.ledger.conway.GovState} so {@code GetProposals} (31) additionally serves
   * proposals tabled by a <b>followed block after the snapshot</b> — re-serialised byte-exactly
   * from the meta the live fold now records ({@code gasProposedIn}/{@code gasExpiresAfter} + the
   * verbatim procedure), appended after the snapshot proposals in {@code proposalsActions} order.
   * This closes residual 2: with the live GovState bound, the reply is the <em>complete</em>,
   * byte-exact set, not a snapshot-only subset. A {@code null} source keeps the prior snapshot-only
   * behaviour.
   */
  public void bindProposals(
      Map<GovActionId, byte[]> snapshotProposalsRaw,
      Supplier<Set<GovActionId>> liveTabledIds,
      Supplier<com.zw3rk.bean.ledger.conway.GovState> liveGovState) {
    this.snapshotProposalsRaw = snapshotProposalsRaw;
    this.liveTabledIdsSource = liveTabledIds;
    this.liveGovStateSource = liveGovState;
  }

  /**
   * Bind the read handle onto the real, live per-issuer op-cert counters (the multi-peer follow's
   * {@code SettledNonceCheckpointer}), enabling {@code GetCBOR(DebugChainDepState)}'s {@code
   * ocertCounters} field. Called once from {@code FullNodeMain#followMultiPeer}; a {@code null}
   * source leaves the query answering the empty map (a fresh/unsynced node, or a follow mode not
   * yet wired to a counter source).
   */
  public void bindOcertCounters(Supplier<Map<String, Long>> source) {
    this.ocertCountersSource = source;
  }

  @Override
  public byte[] ocertCountersCbor() {
    Supplier<Map<String, Long>> src = ocertCountersSource;
    return src == null ? null : StakingQueryCodec.encodeOcertCounters(src.get());
  }

  /**
   * Set the network id (0 testnet / 1 mainnet) used to build the reward-account address header in
   * the pool-params replies. Called once from {@code FullNodeMain} alongside {@link
   * #bindLedgerState}; the default (0) suits Preview/Preprod.
   */
  public void setNetworkId(int networkId) {
    this.networkId = networkId;
  }

  /**
   * Override the {@code maxLovelaceSupply} protocol constant (default 45e15, the Cardano value)
   * that the {@code GetStakeDistribution2} circulation denominator is derived from. Called from
   * {@code FullNodeMain} with the followed network's Shelley-genesis value for completeness.
   */
  public void setMaxLovelaceSupply(long maxLovelaceSupply) {
    this.maxLovelaceSupply = maxLovelaceSupply;
  }

  @Override
  public byte[] stakePoolsCbor() {
    // Shared with the snapshot-less path via LedgerStakeQueries (P1-a) — byte-identical encoding.
    LedgerReadGate gate = ledgerGate;
    return gate == null ? null : gate.read(LedgerStakeQueries::stakePools);
  }

  @Override
  public byte[] delegationsAndRewardsCbor(byte[] stakeCredSetCbor) {
    LedgerReadGate gate = ledgerGate;
    return gate == null
        ? null
        : gate.read(ls -> LedgerStakeQueries.delegationsAndRewards(ls, stakeCredSetCbor));
  }

  @Override
  public byte[] stakeDelegDepositsCbor(byte[] stakeCredSetCbor) {
    LedgerReadGate gate = ledgerGate;
    if (gate == null) {
      return null; // unsynced → {}
    }
    // Decode the argument BEFORE taking the ledger monitor: it does not touch the ledger and would
    // otherwise lengthen the hold that blocks the fold.
    Set<Credential> queried = StakingQueryCodec.decodeCredentialSet(stakeCredSetCbor);
    return gate.read(ls -> deposits(ls, queried));
  }

  /**
   * The {@code GetStakeDelegDeposits} (22) reply body, read as one atomic projection of the ledger:
   * {@code isRegistered} and {@code stakeDepositOf} must agree on one fold position, or a
   * mid-resize read reports a registered credential as unregistered (A-MED-24).
   */
  private byte[] deposits(LedgerState ls, Set<Credential> queried) {
    if (ls == null) {
      return null; // unsynced → {}
    }
    long keyDeposit = keyDeposit(); // after the null check: rawPParams is null from genesis
    // The deposit a registered cred would have refunded on de-registration — what cardano-ledger's
    // lookupDepositDState returns. For a cred bean registered via a Conway reg cert, that is the
    // ACTUAL deposit it paid (retained at registration, byte-exact even after a governance change
    // to
    // keyDeposit). For a cred registered BEFORE the snapshot point (whose cert bean never folded),
    // it is the deposit recorded in the snapshot's DState, seeded into the LedgerState bootstrap
    // deposits map — also byte-exact (residual 1 closed). Only a deprecated tag-0
    // stake_registration
    // (no deposit field) — absent from BOTH maps — falls back to the current keyDeposit pparam
    // (exact while unchanged since registration). An unregistered cred is omitted, matching
    // lookupDepositDState returning Nothing.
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
    // Shared with the snapshot-less path via LedgerStakeQueries (P1-a) — byte-identical encoding.
    LedgerReadGate gate = ledgerGate;
    if (gate == null) {
      return null; // unsynced → {}
    }
    int net = networkId;
    return gate.read(ls -> LedgerStakeQueries.poolParams(ls, poolIdSetCbor, net));
  }

  @Override
  public byte[] poolStateCbor(byte[] maybePoolIdSetCbor) {
    LedgerReadGate gate = ledgerGate;
    if (gate == null) {
      return null; // unsynced → wrapped empty struct
    }
    int net = networkId;
    byte[] inner = gate.read(ls -> poolState(ls, maybePoolIdSetCbor, net));
    return inner == null ? null : StakingQueryCodec.wrapCbor(inner);
  }

  /**
   * The {@code GetPoolState} (19) reply body, read as one atomic projection: the registered-pool
   * population, each pool's current registration params and the pending-retirement map must all come
   * from one fold position, or a reply pairs a pool with another block's retirement (A-MED-24).
   */
  private byte[] poolState(LedgerState ls, byte[] maybePoolIdSetCbor, int networkId) {
    if (ls == null) {
      return null; // unsynced → wrapped empty struct
    }
    long poolDeposit = poolDeposit(); // after the null check: rawPParams is null from genesis
    // Maybe(set<poolId>): null filter ⇒ all registered pools, else the queried subset.
    Set<String> filter = StakingQueryCodec.decodeMaybePoolIdSet(maybePoolIdSetCbor);
    Set<String> ids = filter == null ? ls.registeredPoolIds() : filter;
    List<StakingQueryCodec.StakePoolParam> registered =
        LedgerStakeQueries.collectPoolParams(ls, ids, networkId);
    // WS47: each queried pool's staged re-registration, if any (upstream psFutureStakePoolParams —
    // WS40 already tracks it in LedgerState; only this query used to serve it empty).
    List<StakingQueryCodec.StakePoolParam> future =
        LedgerStakeQueries.collectFutureStakePoolParams(ls, ids, networkId);

    // retiring: poolId → the epoch the pending retirement takes effect (filtered to the queried
    // set).
    Map<byte[], Long> retiring = new LinkedHashMap<>();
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
    return StakingQueryCodec.encodePoolState(registered, future, retiring, deposits);
  }

  // ---- I4: GetStakeSnapshots (20, GetCBOR) + GetStakeDistribution2 (37) ------------------------

  @Override
  public byte[] stakeSnapshotsCbor(byte[] maybePoolIdSetCbor) {
    LedgerReadGate gate = ledgerGate;
    if (gate == null) {
      return null; // unsynced → wrapped empty struct
    }
    byte[] inner = gate.read(ls -> stakeSnapshots(ls, maybePoolIdSetCbor));
    return inner == null ? null : StakingQueryCodec.wrapCbor(inner);
  }

  /**
   * The {@code GetStakeSnapshots} (20) reply body. The mark / set / go triple MUST be read inside one
   * hold of the fold's monitor: {@code StakeSnapshots} is mutated in place (documented "not
   * thread-safe") and {@code rotate()} at an epoch boundary shifts mark→set→go, so three unlocked
   * reads could straddle the rotation and serve a torn triple as authoritative stake (A-MED-24).
   */
  private static byte[] stakeSnapshots(LedgerState ls, byte[] maybePoolIdSetCbor) {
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
    return StakingQueryCodec.encodeStakeSnapshots(perPool, markTotal, setTotal, goTotal);
  }

  /**
   * The aggregated {@code GetStakeDistribution2} inputs, extracted from the live ledger under the
   * fold's monitor: one entry per registered pool (thousands) plus the circulation denominator, so
   * the reply CBOR is encoded <em>after</em> the monitor is released.
   */
  private record StakeDistribution(
      List<StakingQueryCodec.IndividualPoolStake> pools, long circulation) {}

  @Override
  public byte[] stakeDistributionCbor() {
    LedgerReadGate gate = ledgerGate;
    if (gate == null) {
      return null; // unsynced → [{}, 0]
    }
    long supply = maxLovelaceSupply;
    StakeDistribution d = gate.read(ls -> stakeDistribution(ls, supply));
    return d == null ? null : StakingQueryCodec.encodePoolDistr(d.pools(), d.circulation());
  }

  /**
   * Aggregate the live total-stake-fraction distribution. Both reads happen in one hold of the
   * fold's monitor: the {@code circulation} denominator and the per-pool numerators must be from the
   * same fold position, and {@code totalStakeFractionDistribution()} walks the whole delegations map
   * (~1.3M entries on mainnet), which {@code applyTransaction} mutates in place — unlocked that walk
   * threw {@link java.util.ConcurrentModificationException} or silently mixed two ledger states
   * (A-MED-24). Holding the monitor for the single pass is the cheapest correct option; copying the
   * map first is the same O(n) walk under the same lock plus an n-sized allocation.
   */
  private static StakeDistribution stakeDistribution(LedgerState ls, long maxLovelaceSupply) {
    if (ls == null) {
      return null; // unsynced → [{}, 0]
    }
    // GetStakeDistribution2 is cardano-ledger's poolsByTotalStakeFraction (Shelley API/Wallet.hs):
    // computed from the LIVE ledger state (the incremental stake + reward balances aggregated per
    // registered pool), NOT a frozen set/mark snapshot — distinct from poolDistributionForEpoch,
    // which VRF leader election uses. Each pool's relative stake is activeStake / circulation,
    // where
    // circulation = maxLovelaceSupply − reserves.
    var circulationOpt = ls.circulation(maxLovelaceSupply);
    if (circulationOpt.isEmpty()) {
      return null; // reserves (pots) not seeded → cannot denominate → empty
    }
    long circulation = circulationOpt.get();
    List<LedgerState.TotalStakePool> distr = ls.totalStakeFractionDistribution();
    if (distr.isEmpty()) {
      return null; // no registered pools yet → empty distribution
    }
    List<StakingQueryCodec.IndividualPoolStake> pools = new java.util.ArrayList<>(distr.size());
    for (LedgerState.TotalStakePool p : distr) {
      pools.add(
          new StakingQueryCodec.IndividualPoolStake(p.poolId(), p.activeStake(), p.vrfKeyHash()));
    }
    return new StakeDistribution(pools, circulation);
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
    // GetFilteredVoteDelegatees (28), ouroboros-consensus getFilteredVoteDelegatees (Shelley
    // Ledger/Query.hs): an EMPTY query set returns the FULL vote-delegatee map (every credential
    // that
    // has a DRep delegation) — `| Set.null creds = Map.mapMaybe dRepDelegation accountsMap`; a
    // non-empty set restricts to it (`Map.restrictKeys accountsMap creds`). This differs from tag
    // 10
    // (GetFilteredDelegationsAndRewardAccounts), whose empty set yields the empty map. The reply
    // only
    // contains credentials with a delegation, in credential Ord order (the encoder sorts).
    Map<Credential, DRep> delegatees = new LinkedHashMap<>();
    if (queried.isEmpty()) {
      delegatees.putAll(vds.delegations()); // empty filter → the full map
    } else {
      for (Credential c : queried) {
        vds.delegationOf(c).ifPresent(drep -> delegatees.put(c, drep));
      }
    }
    return StakingQueryCodec.encodeVoteDelegatees(delegatees);
  }

  // ---- I5: GetProposals (31) ------------------------------------------------------------------

  @Override
  public byte[] proposalsCbor(byte[] govActionIdSetCbor) {
    Map<GovActionId, byte[]> snap = snapshotProposalsRaw;
    com.zw3rk.bean.ledger.conway.GovState liveGov =
        liveGovStateSource == null ? null : liveGovStateSource.get();
    boolean noSnapshot = snap == null || snap.isEmpty();
    boolean noLive = liveGov == null || liveGov.postSnapshotProposalIds().isEmpty();
    if (noSnapshot && noLive) {
      return null; // nothing tabled → empty Seq (dispatcher emits [])
    }
    // cardano-ledger's GetProposals returns proposalsActions = OMap.toStrictSeq (all tabled, in
    // insertion order); the cli filters client-side, so the query argument is ignored. The reply is
    // the snapshot proposals first (verbatim, byte-exact), then the proposals tabled by FOLLOWED
    // blocks after the snapshot (re-serialised byte-exactly from the meta the live fold now
    // records:
    // gasProposedIn/gasExpiresAfter + the verbatim procedure) — residual 2 closed.
    Supplier<Set<GovActionId>> liveSrc = liveTabledIdsSource;
    Set<GovActionId> live = liveSrc == null ? null : liveSrc.get();
    List<byte[]> ordered = new java.util.ArrayList<>();
    if (!noSnapshot) {
      // Snapshot proposals, dropping any the live fold has since enacted/expired (stale).
      for (Map.Entry<GovActionId, byte[]> e : snap.entrySet()) {
        if (live == null || live.contains(e.getKey())) {
          ordered.add(e.getValue());
        }
      }
    }
    if (!noLive) {
      // Post-snapshot proposals: build a byte-exact GovActionState from the captured meta + the
      // live
      // votes (split by voter role into the three GovActionState vote maps). Skip any that is also
      // a
      // snapshot proposal (a re-table cannot reuse a gasId, but guard defensively).
      for (GovActionId id : liveGov.postSnapshotProposalIds()) {
        if (snap != null && snap.containsKey(id)) {
          continue;
        }
        liveGov
            .proposalMeta(id)
            .ifPresent(meta -> ordered.add(buildGovActionState(id, meta, liveGov)));
      }
    }
    return StakingQueryCodec.encodeProposals(ordered);
  }

  /**
   * Re-serialise a post-snapshot proposal's byte-exact {@code GovActionState}: its captured
   * verbatim procedure + epoch fields ({@link
   * com.zw3rk.bean.ledger.conway.GovState.ProposalMeta}) and its live votes, split from
   * bean's {@code Voter} (role + hash) model back into the three GovActionState vote maps —
   * committee-hot/DRep credentials and bare pool key-hashes (the inverse of {@code
   * SnapshotGovStateLoader.decode{Credential,Pool}Votes}).
   */
  private static byte[] buildGovActionState(
      GovActionId id,
      com.zw3rk.bean.ledger.conway.GovState.ProposalMeta meta,
      com.zw3rk.bean.ledger.conway.GovState liveGov) {
    Map<Credential, com.zw3rk.bean.ledger.conway.Governance.Vote> ccVotes =
        new LinkedHashMap<>();
    Map<Credential, com.zw3rk.bean.ledger.conway.Governance.Vote> drepVotes =
        new LinkedHashMap<>();
    Map<byte[], com.zw3rk.bean.ledger.conway.Governance.Vote> poolVotes =
        new LinkedHashMap<>();
    liveGov
        .votesFor(id)
        .forEach(
            (voter, vote) -> {
              switch (voter.role()) {
                case CC_HOT_KEY -> ccVotes.put(Credential.keyHash(voter.hash()), vote);
                case CC_HOT_SCRIPT -> ccVotes.put(Credential.scriptHash(voter.hash()), vote);
                case DREP_KEY -> drepVotes.put(Credential.keyHash(voter.hash()), vote);
                case DREP_SCRIPT -> drepVotes.put(Credential.scriptHash(voter.hash()), vote);
                case POOL_KEY -> poolVotes.put(voter.hash(), vote);
              }
            });
    return StakingQueryCodec.encodeGovActionState(
        new StakingQueryCodec.GovActionStateView(
            id,
            ccVotes,
            drepVotes,
            poolVotes,
            meta.rawProcedure(),
            meta.proposedIn(),
            meta.expiresAfter()));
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
