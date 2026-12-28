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
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Tip;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.LongFunction;
import java.util.function.LongUnaryOperator;
import java.util.function.Supplier;

/**
 * A {@link NodeQueryState} backed by the node's followed chain: {@code query tip} reports the real
 * {@link ChainReader#tip() ChainDb tip} (slot / hash / blockNo), not genesis. When a Conway
 * genesis parameter follower is bound, it also serves the parameters in force at the queried
 * point. Otherwise protocol parameters fall back to the dispatcher's deployed-Conway default.
 *
 * <p>The UTxO, however, <em>is</em> served when an overlay is supplied: the from-genesis follow
 * path keeps a live off-heap {@link SnapshotUtxoView} overlay ({@link SnapshotUtxoLsm}) current as
 * it applies blocks, but the snapshot-loaded {@link SnapshotNodeQueryState} is the only state that
 * was ever wired to read it — so on the snapshot-less (magic-164) path {@code query utxo} returned
 * {@code {}} regardless of overlay correctness. Pass the <em>same</em> live overlay instance the
 * follow loop writes to (no second instance) and {@code query utxo} stays current; pass {@code
 * null} (or use the 1-arg ctor) to serve the empty default, as a fresh unsynced node does.
 *
 * <p><b>Staking queries (P1-a).</b> The same live {@link LedgerState} the {@code
 * LedgerStateTracker} maintains on the from-genesis path holds the real reward / delegation / pool
 * state; bind it via {@link #bindLedgerState} and {@code query stake-address-info} (tag 10 — {@code
 * [delegations, rewardAccounts]}), {@code query stake-pools} (tag 16), and {@code query
 * pool-params} (tag 17) serve the true value via {@link LedgerStakeQueries} — the byte-identical
 * encoding the snapshot path uses. Until a ledger is bound (early boot, or a node not tracking the
 * ledger) they answer {@code null} → the dispatcher emits the empty form, exactly as an unsynced
 * node did (the UTxO / tip path is unaffected). Stake-distribution (tag 37) is served from the same
 * ledger once {@link #setMaxLovelaceSupply} has the network's supply: the ratio denominator is
 * {@code maxLovelaceSupply − reserves}. Deposit-sizing (tag 22) and pool-state (GetCBOR 19/20)
 * stay empty here.
 */
public final class ChainNodeQueryState implements NodeQueryState {

  /** ZD82: pending from boot until the ledger is bound into this state; see {@link #ledgerBind}. */
  private final LedgerBindLatch ledgerBind = new LedgerBindLatch();

  @Override
  public LedgerBindLatch ledgerBind() {
    return ledgerBind;
  }

  private final ChainReader reader;
  private final SnapshotUtxoView utxo; // null when no UTxO overlay was supplied (fresh node)
  private final byte[] pinnedProtocolParameters; // non-null only on an acquired past-point copy

  // A SERIALIZED read handle onto the live staking ledger (the LedgerStateTracker's LedgerState),
  // the source for tags 10/16/17. Late-bound + volatile because the tracker is built after this
  // query-state is constructed in FullNodeMain; null until bound (or on a node that does not track
  // the ledger), when the staking queries answer empty. Each query runs its whole projection inside
  // one LedgerReadGate#read — one hold of the fold's monitor — because the LedgerState is mutated
  // in
  // place and documents that locking is the caller's responsibility: reading it unlocked from a
  // per-connection virtual thread could report a registered credential as UNREGISTERED mid-resize
  // (A-MED-24).
  private volatile LedgerReadGate ledgerGate;

  // A read handle onto the real, live per-issuer op-cert counters (the multi-peer follow's
  // SettledNonceCheckpointer on the from-genesis path, seeded at η₀ and advanced by every settled
  // header since) — the source for GetCBOR(DebugChainDepState)'s ocertCounters field (`query
  // kes-period-info` / `query leadership-schedule`). Mirrors SnapshotNodeQueryState's field; null
  // until bound (then the query answers the empty map, as an unsynced node does).
  private volatile Supplier<Map<String, Long>> ocertCountersSource;
  private volatile Supplier<PraosNonces> praosNoncesSource;

  // WB-11: B1's served parameter array at the follower's current epoch, bound by LedgerStage once
  // the from-genesis follower is armed. FALLBACK ONLY: when the tip-indexed {@link
  // #parameterSource} is bound it is primary (see {@link #protocolParametersCbor()}); this supplier
  // serves only on a boot that binds no tip-indexed source. Read live per query (a Supplier, not
  // bytes) so a later boundary's enactment is served, not the boot array. Null until bound (or on a
  // boot with no follower): GetCurrentPParams then falls back to the dispatcher's compiled
  // default, as before.
  private volatile Supplier<byte[]> genesisPParamsSource;

  @Override
  public byte[] protocolParametersCbor() {
    // A past-point copy answers from its pinned array alone.
    if (pinnedProtocolParameters != null) {
      return pinnedProtocolParameters;
    }
    // The tip-indexed source is PRIMARY: it folds the enacted history at the tip's own epoch, so
    // while a rollback's store switch has landed but the follower's rollback has not, an epoch-9
    // tip folds epochs <= 9 and cannot serve the not-yet-rolled-back epoch-10 enactment. The
    // follower-epoch genesis supplier (currentEpoch) would serve exactly that future epoch.
    if (parameterSource != null) {
      return protocolParametersAtSlot(tip().map(t -> t.point().slotNo()).orElse(0L));
    }
    Supplier<byte[]> bound = genesisPParamsSource;
    byte[] b = bound == null ? null : bound.get();
    return b != null && b.length > 0 ? b : null;
  }

  /** Bind B1's served array; {@code null} unbinds (the compiled default serves again). */
  public void bindGenesisPParams(Supplier<byte[]> source) {
    genesisPParamsSource = source;
  }

  // The network id (0 testnet / 1 mainnet) that fixes the reward-account address header in the
  // GetStakePoolParams reply. Defaults to testnet (magic-164 is a testnet); FullNodeMain sets it
  // from the followed network. Effectively final after construction-time setup. Volatile because
  // that setup runs on the boot thread while N2C query threads read it: a non-volatile write could
  // stay invisible to a query that has already seen the (volatile) ledger binding, and `query
  // pool-params` would then emit a testnet-flagged reward address (0xE0 instead of 0xE1) on
  // mainnet.
  // The remaining boot window — a query landing between the bind and this set — is closed by
  // setting
  // the network id BEFORE binding the ledger.
  private volatile int networkId;

  // Circulation denominator for GetStakeDistribution2. 45e15 until boot sets the shelley-genesis
  // value. Read at query time; set before bindLedgerState so a query cannot observe the default
  // against a ledger whose reserves were seeded from a different supply.
  private volatile long maxLovelaceSupply = 45_000_000_000_000_000L;

  // Same W42-8-R1 bind as SnapshotNodeQueryState. The from-genesis path has a ledger too.
  private volatile LongFunction<LeiosParams> leiosParamsForEpoch;
  private volatile long leiosMaxKeyAgeEpochs;

  /** Tip from the chain, no UTxO overlay — {@code query utxo} serves the empty default. */
  public ChainNodeQueryState(ChainReader reader) {
    this(reader, null);
  }

  /**
   * @param reader the followed chain (for the tip)
   * @param utxo the node's live UTxO overlay (the <em>same</em> instance the follow loop applies
   *     blocks into, so {@code query utxo} stays current), or {@code null} to serve none
   */
  public ChainNodeQueryState(ChainReader reader, SnapshotUtxoView utxo) {
    this(reader, utxo, null);
  }

  private ChainNodeQueryState(
      ChainReader reader, SnapshotUtxoView utxo, byte[] pinnedProtocolParameters) {
    this.reader = reader;
    this.utxo = utxo;
    this.pinnedProtocolParameters = pinnedProtocolParameters;
  }

  /**
   * Bind the read handle onto the live staking ledger (the {@link
   * com.zw3rk.bean.consensus.runtime.LedgerStateTracker}'s {@code ledgerState}), enabling the
   * {@code LedgerState}-backed staking queries (tags 10/16/17) on the snapshot-less path. Called
   * once from {@code FullNodeMain} after the tracker is built; a {@code null} source leaves them
   * answering empty. Mirrors {@link SnapshotNodeQueryState#bindLedgerState(Supplier)}.
   *
   * <p><b>Confined form.</b> A bare {@link Supplier} carries no lock, so reads through it are not
   * serialized against the follow thread's fold (A-MED-24) — it is for single-threaded fixtures and
   * tests. A node that folds concurrently must bind {@link #bindLedgerState(LedgerReadGate)}.
   */
  public void bindLedgerState(Supplier<LedgerState> source) {
    this.ledgerGate = source == null ? null : LedgerReadGate.confined(source);
  }

  /**
   * Bind the <b>serialized</b> read handle onto the live staking ledger — the production form,
   * mirroring {@link SnapshotNodeQueryState#bindLedgerState(LedgerReadGate)}. Call {@link
   * #setNetworkId} <em>before</em> this so no query can observe the default network id.
   */
  public void bindLedgerState(LedgerReadGate gate) {
    this.ledgerGate = gate;
  }

  /**
   * Set the network id (0 testnet / 1 mainnet) used to build the reward-account address header in
   * the pool-params reply. Called once from {@code FullNodeMain} alongside {@link
   * #bindLedgerState}; the default (0) suits the testnets (magic-164 included).
   */
  public void setNetworkId(int networkId) {
    this.networkId = networkId;
  }

  /**
   * The network's {@code maxLovelaceSupply}. {@code GetStakeDistribution2} divides each pool's
   * active stake by {@code maxLovelaceSupply − reserves}. Call before {@link #bindLedgerState}.
   */
  public void setMaxLovelaceSupply(long maxLovelaceSupply) {
    this.maxLovelaceSupply = maxLovelaceSupply;
  }

  /**
   * Bind the per-epoch Leios parameters and the key-age bound used to answer tags 40 and 41.
   * Unbound, those queries are refused.
   */
  public void bindLeiosCommittee(LongFunction<LeiosParams> paramsForEpoch, long maxKeyAgeEpochs) {
    this.leiosParamsForEpoch = paramsForEpoch;
    this.leiosMaxKeyAgeEpochs = maxKeyAgeEpochs;
  }

  @Override
  public Optional<Tip> tip() {
    Tip tip = reader.tip();
    return tip.point().isOrigin() ? Optional.empty() : Optional.of(tip);
  }

  private record ParameterSource(LongFunction<byte[]> byEpoch, LongUnaryOperator slotToEpoch) {}

  private volatile ParameterSource parameterSource;

  /** Bind the network's enacted parameter history and the schedule it follows. */
  public void bindProtocolParameters(LongFunction<byte[]> byEpoch, LongUnaryOperator slotToEpoch) {
    parameterSource = new ParameterSource(byEpoch, slotToEpoch);
  }

  @Override
  public byte[] protocolParametersAtSlot(long slot) {
    ParameterSource source = parameterSource;
    return source == null
        ? pinnedProtocolParameters
        : source.byEpoch().apply(source.slotToEpoch().applyAsLong(slot));
  }

  @Override
  public byte[] protocolParametersInEpoch(long epoch) {
    ParameterSource source = parameterSource;
    return source == null ? pinnedProtocolParameters : source.byEpoch().apply(epoch);
  }

  /** The epoch of {@code slot} on this network, if the parameter source is bound. */
  public java.util.OptionalLong epochOfSlot(long slot) {
    ParameterSource source = parameterSource;
    return source == null
        ? java.util.OptionalLong.empty()
        : java.util.OptionalLong.of(source.slotToEpoch().applyAsLong(slot));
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

  @Override
  public byte[] stakePoolsCbor() {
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
  public byte[] poolParamsCbor(byte[] poolIdSetCbor) {
    LedgerReadGate gate = ledgerGate;
    if (gate == null) {
      return null; // unsynced → {}
    }
    int net = networkId;
    return gate.read(ls -> LedgerStakeQueries.poolParams(ls, poolIdSetCbor, net));
  }

  @Override
  public byte[] stakeDistributionCbor() {
    return stakeDistributionCbor(false);
  }

  @Override
  public byte[] stakeDistributionCbor(boolean dijkstra) {
    LedgerReadGate gate = ledgerGate;
    if (gate == null) {
      return null;
    }
    long supply = maxLovelaceSupply;
    return gate.read(ls -> LedgerStakeQueries.stakeDistribution(ls, supply, dijkstra));
  }

  @Override
  public byte[] stakeDistributionLegacyCbor() {
    LedgerReadGate gate = ledgerGate;
    if (gate == null) {
      return null; // unsynced → bare empty map
    }
    long supply = maxLovelaceSupply;
    return gate.read(ls -> LedgerStakeQueries.stakeDistributionLegacy(ls, supply));
  }

  @Override
  public byte[] poolDistr2Cbor(byte[] maybePoolIdSetCbor, boolean dijkstra) {
    LedgerReadGate gate = ledgerGate;
    if (gate == null) {
      return null; // unsynced → wrapped [{}, 1]
    }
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
    Set<String> filter = StakingQueryCodec.decodeMaybePoolIdSet(maybePoolIdSetCbor);
    byte[] inner = gate.read(ls -> LedgerStakeQueries.poolDistr1(ls, filter));
    return inner == null ? null : StakingQueryCodec.wrapCbor(inner);
  }

  @Override
  public byte[] stakePoolStateCbor(byte[] maybePoolIdSetCbor, boolean includeDelegators) {
    LedgerReadGate gate = ledgerGate;
    if (gate == null) {
      return null;
    }
    int net = networkId;
    List<W42StakingQueries.StakePoolRow> rows =
        gate.read(
            ls -> W42LedgerQueries.stakePoolRows(ls, maybePoolIdSetCbor, includeDelegators, net));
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

  /**
   * Bind the read handle onto the real, live per-issuer op-cert counters (the multi-peer follow's
   * {@code SettledNonceCheckpointer}), enabling {@code GetCBOR(DebugChainDepState)}'s {@code
   * ocertCounters} field. Called once from {@code FullNodeMain#followMultiPeer}; a {@code null}
   * source leaves the query answering the empty map (a fresh/unsynced node, or a follow mode not
   * yet wired to a counter source). Mirrors {@link SnapshotNodeQueryState#bindOcertCounters}.
   */
  public void bindOcertCounters(Supplier<Map<String, Long>> source) {
    this.ocertCountersSource = source;
  }

  private volatile java.util.function.LongSupplier enactedProtocolMajorSource;
  private volatile java.util.function.LongSupplier maxBlockHeaderSizeSource;

  /**
   * ZD58: the header-envelope sources of a snapshot-less boot (K-OBSOLETE's enacted protocol major
   * and HDR27-1's max block-header size). This state serves no pparams of its own, so the
   * from-genesis parameter follower binds them here; the multi-peer follow reads them back when it
   * builds its per-peer header validators. Unbound (a node with no follower) leaves both checks
   * unarmed, and the caller says so.
   */
  public void bindHeaderEnvelope(
      java.util.function.LongSupplier enactedProtocolMajor,
      java.util.function.LongSupplier maxBlockHeaderSize) {
    this.enactedProtocolMajorSource = enactedProtocolMajor;
    this.maxBlockHeaderSizeSource = maxBlockHeaderSize;
  }

  /** The bound enacted-major source, or {@code null}. */
  public java.util.function.LongSupplier enactedProtocolMajorSource() {
    return enactedProtocolMajorSource;
  }

  /** The bound max-block-header-size source, or {@code null}. */
  public java.util.function.LongSupplier maxBlockHeaderSizeSource() {
    return maxBlockHeaderSizeSource;
  }

  @Override
  public byte[] ocertCountersCbor() {
    Supplier<Map<String, Long>> src = ocertCountersSource;
    return src == null ? null : StakingQueryCodec.encodeOcertCounters(src.get());
  }

  /**
   * Bind the read handle onto the live Praos nonce state (the multi-peer follow's {@code
   * SettledNonceCheckpointer}). Mirrors {@link SnapshotNodeQueryState#bindPraosNonces}.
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
   * HC21: a copy of this query state that answers from {@code sources} (the snapshot-less path
   * serves no protocol parameters or governance of its own, so only the tip, UTxO and ledger are
   * pinned).
   */
  @Override
  public NodeQueryState atPoint(PointSources sources) {
    // The parameters captured at the point travel as this copy's pinned array: protocolParametersCbor
    // on the copy has no live source, so without them a past-point GetCurrentPParams would fall
    // back to the dispatcher's built-in default instead of the point's enacted values.
    ChainNodeQueryState at =
        new ChainNodeQueryState(sources.reader(), sources.utxo(), sources.protocolParameters());
    at.ledgerBind.resolve();
    at.ledgerGate = sources.ledgerGate();
    at.networkId = networkId;
    at.maxLovelaceSupply = maxLovelaceSupply;
    at.leiosParamsForEpoch = leiosParamsForEpoch;
    at.leiosMaxKeyAgeEpochs = leiosMaxKeyAgeEpochs;
    // F8.7: not the header-envelope sources. They are the live tip's values (the multi-peer
    // follow's header validators read them back; no query does), so a past copy binds neither.
    // R7/N2: not the live op-cert/nonce sources either (the tear 7a closed on the snapshot
    // path): a past copy serves NeutralNonce/empty, so tag-13 refuses instead of printing the
    // live η against a past epoch — fail-closed.
    return at;
  }
}
