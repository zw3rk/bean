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

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoView;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.node.CommitteeMembership;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.PParamsScalars;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.StakeSnapshots;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Tip;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.LongFunction;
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

  /** ZD82: pending from boot until the ledger is bound into this state; see {@link #ledgerBind}. */
  private final LedgerBindLatch ledgerBind = new LedgerBindLatch();

  @Override
  public LedgerBindLatch ledgerBind() {
    return ledgerBind;
  }

  private static final HexFormat HEX = HexFormat.of();

  // The served protocol parameters. Volatile because the follow thread enacts updates (a protocol
  // version bump observed in a header, or a ratified ParameterChange) while N2C query threads read
  // them — the reference is replaced atomically, so a reader sees a complete old-or-new blob.
  private volatile byte[] rawPParams;
  // The served protocol major, decoded once at construction and on every enactment (see {@link
  // #decodeProtocolMajor}). Volatile like the params blob itself, so query threads observe the
  // major of the params they serve.
  private volatile int cachedProtocolMajor;
  private final ChainReader reader;
  private final SnapshotUtxoView utxo; // null when no UTxO table was supplied
  // DEBUG-EPOCHSTATE (tag 8): the whole snapshot bytes (frozen-section decodes). Set once at
  // construction; never copied by atPoint (a past-point acquire refuses tag 8).
  private volatile byte[] snapshotBytes;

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
  // built after this query-state is constructed in FullNodeMain; null until bound, or on a node
  // that
  // does not track the ledger (then the staking queries answer empty). Every query runs its WHOLE
  // projection inside one LedgerReadGate#read, i.e. one hold of the fold's monitor — the live
  // LedgerState/StakeSnapshots are mutated in place and document that locking is the caller's
  // responsibility, so reading them from a per-connection virtual thread without that hold returned
  // torn mark/set/go triples and could throw ConcurrentModificationException (A-MED-24).
  private volatile LedgerReadGate ledgerGate;

  // W42-8-R1: governed committee size and the key-age bound for tags 40/41. Null / non-positive
  // until ProductionStage binds the same schedule the certificate committee uses. A query then
  // refuses instead of answering an empty committee.
  private volatile LongFunction<LeiosParams> leiosParamsForEpoch;
  private volatile long leiosMaxKeyAgeEpochs;

  // A read handle onto the live vote-delegation state (the GovernanceTracker's
  // VoteDelegationState),
  // supplying the staker → DRep map for GetFilteredVoteDelegatees (28). Late-bound + volatile for
  // the
  // same reason as ledgerGate (built after this query-state in FullNodeMain); null until
  // bound, or on a node that does not track governance (then tag 28 answers the empty map). The
  // supplier returns the tracker's synchronized current state.
  private volatile Supplier<VoteDelegationState> voteDelegationSource;

  // The snapshot's live GovActionState CBOR keyed by gasId, in proposalsActions order. WS80:
  // GetProposals (31) reads a snapshot-tabled proposal's procedure and epochs from it (they do not
  // change after tabling). Set once at bootstrap.
  private volatile Map<GovActionId, byte[]> snapshotProposalsRaw;

  // A supplier of the live GovState — the source of proposals tabled by a FOLLOWED block after the
  // snapshot, which carry byte-exact GovActionState meta (gasProposedIn/gasExpiresAfter + the
  // verbatim procedure). GetProposals appends these after the snapshot proposals, byte-exact —
  // closing residual 2. Null (or no meta-carrying proposals) ⇒ only the snapshot proposals are
  // served (the prior subset behaviour).
  private volatile Supplier<com.zw3rk.bean.ledger.conway.GovState> liveGovStateSource;

  // WS80: GetProposals (31) serves what a stock node's queryProposals does — the DRep pulser's
  // proposals for the tip's epoch, filtered by the requested ids (cardano-ledger a8202cd7f3
  // libs/cardano-ledger-api/src/Cardano/Ledger/Api/State/Query.hs:417-432). In the snapshot's epoch
  // that is the snapshot's own pulser (stock-encoded, kept as held); after a boundary bean crossed,
  // the RATIFY monitor's pulser freeze for the epoch. Null until bound.
  private volatile Map<GovActionId, byte[]> snapshotPulserRaw;
  private volatile long snapshotEpoch = Long.MIN_VALUE;
  private volatile java.util.function.LongFunction<
          java.util.Optional<com.zw3rk.bean.ledger.conway.GovState>>
      pulserProposalsSource;
  private volatile java.util.function.LongUnaryOperator slotToEpoch;

  // A read handle onto the real, live per-issuer op-cert counters (the multi-peer follow's
  // SettledNonceCheckpointer, seeded from the snapshot's own PraosState.ocertCounters and advanced
  // by every settled header since) — the source for GetCBOR(DebugChainDepState)'s ocertCounters
  // field (`query kes-period-info` / `query leadership-schedule`). Late-bound + volatile for the
  // same reason as ledgerGate (built after this query-state in FullNodeMain); null until
  // bound (then the query answers the empty map, as an unsynced node does).
  private volatile Supplier<Map<String, Long>> ocertCountersSource;
  private volatile Supplier<PraosNonces> praosNoncesSource;

  // R6/F5: refuse GetCBOR(DebugEpochState) (tag 8) on a producing node unless the operator opted
  // in with --allow-debug-epoch-state. The gather holds the ledger tracker lock for its whole
  // duration, stalling block application — a forge stall the producer must take deliberately,
  // never by accident. Set once from the boot's producer mode + opt-in; a past-point copy
  // (atPoint) re-arms it below, since a pinned session on a producer refuses tag 8 the same way.
  private volatile boolean refuseDebugEpochState;

  // DEBUG-EPOCHSTATE (tag 8) live inputs, all tip-bound. Deliberately NOT copied by atPoint: a
  // past-point acquire must refuse tag 8, never serve the tip's committee/enactment state. Null
  // until bound (then tag 8 refuses with the missing source named).
  private volatile Supplier<
          Map<
              com.zw3rk.bean.ledger.conway.Credential,
              Optional<com.zw3rk.bean.ledger.conway.Credential>>>
      committeeHotAuthsSource;
  private volatile Supplier<Map<com.zw3rk.bean.ledger.conway.Credential, byte[]>>
      committeeAnchorsSource;
  private volatile java.util.function.BooleanSupplier committeeAnchorsKnownSource;
  private volatile Supplier<com.zw3rk.bean.node.RatifyMonitor.EnactedChain> enactedChainSource;
  private volatile Supplier<Optional<com.zw3rk.bean.node.RatifyMonitor.ConstitutionInForce>>
      constitutionSource;
  private volatile LongFunction<
          Optional<com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs>>
      pulsingInputsSource;
  private volatile java.util.function.LongFunction<
          Map<com.zw3rk.bean.ledger.conway.Credential, Long>>
      enactedWithdrawalsSource;
  private volatile java.util.function.LongFunction<Optional<CommitteeMembership>>
      committeeMembershipSource;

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
    // DEBUG-EPOCHSTATE (tag 8): retain the snapshot bytes for the splice's frozen-section
    // decodes. Deliberately NOT copied by atPoint: a past-point acquire must refuse tag 8,
    // never serve the tip's snapshot at a past point.
    this.snapshotBytes = snapshotState;
    // DEBUG-EPOCHSTATE gate 10 (R1): seed the previous parameters from the snapshot's
    // cgsPrevPParams (field 4). Undecodable (or no snapshot) stays unknown, never a guess.
    if (snapshotState != null) {
      try {
        SnapshotGovStateLoader.decodePrevPParams(SnapshotLoader.rawConwayGovState(snapshotState))
            .ifPresent(prev -> bootPrevPParams = prev);
      } catch (RuntimeException unreadable) {
        LOG.log(
            System.Logger.Level.WARNING,
            "snapshot cgsPrevPParams unreadable; previous parameters unknown: " + unreadable);
      }
    }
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
    this.cachedProtocolMajor = decodeProtocolMajor(rawProtocolParams);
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
   * Replace the served protocol parameters at boot: the array in force at the resume point (a TRUST
   * resume's one-shot or freeze hand-over, WS46 / WS49), or a test's starting array. The new bytes
   * must be the full Conway {@code PParams} positional-array CBOR, as served. HC21 F5: it is the
   * array for every point a past-point acquire can name until the next folded enactment ({@link
   * #enactInEpoch}): the retained window starts at the resume point. A folded enactment must use
   * {@link #enactInEpoch}, which knows the epoch it puts the array in force for.
   */
  public void enact(byte[] newProtocolParams) {
    enactInEpoch(Long.MIN_VALUE, newProtocolParams);
  }

  /**
   * Replace the served protocol parameters with the result of an enactment folded for {@code epoch}
   * (e.g. {@link com.zw3rk.bean.ledger.conway.Enact#applyHardFork} for an observed protocol-version
   * bump, or {@code applyParameterChange} for a ratified change), or put the parent epoch's array
   * back when a rollback undoes the boundary into {@code epoch}. The new bytes must be the full
   * Conway {@code PParams} positional-array CBOR, as served. Called from the follow thread; the
   * volatile field makes it visible to query threads.
   *
   * @param epoch the epoch the array is in force from (the enact sink's {@code effectiveEpoch}), or
   *     {@link Long#MIN_VALUE} for the whole retained window ({@link #enact})
   */
  public void enactInEpoch(long epoch, byte[] newProtocolParams) {
    byte[] prior = rawPParams;
    this.rawPParams = newProtocolParams.clone();
    this.cachedProtocolMajor = decodeProtocolMajor(newProtocolParams);
    if (epoch == Long.MIN_VALUE && !Arrays.equals(prior, rawPParams)) {
      // DEBUG-EPOCHSTATE gate 10 (R1): a boot/TRUST hand-over to a different array moved the
      // resume past the snapshot, so the snapshot's field 4 is no longer the previous array —
      // unknown, never a guess. A re-affirmation (same array) keeps the boot seed.
      bootPrevPParams = null;
    }
    recordEnacted(epoch, prior, rawPParams);
  }

  /**
   * DEBUG-EPOCHSTATE gate 10 (R1): the snapshot's {@code cgsPrevPParams} (field 4) verbatim — the
   * previous array until the first folded enactment supersedes the boot array (from then on the
   * derivation below reads the recorded window). Null when the snapshot carries none decodable,
   * on a from-genesis boot, or after a boot hand-over to a different array moved the resume past
   * the snapshot: unknown, never a guess. Volatile like the served blob (follow thread seeds and
   * clears; query threads read).
   */
  private volatile byte[] bootPrevPParams;

  /**
   * HC21: the served parameters per epoch they came into force in, for an acquire at a past point.
   * Keyed by the epoch the enact sink names (F5: not the chain store's tip, which can lead the fold
   * by an epoch during catch-up); {@link #HISTORY_EPOCHS} newest kept (the acquire window, k
   * blocks, spans at most two epochs). Guarded by itself.
   */
  private final java.util.TreeMap<Long, byte[]> enactedByEpoch = new java.util.TreeMap<>();

  private static final int HISTORY_EPOCHS = 4;

  private void recordEnacted(long epoch, byte[] prior, byte[] enacted) {
    synchronized (enactedByEpoch) {
      if (epoch == Long.MIN_VALUE) {
        // A boot hand-over: in force for the whole window (F5: the snapshot file's array is not
        // what the epoch before the restart tip was under).
        enactedByEpoch.clear();
      } else if (enactedByEpoch.isEmpty() && prior != null) {
        enactedByEpoch.put(Long.MIN_VALUE, prior); // in force before the first recorded boundary
      }
      // A later key cannot outlive a write for an earlier epoch: on the forward path keys only
      // grow, and a rollback restore for this epoch undid every boundary after it.
      enactedByEpoch.tailMap(epoch, false).clear();
      enactedByEpoch.put(epoch, enacted);
      while (enactedByEpoch.size() > HISTORY_EPOCHS) {
        enactedByEpoch.pollFirstEntry();
      }
    }
  }

  @Override
  public byte[] protocolParametersInEpoch(long epoch) {
    synchronized (enactedByEpoch) {
      Map.Entry<Long, byte[]> e = enactedByEpoch.floorEntry(epoch);
      return e != null ? e.getValue() : rawPParams;
    }
  }

  /**
   * DEBUG-EPOCHSTATE gate 10 (R1): the {@code cgsPrevPParams} array in force at {@code epoch} —
   * the array the boundary that installed the then-current array superseded — or {@code null} when
   * unknown (undecodable snapshot, from-genesis boot, resume past the snapshot, or an evicted
   * history bottom). Derived from the rollback-truncated {@link #enactedByEpoch} window: the
   * current array's first window key determines the previous entry; below the window's bottom the
   * boot-seeded snapshot field answers, and below a bottom the window already evicted nothing
   * does. Never fabricated: every path either names a recorded array or answers null.
   */
  public byte[] prevProtocolParamsInEpoch(long epoch) {
    synchronized (enactedByEpoch) {
      Map.Entry<Long, byte[]> curEntry = enactedByEpoch.floorEntry(epoch);
      byte[] cur = curEntry != null ? curEntry.getValue() : rawPParams;
      Long first = null;
      for (Map.Entry<Long, byte[]> e : enactedByEpoch.entrySet()) {
        if (e.getKey() > epoch) {
          break;
        }
        if (Arrays.equals(e.getValue(), cur)) {
          first = e.getKey();
          break;
        }
      }
      if (first == null) {
        // No recorded installation at or before the epoch: sound only when nothing was ever
        // recorded (the boot array is still current, so its predecessor is the boot seed). A
        // non-empty window whose bottom lies past the epoch lost its predecessor to eviction.
        return enactedByEpoch.isEmpty() ? bootPrevPParams : null;
      }
      Map.Entry<Long, byte[]> prev = enactedByEpoch.lowerEntry(first);
      if (prev != null) {
        return prev.getValue();
      }
      // Below the window's bottom: sound only when the bottom is the boot hand-over, whose
      // predecessor is the boot-seeded snapshot field. An evicted bottom answers unknown.
      return first == Long.MIN_VALUE ? bootPrevPParams : null;
    }
  }

  /** HC21: the epoch of {@code slot} on this network, if the schedule is bound. */
  public java.util.OptionalLong epochOfSlot(long slot) {
    java.util.function.LongUnaryOperator toEpoch = slotToEpoch;
    return toEpoch == null
        ? java.util.OptionalLong.empty()
        : java.util.OptionalLong.of(toEpoch.applyAsLong(slot));
  }

  /**
   * HC21: a copy of this query state that answers from {@code sources}: the same encoders and
   * bindings, with the tip, protocol parameters, UTxO, ledger and governance pinned at the point.
   */
  @Override
  public NodeQueryState atPoint(PointSources sources) {
    SnapshotNodeQueryState at =
        new SnapshotNodeQueryState(
            sources.protocolParameters(), sources.utxo(), sources.reader(), true);
    at.ledgerBind.resolve();
    at.networkId = networkId;
    at.maxLovelaceSupply = maxLovelaceSupply;
    at.ledgerGate = sources.ledgerGate();
    at.leiosParamsForEpoch = leiosParamsForEpoch;
    at.leiosMaxKeyAgeEpochs = leiosMaxKeyAgeEpochs;
    at.voteDelegationSource = sources.voteDelegation();
    at.snapshotProposalsRaw = snapshotProposalsRaw;
    at.liveGovStateSource = sources.govState();
    at.snapshotPulserRaw = snapshotPulserRaw;
    at.snapshotEpoch = snapshotEpoch;
    at.pulserProposalsSource = pulserProposalsSource;
    at.slotToEpoch = slotToEpoch;
    // R6/F7: a past copy binds NEITHER the live op-cert counters NOR the live Praos nonces (both
    // stay null, as on an unbound node): serving the live η against a past epoch would print a
    // wrong schedule, so tag-13 answers NeutralNonce here and the CLI refuses — fail-closed. The
    // same tear the pinned-tip session would otherwise read (tip at the point, η live).
    // R6/F5: a pinned past-point session on a producer refuses tag 8 the same way (the pin does
    // not lift the forge stall).
    at.refuseDebugEpochState = refuseDebugEpochState;
    return at;
  }

  @Override
  public byte[] utxoByTxInCbor(byte[] txInSetCbor) {
    return utxo != null ? utxo.byTxIn(txInSetCbor) : null;
  }

  @Override
  public byte[] utxoByAddressCbor(byte[] addressSetCbor) {
    return utxo != null ? utxo.byAddress(addressSetCbor) : null;
  }

  @Override
  public byte[] utxoByAddressCbor(
      byte[] addressSetCbor, java.util.function.BooleanSupplier clientOpen) {
    return utxo != null ? utxo.byAddress(addressSetCbor, clientOpen) : null;
  }

  @Override
  public byte[] utxoWholeCbor() {
    return utxo != null ? utxo.wholeCbor() : null;
  }

  /**
   * Bind the read handle onto the live staking ledger (the {@link
   * com.zw3rk.bean.consensus.runtime.LedgerStateTracker}'s {@code ledgerState}), enabling the
   * staking LSQ queries. Called once from {@code FullNodeMain} after the tracker is built;
   * idempotent for a {@code null} source (leaves the queries answering empty).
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
   * Bind the per-epoch Leios parameters and the key-age bound used to answer tags 40 and 41. The
   * production source is the same schedule the certificate committee reads. Unbound, those queries
   * are refused.
   */
  public void bindLeiosCommittee(LongFunction<LeiosParams> paramsForEpoch, long maxKeyAgeEpochs) {
    this.leiosParamsForEpoch = paramsForEpoch;
    this.leiosMaxKeyAgeEpochs = maxKeyAgeEpochs;
  }

  /**
   * Bind the read handle onto the live vote-delegation state (the {@link
   * com.zw3rk.bean.consensus.runtime.GovernanceTracker}'s {@code delegationState}), enabling
   * {@code GetFilteredVoteDelegatees} (28). Called once from {@code FullNodeMain}; a {@code null}
   * source leaves the query answering the empty map.
   */
  public void bindVoteDelegation(Supplier<VoteDelegationState> source) {
    this.voteDelegationSource = source;
  }

  /**
   * Bind the snapshot's live {@code GovActionState} CBOR (keyed by gasId — {@link
   * com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader#loadProposalGovActionStatesRaw}) and a
   * supplier of the live-tabled ids (no longer read, WS80). See {@link #bindProposals(Map,
   * Supplier, Supplier)}.
   */
  public void bindProposals(
      Map<GovActionId, byte[]> snapshotProposalsRaw, Supplier<Set<GovActionId>> liveTabledIds) {
    bindProposals(snapshotProposalsRaw, liveTabledIds, null);
  }

  /**
   * Bind the sources {@code GetProposals} (31) reads besides the pulser (WS80, {@link
   * #proposalsCbor}): the snapshot's live {@code GovActionState}s, for a snapshot-tabled proposal's
   * procedure and epochs, and the live {@link com.zw3rk.bean.ledger.conway.GovState}, served
   * only when no pulser is known for the tip's epoch.
   */
  public void bindProposals(
      Map<GovActionId, byte[]> snapshotProposalsRaw,
      Supplier<Set<GovActionId>> liveTabledIds,
      Supplier<com.zw3rk.bean.ledger.conway.GovState> liveGovState) {
    this.snapshotProposalsRaw = snapshotProposalsRaw;
    this.liveGovStateSource = liveGovState;
  }

  /**
   * WS80: bind the snapshot's own DRep pulser proposals ({@link
   * com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader#loadPulserGovActionStatesRaw}) and the
   * snapshot's epoch: {@code GetProposals} serves them, as held, while the tip is in that epoch.
   */
  public void bindSnapshotPulser(long snapshotEpoch, Map<GovActionId, byte[]> pulserRaw) {
    this.snapshotPulserRaw = pulserRaw;
    this.snapshotEpoch = snapshotEpoch;
  }

  /**
   * WS80: bind the RATIFY monitor's pulser freeze per epoch ({@code RatifyMonitor.pulserProposals})
   * and the slot→epoch map: after a boundary bean crossed, {@code GetProposals} serves the freeze
   * for the tip's epoch.
   */
  public void bindPulserProposals(
      java.util.function.LongFunction<
              java.util.Optional<com.zw3rk.bean.ledger.conway.GovState>>
          source,
      java.util.function.LongUnaryOperator slotToEpoch) {
    this.pulserProposalsSource = source;
    this.slotToEpoch = slotToEpoch;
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

  /**
   * DEBUG-EPOCHSTATE (tag 8) live inputs: the committee authorizations (cold → hot or the resigned
   * marker) folded off the chain. Unbound, tag 8 refuses.
   */
  public void bindCommitteeHotAuthorizations(
      Supplier<Map<com.zw3rk.bean.ledger.conway.Credential,
              Optional<com.zw3rk.bean.ledger.conway.Credential>>>
          source) {
    this.committeeHotAuthsSource = source;
  }

  /**
   * DEBUG-EPOCHSTATE (tag 8) live inputs: the resignation-anchor bytes per cold credential that
   * resigned WITH an anchor. Unbound (or unknown — see {@link #bindCommitteeAnchorsKnown}), tag 8
   * refuses rather than serving a partial committee map.
   */
  public void bindCommitteeResignationAnchors(
      Supplier<Map<com.zw3rk.bean.ledger.conway.Credential, byte[]>> source) {
    this.committeeAnchorsSource = source;
  }

  /**
   * DEBUG-EPOCHSTATE (tag 8) live inputs: whether the bound resignation anchors are complete.
   * False after a TRUST resume (the sidecar never carried anchors); tag 8 refuses while false.
   * Defaults to false — fail-closed until the governance boot marks the fold complete.
   */
  public void bindCommitteeAnchorsKnown(java.util.function.BooleanSupplier source) {
    this.committeeAnchorsKnownSource = source;
  }

  /**
   * DEBUG-EPOCHSTATE (tag 8) live inputs: the RATIFY monitor's enacted chain (relation, version,
   * guardrails) for the EnactState committee, constitution hash half and version gates. Unbound,
   * tag 8 refuses.
   */
  public void bindEnactedChain(Supplier<com.zw3rk.bean.node.RatifyMonitor.EnactedChain> source) {
    this.enactedChainSource = source;
  }

  /**
   * DEBUG-EPOCHSTATE (tag 8) live inputs: the constitution in force (verbatim anchor plus
   * guardrails hash), or empty when not known. Unbound or empty, tag 8 refuses.
   */
  public void bindConstitution(
      Supplier<Optional<com.zw3rk.bean.node.RatifyMonitor.ConstitutionInForce>> source) {
    this.constitutionSource = source;
  }

  /**
   * DEBUG-EPOCHSTATE (tag 8) live inputs: the pulser inputs frozen for an epoch (the
   * distributions the pulsing snapshot re-emits). Unbound or empty for the tip's epoch, tag 8
   * refuses.
   */
  public void bindPulsingInputs(
      java.util.function.LongFunction<
              Optional<com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs>>
          source) {
    this.pulsingInputsSource = source;
  }

  /**
   * DEBUG-EPOCHSTATE (tag 8) live inputs: the enacted treasury withdrawals per credential for an
   * epoch. Unbound, tag 8 refuses.
   */
  public void bindEnactedWithdrawals(
      java.util.function.LongFunction<Map<com.zw3rk.bean.ledger.conway.Credential, Long>> source) {
    this.enactedWithdrawalsSource = source;
  }

  /**
   * DEBUG-EPOCHSTATE (tag 8) live inputs: the enacted committee membership at the tip (members,
   * quorum, presence and the boundary gates). Unbound or absent, tag 8 refuses.
   */
  public void bindCommitteeMembership(
      java.util.function.LongFunction<Optional<CommitteeMembership>> source) {
    this.committeeMembershipSource = source;
  }

  /** The tag-8 sources, for the splice. Null when unbound. */
  Supplier<Map<com.zw3rk.bean.ledger.conway.Credential,
          Optional<com.zw3rk.bean.ledger.conway.Credential>>>
      tag8CommitteeHotAuths() {
    return committeeHotAuthsSource;
  }

  /** The tag-8 sources, for the splice. Null when unbound. */
  Supplier<Map<com.zw3rk.bean.ledger.conway.Credential, byte[]>> tag8CommitteeAnchors() {
    return committeeAnchorsSource;
  }

  /** The tag-8 sources, for the splice. Null when unbound. */
  java.util.function.BooleanSupplier tag8CommitteeAnchorsKnown() {
    return committeeAnchorsKnownSource;
  }

  /** The tag-8 sources, for the splice. Null when unbound. */
  Supplier<com.zw3rk.bean.node.RatifyMonitor.EnactedChain> tag8EnactedChain() {
    return enactedChainSource;
  }

  /** The tag-8 sources, for the splice. Null when unbound. */
  Supplier<Optional<com.zw3rk.bean.node.RatifyMonitor.ConstitutionInForce>> tag8Constitution() {
    return constitutionSource;
  }

  /** The tag-8 sources, for the splice. Null when unbound. */
  LongFunction<Optional<com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs>>
      tag8PulsingInputs() {
    return pulsingInputsSource;
  }

  /** The tag-8 sources, for the splice. Null when unbound. */
  java.util.function.LongFunction<Map<com.zw3rk.bean.ledger.conway.Credential, Long>>
      tag8EnactedWithdrawals() {
    return enactedWithdrawalsSource;
  }

  /** The tag-8 sources, for the splice. Null when unbound. */
  java.util.function.LongFunction<Optional<CommitteeMembership>> tag8CommitteeMembership() {
    return committeeMembershipSource;
  }

  /** The tag-8 sources, for the splice: the snapshot's epoch (WS80 pulser binding). */
  long tag8SnapshotEpoch() {
    return snapshotEpoch;
  }

  /** The tag-8 sources, for the splice: the snapshot-tabled proposal items, or null. */
  Map<GovActionId, byte[]> tag8SnapshotProposals() {
    return snapshotProposalsRaw;
  }

  /** The tag-8 sources, for the splice: the live gov state, or null when unbound. */
  Supplier<com.zw3rk.bean.ledger.conway.GovState> tag8LiveGovState() {
    return liveGovStateSource;
  }

  /** The tag-8 sources, for the splice: the slot→epoch map, or null when unbound. */
  java.util.function.LongUnaryOperator tag8SlotToEpoch() {
    return slotToEpoch;
  }

  /**
   * The tag-8 sources, for the splice: the per-epoch Leios parameter schedule, or null when
   * unbound. The splice reads the in-force size (serve epoch) and the captured size (serve epoch
   * − 1) off it for the Dijkstra snapshot wrappers.
   */
  java.util.function.LongFunction<com.zw3rk.bean.consensus.leios.LeiosParams>
      tag8LeiosParamsForEpoch() {
    return leiosParamsForEpoch;
  }

  /**
   * The tag-8 sources, for the splice: the Leios key-age bound in epochs, or ≤ 0 when unbound.
   * The splice stamps the Dijkstra mark snapshot's age bound with it.
   */
  long tag8LeiosMaxKeyAgeEpochs() {
    return leiosMaxKeyAgeEpochs;
  }

  /** The tag-8 sources, for the splice: the network id (0 testnet / 1 mainnet). */
  int tag8NetworkId() {
    return networkId;
  }

  /** The tag-8 sources, for the splice: the live UTxO view, or null without a UTxO table. */
  SnapshotUtxoView tag8Utxo() {
    return utxo;
  }

  /** The tag-8 sources, for the splice: the vote-delegation source, or null when unbound. */
  Supplier<VoteDelegationState> tag8VoteDelegation() {
    return voteDelegationSource;
  }

  /**
   * The tag-8 sources, for the splice: one tabled proposal's {@code GovActionState}, re-serialised
   * from its verbatim procedure and epochs plus its live votes (the same bytes {@link
   * #proposalsCbor} serves for a post-snapshot proposal). Throws the splice's refuse error when
   * the proposal has no procedure on record.
   */
  byte[] tag8GovActionItem(
      GovActionId id, com.zw3rk.bean.ledger.conway.GovState liveGov) {
    Optional<com.zw3rk.bean.ledger.conway.GovState.ProposalMeta> meta =
        liveGov.proposalMeta(id).or(() -> snapshotMeta(id));
    if (meta.isEmpty()) {
      throw new DebugEpochStateSplice.Unservable(
          "proposal "
              + HexFormat.of().formatHex(id.txId())
              + "#"
              + id.index()
              + " has no procedure on record");
    }
    return buildGovActionState(id, meta.get(), liveGov);
  }

  /** The tag-8 sources, for the splice: the whole snapshot bytes (for snapshot decodes). */
  byte[] tag8SnapshotBytes() {
    return snapshotBytes;
  }

  /** The tag-8 sources, for the splice: the tip slot the query acquires at. */
  long tag8TipSlot() {
    return tip()
        .map(t -> t.point().slotNo())
        .orElseThrow(() -> new DebugEpochStateSplice.Unservable("node tip is not bound"));
  }

  /**
   * The tag-8 sources, for the splice: run a projection under the one ledger-gate hold the
   * whole query needs. Throws the splice's refuse error when no ledger is bound.
   */
  <R> R tag8Read(java.util.function.Function<LedgerState, R> projection) {
    LedgerReadGate gate = ledgerGate;
    if (gate == null) {
      throw new DebugEpochStateSplice.Unservable("no ledger bound");
    }
    return gate.read(projection);
  }

  @Override
  public byte[] ocertCountersCbor() {
    Supplier<Map<String, Long>> src = ocertCountersSource;
    return src == null ? null : StakingQueryCodec.encodeOcertCounters(src.get());
  }

  /**
   * Bind the read handle onto the live Praos nonce state (the multi-peer follow's {@code
   * SettledNonceCheckpointer}), enabling {@code GetCBOR(DebugChainDepState)}'s nonce fields.
   * Called once from the follow boot alongside {@link #bindOcertCounters}; a {@code null} source
   * leaves the query answering {@code NeutralNonce} placeholders.
   */
  public void bindPraosNonces(Supplier<PraosNonces> source) {
    this.praosNoncesSource = source;
  }

  @Override
  public PraosNonces chainNonces() {
    Supplier<PraosNonces> src = praosNoncesSource;
    return src == null ? null : src.get();
  }

  /**
   * R6/F5: arm (or disarm) the producer tag-8 refusal. Called once from the boot with {@code
   * producerMode && !allowDebugEpochState}: a producing node then refuses tag 8 fail-closed
   * instead of stalling block application under the tracker lock for the gather's whole duration.
   */
  public void setRefuseDebugEpochState(boolean refuse) {
    this.refuseDebugEpochState = refuse;
  }

  /** Whether tag 8 is currently refused on this state (the producer default-refusal). */
  public boolean refusesDebugEpochState() {
    return refuseDebugEpochState;
  }

  @Override
  public byte[] debugEpochStateCbor(boolean dijkstra) {
    if (refuseDebugEpochState) {
      throw new DebugEpochStateSplice.Unservable(
          "tag 8 refused on a producing node: the gather would stall block application under the"
              + " ledger tracker lock. Restart with --allow-debug-epoch-state to serve it anyway"
              + " (never on a block-producing mainnet node).");
    }
    return DebugEpochStateSplice.serve(this, tag8TipSlot(), dijkstra);
  }

  @Override
  public boolean debugEpochStateStreamed(
      boolean dijkstra,
      java.io.OutputStream out,
      java.util.function.BooleanSupplier clientOpen) {
    if (refuseDebugEpochState) {
      throw new DebugEpochStateSplice.Unservable(
          "tag 8 refused on a producing node: the gather would stall block application under the"
              + " ledger tracker lock. Restart with --allow-debug-epoch-state to serve it anyway"
              + " (never on a block-producing mainnet node).");
    }
    DebugEpochStateSplice.serveStreamed(this, tag8TipSlot(), dijkstra, out, clientOpen);
    return true;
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
    long keyDeposit = keyDeposit();
    Map<Credential, Long> deposits = gate.read(ls -> deposits(ls, queried, keyDeposit));
    return deposits == null ? null : StakingQueryCodec.encodeDeposits(deposits);
  }

  /**
   * The {@code GetStakeDelegDeposits} (22) projection, read as one atomic pass over the ledger:
   * {@code isRegistered} and {@code stakeDepositOf} must agree on one fold position, or a
   * mid-resize read reports a registered credential as unregistered (A-MED-24). Encoding happens
   * after the monitor is released (Z-FOLDLOCK).
   *
   * <p>WS82: an EMPTY queried set answers every currently-registered credential, not the empty map
   * — cardano-ledger {@code a8202cd7f3} {@code queryAccountsDeposits} ({@code
   * libs/cardano-ledger-api/src/Cardano/Ledger/Api/State/Query/Account.hs:20-34}): {@code selected
   * | Set.null creds = accountsMap | otherwise = accountsMap `Map.restrictKeys` creds}. The sibling
   * query backed by the same upstream pattern ({@link #voteDelegateesCbor}, {@code
   * queryDRepDelegatees}, same file :36-48) already gets this right.
   */
  private static Map<Credential, Long> deposits(
      LedgerState ls, Set<Credential> queried, long keyDeposit) {
    if (ls == null) {
      return null; // unsynced → {}
    }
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
    Set<Credential> selected = queried.isEmpty() ? ls.registeredStakeCredentials() : queried;
    Map<Credential, Long> deposits = new LinkedHashMap<>();
    for (Credential c : selected) {
      if (ls.isRegistered(c)) {
        deposits.put(c, ls.stakeDepositOf(c).orElse(keyDeposit));
      }
    }
    return deposits;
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

  /**
   * The extracted {@code GetPoolState} (19) inputs read under the fold's monitor so reply CBOR
   * encoding runs after the monitor is released (Z-FOLDLOCK).
   */
  private record PoolState(
      List<StakingQueryCodec.StakePoolParam> registered,
      List<StakingQueryCodec.StakePoolParam> future,
      Map<byte[], Long> retiring,
      Map<byte[], Long> deposits) {}

  @Override
  public byte[] poolStateCbor(byte[] maybePoolIdSetCbor) {
    LedgerReadGate gate = ledgerGate;
    if (gate == null) {
      return null; // unsynced → wrapped empty struct
    }
    // Maybe(set<poolId>): null filter ⇒ all registered pools, else the queried subset.
    Set<String> filter = StakingQueryCodec.decodeMaybePoolIdSet(maybePoolIdSetCbor);
    int net = networkId;
    long poolDeposit = poolDeposit();
    PoolState state = gate.read(ls -> poolState(ls, filter, net, poolDeposit));
    if (state == null) {
      return null;
    }
    byte[] inner =
        StakingQueryCodec.encodePoolState(
            state.registered(), state.future(), state.retiring(), state.deposits());
    return StakingQueryCodec.wrapCbor(inner);
  }

  /**
   * The {@code GetPoolState} (19) projection, read as one atomic pass over the ledger: the
   * registered-pool population, each pool's current registration params and the pending-retirement
   * map must all come from one fold position, or a reply pairs a pool with another block's
   * retirement (A-MED-24). Encoding happens after the monitor is released (Z-FOLDLOCK).
   */
  private static PoolState poolState(
      LedgerState ls, Set<String> filter, int networkId, long poolDeposit) {
    if (ls == null) {
      return null; // unsynced → wrapped empty struct
    }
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
      // deposits: each pool's own recorded deposit (paid at registration, STO5-1), falling
      // back to the current poolDeposit pparam while the per-pool record is unseeded.
      long paid = ls.poolDepositOf(hex);
      deposits.put(p.poolId(), paid >= 0 ? paid : poolDeposit);
    }
    return new PoolState(registered, future, retiring, deposits);
  }

  @Override
  public byte[] stakePoolStateCbor(byte[] maybePoolIdSetCbor, boolean includeDelegators) {
    LedgerReadGate gate = ledgerGate;
    if (gate == null) {
      return null;
    }
    int net = networkId;
    long poolDeposit;
    try {
      poolDeposit = poolDeposit();
    } catch (RuntimeException noPParams) {
      poolDeposit = 0L; // no served parameters: an unrecorded pool deposit reports 0 (ZD190)
    }
    final long depositFallback = poolDeposit;
    List<W42StakingQueries.StakePoolRow> rows =
        gate.read(
            ls ->
                W42LedgerQueries.stakePoolRows(
                    ls, maybePoolIdSetCbor, includeDelegators, net, depositFallback));
    return rows == null ? null : W42StakingQueries.encodeStakePoolState(rows);
  }

  @Override
  public byte[] leiosCommitteeCbor() {
    LedgerReadGate gate = ledgerGate;
    LongFunction<LeiosParams> params = leiosParamsForEpoch;
    long maxKeyAge = leiosMaxKeyAgeEpochs;
    if (gate == null || params == null || maxKeyAge <= 0) {
      return null;
    }
    com.zw3rk.bean.ledger.conway.LeiosPrototype[] prototype = {
      com.zw3rk.bean.ledger.conway.LeiosPrototype.NONE
    };
    W42StakingQueries.Committee committee =
        gate.read(
            ls -> {
              prototype[0] = ls.leiosPrototype();
              return W42LedgerQueries.committee(ls, params, maxKeyAge);
            });
    return committee == null ? null : W42StakingQueries.encodeCommittee(committee, prototype[0]);
  }

  // ---- I4: GetStakeSnapshots (20, GetCBOR) + GetStakeDistribution2 (37) ------------------------

  /**
   * The extracted {@code GetStakeSnapshots} (20) inputs read under the fold's monitor so reply CBOR
   * encoding runs after the monitor is released (Z-FOLDLOCK).
   */
  private record StakeSnapshotsView(
      Map<byte[], long[]> perPool, long markTotal, long setTotal, long goTotal) {}

  /**
   * The {@code GetStakeSnapshots} (20) projection. The mark / set / go triple MUST be read inside
   * one hold of the fold's monitor: {@code StakeSnapshots} is mutated in place (documented "not
   * thread-safe") and {@code rotate()} at an epoch boundary shifts mark→set→go, so three unlocked
   * reads could straddle the rotation and serve a torn triple as authoritative stake (A-MED-24).
   * Encoding happens after the monitor is released (Z-FOLDLOCK).
   */
  @Override
  public byte[] stakeSnapshotsCbor(byte[] maybePoolIdSetCbor) {
    LedgerReadGate gate = ledgerGate;
    if (gate == null) {
      return null; // unsynced → wrapped empty struct
    }
    Set<String> filter = StakingQueryCodec.decodeMaybePoolIdSet(maybePoolIdSetCbor);
    int pv = protocolMajor();
    StakeSnapshotsView view = gate.read(ls -> stakeSnapshots(ls, filter, pv));
    if (view == null) {
      return null;
    }
    byte[] inner =
        StakingQueryCodec.encodeStakeSnapshots(
            view.perPool(), view.markTotal(), view.setTotal(), view.goTotal());
    return StakingQueryCodec.wrapCbor(inner);
  }

  /**
   * The served protocol major for {@link #stakeSnapshotsCbor}: the cached {@link
   * #cachedProtocolMajor}, decoded once per params version instead of once per query.
   */
  private int protocolMajor() {
    return this.cachedProtocolMajor;
  }

  /** The major of a served PParams array, falling back to {@code 10} when absent or unparseable. */
  private static int decodeProtocolMajor(byte[] raw) {
    if (raw == null) {
      return 10;
    }
    try {
      long major = PParamsScalars.decode(raw).protocolMajor();
      return major > 0 && major <= Integer.MAX_VALUE ? (int) major : 10;
    } catch (RuntimeException e) {
      return 10;
    }
  }

  /**
   * The {@code GetStakeSnapshots} (20) projection with the pre-Conway membership rule (every
   * requested pool is answered, even at zero stake). Kept so reflective callers keep working;
   * {@link #stakeSnapshotsCbor} uses the protocol-versioned overload below.
   */
  private static StakeSnapshotsView stakeSnapshots(LedgerState ls, Set<String> filter) {
    return stakeSnapshots(ls, filter, 10);
  }

  /**
   * The {@code GetStakeSnapshots} (20) projection with protocol-versioned membership ({@code
   * Cardano.Ledger.Api.State.Query}, {@code getStakeSnapshots}: before protocol version 11 the
   * explicit filter is the output domain — requested pools absent from every snapshot are answered
   * with {@code [0, 0, 0]}; from version 11 on only pools with positive stake are retained). Totals
   * are always the sums over the full snapshot maps.
   */
  private static StakeSnapshotsView stakeSnapshots(
      LedgerState ls, Set<String> filter, int protocolMajor) {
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

    // Union of all pools that appear in any of the three snapshots (intersected with the filter).
    Set<String> pools = new LinkedHashSet<>();
    if (filter != null) {
      // The explicit filter is the output domain, including requested pools absent from
      // mark/set/go (answered with [0, 0, 0] below, subject to the PV-11 positive-stake skip).
      pools.addAll(filter);
    } else {
      pools.addAll(mark.keySet());
      pools.addAll(set.keySet());
      pools.addAll(go.keySet());
    }
    Map<byte[], long[]> perPool = new LinkedHashMap<>();
    for (String hex : pools) {
      long m = mark.getOrDefault(hex, 0L);
      long s = set.getOrDefault(hex, 0L);
      long g = go.getOrDefault(hex, 0L);
      if (protocolMajor >= 11 && !(m > 0 || s > 0 || g > 0)) {
        continue; // from PV 11 on, only pools with positive stake are retained
      }
      perPool.put(HEX.parseHex(hex), new long[] {m, s, g});
    }
    long markTotal = sum(mark.values());
    long setTotal = sum(set.values());
    long goTotal = sum(go.values());
    return new StakeSnapshotsView(perPool, markTotal, setTotal, goTotal);
  }

  @Override
  public byte[] stakeDistributionCbor() {
    return stakeDistributionCbor(false); // Conway-only, 3-field form (pre-WS87 behaviour)
  }

  @Override
  public byte[] stakeDistributionCbor(boolean dijkstra) {
    LedgerReadGate gate = ledgerGate;
    if (gate == null) {
      return null; // unsynced → [{}, 1]
    }
    // One hold of the fold's monitor: circulation and the per-pool numerators must be from the
    // same fold position. totalStakeFractionDistribution walks the delegations map, which
    // applyTransaction mutates in place (A-MED-24).
    long supply = maxLovelaceSupply;
    return gate.read(ls -> LedgerStakeQueries.stakeDistribution(ls, supply, dijkstra));
  }

  @Override
  public byte[] stakeDistributionLegacyCbor() {
    LedgerReadGate gate = ledgerGate;
    if (gate == null) {
      return null; // unsynced → bare empty map
    }
    // Same single-hold rationale as above: rows and circulation from one fold position.
    long supply = maxLovelaceSupply;
    return gate.read(ls -> LedgerStakeQueries.stakeDistributionLegacy(ls, supply));
  }

  @Override
  public byte[] poolDistr2Cbor(byte[] maybePoolIdSetCbor, boolean dijkstra) {
    LedgerReadGate gate = ledgerGate;
    if (gate == null) {
      return null; // unsynced → wrapped [{}, 1]
    }
    // Maybe(set<poolId>): null/empty filter ⇒ all pools, else the queried subset (pools absent
    // from the set-snapshot distribution are omitted; the total stays the full snapshot one — see
    // LedgerStakeQueries#poolDistr2). One hold of the fold's monitor, as above.
    Set<String> filter = StakingQueryCodec.decodeMaybePoolIdSet(maybePoolIdSetCbor);
    byte[] inner = gate.read(ls -> LedgerStakeQueries.poolDistr2(ls, dijkstra, filter));
    return inner == null ? null : StakingQueryCodec.wrapCbor(inner);
  }

  @Override
  public byte[] poolDistr1Cbor(byte[] maybePoolIdSetCbor) {
    LedgerReadGate gate = ledgerGate;
    if (gate == null) {
      return null; // unsynced → wrapped bare empty map
    }
    // Same Maybe(set<poolId>) filter rule as GetPoolDistr2 (null/empty ⇒ all pools). One hold of
    // the fold's monitor, as above.
    Set<String> filter = StakingQueryCodec.decodeMaybePoolIdSet(maybePoolIdSetCbor);
    byte[] inner = gate.read(ls -> LedgerStakeQueries.poolDistr1(ls, filter));
    return inner == null ? null : StakingQueryCodec.wrapCbor(inner);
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
    // An empty query set returns the full map: hand the encoder the live view instead of copying
    // all ~280k entries into a new map (the encoder only reads).
    final Map<Credential, DRep> delegatees;
    if (queried.isEmpty()) {
      delegatees = vds.delegations();
    } else {
      delegatees = new LinkedHashMap<>();
      for (Credential cred : queried) {
        vds.delegationOf(cred).ifPresent(drep -> delegatees.put(cred, drep));
      }
    }
    return StakingQueryCodec.encodeVoteDelegatees(delegatees);
  }

  // ---- I5: GetProposals (31) ------------------------------------------------------------------

  private static final System.Logger LOG = System.getLogger(SnapshotNodeQueryState.class.getName());

  /** Proposals {@link #proposalsCbor} has warned it cannot serve (no procedure on record). */
  private final Set<GovActionId> warnedNoProcedure =
      java.util.concurrent.ConcurrentHashMap.newKeySet();

  /** The epoch {@link #proposalsCbor} last warned about serving a non-pulser view for. */
  private volatile long warnedFallbackEpoch = Long.MIN_VALUE;

  /**
   * WS80: what a stock node's {@code queryProposals} answers (cardano-ledger {@code a8202cd7f3}
   * {@code libs/cardano-ledger-api/src/Cardano/Ledger/Api/State/Query.hs:417-432}): the DRep
   * pulser's proposals — the proposals and votes at the boundary into the tip's epoch, after that
   * boundary's removals ({@code eras/conway/impl/src/Cardano/Ledger/Conway/Governance.hs:487},
   * {@code :510}) — in the pulser's order, filtered to the requested ids when the set is not empty.
   *
   * <ul>
   *   <li>In the snapshot's epoch: the snapshot's own pulser ({@link #bindSnapshotPulser}), served
   *       as held: a stock node wrote those bytes.
   *   <li>After a boundary bean crossed: the RATIFY monitor's pulser freeze for the epoch ({@link
   *       #bindPulserProposals}), each {@code GovActionState} built from the freeze's votes and the
   *       proposal's procedure and epochs (its meta, or the snapshot's bytes for a proposal the
   *       snapshot tabled), the procedure re-encoded as a stock node does.
   *   <li>Neither (no RATIFY monitor, or no freeze for the epoch): the live proposals not tabled in
   *       the tip's epoch, with live votes, and a warning once per epoch — the boundary's votes are
   *       not known.
   * </ul>
   */
  @Override
  public byte[] proposalsCbor(byte[] govActionIdSetCbor) {
    List<Map.Entry<GovActionId, byte[]>> pulser = pulserView();
    if (pulser == null) {
      return null; // nothing bound → the dispatcher emits the empty Seq
    }
    Set<GovActionId> wanted = decodeGovActionIdSet(govActionIdSetCbor);
    List<byte[]> served = new java.util.ArrayList<>();
    for (Map.Entry<GovActionId, byte[]> e : pulser) {
      if (wanted.isEmpty() || wanted.contains(e.getKey())) {
        served.add(e.getValue());
      }
    }
    return StakingQueryCodec.encodeProposals(served);
  }

  /** The pulser's proposals for the tip's epoch, in order (see {@link #proposalsCbor}). */
  private List<Map.Entry<GovActionId, byte[]>> pulserView() {
    java.util.function.LongUnaryOperator toEpoch = slotToEpoch;
    Long epoch = toEpoch == null ? null : toEpoch.applyAsLong(reader.tip().point().slotNo());
    Map<GovActionId, byte[]> snapshotPulser = snapshotPulserRaw;
    if (epoch != null && snapshotPulser != null && epoch == snapshotEpoch) {
      return List.copyOf(snapshotPulser.entrySet());
    }
    var source = pulserProposalsSource;
    if (epoch != null && source != null) {
      Optional<com.zw3rk.bean.ledger.conway.GovState> frozen = source.apply(epoch);
      if (frozen.isPresent()) {
        return build(frozen.get(), id -> true);
      }
    }
    Supplier<com.zw3rk.bean.ledger.conway.GovState> liveSrc = liveGovStateSource;
    com.zw3rk.bean.ledger.conway.GovState live = liveSrc == null ? null : liveSrc.get();
    if (live == null) {
      return null;
    }
    long fallbackEpoch = epoch == null ? Long.MAX_VALUE : epoch;
    if (warnedFallbackEpoch != fallbackEpoch) {
      warnedFallbackEpoch = fallbackEpoch;
      LOG.log(
          System.Logger.Level.WARNING,
          "GetProposals: no pulser freeze for epoch "
              + (epoch == null ? "(unknown)" : epoch)
              + " — serving the live proposals with live votes, not the boundary's a stock node"
              + " serves (no RATIFY monitor, or it froze no pulser for this epoch)");
    }
    return build(
        live,
        id -> epoch == null || live.proposalMeta(id).map(m -> m.proposedIn() < epoch).orElse(true));
  }

  /** {@code GovActionState}s of {@code gov}'s tabled proposals that pass {@code keep}, in order. */
  private List<Map.Entry<GovActionId, byte[]>> build(
      com.zw3rk.bean.ledger.conway.GovState gov,
      java.util.function.Predicate<GovActionId> keep) {
    List<Map.Entry<GovActionId, byte[]>> out = new java.util.ArrayList<>();
    for (GovActionId id : gov.tabledProposals().keySet()) {
      if (!keep.test(id)) {
        continue;
      }
      Optional<com.zw3rk.bean.ledger.conway.GovState.ProposalMeta> meta =
          gov.proposalMeta(id).or(() -> snapshotMeta(id));
      if (meta.isEmpty()) {
        if (!warnedNoProcedure.add(id)) {
          continue; // warned once for this proposal
        }
        LOG.log(
            System.Logger.Level.WARNING,
            "GetProposals: proposal "
                + HexFormat.of().formatHex(id.txId())
                + "#"
                + id.index()
                + " has no procedure on record (no meta, not in the snapshot) and is not served");
        continue;
      }
      out.add(Map.entry(id, buildGovActionState(id, meta.get(), gov)));
    }
    return out;
  }

  /**
   * A snapshot-tabled proposal's procedure and epochs, read from the snapshot's {@code
   * GovActionState} ({@code [id, cc, drep, spo, procedure, proposedIn, expiresAfter]}); they do not
   * change after tabling.
   */
  private Optional<com.zw3rk.bean.ledger.conway.GovState.ProposalMeta> snapshotMeta(
      GovActionId id) {
    Map<GovActionId, byte[]> live = snapshotProposalsRaw;
    Map<GovActionId, byte[]> pulser = snapshotPulserRaw;
    byte[] raw = live == null ? null : live.get(id);
    if (raw == null && pulser != null) {
      raw = pulser.get(id);
    }
    if (raw == null) {
      return Optional.empty();
    }
    com.zw3rk.bean.cbor.CborReader r =
        new com.zw3rk.bean.cbor.CborReader(java.lang.foreign.MemorySegment.ofArray(raw));
    r.readArrayHeader();
    for (int i = 0; i < 4; i++) {
      r.skipValue(); // id, committee, DRep and pool votes
    }
    byte[] procedure = r.readRawItem().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
    long proposedIn = r.readUInt();
    long expiresAfter = r.readUInt();
    return Optional.of(
        new com.zw3rk.bean.ledger.conway.GovState.ProposalMeta(
            proposedIn, expiresAfter, procedure));
  }

  /** The {@code Set GovActionId} query argument (tag 258 optional); empty for none / null. */
  private static Set<GovActionId> decodeGovActionIdSet(byte[] cbor) {
    Set<GovActionId> ids = new java.util.HashSet<>();
    if (cbor == null || cbor.length == 0) {
      return ids;
    }
    com.zw3rk.bean.cbor.CborReader r =
        new com.zw3rk.bean.cbor.CborReader(java.lang.foreign.MemorySegment.ofArray(cbor));
    if (r.peekMajorType() == 6) {
      long tag = r.readTag();
      if (tag != 258L) {
        throw new IllegalArgumentException("set tag " + tag + ", expected 258");
      }
    }
    long n = r.readArrayHeader();
    for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
      // N2C34-1: each GovActionId is exactly [txId, govActionIx] with a 32-byte txId and a
      // Word16 index — fail closed on any other tuple shape instead of aliasing a distant
      // index down to a live proposal's.
      if (r.readArrayHeader() != 2) {
        throw new IllegalArgumentException("GovActionId must be a 2-element array");
      }
      byte[] txId = r.readByteString().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
      if (txId.length != 32) {
        throw new IllegalArgumentException("GovActionId txId must be 32 bytes, got " + txId.length);
      }
      long rawIx = r.readUInt();
      if (Long.compareUnsigned(rawIx, 0xFFFFL) > 0) {
        throw new IllegalArgumentException("GovActionId index out of Word16 range: " + rawIx);
      }
      ids.add(new GovActionId(txId, (int) rawIx));
    }
    return ids;
  }

  /**
   * Re-serialise a post-snapshot proposal's byte-exact {@code GovActionState}: its captured
   * verbatim procedure + epoch fields ({@link
   * com.zw3rk.bean.ledger.conway.GovState.ProposalMeta}) and its live votes, split from bean's
   * {@code Voter} (role + hash) model back into the three GovActionState vote maps —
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

  private record PParamsDecode(byte[] raw, ProtocolParams params) {}

  private volatile PParamsDecode pparamsDecode;

  /** The currently-served protocol parameters, decoded once and re-decoded only when replaced. */
  private ProtocolParams protocolParams() {
    byte[] raw = rawPParams;
    PParamsDecode cached = pparamsDecode;
    if (cached != null && java.util.Arrays.equals(cached.raw(), raw)) {
      return cached.params();
    }
    ProtocolParams decoded = SnapshotLoader.protocolParamsFromArray(raw);
    pparamsDecode = new PParamsDecode(raw.clone(), decoded);
    return decoded;
  }

  /** The keyDeposit pparam from the currently-served protocol parameters. */
  private long keyDeposit() {
    return protocolParams().keyDeposit();
  }

  /** The poolDeposit pparam from the currently-served protocol parameters. */
  private long poolDeposit() {
    return protocolParams().poolDeposit();
  }
}
