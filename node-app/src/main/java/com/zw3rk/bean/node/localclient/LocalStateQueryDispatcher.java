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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.ConwayProtocolParams;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.era.DijkstraIntake;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.handshake.NodeToClientHandshake;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryHandler;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Answers LocalStateQuery queries (M4.3). Decodes the nested {@code Query} envelope and produces
 * the Conway result, all byte-exact to the ouroboros-consensus encoders (researched + cross-checked
 * against a live {@code cardano-cli}):
 *
 * <ul>
 *   <li>top-level ({@code Ledger/Query.hs}): {@code [0, blockQuery]} BlockQuery, {@code [1]}
 *       GetSystemStart, {@code [2]} GetChainBlockNo, {@code [3]} GetChainPoint;
 *   <li>HardFork ({@code HardFork/.../SerialiseNodeToClient.hs}): {@code [2, hfq]} QueryHardFork
 *       ({@code [1]} GetInterpreter, {@code [1]} with tag 1 GetCurrentEra), {@code [0, ns]}
 *       QueryIfCurrent (era-specific — pparams/UTxO, added with a loaded snapshot).
 * </ul>
 *
 * <p>This serves the queries {@code cardano-cli query tip} fires (system-start, era, era-history,
 * chain block-no, chain point). With no chain loaded the tip is origin; the era is Conway. Results:
 * GetSystemStart / GetCurrentEra / GetInterpreter are emitted bare (top-level or QueryHardFork
 * paths); QueryIfCurrent results carry the {@code [1, …]} current-era envelope.
 */
public final class LocalStateQueryDispatcher implements LocalStateQueryHandler {

  /** Conway's index in the Cardano era telescope (Byron 0 … Conway 6). */
  private static final int CONWAY_ERA_INDEX = Era.CONWAY.telescopeIndex();

  /**
   * Dijkstra's index in the era telescope (7). Dijkstra reuses the Conway ledger-query surface —
   * the inner Shelley queries are identical — so the only wire difference for a staking query is
   * the era index in the {@code QueryIfCurrent} envelope. We serve era 7 alongside Conway (#99).
   */
  private static final int DIJKSTRA_ERA_INDEX = Era.DIJKSTRA.telescopeIndex();

  /**
   * HC4: the last index of the Cardano era list (Byron 0 … Dijkstra 7). An index past it does not
   * decode upstream ({@code decodeNS}), so the exchange ends.
   */
  private static final int LAST_ERA_INDEX = Era.DIJKSTRA.telescopeIndex();

  /** HC4b: the system property that selects strict era matching (default on). */
  static final String STRICT_ERA_MATCH_PROPERTY = "cardano.bean.n2c.strictEraMatch";

  /**
   * HC4b (OWNER 2026-11-16): when true (the default), a Conway query on a Dijkstra ledger (and a
   * Dijkstra query on any other ledger) gets the upstream era-mismatch reply, as every other era
   * mismatch does. {@code -Dcardano.bean.n2c.strictEraMatch=false} is the escape hatch: it serves
   * both of those eras whatever the ledger's era, as since #99 (for a client that hard-codes the
   * Conway envelope, like bean-wallet before it asked {@code GetCurrentEra}). Read at class load.
   */
  private static volatile boolean strictEraMatch =
      strictEraMatchFrom(System.getProperty(STRICT_ERA_MATCH_PROPERTY));

  /**
   * The strict-era-match setting for a property value: on unless the value is {@code false}
   * (ignoring case). Unset or any other value keeps upstream's semantics, so a typo cannot turn on
   * the cross-era serving.
   */
  static boolean strictEraMatchFrom(String value) {
    return !"false".equalsIgnoreCase(value == null ? null : value.trim());
  }

  /** HC4: Conway/Dijkstra queries answered on a ledger of another era (escape hatch only). */
  private static final java.util.concurrent.atomic.AtomicLong CROSS_ERA_ANSWERS =
      new java.util.concurrent.atomic.AtomicLong();

  /** For tests: switch the strict era match on or off. */
  static void strictEraMatch(boolean strict) {
    strictEraMatch = strict;
  }

  /** How many Conway/Dijkstra queries were answered on a ledger of another era. */
  static long crossEraAnswers() {
    return CROSS_ERA_ANSWERS.get();
  }

  private final long networkMagic;
  private final NodeQueryState state;

  /**
   * The era of the chain tip — Conway before the Conway→Dijkstra hard fork, Dijkstra after. Drives
   * {@code GetCurrentEra} (so a cardano-cli builds a tx in the right era) and which {@code
   * QueryIfCurrent} era the dispatcher serves. A function so it tracks the live tip as the node
   * crosses the fork; defaults to Conway for the snapshot/stub paths.
   */
  private final Supplier<Era> currentEra;

  /**
   * The genesis {@code systemStart} in epoch-millis, when the caller knows it — {@code null} to
   * resolve it from {@link SlotTime#forNetwork} via {@link EpochSchedule#networkName}.
   *
   * <p>The magic table only knows preprod/mainnet/preview and falls back to preview for everything
   * else, so a magic it does not name (the Leios magic-164 "musashi" testnet) used to be answered
   * with preview's 2022-10-25. That disagreed with the rest of the node: {@code
   * FullNodeMain.networkSystemStart(164)} is deliberately empty and falls through to the loaded
   * {@code shelley-genesis.json}, so the slot clock, the forge and the leadership schedule all ran
   * on the real instant while only this N2C reply did not — and a {@code cardano-cli} derives
   * {@code syncProgress} and slot→time from this reply.
   *
   * <p>Re-pinning a literal would not hold: musashi respins roughly every two weeks. The genesis is
   * the only source that stays correct across a respin. For the named public networks the table
   * remains authoritative and callers pass {@code null} — a real mainnet/preprod genesis carries
   * the Byron-era systemStart, which must NOT override the Shelley-anchored table value.
   */
  private final Long systemStartMs;

  /**
   * WS91: the epoch schedule for a magic {@link EpochSchedule#forMagic} does not name — see {@link
   * #epochSchedule()}. {@code null} for the named public networks (and for a caller that has no
   * genesis to offer), where the per-magic table is authoritative.
   */
  private final EpochSchedule epochScheduleOverride;

  /**
   * Forecast-horizon {@code safeFromTip} ({@code ceiling(3k/f)}) for a magic the named tables do
   * not cover. {@code null} keeps the historical preview constant {@code 25_920}.
   */
  private final Long safeFromTipSlots;

  /**
   * Shelley-onward slot length in milliseconds for that same magic. {@code null} keeps {@code
   * 1_000}.
   */
  private final Long shelleySlotLengthMs;

  /**
   * The loaded {@code shelley-genesis.json}, when the caller has one — {@code null} for the named
   * public networks (and for callers with no genesis to offer), where the {@code
   * GenesisConfigConstants} table stays authoritative for {@code GetGenesisConfig}.
   */
  private final ShelleyGenesis shelleyGenesis;

  /**
   * The Leios generation of the network, read only for a parameter array whose shape exists in one
   * generation alone: the 54-entry rc-2026w41 Dijkstra array is served in its stock form only from
   * {@link LeiosPrototype#W42} ({@link #protocolParameters()}). Defaults to the armed generation.
   */
  private final Supplier<LeiosPrototype> generation;

  /**
   * HC22: the NodeToClient version the connection negotiated (16..24). It selects the {@code
   * GetGenesisConfig} encoding: V16..V20 map to {@code ShelleyNodeToClientVersion8..12}, which get
   * {@code LegacyShelleyGenesis}; V21..V24 map to {@code 13..16} (ouroboros-consensus {@code
   * 0ce94ef21} {@code Cardano/Node.hs:448-458}, {@code Shelley/Ledger/Query.hs:1113-1125}). A
   * dispatcher no connection has versioned answers as the newest version.
   */
  private final int nodeToClientVersion;

  /** HC22: the first NodeToClient version whose Shelley query version is 13 (V21). */
  private static final int FIRST_SHELLEY_V13_VERSION = 21;

  /** A stub node (genesis tip, empty UTxO, default pparams). */
  public LocalStateQueryDispatcher(long networkMagic) {
    this(networkMagic, NodeQueryState.GENESIS);
  }

  /**
   * Serve from {@code state} — a chain-following / snapshot-loaded node's real tip/UTxO/pparams —
   * with the era fixed to Conway.
   */
  public LocalStateQueryDispatcher(long networkMagic, NodeQueryState state) {
    this(networkMagic, state, () -> Era.CONWAY);
  }

  /**
   * As above, with the current era tracked from the followed tip ({@code currentEra}) so the node
   * serves {@code GetCurrentEra} and era-tagged {@code QueryIfCurrent} for the live era — Dijkstra
   * once the chain has crossed the hard fork.
   */
  public LocalStateQueryDispatcher(
      long networkMagic, NodeQueryState state, Supplier<Era> currentEra) {
    this(networkMagic, state, currentEra, null);
  }

  /**
   * As above, with an explicit genesis {@code systemStart} (epoch-millis) for a network the {@link
   * SlotTime#forNetwork} magic table does not name — see {@link #systemStartMs}. Pass {@code null}
   * for the named public networks, where the table is authoritative.
   */
  public LocalStateQueryDispatcher(
      long networkMagic, NodeQueryState state, Supplier<Era> currentEra, Long systemStartMs) {
    this(networkMagic, state, currentEra, systemStartMs, null);
  }

  /**
   * As above, with an explicit genesis-derived {@code epochScheduleOverride} (WS91) for a magic
   * {@link EpochSchedule#forMagic} does not name — {@code forMagic} → {@code networkName} only
   * names preprod/mainnet/preview and silently falls back to preview's table entry for every other
   * magic (a from-genesis devnet like magic-164 respins roughly every two weeks, so that fallback
   * goes stale the moment the net is re-created — the same bug class WS90 found at {@code
   * GovernanceBoot}, applied here to every reply this dispatcher derives from an epoch schedule:
   * {@code GetEpochNo}, {@code GetGenesisConfig}'s {@code sgEpochLength}, and {@code
   * GetEraHistory}'s era {@code epochSize}). Pass {@code null} for the named public networks (and
   * when the caller has no genesis to offer), where the per-magic table is authoritative.
   */
  public LocalStateQueryDispatcher(
      long networkMagic,
      NodeQueryState state,
      Supplier<Era> currentEra,
      Long systemStartMs,
      EpochSchedule epochScheduleOverride) {
    this(
        networkMagic,
        state,
        currentEra,
        systemStartMs,
        epochScheduleOverride,
        LeiosPrototype::active);
  }

  /**
   * As above, with the genesis forecast-horizon {@code safeFromTip} and Shelley slot length for a
   * magic the named tables do not cover. Either {@code null} keeps the historical constant ({@code
   * 25_920} slots, {@code 1_000} ms).
   */
  public LocalStateQueryDispatcher(
      long networkMagic,
      NodeQueryState state,
      Supplier<Era> currentEra,
      Long systemStartMs,
      EpochSchedule epochScheduleOverride,
      Long safeFromTipSlots,
      Long shelleySlotLengthMs) {
    this(
        networkMagic,
        state,
        currentEra,
        systemStartMs,
        epochScheduleOverride,
        LeiosPrototype::active,
        safeFromTipSlots,
        shelleySlotLengthMs,
        null);
  }

  /**
   * As above, with the loaded {@code shelley-genesis.json} so {@code GetGenesisConfig} answers the
   * network's real genesis constants instead of the {@code GenesisConfigConstants} table. {@code
   * null} keeps the table (the named public networks).
   */
  public LocalStateQueryDispatcher(
      long networkMagic,
      NodeQueryState state,
      Supplier<Era> currentEra,
      Long systemStartMs,
      EpochSchedule epochScheduleOverride,
      Long safeFromTipSlots,
      Long shelleySlotLengthMs,
      ShelleyGenesis shelleyGenesis) {
    this(
        networkMagic,
        state,
        currentEra,
        systemStartMs,
        epochScheduleOverride,
        LeiosPrototype::active,
        safeFromTipSlots,
        shelleySlotLengthMs,
        shelleyGenesis);
  }

  /**
   * As above, with the Leios {@code generation} given rather than read from {@link
   * LeiosPrototype#active()}: package-private, for tests of the generation-selected replies.
   */
  LocalStateQueryDispatcher(
      long networkMagic,
      NodeQueryState state,
      Supplier<Era> currentEra,
      Long systemStartMs,
      EpochSchedule epochScheduleOverride,
      Supplier<LeiosPrototype> generation) {
    this(
        networkMagic,
        state,
        currentEra,
        systemStartMs,
        epochScheduleOverride,
        generation,
        null,
        null,
        null);
  }

  private LocalStateQueryDispatcher(
      long networkMagic,
      NodeQueryState state,
      Supplier<Era> currentEra,
      Long systemStartMs,
      EpochSchedule epochScheduleOverride,
      Supplier<LeiosPrototype> generation,
      Long safeFromTipSlots,
      Long shelleySlotLengthMs,
      ShelleyGenesis shelleyGenesis) {
    this(
        networkMagic,
        state,
        currentEra,
        systemStartMs,
        epochScheduleOverride,
        generation,
        safeFromTipSlots,
        shelleySlotLengthMs,
        shelleyGenesis,
        NodeToClientHandshake.MAX_VERSION);
  }

  private LocalStateQueryDispatcher(
      long networkMagic,
      NodeQueryState state,
      Supplier<Era> currentEra,
      Long systemStartMs,
      EpochSchedule epochScheduleOverride,
      Supplier<LeiosPrototype> generation,
      Long safeFromTipSlots,
      Long shelleySlotLengthMs,
      ShelleyGenesis shelleyGenesis,
      int nodeToClientVersion) {
    this.nodeToClientVersion = nodeToClientVersion;
    this.networkMagic = networkMagic;
    this.state = state;
    this.currentEra = currentEra;
    this.systemStartMs = systemStartMs;
    this.epochScheduleOverride = epochScheduleOverride;
    this.generation = generation;
    this.safeFromTipSlots = safeFromTipSlots;
    this.shelleySlotLengthMs = shelleySlotLengthMs;
    this.shelleyGenesis = shelleyGenesis;
  }

  /**
   * NET3-2: freeze this dispatcher's acquired view for one {@code Acquired} session. The returned
   * dispatcher answers every query of the session from the tip, tip era and (HC5) protocol
   * parameters captured <em>now</em> — so repeated {@code GetChainPoint}/{@code GetChainBlockNo}/
   * {@code GetEpochNo}/{@code GetCurrentPParams} (and the era-gated envelopes) stay mutually
   * consistent while the node adopts blocks, rolls back or enacts — while every other query reads
   * the live state as before. A new per-session instance, so the
   * shared dispatcher behind concurrent N2C connections keeps no session state. The server
   * refreshes it on {@code ReAcquire} and drops it on {@code Release}/{@code Done}.
   */
  @Override
  public LocalStateQueryHandler snapshotForSession() {
    // Capture (era, tip, parameters) atomically between two whole adoptions: without the ordering
    // lock an adoption's store switch (tip already at the new point) could land between the era/
    // tip read and the parameter fold, pinning the old epoch's parameters against the new point
    // (or the reverse). The lock is the same reentrant adoption ordering lock PastPointResolver
    // acquires under, so a fallback acquire already holding it nests without deadlock.
    return adoptionOrdering
        .get()
        .run(
            () -> {
              Era pinnedEra = currentEra.get();
              var tip = state.tip();
              // The snapshot-less parameter source looks up enacted values by the captured tip's
              // slot.
              byte[] pparams =
                  state instanceof ChainNodeQueryState
                      ? state.protocolParametersAtSlot(tip.map(t -> t.point().slotNo()).orElse(0L))
                      : state.protocolParametersCbor();
              return withPastPoints(
                  new LocalStateQueryDispatcher(
                      networkMagic,
                      new PinnedTipState(state, tip, pparams),
                      () -> pinnedEra,
                      systemStartMs,
                      epochScheduleOverride,
                      generation,
                      safeFromTipSlots,
                      shelleySlotLengthMs,
                      shelleyGenesis,
                      nodeToClientVersion));
            });
  }

  private LocalStateQueryDispatcher withPastPoints(LocalStateQueryDispatcher copy) {
    copy.pastPoints = pastPoints;
    copy.adoptionOrdering = adoptionOrdering;
    return copy;
  }

  /**
   * HC22: this dispatcher for a connection that negotiated NodeToClient {@code version}; see
   * {@link #nodeToClientVersion}. The shared dispatcher keeps no per-connection state.
   */
  @Override
  public LocalStateQueryHandler forNodeToClientVersion(int version) {
    if (version < NodeToClientHandshake.MIN_VERSION
        || version > NodeToClientHandshake.MAX_VERSION) {
      throw new IllegalArgumentException("NodeToClient version " + version + " is not served");
    }
    return withPastPoints(
        new LocalStateQueryDispatcher(
            networkMagic,
            state,
            currentEra,
            systemStartMs,
            epochScheduleOverride,
            generation,
            safeFromTipSlots,
            shelleySlotLengthMs,
            shelleyGenesis,
            version));
  }

  /**
   * NET3-2: a {@link NodeQueryState} with the acquired tip frozen — every other query delegates to
   * the live state. Pinning the whole ledger (UTxO overlays, live {@code LedgerState}) is
   * infeasible — those are mutated in place by the follow loop — so only the tip-derived answers
   * (point, block number, epoch number, current era) and, HC5, the protocol parameters are
   * session-stable; content queries (UTxO, stake, pools, proposals) still read the live state.
   * Upstream answers every query of a session from a read-only forker at the acquired point
   * (ouroboros-consensus {@code 0ce94ef21} {@code MiniProtocol/LocalStateQuery/Server.hs:47-81});
   * that residual is HC5's open part. The parameters can be pinned because an enactment replaces
   * the served bytes rather than mutating them ({@link SnapshotNodeQueryState#enact}).
   */
  /**
   * R6/F7: a session pinned at a point. The tip and protocol parameters are the pinned ones;
   * every other query delegates to the wrapped state — which is the pinned past-point copy for a
   * past session and the live state for a tip session. The wrapped past copy carries NO live
   * nonce/op-cert sources (a past copy binds neither), so a past session cannot read the tip at
   * its point against a live η — the pre-fix tear.
   */
  private static final class PinnedTipState implements NodeQueryState {
    private final NodeQueryState live;
    private final Optional<Tip> pinnedTip;
    private final byte[] pinnedProtocolParameters;

    PinnedTipState(NodeQueryState live, Optional<Tip> pinnedTip, byte[] protocolParameters) {
      this.live = live;
      this.pinnedTip = pinnedTip;
      this.pinnedProtocolParameters = protocolParameters;
    }

    @Override
    public Optional<Tip> tip() {
      return pinnedTip;
    }

    @Override
    public LedgerBindLatch ledgerBind() {
      return live.ledgerBind();
    }

    @Override
    public byte[] protocolParametersCbor() {
      return pinnedProtocolParameters;
    }

    /**
     * The session's parameters are frozen at acquire ({@link #protocolParametersCbor}), whatever
     * slot is asked: delegating to the live state would un-pin them. Declared explicitly so the
     * interface default can never be what answers a pinned session by accident.
     */
    @Override
    public byte[] protocolParametersAtSlot(long slot) {
      return pinnedProtocolParameters;
    }

    @Override
    public byte[] utxoByAddressCbor(byte[] addressSetCbor) {
      return live.utxoByAddressCbor(addressSetCbor);
    }

    @Override
    public byte[] utxoByAddressCbor(
        byte[] addressSetCbor, java.util.function.BooleanSupplier clientOpen) {
      return live.utxoByAddressCbor(addressSetCbor, clientOpen);
    }

    @Override
    public byte[] utxoByTxInCbor(byte[] txInSetCbor) {
      return live.utxoByTxInCbor(txInSetCbor);
    }

    @Override
    public byte[] utxoWholeCbor() {
      return live.utxoWholeCbor();
    }

    @Override
    public byte[] delegationsAndRewardsCbor(byte[] stakeCredSetCbor) {
      return live.delegationsAndRewardsCbor(stakeCredSetCbor);
    }

    @Override
    public byte[] stakePoolsCbor() {
      return live.stakePoolsCbor();
    }

    @Override
    public byte[] stakeDelegDepositsCbor(byte[] stakeCredSetCbor) {
      return live.stakeDelegDepositsCbor(stakeCredSetCbor);
    }

    @Override
    public byte[] poolParamsCbor(byte[] poolIdSetCbor) {
      return live.poolParamsCbor(poolIdSetCbor);
    }

    @Override
    public byte[] poolStateCbor(byte[] maybePoolIdSetCbor) {
      return live.poolStateCbor(maybePoolIdSetCbor);
    }

    @Override
    public byte[] stakePoolStateCbor(byte[] maybePoolIdSetCbor, boolean includeDelegators) {
      return live.stakePoolStateCbor(maybePoolIdSetCbor, includeDelegators);
    }

    @Override
    public byte[] leiosCommitteeCbor() {
      return live.leiosCommitteeCbor();
    }

    @Override
    public byte[] stakeSnapshotsCbor(byte[] maybePoolIdSetCbor) {
      return live.stakeSnapshotsCbor(maybePoolIdSetCbor);
    }

    @Override
    public byte[] stakeDistributionCbor() {
      return live.stakeDistributionCbor();
    }

    @Override
    public byte[] stakeDistributionCbor(boolean dijkstra) {
      return live.stakeDistributionCbor(dijkstra);
    }

    @Override
    public byte[] stakeDistributionLegacyCbor() {
      return live.stakeDistributionLegacyCbor();
    }

    @Override
    public byte[] poolDistr2Cbor(byte[] maybePoolIdSetCbor, boolean dijkstra) {
      return live.poolDistr2Cbor(maybePoolIdSetCbor, dijkstra);
    }

    @Override
    public byte[] poolDistr1Cbor(byte[] maybePoolIdSetCbor) {
      return live.poolDistr1Cbor(maybePoolIdSetCbor);
    }

    @Override
    public byte[] voteDelegateesCbor(byte[] stakeCredSetCbor) {
      return live.voteDelegateesCbor(stakeCredSetCbor);
    }

    @Override
    public byte[] proposalsCbor(byte[] govActionIdSetCbor) {
      return live.proposalsCbor(govActionIdSetCbor);
    }

    @Override
    public byte[] ocertCountersCbor() {
      return live.ocertCountersCbor();
    }

    @Override
    public PraosNonces chainNonces() {
      return live.chainNonces();
    }

    @Override
    public byte[] debugEpochStateCbor(boolean dijkstra) {
      return live.debugEpochStateCbor(dijkstra);
    }

    @Override
    public boolean debugEpochStateStreamed(
        boolean dijkstra,
        java.io.OutputStream out,
        java.util.function.BooleanSupplier clientOpen) {
      return live.debugEpochStateStreamed(dijkstra, out, clientOpen);
    }
  }

  /** The epoch schedule this dispatcher derives GetEpochNo/GetGenesisConfig/GetEraHistory from. */
  private EpochSchedule epochSchedule() {
    return epochScheduleOverride != null
        ? epochScheduleOverride
        : EpochSchedule.forMagic(networkMagic);
  }

  /**
   * N2C27-1: read a query tag as an unsigned 64-bit CBOR uint and narrow it only when it fits an
   * {@code int}. A bare {@code (int)} cast lets a high-bit tag such as {@code (1L << 32) | 3} alias
   * a valid tag; that aliasing is rejected here instead.
   */
  private static int readBoundedTag(CborReader r) {
    long raw = r.readUInt();
    if (Long.compareUnsigned(raw, Integer.MAX_VALUE) > 0) {
      throw new IllegalArgumentException("query tag out of range: " + Long.toUnsignedString(raw));
    }
    return (int) raw;
  }

  /** N2C27-1: require an exact array arity, so trailing items cannot hide inside the envelope. */
  private static void requireLen(long actual, long expected, String what) {
    if (actual != expected) {
      throw new IllegalArgumentException(what + " is length " + actual + ", not " + expected);
    }
  }

  /** The ledger-bind latch of the state this dispatcher serves from (ZD82). */
  public LedgerBindLatch ledgerBind() {
    return state.ledgerBind();
  }

  /** The connection-open probe of the query being answered on this thread (ZD82 park). */
  private static final ThreadLocal<java.util.function.BooleanSupplier> CONNECTION_OPEN =
      new ThreadLocal<>();

  @Override
  public byte[] answer(byte[] queryCbor, java.util.function.BooleanSupplier connectionOpen) {
    java.util.function.BooleanSupplier previous = CONNECTION_OPEN.get();
    CONNECTION_OPEN.set(connectionOpen);
    try {
      return answer(queryCbor);
    } finally {
      if (previous == null) {
        CONNECTION_OPEN.remove();
      } else {
        CONNECTION_OPEN.set(previous);
      }
    }
  }

  @Override
  public byte[] answer(byte[] queryCbor) {
    CborReader r = new CborReader(MemorySegment.ofArray(queryCbor));
    long outerLen = r.readArrayHeader();
    int tag = readBoundedTag(r);
    byte[] response =
        switch (tag) {
          case 1 -> {
            requireLen(outerLen, 1, "GetSystemStart");
            yield systemStart();
          }
          case 2 -> {
            requireLen(outerLen, 1, "GetChainBlockNo");
            yield chainBlockNo();
          }
          case 3 -> {
            requireLen(outerLen, 1, "GetChainPoint");
            yield chainPoint();
          }
          case 0 -> {
            requireLen(outerLen, 2, "BlockQuery");
            yield blockQuery(r);
          }
          default ->
              throw new UnsupportedOperationException("unsupported top-level query tag " + tag);
        };
    if (r.hasRemaining()) {
      throw new IllegalArgumentException("trailing bytes in LocalStateQuery query");
    }
    return response;
  }

  /**
   * The streamed answer (R4/B2): only the tag-8 epoch-state reply streams; every other query
   * returns false without writing anything, and the server falls back to {@link #answer}. The
   * shape recognition mirrors {@link #queryIfCurrent} + {@link #getCbor} exactly (same envelope,
   * same era gate, same ledger park); any deviation falls back so the materialised path keeps
   * producing its exact reply or refusal.
   */
  @Override
  public boolean answerTo(
      byte[] queryCbor,
      java.io.OutputStream out,
      java.util.function.BooleanSupplier connectionOpen) {
    java.util.function.BooleanSupplier previous = CONNECTION_OPEN.get();
    CONNECTION_OPEN.set(connectionOpen);
    try {
      return answerToInner(queryCbor, out, connectionOpen);
    } finally {
      if (previous == null) {
        CONNECTION_OPEN.remove();
      } else {
        CONNECTION_OPEN.set(previous);
      }
    }
  }

  private boolean answerToInner(
      byte[] queryCbor,
      java.io.OutputStream out,
      java.util.function.BooleanSupplier connectionOpen) {
    CborReader r = new CborReader(MemorySegment.ofArray(queryCbor));
    int recognisedEra = -1;
    try {
      long outerLen = r.readArrayHeader();
      if (outerLen != 2 || readBoundedTag(r) != 0) {
        return false;
      }
      long armLen = r.readArrayHeader();
      if (armLen != 2 || readBoundedTag(r) != 0) {
        return false;
      }
      long nsLen = r.readArrayHeader();
      if (nsLen != 2) {
        return false;
      }
      long rawEra = r.readUInt();
      if (Long.compareUnsigned(rawEra, LAST_ERA_INDEX) > 0) {
        return false;
      }
      int eraIndex = (int) rawEra;
      Era queried = Era.forTelescopeIndex(eraIndex).orElseThrow();
      if (!servesEra(queried, currentEra.get())) {
        return false;
      }
      long innerLen = r.readArrayHeader();
      if (readBoundedTag(r) != 9 || innerLen != 2) {
        return false;
      }
      byte[] innerQueryCbor = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
      if (r.hasRemaining()) {
        return false;
      }
      CborReader inner = new CborReader(MemorySegment.ofArray(innerQueryCbor));
      long innerQueryLen = inner.readArrayHeader();
      if (innerQueryLen != 1 || readBoundedTag(inner) != 8) {
        return false;
      }
      if (inner.hasRemaining()) {
        return false;
      }
      recognisedEra = eraIndex;
    } catch (RuntimeException notTag8) {
      // Not the tag-8 shape (or not decodable as one): the materialised path answers it —
      // with its result, era mismatch, or exact refusal — instead.
      return false;
    }
    parkUntilLedgerBound(8);
    return debugEpochStateTo(recognisedEra == DIJKSTRA_ERA_INDEX, out, connectionOpen);
  }

  /**
   * Dispatch a HardFork block query: {@code [0, ns]} QueryIfCurrent / {@code [1, q, era]}
   * QueryAnytime / {@code [2, hfq]} QueryHardFork (ouroboros-consensus {@code 0ce94ef21} {@code
   * SerialiseNodeToClient.hs:458-479}).
   */
  private byte[] blockQuery(CborReader r) {
    long outerLen = r.readArrayHeader();
    int arm = readBoundedTag(r);
    return switch (arm) {
      case 0 -> {
        requireLen(outerLen, 2, "HardFork block query");
        yield queryIfCurrent(r);
      }
      case 1 -> {
        requireLen(outerLen, 3, "QueryAnytime");
        yield queryAnytime(r);
      }
      case 2 -> {
        requireLen(outerLen, 2, "HardFork block query");
        yield queryHardFork(r);
      }
      default -> {
        requireLen(outerLen, 2, "HardFork block query");
        throw new UnsupportedOperationException("unsupported HardFork query arm " + arm);
      }
    };
  }

  /**
   * HC79: {@code QueryAnytime}: {@code [0]} GetEraStart, then the era index ({@code Ledger/Query.hs
   * :538-550}, {@code SingleEraBlock.hs:173-179}). The result is a bare {@code Maybe Bound}
   * ({@code :552-553}): the start of a past or the current era; {@code Nothing} for a later era.
   * Upstream answers the next era with its start once the ledger knows the transition ({@code
   * :484-495}); bean does not track a scheduled transition and answers {@code Nothing} for it, which
   * is the upstream answer until a hard fork is confirmed. The starts come from {@link EraStarts};
   * an era whose start is not known for this network ends the exchange, as before.
   */
  private byte[] queryAnytime(CborReader r) {
    long qLen = r.readArrayHeader();
    requireLen(qLen, 1, "QueryAnytime");
    int q = readBoundedTag(r);
    if (q != 0) {
      throw new IllegalArgumentException("QueryAnytime: invalid tag " + q);
    }
    long rawEra = r.readUInt();
    if (Long.compareUnsigned(rawEra, LAST_ERA_INDEX) > 0) {
      throw new IllegalArgumentException(
          "EraIndex: invalid index " + Long.toUnsignedString(rawEra));
    }
    int era = (int) rawEra;
    if (era > currentEra.get().telescopeIndex()) {
      return new byte[] {(byte) 0x80}; // Nothing
    }
    long[] start = EraStarts.start(networkMagic, era);
    if (start == null) {
      throw new UnsupportedOperationException(
          "GetEraStart: the start of era " + era + " on network magic " + networkMagic
              + " is not known to this node");
    }
    CborWriter w = new CborWriter().writeArrayHeader(1).writeArrayHeader(3); // Just Bound
    writeBoundTimeSeconds(w, start[0]);
    return w.writeUInt(start[1]).writeUInt(start[2]).toByteArray();
  }

  /**
   * {@code QueryIfCurrent}: {@code [2, eraIndex, innerEraQuery]} — an era-specific (Conway) query.
   * The inner Shelley query is {@code [2, 6, addrs]} GetUTxOByAddress / {@code [2, 15, txins]}
   * GetUTxOByTxIn / {@code [1, 7]} GetUTxOWhole / {@code [2, 10, creds]}
   * GetFilteredDelegationsAndRewardAccounts / {@code [1, 16]} GetStakePools / {@code [2, 22,
   * creds]} GetStakeDelegDeposits / {@code [2, 17, poolIds]} GetStakePoolParams / {@code [1, 37]}
   * GetStakeDistribution2 / {@code [2, 28, creds]} GetFilteredVoteDelegatees / {@code [2, 31,
   * gids]} GetProposals / {@code [2, 9, inner]} GetCBOR (wrapping {@code GetPoolState} 19 / {@code
   * GetStakeSnapshots} 20 / {@code GetPoolDistr2} 36 / {@code DebugChainDepState} 13) / {@code [1,
   * 3]} GetCurrentPParams /
   * {@code [1, 1]} GetEpochNo / {@code [1, 11]} GetGenesisConfig / {@code [3, 40, maybeSet, bool]}
   * GetStakePoolState and {@code [1, 41]} GetLeiosCommittee, the last two only while the armed
   * generation is at least W42. Results carry the current-era success envelope {@code [1, result]}
   * (encodeEitherMismatch Right with the HardFork enabled).
   *
   * <p>HC4: a query of the ledger's own era is served. A query of another era gets the era-mismatch
   * result in band, as upstream's {@code interpretQueryIfCurrent} answers {@code Left
   * MismatchEraInfo} (ouroboros-consensus {@code 0ce94ef21} {@code
   * HardFork/Combinator/Ledger/Query.hs:365-387}, encoded by {@code encodeEitherMismatch}, {@code
   * Serialisation/Common.hs:530-559}). Only with the escape hatch ({@link #strictEraMatch} off) are
   * Conway (6) and Dijkstra (7) queries served on a ledger of the other era (#99; Dijkstra reuses
   * the Conway query surface). Only an era index past Dijkstra, or an inner query the era's decoder
   * rejects, ends the exchange, as a decode failure does upstream.
   */
  private byte[] queryIfCurrent(CborReader r) {
    long nsLen = r.readArrayHeader(); // [eraIndex, innerEraQuery]  (encodeNS)
    requireLen(nsLen, 2, "QueryIfCurrent");
    long rawEra = r.readUInt();
    if (Long.compareUnsigned(rawEra, LAST_ERA_INDEX) > 0) {
      throw new IllegalArgumentException(
          "QueryIfCurrent era index " + Long.toUnsignedString(rawEra) + " is past Dijkstra (7)");
    }
    int eraIndex = (int) rawEra;
    Era queried = Era.forTelescopeIndex(eraIndex).orElseThrow();
    Era ledger = currentEra.get();
    if (!servesEra(queried, ledger)) {
      requireDecodableEraQuery(r, queried);
      return eraMismatch(queried, ledger);
    }
    long innerLen = r.readArrayHeader(); // inner Shelley query: [tag] or [tag, arg]
    int tag = readBoundedTag(r);
    // Tags 40 and 41 exist on the V23/V24 query surface (ouroboros-consensus 840e789b
    // + #2612 for V24,
    // Shelley/Ledger/Query.hs:332-341, :833-836, :917-921). blockQueryIsSupportedOnVersion is
    // const True for both at that pin (:528-531): the prototype only negotiates
    // ShelleyNodeToClientVersion15, and support on a version is a client-side check upstream, so
    // the negotiated version (HC22) does not gate them. A generation below W42 keeps the refusal
    // — except NONE: since cardano-node 12.0.0 (#2612/#6822) the V24 tags are served by a flagless
    // released follower too, and an unarmed generation is exactly that follower.
    if ((tag == 40 || tag == 41) && !servesLeiosCommitteeQueries()) {
      throw new UnsupportedOperationException(
          "Conway query tag " + tag + " needs a loaded ledger (not yet served)");
    }
    byte[] arg;
    boolean includeDelegators = false;
    if (tag == 40) {
      if (innerLen != 3) {
        throw new UnsupportedOperationException(
            "GetStakePoolState is [40, maybe-set, bool], not length " + innerLen);
      }
      arg = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
      includeDelegators = r.readBool();
    } else if (tag == 41) {
      if (innerLen != 1) {
        throw new UnsupportedOperationException(
            "GetLeiosCommittee is [41], not length " + innerLen);
      }
      arg = null;
    } else {
      // N2C27-1: no-arg queries are exactly [tag], one-arg queries exactly [tag, arg] — any
      // other arity is a malformed envelope, not a query with extra items to skip.
      switch (tag) {
        case 0, 1, 3, 5, 7, 11, 13, 16, 37 -> {
          requireLen(innerLen, 1, "Conway query tag " + tag);
          arg = null;
        }
        case 6, 9, 10, 15, 17, 22, 28, 31 -> {
          requireLen(innerLen, 2, "Conway query tag " + tag);
          arg = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
        }
        default -> arg = innerLen >= 2 ? r.readRawItem().toArray(ValueLayout.JAVA_BYTE) : null;
      }
    }
    parkUntilLedgerBound(tag);
    byte[] result =
        switch (tag) {
          case 3 -> protocolParameters(); // GetCurrentPParams
          // GetLedgerTip (no arg, HC23) — the served ledger's tip point, encodePoint (consensus
          // 0ce94ef21 Shelley/Ledger/Query.hs:943, :1007). bean serves the ledger at the (acquired)
          // chain tip, so it is that tip's point.
          case 0 -> chainPoint();
          // GetEpochNo (no arg) — the current epoch (bare EpochNo, a uint). `query
          // leadership-schedule` fires this after era/pparams/protocol-state/era-history.
          case 1 -> epochNo();
          // GetUTxOWhole (no arg, tag 7) — the *entire* UTxO, e.g. bare `cardano-cli query utxo`
          // with no --address/--tx-in filter. Same map shape as the filtered forms below; an
          // unfunded / no-ledger node (or one that does not expose a whole-UTxO source) answers
          // empty, same as the filtered queries.
          case 7 -> utxoOrEmpty(state.utxoWholeCbor());
          // GetGenesisConfig (no arg) — the network's genesis constants (systemStart, k, KES
          // period/evolutions, …). `query kes-period-info` fires this to compute the operational
          // certificate's KES interval/expiry independently of any loaded ledger state.
          case 11 -> genesisConfig();
          // GetUTxOByAddress / GetUTxOByTxIn: the node's UTxO at the queried addresses/inputs (a
          // synced node), else an empty map — what an unfunded / no-ledger node holds.
          // The connection probe lets a full by-address scan be skipped for a client that has
          // gone (LSQ collapse 2026-11-14: scans kept running for clients long disconnected).
          case 6 -> utxoOrEmpty(state.utxoByAddressCbor(arg, CONNECTION_OPEN.get()));
          case 15 -> utxoOrEmpty(state.utxoByTxInCbor(arg));
          // GetFilteredDelegationsAndRewardAccounts — `transaction build` / `query stake-address-
          // info` issues this for a tx with stake certs/withdrawals, to learn whether the stake
          // credentials are already registered (so it can size the key deposit) and their reward
          // balances. The result is [delegations, rewardAccounts] (two maps keyed by credential).
          case 10 -> delegationsAndRewardsOrEmpty(state.delegationsAndRewardsCbor(arg));
          // GetStakePools (no arg) — `query stake-pools`. Result is set<bytes28> (pool key hashes).
          case 16 -> stakePoolsOrEmpty(state.stakePoolsCbor());
          // GetStakeDelegDeposits — `transaction build` / `query stake-address-info` issues this to
          // size the stake-deposit refund. Result is map<credential, coin> (the deposit per
          // registered queried credential); empty means none registered.
          case 22 -> stakeDelegDepositsOrEmpty(state.stakeDelegDepositsCbor(arg));
          // GetStakePoolParams — `query pool-params`. Result is map<poolId, StakePoolParams>.
          case 17 -> poolParamsOrEmpty(state.poolParamsCbor(arg));
          // GetStakeDistribution2 — `query stake-distribution` (modern; tag 5 deprecated). Result
          // is core PoolDistr = [map<poolId, IndividualPoolStake>, totalActiveStake]. The row shape
          // is era-version-gated (cardano-ledger a8202cd7f3 PoolDistr.hs:89-96): below version 12
          // (Conway) every row is 3 fields; at 12 (Dijkstra) every row is 4 fields, with SNothing
          // as 80. eraIndex is this query's own envelope arm. Tag 36 (GetPoolDistr2, the API form
          // with the set-snapshot source) is served under GetCBOR (case 9) below.
          case 37 -> poolDistrOrEmpty(state.stakeDistributionCbor(eraIndex == DIJKSTRA_ERA_INDEX));
          // CN60: DebugChainDepState served directly ([2, era, [13]], decodeShelleyQuery (1, 13)):
          // the bare ChainDepState, not the GetCBOR mkSerialised bytestring of the [9, [13]] form.
          case 13 -> protocolStateBytes();
          // GetStakeDistribution (tag 5, deprecated) — older cardano-cli versions (10.x) send
          // this for `query stake-distribution`. Upstream (0ce94ef21 Shelley/Ledger/Query.hs:
          // 164-165, :950) decodes (1, 5) as GetStakeDistribution, whose result type is the
          // consensus-copy PoolDistr — a BARE map poolId → [stake, vrf], no trailing total
          // (Shelley/Ledger/Query/Types.hs:32-37, :46-52, :63-67) — while GetStakeDistribution2's
          // result is the ledger SL.PoolDistr 2-list (:365-366). NOT identical shapes: verified
          // against a stock cardano-node 11.0.1 oracle (bare `a3 ...` map, accepted by cli 10.x
          // where the `82 ...` 2-list is rejected). See StakingQueryCodec#encodeLegacyPoolDistr.
          case 5 -> legacyPoolDistrOrEmpty(state.stakeDistributionLegacyCbor());
          // GetFilteredVoteDelegatees — the 3rd query `query stake-address-info` fires (Conway).
          // The
          // result is map<credential, DRep> (the vote delegatee per stake cred). A populated reply
          // comes from the query source; an empty map is the missing-source fallback (an unsynced
          // node, or queried creds with no delegatee — the common case), which `query
          // stake-address-info` accepts (see NodeQueryState).
          case 28 -> voteDelegateesOrEmpty(state.voteDelegateesCbor(arg));
          // GetProposals — the 4th query `query stake-address-info` fires (Conway), to size the
          // gov-
          // action-deposit column. The result is seq<GovActionState>. A populated reply comes from
          // the query source; an empty sequence is the missing-source fallback — a shape-correct
          // reply the cli accepts.
          case 31 -> proposalsOrEmpty(state.proposalsCbor(arg));
          // GetStakePoolState (40) and GetLeiosCommittee (41). Refused above unless the armed
          // generation is at least W42. A null reader answer is the same refusal as an unsupported
          // tag: bean has not read a committee or a pool row, and an empty map would tell the
          // client that the committee and the pools are empty.
          case 40 -> requireLedgerAnswer(state.stakePoolStateCbor(arg, includeDelegators), tag);
          case 41 -> requireLedgerAnswer(state.leiosCommitteeCbor(), tag);
          // GetCBOR — `query pool-state` (19) / `query stake-snapshot` (20) / `query
          // leadership-schedule --current`'s pool distribution (36) are wrapped in GetCBOR;
          // the inner query is the arg, and the result is a CBOR bytestring (mkSerialised).
          case 9 -> getCbor(arg, eraIndex == DIJKSTRA_ERA_INDEX);
          default ->
              throw new UnsupportedOperationException(
                  "Conway query tag " + tag + " needs a loaded ledger (not yet served)");
        };
    // QueryIfCurrent success (current era) = [result] (array(1): stock golden
    // Result_Conway_EpochNo is 810a).
    byte[] response = new byte[1 + result.length];
    response[0] = (byte) 0x81;
    System.arraycopy(result, 0, response, 1, result.length);
    return response;
  }

  /** Logged once: the first Conway/Dijkstra query answered on a ledger of another era. */
  private static final java.util.concurrent.atomic.AtomicBoolean CROSS_ERA_LOGGED =
      new java.util.concurrent.atomic.AtomicBoolean();

  /**
   * HC4: whether a {@code QueryIfCurrent} of {@code queried} is answered from this node's state on
   * a ledger in {@code ledger}; otherwise it gets the era-mismatch reply. LF2 (gate G2): a process
   * that does not run the Dijkstra era (--leios off) refuses an era-7 query by name (counted) — as
   * the mismatch reply, which is how upstream refuses a query of an era its ledger is not in.
   */
  private static boolean servesEra(Era queried, Era ledger) {
    if (queried == Era.DIJKSTRA) {
      try {
        DijkstraIntake.admit(
            DijkstraIntake.Intake.LOCAL_STATE_QUERY,
            Era.DIJKSTRA,
            () -> "QueryIfCurrent era " + DIJKSTRA_ERA_INDEX);
      } catch (DijkstraIntake.Refused refused) {
        return false;
      }
    }
    if (queried == ledger) {
      return true;
    }
    if (strictEraMatch || (queried != Era.CONWAY && queried != Era.DIJKSTRA)) {
      return false;
    }
    CROSS_ERA_ANSWERS.incrementAndGet();
    if (CROSS_ERA_LOGGED.compareAndSet(false, true)) {
      System.getLogger(LocalStateQueryDispatcher.class.getName())
          .log(
              System.Logger.Level.INFO,
              "n2c lsq: answering a "
                  + queried.displayName()
                  + " query on a "
                  + ledger.displayName()
                  + " ledger (a stock node answers an era mismatch; logged once;"
                  + " -Dcardano.bean.n2c.strictEraMatch=false is set)");
    }
    return true;
  }

  /**
   * HC4: the era-mismatch result, {@code encodeEitherMismatch}'s {@code Left}: a length-2 array of
   * two {@code encodeNS} pairs {@code [index, eraName]}, the query's era first and the ledger's
   * second (ouroboros-consensus {@code 0ce94ef21} {@code Serialisation/Common.hs:547-559}, {@code
   * AcrossEras.hs:128-136}; the names are {@code singleEraName}, the ledger's {@code eraName}).
   */
  private static byte[] eraMismatch(Era queried, Era ledger) {
    // issue#1: one encoder for both era-mismatch replies (this one and LocalTxSubmission's
    // HardForkApplyTxErrWrongEra), byte-exact with upstream's ApplyTxErr_WrongEra* goldens.
    return com.zw3rk.bean.ledger.conway.HardForkApplyTxErrCodec.encodeWrongEra(
        queried.telescopeIndex(), ledger.telescopeIndex());
  }

  /**
   * HC4: consume the inner query of a {@code QueryIfCurrent} that gets the mismatch reply, failing
   * as upstream's decoder does on one it rejects: Byron's is the bare word {@code 0} ({@code
   * GetUpdateInterfaceState}, {@code Byron/Ledger/Ledger.hs:559-564}); every Shelley-based era uses
   * {@code decodeShelleyQuery} ({@code Shelley/Ledger/Query.hs:916-990}). The arguments are skipped
   * as CBOR items, not decoded.
   */
  private void requireDecodableEraQuery(CborReader r, Era era) {
    if (era == Era.BYRON) {
      if (r.readUInt() != 0) {
        throw new IllegalArgumentException("Byron query: invalid tag");
      }
      return;
    }
    requireDecodableShelleyQuery(r, era.telescopeIndex() >= CONWAY_ERA_INDEX);
  }

  /**
   * Whether tags 40/41 are served at the armed generation: every Leios generation from W42 on,
   * and {@code NONE} — the flagless released-12.0.0 follower (cardano-node #2612 advertises the
   * V24 tags without experimental flags; #6822 un-gates PV12).
   */
  private boolean servesLeiosCommitteeQueries() {
    LeiosPrototype gen = generation.get();
    return gen == LeiosPrototype.NONE || gen.atLeast(LeiosPrototype.W42);
  }

  /** {@code decodeShelleyQuery}'s {@code (len, tag)} table; {@code conway} = {@code requireCG}. */
  private void requireDecodableShelleyQuery(CborReader r, boolean conway) {
    long len = r.readArrayHeader();
    int tag = readBoundedTag(r);
    boolean known =
        switch ((int) Math.min(len, 9)) {
          case 1 ->
              switch (tag) {
                case 0, 1, 3, 4, 5, 7, 8, 11, 12, 13, 14, 16, 18, 24, 29, 34, 37, 38 -> true;
                case 23, 32, 33 -> conway;
                case 41 -> conway && servesLeiosCommitteeQueries();
                default -> false;
              };
          case 2 ->
              switch (tag) {
                case 2, 6, 9, 10, 15, 17, 19, 20, 21, 22, 34, 36 -> true;
                case 25, 26, 28, 30, 31, 35, 39 -> conway;
                default -> false;
              };
          case 3 -> tag == 40 && conway && servesLeiosCommitteeQueries();
          case 4 -> tag == 27 && conway;
          default -> false;
        };
    if (!known) {
      throw new IllegalArgumentException(
          "decodeShelleyQuery: invalid (len, tag) = (" + len + ", " + tag + ")");
    }
    if (len == 2 && tag == 9) {
      requireDecodableShelleyQuery(r, conway); // GetCBOR wraps a whole query
    } else if (len == 2 && tag == 34) {
      if (Long.compareUnsigned(r.readUInt(), 1) > 0) {
        throw new IllegalArgumentException("GetLedgerPeerSnapshot: invalid peer kind");
      }
    } else {
      for (long i = 1; i < len; i++) {
        r.skipValue();
      }
    }
  }

  /** Longest a parked query waits for the boot to bind the ledger; then it answers as before. */
  private static final long PARK_MAX_NANOS =
      java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(
          Long.getLong("cardano.bean.n2c.parkUntilLedgerMs", 1_800_000L));

  /** How often a parked query checks that its client connection is still open (ZD82). */
  private static final long PARK_SLICE_NANOS =
      java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(
          Long.getLong("cardano.bean.n2c.parkSliceMs", 1_000L));

  /**
   * ZD82: the tags whose answer is read from the ledger the boot binds in stages 5 to 8 (stake
   * addresses, pools, deposits, vote delegation, proposals, the stake distribution and the Leios
   * tags 40/41; the GetCBOR-wrapped pool-state, stake-snapshot and pool-distribution queries park
   * in {@link #getCbor}).
   */
  private static boolean needsBoundLedger(int tag) {
    return switch (tag) {
      case 8, 10, 16, 17, 22, 28, 31, 37, 40, 41 -> true;
      default -> false;
    };
  }

  /**
   * {@code DebugEpochState} (tag 8): serve the splice. The splice refuses fail-closed (its
   * {@code Unservable} naming the first missing input) instead of fabricating a partial epoch
   * state; the refusal propagates like the previous unwired arm.
   */
  /**
   * R4 admission: one tag-8 assembly at a time per process. Sessions arrive on fresh
   * dispatcher instances ({@link #snapshotForSession}), so the flag is static — a second
   * concurrent tag-8 (another connection, or a retrying client) refuses fail-closed instead
   * of doubling a GB-scale assembly next to the forging thread. Released in {@code finally},
   * so a refusal or a crash never wedges later queries.
   */
  private static final AtomicBoolean TAG8_IN_FLIGHT = new AtomicBoolean();

  /**
   * R7/N3: test-only reset for the single-flight gate ({@code Tag8SingleFlightTest} drives the
   * flag directly instead of poking the static through reflection).
   */
  static void resetTag8InFlightForTests() {
    TAG8_IN_FLIGHT.set(false);
  }

  /** R7/N3: test-only arm for the single-flight gate (see {@link #resetTag8InFlightForTests}). */
  static void armTag8InFlightForTests() {
    TAG8_IN_FLIGHT.set(true);
  }

  private byte[] debugEpochState(boolean dijkstra) {
    if (!TAG8_IN_FLIGHT.compareAndSet(false, true)) {
      throw new DebugEpochStateSplice.Unservable("tag 8 already running (single-flight)");
    }
    // R4 forge yield: the assembly walks the whole UTxO on this N2C worker; run it at the
    // lowest priority (best-effort — the host scheduler decides) and restore afterwards, so a
    // tag-8 cannot starve block production on a forging node.
    Thread self = Thread.currentThread();
    int savedPriority = self.getPriority();
    boolean lowered = false;
    if (savedPriority > Thread.MIN_PRIORITY) {
      self.setPriority(Thread.MIN_PRIORITY);
      lowered = true;
    }
    try {
      byte[] out = state.debugEpochStateCbor(dijkstra);
      if (out == null) {
        throw new DebugEpochStateSplice.Unservable("tag 8 needs snapshot query state");
      }
      return out;
    } finally {
      if (lowered) {
        self.setPriority(savedPriority);
      }
      TAG8_IN_FLIGHT.set(false);
    }
  }

  /**
   * The streamed tag-8: same admission (single-flight), priority dip and forge yield as {@link
   * #debugEpochState}, but the reply streams with bounded heap through {@code out} (the full
   * {@code [4, result]} message, framing included). Returns false without writing anything when
   * the state has no streamed form (the caller falls back to {@link #answer}).
   */
  private boolean debugEpochStateTo(
      boolean dijkstra,
      java.io.OutputStream out,
      java.util.function.BooleanSupplier clientOpen) {
    if (!TAG8_IN_FLIGHT.compareAndSet(false, true)) {
      throw new DebugEpochStateSplice.Unservable("tag 8 already running (single-flight)");
    }
    Thread self = Thread.currentThread();
    int savedPriority = self.getPriority();
    boolean lowered = false;
    if (savedPriority > Thread.MIN_PRIORITY) {
      self.setPriority(Thread.MIN_PRIORITY);
      lowered = true;
    }
    try {
      return state.debugEpochStateStreamed(dijkstra, out, clientOpen);
    } finally {
      if (lowered) {
        self.setPriority(savedPriority);
      }
      TAG8_IN_FLIGHT.set(false);
    }
  }

  /**
   * ZD82: a ledger-backed query that arrives before the boot has bound the ledger waits for it
   * instead of being answered from nothing (an empty "unregistered", or the tag 40/41 refusal that
   * closes the connection). It is answered when the bind resolves; after {@link #PARK_MAX_NANOS}
   * it falls through to the previous answer. Queries that need no ledger are never parked.
   */
  private void parkUntilLedgerBound(int tag) {
    LedgerBindLatch bind = state.ledgerBind();
    if (!(needsBoundLedger(tag) || tag == 19 || tag == 20 || tag == 36) || !bind.isPending()) {
      return;
    }
    System.getLogger(LocalStateQueryDispatcher.class.getName())
        .log(
            System.Logger.Level.INFO,
            "N2C query parked until ledger-state: Conway query tag "
                + tag
                + " arrived before the ledger was bound (answered when the boot binds it, at"
                + " most "
                + java.util.concurrent.TimeUnit.NANOSECONDS.toMinutes(PARK_MAX_NANOS)
                + " min)");
    // Wait in short slices and stop as soon as the client connection is gone (the mux closes an
    // idle one after 300 s): a dead client must not keep its server thread and N2C connection
    // slot until the bind or PARK_MAX_NANOS, or retrying clients exhaust the 64-slot cap.
    java.util.function.BooleanSupplier open = CONNECTION_OPEN.get();
    long deadline = System.nanoTime() + PARK_MAX_NANOS;
    while (true) {
      long left = deadline - System.nanoTime();
      if (left <= 0) {
        return;
      }
      if (bind.awaitResolved(Math.min(left, PARK_SLICE_NANOS))) {
        return;
      }
      if (Thread.currentThread().isInterrupted()) {
        return;
      }
      if (open != null && !open.getAsBoolean()) {
        throw new IllegalStateException(
            "N2C client connection closed while query tag " + tag + " was parked");
      }
    }
  }

  private static byte[] utxoOrEmpty(byte[] utxo) {
    // `{}` without the writer: one 1-byte array, no buffer or copy.
    return utxo != null ? utxo : new byte[] {(byte) 0xA0};
  }

  /**
   * {@code GetFilteredDelegationsAndRewardAccounts} result = {@code [delegations, rewardAccounts]}
   * (two maps keyed by stake credential). bean tracks the UTxO, not the delegation/reward state, so
   * it answers <b>empty</b> — which means "the queried credentials are unregistered". That is
   * exactly correct for a fresh stake/pool registration (the case {@code transaction build} needs
   * to size the key deposit). A credential that is in fact registered would need delegation-state
   * tracking to answer truthfully (a future enhancement); a ledger-backed {@link NodeQueryState}
   * can override.
   */
  private static byte[] delegationsAndRewardsOrEmpty(byte[] dr) {
    // `[{}, {}]` without the writer: one 3-byte array, no buffer or copy.
    return dr != null ? dr : new byte[] {(byte) 0x82, (byte) 0xA0, (byte) 0xA0};
  }

  /**
   * {@code GetStakePools} result = {@code set<bytes28>} (registered pool key hashes). A node that
   * does not track the pool state (unsynced, or no ledger) answers an <b>empty set</b> — the {@code
   * encodeSet} form {@code 258([])} ({@code d90102 80}), byte-identical to a synced node with no
   * registered pools, not a bare empty array.
   */
  private static byte[] stakePoolsOrEmpty(byte[] pools) {
    return pools != null
        ? pools
        : StakingQueryCodec.encodePoolKeyHashSet(new java.util.LinkedHashSet<>());
  }

  /**
   * {@code GetStakeDelegDeposits} result = {@code map<credential, coin>} (deposit per registered
   * queried credential). Empty answers "none of the queried credentials are registered" — what a
   * node not tracking the delegation state, or a fresh registration, sees.
   */
  private static byte[] stakeDelegDepositsOrEmpty(byte[] deposits) {
    return deposits != null ? deposits : new byte[] {(byte) 0xA0};
  }

  /**
   * {@code GetStakePoolParams} result = {@code map<poolId, StakePoolParams>} (params per queried,
   * registered pool). A node that does not track the pool state answers an <b>empty map</b>.
   */
  private static byte[] poolParamsOrEmpty(byte[] params) {
    return params != null ? params : new byte[] {(byte) 0xA0};
  }

  /**
   * {@code GetStakeDistribution2} result = {@code PoolDistr = [map<poolId, IndividualPoolStake>,
   * totalActiveStake]}. An unsynced node answers the empty distribution {@code [{}, 0]}.
   */
  private static byte[] poolDistrOrEmpty(byte[] distr) {
    // Unsynced / no distribution: the 9df9f98c empty PoolDistr, total NonZero 1, not Coin 0.
    return distr != null ? distr : StakingQueryCodec.encodePoolDistr(java.util.List.of(), 1);
  }

  /**
   * The deprecated {@code GetStakeDistribution} (tag 5) empty form: the consensus-copy {@code
   * PoolDistr} is a bare map, so empty is just {@code {}} ({@code a0}) — there is no trailing
   * total to default (cf. {@link #poolDistrOrEmpty}).
   */
  private static byte[] legacyPoolDistrOrEmpty(byte[] distr) {
    return distr != null ? distr : StakingQueryCodec.encodeLegacyPoolDistr(java.util.List.of(), 1);
  }

  /**
   * {@code GetPoolDistr2} reply = a CBOR-in-CBOR value (tag 24 over a bytestring) holding {@code
   * QueryResultPoolDistr = [map<poolId, IndividualPoolStake>, pdTotalActiveStake]}. The empty form
   * (unsynced) is the empty map + {@code NonZero} 1 total, in the same tag-24 framing as the
   * populated reply — the first case of the ledger {@code querySetSnapshotStakePoolDistr} golden
   * ({@code conway/cbor/querySetSnapshotStakePoolDistr.cbor} opens {@code 82 a0 01}).
   */
  private static byte[] poolDistr2OrEmpty(byte[] distr) {
    if (distr != null) {
      return distr;
    }
    return StakingQueryCodec.wrapCbor(StakingQueryCodec.encodePoolDistr(java.util.List.of(), 1));
  }

  /**
   * {@code GetPoolDistr} reply = a CBOR-in-CBOR value (tag 24 over a bytestring) holding the
   * consensus-copy {@code PoolDistr} (bare {@code map<poolId, [individualPoolStake,
   * individualPoolStakeVrf]>}). The empty form (unsynced) is the bare empty map in the same tag-24
   * framing as the populated reply — the consensus copy has no trailing total to default (cf.
   * {@link #legacyPoolDistrOrEmpty}).
   */
  private static byte[] poolDistr1OrEmpty(byte[] distr) {
    if (distr != null) {
      return distr;
    }
    return StakingQueryCodec.wrapCbor(
        StakingQueryCodec.encodeLegacyPoolDistr(java.util.List.of(), 1));
  }

  /**
   * {@code GetFilteredVoteDelegatees} result = {@code map<credential, DRep>}. A populated reply
   * comes from the query source; a {@code null} source answers the <b>empty map</b> {@code {}} as
   * the missing-source fallback — "none of the queried credentials delegates their vote", correct
   * for the common case and sufficient for {@code query stake-address-info} to complete (see {@link
   * NodeQueryState}).
   */
  private static byte[] voteDelegateesOrEmpty(byte[] delegatees) {
    return delegatees != null ? delegatees : new byte[] {(byte) 0xA0};
  }

  /**
   * {@code GetProposals} result = {@code seq<GovActionState>}. A populated reply comes from the
   * query source; a {@code null} source answers the <b>empty sequence</b> {@code []} as the
   * missing-source fallback — a spec-valid, shape-correct reply (an empty Seq is a definite-length
   * zero array) that {@code query stake-address-info} accepts for an address with no proposals.
   */
  private static byte[] proposalsOrEmpty(byte[] proposals) {
    return proposals != null ? proposals : new byte[] {(byte) 0x80};
  }

  /**
   * Tags 40 and 41 refuse when the reader has no answer. The sentence is the unsupported-tag
   * refusal, so a client cannot tell a missing committee from a query this node does not serve, and
   * it cannot mistake either for an empty one.
   */
  private static byte[] requireLedgerAnswer(byte[] state, long tag) {
    if (state == null) {
      throw new UnsupportedOperationException(
          "Conway query tag " + tag + " needs a loaded ledger (not yet served)");
    }
    return state;
  }

  /**
   * {@code GetCBOR query} ({@code Ouroboros.Consensus.Shelley.Ledger.Query} tag 9): the inner query
   * is the argument, and the reply is its result re-serialised as a single CBOR byte string ({@code
   * mkSerialised}). bean serves the GetCBOR-wrapped staking queries here — {@code GetPoolState}
   * (19), {@code GetStakeSnapshots} (20), {@code GetPoolDistr} (21, {@code query
   * leadership-schedule --current}'s pool distribution on cardano-cli 10.x) and {@code
   * GetPoolDistr2} (36, the same on newer CLIs) — whose {@link NodeQueryState} methods
   * already return the bytestring-wrapped result; an unsynced node returns the empty inner result,
   * wrapped. Tag 13 ({@code DebugNewEpochState} protocol-state) is served too (see {@link
   * #protocolState}). Tag 8 ({@code DebugEpochState}, {@code query leadership-schedule --next}'s
   * epoch-state read) is recognised and refuses fail-closed until the live assembly lands (see
   * {@link #debugEpochState}). Missing-source answers stay empty fallbacks;
   * populated query-source replies
   * pass through.
   *
   * @param innerQueryCbor the wrapped inner query {@code [tag, Maybe(set<poolId>)]}
   * @param dijkstra whether the enclosing {@code QueryIfCurrent} era arm is Dijkstra (the
   *     decoder-version gate for the pool-distribution BLS-key field)
   */
  private byte[] getCbor(byte[] innerQueryCbor, boolean dijkstra) {
    CborReader r = new CborReader(MemorySegment.ofArray(innerQueryCbor));
    long innerLen = r.readArrayHeader(); // [tag] or [tag, arg]
    int tag = readBoundedTag(r);
    // N2C27-1: DebugEpochState (8) and DebugChainDepState (13) take no argument; GetPoolState
    // (19), GetStakeSnapshots (20), GetPoolDistr (21) and GetPoolDistr2 (36) take exactly one
    // (the optional pool-id set).
    byte[] arg;
    if (tag == 13 || tag == 8) {
      requireLen(innerLen, 1, tag == 13 ? "DebugChainDepState" : "DebugEpochState");
      arg = null;
    } else if (tag == 19 || tag == 20 || tag == 21 || tag == 36) {
      requireLen(innerLen, 2, "GetCBOR query tag " + tag);
      arg = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    } else {
      arg = innerLen >= 2 ? r.readRawItem().toArray(ValueLayout.JAVA_BYTE) : null;
    }
    if (r.hasRemaining()) {
      throw new IllegalArgumentException("trailing bytes in GetCBOR query");
    }
    if (tag == 8 || tag == 19 || tag == 20 || tag == 36) {
      parkUntilLedgerBound(tag);
    }
    return switch (tag) {
      // DebugEpochState — `query leadership-schedule --next` fires this (GetCBOR-wrapped) to
      // read the whole epoch state for forecasting. The splice binds every section from held
      // state and refuses (fail-closed, naming the gap) when an input is missing.
      case 8 -> debugEpochState(dijkstra);
      case 19 -> poolStateOrEmpty(state.poolStateCbor(arg));
      case 20 -> stakeSnapshotsOrEmpty(state.stakeSnapshotsCbor(arg));
      // GetPoolDistr — `query leadership-schedule --current` fires this (`queryPoolDistribution`,
      // cardano-cli 10.x) for the set-snapshot active-stake distribution it feeds the leader-value
      // check. Same source and filter rule as tag 36, legacy consensus-copy shape (bare map, no
      // total — upstream answers it via `fromLedgerPoolDistr` over the tag-36 result).
      case 21 -> poolDistr1OrEmpty(state.poolDistr1Cbor(arg));
      // GetPoolDistr2 — `query leadership-schedule --current` fires this (`queryPoolDistribution`)
      // for the set-snapshot active-stake distribution it feeds the leader-value check. Filtered to
      // the queried pool set with the full total, like upstream's querySetSnapshotStakePoolDistr.
      case 36 -> poolDistr2OrEmpty(state.poolDistr2Cbor(arg, dijkstra));
      // DebugChainDepState — `query kes-period-info` / `query leadership-schedule` fire this
      // (`queryProtocolState`) to read the operational-certificate issue-number counter the chain
      // has recorded per pool (`Consensus.getOpCertCounters`). See #protocolState for the scope of
      // what bean serves here today.
      case 13 -> protocolState();
      default ->
          throw new UnsupportedOperationException("unsupported GetCBOR-wrapped query tag " + tag);
    };
  }

  /**
   * {@code GetPoolState} reply = a CBOR-in-CBOR value (tag 24 over a bytestring) holding {@code
   * QueryPoolStateResult = [registered, future, retiring, deposits]}. The empty form (unsynced) is
   * the four-empty-map struct in the same framing as the populated reply (ZD19: it used to be a
   * bare untagged bytestring, so one node answered the same query in two framings).
   */
  private static byte[] poolStateOrEmpty(byte[] poolState) {
    if (poolState != null) {
      return poolState;
    }
    byte[] empty =
        new CborWriter()
            .writeArrayHeader(4)
            .writeMapHeader(0)
            .writeMapHeader(0)
            .writeMapHeader(0)
            .writeMapHeader(0)
            .toByteArray();
    return StakingQueryCodec.wrapCbor(empty); // tag 24, like the populated reply (ZD19)
  }

  /**
   * {@code GetStakeSnapshots} reply = a CBOR bytestring holding {@code StakeSnapshots = [perPool,
   * markTotal, setTotal, goTotal]}. The empty form (unsynced) is an empty per-pool map + zero
   * totals, in the same tag-24 framing as the populated reply (ZD19).
   */
  private static byte[] stakeSnapshotsOrEmpty(byte[] snapshots) {
    if (snapshots != null) {
      return snapshots;
    }
    byte[] empty =
        new CborWriter()
            .writeArrayHeader(4)
            .writeMapHeader(0)
            .writeUInt(0)
            .writeUInt(0)
            .writeUInt(0)
            .toByteArray();
    return StakingQueryCodec.wrapCbor(empty); // tag 24, like the populated reply (ZD19)
  }

  /**
   * The synced node's real protocol parameters, else the built-in deployed-Conway default, as a
   * stock node encodes them (WS80): {@code EncCBOR (PParams era)} of the decoded parameters ({@link
   * com.zw3rk.bean.ledger.conway.StockShapes#protocolParameters}). Bean holds the snapshot's
   * array with each enacted update spliced in as the transaction's bytes. A value that is not a
   * Conway (31) or Dijkstra (46) parameter array has no stock form here and is served as held.
   *
   * <p>LF4 (w41 step 7a): on an rc-2026w41 network the Dijkstra array has 54 entries
   * (cardano-ledger {@code 505fa722} {@code Dijkstra/PParams.hs:741-795}), served in its stock form
   * only when the {@link #generation} is {@link LeiosPrototype#W42}; before that generation it is
   * served as held, as before. The generation is read only for such an array.
   */
  private byte[] protocolParameters() {
    byte[] real = state.protocolParametersCbor();
    byte[] held = real != null ? real : ConwayProtocolParams.pparams();
    if (com.zw3rk.bean.ledger.conway.StockShapes.isProtocolParameters(held)) {
      return com.zw3rk.bean.ledger.conway.StockShapes.protocolParameters(held);
    }
    if (!com.zw3rk.bean.ledger.conway.StockShapes.isProtocolParameters(
        held, LeiosPrototype.W42)) {
      return held; // no stock form at any generation: served as held, as before
    }
    LeiosPrototype armed = generation.get();
    return com.zw3rk.bean.ledger.conway.StockShapes.isProtocolParameters(held, armed)
        ? com.zw3rk.bean.ledger.conway.StockShapes.protocolParameters(held, armed)
        : held;
  }

  /** {@code EpochNo} (bare uint) — the epoch of the current tip, or {@code 0} at genesis. */
  private byte[] epochNo() {
    long slot = state.tip().map(t -> t.point().slotNo()).orElse(0L);
    long epoch = epochSchedule().epochOf(slot);
    return new CborWriter().writeUInt(epoch).toByteArray();
  }

  /**
   * Shelley genesis constants shared by every Cardano network ({@code GenesisConfigConstants} holds
   * the ones that vary — {@code securityParam}, {@code networkId}, {@code genDelegs}).
   */
  private static final long SLOTS_PER_KES_PERIOD = 129_600;

  private static final long MAX_KES_EVOLUTIONS = 62;
  private static final long SLOT_LENGTH_MICROS = 1_000_000; // 1s, as a NominalDiffTimeMicro
  private static final long UPDATE_QUORUM = 5;
  private static final long MAX_LOVELACE_SUPPLY = 45_000_000_000_000_000L;

  /**
   * {@code GetGenesisConfig} result — {@code CompactGenesis}, a newtype-derived {@code
   * ToCBOR}/{@code FromCBOR} wrapper around {@code Cardano.Ledger.Shelley.Genesis.ShelleyGenesis}
   * itself (source-verified: {@code Ouroboros.Consensus.Shelley.Ledger.Config}'s {@code newtype
   * CompactGenesis = CompactGenesis { getCompactGenesis :: ShelleyGenesis } deriving newtype
   * (ToCBOR, FromCBOR)} — for a connection whose {@code ShelleyNodeToClientVersion} is {@code >=13}
   * (N2C V21+; HC22: V16..V20 get the legacy form, {@link #writeProtocolVersion}), the
   * same threshold {@code GetCurrentPParams} already crosses to use its own current/direct form
   * rather than the pre-node-10.5 {@code LegacyShelleyGenesis} shim; {@code
   * Ouroboros.Consensus.Shelley.Ledger.Query.currentPParamsEnDecoding} /{@code
   * genesisConfigEnDecoding} both branch on that exact version). {@code cardano-cli query
   * kes-period-info} fires this (via {@code queryGenesisParameters}) to read {@code
   * slotsPerKESPeriod}/{@code maxKESEvolutions}/{@code systemStart} — the genesis-only constants
   * (never on-chain-updatable) it needs to compute the operational certificate's KES
   * interval/expiry; {@code cardano-api}'s {@code fromShelleyGenesis} discards every other field
   * immediately after decoding, so only the CBOR <em>shape</em> of those fields matters, not their
   * content (except {@code sgProtocolParams}, which must still decode as a well-typed {@code
   * PParams ShelleyEra} — see below).
   *
   * <pre>
   *   [ systemStart, networkMagic, networkId, activeSlotsCoeff, securityParam, epochLength,
   *     slotsPerKESPeriod, maxKESEvolutions, slotLength, updateQuorum, maxLovelaceSupply,
   *     protocolParams, genDelegs, initialFunds, staking ]
   * </pre>
   *
   * <p>This is the <em>same 15-field shape</em> {@code LegacyShelleyGenesis} has (only the embedded
   * {@code sgProtocolParams} sub-encoding differs by version — see below); {@code systemStart}
   * reuses {@link #systemStart}'s {@code [year, dayOfYear, ps]} encoding verbatim (the same genesis
   * instant {@code GetSystemStart} answers). {@code activeSlotsCoeff} is a plain {@code [1, 20]}
   * pair, no CBOR tag: {@code ShelleyGenesis}'s own {@code ToCBOR} pins its whole encoding to
   * {@code shelleyProtVer} ({@code natVersion@2}), below the {@code natVersion@9} threshold {@code
   * encodeRatio} needs to emit the tag. {@code genDelegs} is the network's real federated genesis
   * delegates ({@link GenesisConfigConstants}), sorted ascending by key hash to match {@code
   * Data.Map}'s canonical iteration. {@code initialFunds}/{@code staking} are the empty forms —
   * verified empty on mainnet, preprod <em>and</em> preview's real genesis files.
   *
   * <p><b>{@code sgProtocolParams} is NOT the current era's PParams — it is genesis-frozen and
   * always Shelley-shaped</b> (this was a real bug, caught live: {@code
   * ShelleyGenesis.sgProtocolParams :: !(PParams (ShelleyEra c))} is hard-typed to the ORIGINAL
   * Shelley pparams record regardless of the chain's current era — embedding bean's live
   * Conway/Dijkstra pparams here, as a first attempt did, decodes fine standalone but throws a
   * decoder "Expected tag" once nested here, because Shelley's {@code a0}/{@code rho}/{@code tau}/
   * {@code d} are unconditionally tag-30 while Conway's own rationals go through a version-gated
   * encoder — the two pparams shapes are laid out differently). {@link #shelleyGenesisPParams}
   * writes the genesis-time Shelley constants directly, source-verified against {@code
   * Cardano.Ledger.Shelley.Genesis.ShelleyGenesis}'s embedded {@code ShelleyPParams} field order
   * and against mainnet/preprod/preview's real {@code shelley-genesis.json} {@code protocolParams}
   * blocks (identical on all three save {@code protocolVersion.major}).
   */
  private byte[] genesisConfig() {
    // HC22: below ShelleyNodeToClientVersion13 (N2C V21) the genesis is LegacyShelleyGenesis, whose
    // sgProtocolParams is the 18-field LegacyPParams with pvMajor/pvMinor flat (consensus 0ce94ef21
    // Query/LegacyShelleyGenesis.hs:32-53, Query/LegacyPParams.hs:43-66).
    boolean legacy = nodeToClientVersion < FIRST_SHELLEY_V13_VERSION;
    if (shelleyGenesis != null) {
      return genesisConfigFromShelleyGenesis(shelleyGenesis, legacy);
    }
    GenesisConfigConstants.Network net = GenesisConfigConstants.forMagic(networkMagic);
    CborWriter w = new CborWriter();
    w.writeArrayHeader(15);
    w.writeEncoded(systemStart());
    w.writeUInt(networkMagic);
    w.writeUInt(net.networkId());
    w.writeArrayHeader(2).writeUInt(1).writeUInt(20); // activeSlotsCoeff = 1/20 (no CBOR tag)
    w.writeUInt(net.securityParam());
    w.writeUInt(epochSchedule().shelleyEpochLength());
    w.writeUInt(SLOTS_PER_KES_PERIOD);
    w.writeUInt(MAX_KES_EVOLUTIONS);
    w.writeUInt(SLOT_LENGTH_MICROS);
    w.writeUInt(UPDATE_QUORUM);
    w.writeUInt(MAX_LOVELACE_SUPPLY);
    shelleyGenesisPParams(w, net.sgProtocolParamsMajor(), legacy);
    writeGenDelegs(w, net.genDelegs());
    w.writeMapHeader(0); // initialFunds = {}
    w.writeArrayHeader(2).writeMapHeader(0).writeMapHeader(0); // staking = [pools={}, stake={}]
    return w.toByteArray();
  }

  /**
   * {@code GetGenesisConfig} from the loaded {@code shelley-genesis.json}: the same 15-field {@code
   * CompactGenesis} shape as the {@code GenesisConfigConstants} table above (including the nested
   * 17-field Shelley {@code sgProtocolParams} and the sorted {@code genDelegs} map), with every
   * genesis-carried constant taken from the file: the {@code systemStart} instant, the network
   * magic/id, the exact {@code activeSlotsCoeff} (bare {@code [num, den]}, no tag 30 — same
   * rule as {@link #genesisConfig}), {@code securityParam}, {@code epochLength}, {@code
   * slotsPerKESPeriod}, {@code maxKESEvolutions}, the
   * slot length in microseconds, {@code updateQuorum}, {@code maxLovelaceSupply}, the genesis-time
   * Shelley pparams, and the file's federated genesis delegates. {@code initialFunds}/{@code
   * staking} stay empty, exactly as the table answers.
   */
  private static byte[] genesisConfigFromShelleyGenesis(ShelleyGenesis genesis, boolean legacy) {
    ShelleyGenesis.InitialPParams pp = genesis.initialPParams();
    CborWriter w = new CborWriter();
    w.writeArrayHeader(15);
    w.writeEncoded(systemStartBytes(genesis.systemStartEpochMillis()));
    w.writeUInt(genesis.networkMagic());
    w.writeUInt("Mainnet".equalsIgnoreCase(genesis.networkId()) ? 1 : 0);
    // activeSlotsCoeff is a bare [num, den] pair — Shelley's own ToCBOR pins the whole genesis
    // encoding to shelleyProtVer (natVersion@2), below the natVersion@9 threshold where the
    // generic EncCBOR Rational would emit tag 30 (see #genesisConfig). a0/rho/tau/d stay tagged:
    // those are BoundedRatio newtypes with their own always-tagged encoder.
    Ratio f = genesis.activeSlotCoeffRatio();
    w.writeArrayHeader(2).writeInteger(f.numerator()).writeInteger(f.denominator());
    w.writeUInt(genesis.securityParam());
    w.writeUInt(genesis.epochLength());
    w.writeUInt(genesis.slotsPerKesPeriod());
    w.writeUInt(genesis.maxKesEvolutions());
    w.writeUInt(genesis.slotLengthMicros());
    w.writeUInt(genesis.updateQuorum());
    w.writeUInt(genesis.maxLovelaceSupply());
    shelleyGenesisPParamsFrom(w, pp, legacy);
    writeGenDelegs(w, genDelegsOf(genesis));
    w.writeMapHeader(0); // initialFunds = {}
    w.writeArrayHeader(2).writeMapHeader(0).writeMapHeader(0); // staking = [pools={}, stake={}]
    return w.toByteArray();
  }

  /** A {@code BoundedRatio}-shaped field — CBOR tag 30 {@code [num, den]}. */
  private static void writeRatio(CborWriter w, Ratio r) {
    w.writeTag(30).writeArrayHeader(2).writeInteger(r.numerator()).writeInteger(r.denominator());
  }

  /** The loaded genesis's federated delegates as {@code sgGenDelegs} entries. */
  private static List<GenesisConfigConstants.GenDelegate> genDelegsOf(ShelleyGenesis genesis) {
    HexFormat hex = HexFormat.of();
    List<GenesisConfigConstants.GenDelegate> out = new ArrayList<>();
    for (java.util.Map.Entry<String, ShelleyGenesis.GenDelegate> e :
        genesis.genDelegs().entrySet()) {
      out.add(
          new GenesisConfigConstants.GenDelegate(
              hex.parseHex(e.getKey()),
              hex.parseHex(e.getValue().delegateKeyHash()),
              hex.parseHex(e.getValue().vrfKeyHash())));
    }
    return out;
  }

  /**
   * {@code sgProtocolParams} from the loaded genesis's genesis-time Shelley pparams; {@code legacy}
   * writes the 18-field {@code LegacyPParams} (HC22, see {@link #writeProtocolVersion}).
   */
  private static void shelleyGenesisPParamsFrom(
      CborWriter w, ShelleyGenesis.InitialPParams pp, boolean legacy) {
    w.writeArrayHeader(legacy ? 18 : 17);
    w.writeUInt(pp.minFeeA());
    w.writeUInt(pp.minFeeB());
    w.writeUInt(pp.maxBlockBodySize());
    w.writeUInt(pp.maxTxSize());
    w.writeUInt(pp.maxBlockHeaderSize());
    w.writeUInt(pp.keyDeposit());
    w.writeUInt(pp.poolDeposit());
    w.writeUInt(pp.eMax());
    w.writeUInt(pp.nOpt());
    writeRatio(w, pp.a0());
    writeRatio(w, pp.rho());
    writeRatio(w, pp.tau());
    writeRatio(w, pp.decentralisation());
    w.writeArrayHeader(1).writeUInt(0); // extraEntropy = NeutralNonce
    writeProtocolVersion(w, pp.protocolMajor(), pp.protocolMinor(), legacy);
    w.writeUInt(pp.minUTxOValue());
    w.writeUInt(pp.minPoolCost());
  }

  /**
   * {@code sgProtocolParams}: the genesis-frozen, always-Shelley-shaped 17-field {@code PParams
   * ShelleyEra}, positionally {@code [minFeeA, minFeeB, maxBBSize, maxTxSize, maxBHSize,
   * keyDeposit, poolDeposit, eMax, nOpt, a0, rho, tau, d, extraEntropy, protocolVersion,
   * minUTxOValue, minPoolCost]}. Live-verified against a real {@code cardano-cli 10.15.1} (two
   * wrong attempts along the way, both caught by the decisive test — see {@code
   * lode/research/ouroboros-network/node-to-client.md} — not by reasoning alone):
   *
   * <ul>
   *   <li>{@code a0}/{@code rho}/{@code tau}/{@code d} are CBOR tag-30 {@code [num, den]} pairs —
   *       <b>unconditionally</b>: each is a {@code BoundedRatio} newtype ({@code UnitInterval} et
   *       al.) whose own {@code EncCBOR} instance is {@code encCBOR (BoundedRatio u) =
   *       encodeRatioWithTag encCBOR u} (cardano-ledger-core {@code BaseTypes.hs}) — always tagged,
   *       with no ambient-version check at all. This differs from {@code activeSlotsCoeff} above,
   *       which first unwraps to a bare {@code Rational} via {@code unboundRational} and only then
   *       hits the GENERIC, version-gated {@code EncCBOR Rational = encodeRatio} (untagged below
   *       {@code natVersion@9}) — the first attempt applied that reasoning here too and got the
   *       live decoder's "Expected tag".
   *   <li>{@code protocolVersion} is ONE nested {@code [major, minor]} field (hence 17 fields, not
   *       18): {@code ShelleyGenesis}'s own (non-{@code Legacy}) {@code ToCBOR}/{@code FromCBOR} —
   *       which {@code CompactGenesis} derives via {@code deriving newtype}, and which is what
   *       {@code genesisConfigEnDecoding} actually selects at bean's negotiated {@code
   *       ShelleyNodeToClientVersion >= 13} (the same threshold {@code GetCurrentPParams} already
   *       crosses) — decodes {@code sgProtocolParams} with the plain generic {@code EncCBOR
   *       (PParams ShelleyEra)}, not the {@code LegacyPParams} shim. That shim's flat, two-term
   *       {@code pvMajor}/{@code pvMinor} backs only {@code LegacyShelleyGenesis} — a wholly
   *       different, older wire structure this query never reaches at bean's version. The second
   *       attempt assumed the flat form (reasoning from the wrong sibling type) and got "expected
   *       list len or indef" at exactly this field.
   * </ul>
   *
   * <p>Values are the real genesis-time Shelley pparams (identical on mainnet/preprod/preview
   * except {@code pvMajor}): minFeeA 44, minFeeB 155381, maxBBSize 65536, maxTxSize 16384,
   * maxBHSize 1100, keyDeposit 2_000_000, poolDeposit 500_000_000, eMax 18, nOpt 150, a0 3/10, rho
   * 3/1000, tau 2/10, d 1/1, extraEntropy NeutralNonce, minUTxOValue 1_000_000, minPoolCost
   * 340_000_000.
   */
  private static void shelleyGenesisPParams(
      CborWriter w, int protocolVersionMajor, boolean legacy) {
    w.writeArrayHeader(legacy ? 18 : 17);
    w.writeUInt(44); // minFeeA
    w.writeUInt(155_381); // minFeeB
    w.writeUInt(65_536); // maxBBSize
    w.writeUInt(16_384); // maxTxSize
    w.writeUInt(1_100); // maxBHSize
    w.writeUInt(2_000_000); // keyDeposit
    w.writeUInt(500_000_000); // poolDeposit
    w.writeUInt(18); // eMax
    w.writeUInt(150); // nOpt
    boundedRatio(w, 3, 10); // a0 = 3/10
    boundedRatio(w, 3, 1_000); // rho = 3/1000
    boundedRatio(w, 2, 10); // tau = 2/10
    boundedRatio(w, 1, 1); // d (decentralisation) = 1/1
    w.writeArrayHeader(1).writeUInt(0); // extraEntropy = NeutralNonce
    writeProtocolVersion(w, protocolVersionMajor, 0, legacy); // protocolVersion
    w.writeUInt(1_000_000); // minUTxOValue
    w.writeUInt(340_000_000); // minPoolCost
  }

  /**
   * The Shelley pparams' protocol version: one nested {@code [major, minor]} ({@code ProtVer}), or
   * — HC22, the {@code LegacyPParams} form below N2C V21 — {@code major} and {@code minor} as two
   * flat fields (consensus {@code 0ce94ef21} {@code Query/LegacyPParams.hs:61-62}).
   */
  private static void writeProtocolVersion(CborWriter w, long major, long minor, boolean legacy) {
    if (!legacy) {
      w.writeArrayHeader(2);
    }
    w.writeUInt(major).writeUInt(minor);
  }

  /**
   * A {@code BoundedRatio} field ({@code UnitInterval}/{@code NonNegativeInterval}/{@code
   * PositiveUnitInterval}) — CBOR tag 30 {@code [num, den]}, always (see {@link
   * #shelleyGenesisPParams}).
   */
  private static void boundedRatio(CborWriter w, long num, long den) {
    w.writeTag(30).writeArrayHeader(2).writeUInt(num).writeUInt(den);
  }

  /** {@code sgGenDelegs}: {@code map<bytes28, [delegateKeyHash(28), vrfKeyHash(32)]>}. */
  private static void writeGenDelegs(
      CborWriter w, java.util.List<GenesisConfigConstants.GenDelegate> genDelegs) {
    java.util.List<GenesisConfigConstants.GenDelegate> sorted =
        new java.util.ArrayList<>(genDelegs);
    sorted.sort((a, b) -> java.util.Arrays.compareUnsigned(a.genesisKeyHash(), b.genesisKeyHash()));
    w.writeMapHeader(sorted.size());
    for (GenesisConfigConstants.GenDelegate gd : sorted) {
      w.writeBytes(gd.genesisKeyHash());
      w.writeArrayHeader(2).writeBytes(gd.delegateKeyHash()).writeBytes(gd.vrfKeyHash());
    }
  }

  /**
   * {@code GetCBOR}-wrapped {@code DebugChainDepState} result — the consensus {@code PraosState}
   * (Conway and Dijkstra both run Praos, never TPraos): {@code [0, [lastSlot, ocertCounters,
   * evolvingNonce, candidateNonce, epochNonce, labNonce, lastEpochBlockNonce]]} — the leading
   * {@code 0} is {@code Util.Versioned}'s format version, not part of {@code PraosState} itself.
   * The field list is the pre-{@code previousEpochNonce} 7-field form (ouroboros-consensus-protocol
   * {@code 0.10.0.0} {@code Protocol/Praos.hs:246-260}: no {@code praosStatePreviousEpochNonce};
   * the 8-field form with it in fourth position postdates the cardano-cli 10.x decoder, which
   * rejects 8 fields with {@code DeserialiseFailure 3 "Size mismatch ... Expected 7, but found
   * 8"}). The whole thing is wrapped as CBOR-in-CBOR (tag 24) — live-verified: {@code GetCBOR}'s
   * own result type is {@code Serialised x}, and {@code Ouroboros.Network.Block}'s {@code instance
   * Serialise (Serialised a)} is {@code [encodeTag 24, encodeBytes bs]}, unlike bean's existing
   * {@code GetPoolState}/{@code GetStakeSnapshots} handlers ({@link #poolStateOrEmpty}/{@link
   * #stakeSnapshotsOrEmpty}) — every GetCBOR reply is the same {@code Serialised} framing (ZD19
   * removed the bare-bytestring empty form those two used to have). {@code cardano-cli query
   * kes-period-info} / {@code query leadership-schedule} fire this ({@code queryProtocolState}) to
   * read {@code ocertCounters} — the per-pool operational-certificate issue-number counter the
   * chain has recorded — and compare it against the counter in the operator's on-disk (possibly
   * freshly-rotated) certificate; {@code query leadership-schedule --current} additionally reads
   * the {@code epochNonce} to seed the leader-value check.
   *
   * <p><b>{@code ocertCounters} is real, sourced from {@link NodeQueryState#ocertCountersCbor}.</b>
   * This was believed to be a tracking gap ("bean does not yet track, per pool, the op-cert counter
   * its adopted blocks carried") until checked against the source: bean already tracks exactly this
   * — {@code PeerHeaderValidator}/{@code HeaderMonitor} maintain it for CONS-5 (the opcert-counter
   * rule {@code m ≤ n ≤ m+1}), seeded from the snapshot's own real {@code PraosState.ocertCounters}
   * ({@code SnapshotLoader.loadOcertCounters}) and advanced by every subsequent header. It was only
   * ever an <em>exposure</em> gap: the multi-peer follow's {@code SettledNonceCheckpointer} already
   * folds the SETTLED (never-rolled-back) chain's counters into exactly the map cardano-ledger's
   * {@code Consensus.getOpCertCounters} would report, just never wired to this reply — see {@code
   * FullNodeMain#followMultiPeer}'s {@code bindOcertCounters} call. A node with no such source
   * bound (a stub, or the single-peer {@code HeaderMonitor} path, not yet wired) answers the empty
   * map, so {@code kes-period-info} reads "No blocks minted so far" there — correct for a genuinely
   * unsynced node, misleading only where a real source exists and isn't bound. Everything else
   * {@code kes-period-info} reports (the KES interval/expiry — its primary, safety-relevant output)
   * comes from {@link #genesisConfig} + the chain tip and is unaffected.
   *
   * <p><b>The nonces are real too, sourced from {@link NodeQueryState#chainNonces}.</b> The same
   * checkpointer folds the settled chain's {@code PraosNonces} (seeded from the snapshot, advanced
   * by every settled header), bound next to the counters. Unbound (a stub, or a follow mode not
   * yet wired) answers {@code NeutralNonce} placeholders — {@code leadership-schedule} then
   * computes against the wrong randomness, so the follow boot is the fix, not the query.
   */
  private byte[] protocolState() {
    return new CborWriter().writeCborInCbor(protocolStateBytes()).toByteArray();
  }

  /** The bare {@code ChainDepState} (Versioned PraosState) the direct query answers (CN60). */
  private byte[] protocolStateBytes() {
    CborWriter inner = new CborWriter();
    inner.writeArrayHeader(2).writeUInt(0); // Util.Versioned wrapper, format version 0
    inner.writeArrayHeader(7); // PraosState's 7 fields (pre-previousEpochNonce form)
    inner.writeArrayHeader(1).writeUInt(0); // praosStateLastSlot = WithOrigin Origin
    inner.writeEncoded(ocertCountersOrEmpty()); // praosStateOCertCounters
    PraosNonces nonces = state.chainNonces();
    writeNonce(inner, nonces == null ? null : nonces.evolving());
    writeNonce(inner, nonces == null ? null : nonces.candidate());
    writeNonce(inner, nonces == null ? null : nonces.epoch());
    writeNonce(inner, nonces == null ? null : nonces.lab());
    writeNonce(inner, nonces == null ? null : nonces.lastEpochBlock());
    return inner.toByteArray();
  }

  /**
   * A ledger {@code Nonce} on the wire (cardano-ledger {@code BaseTypes.hs} {@code ToCBOR Nonce}:
   * {@code [0]} = {@code NeutralNonce}, {@code [1, bstr32]} = a value). A {@code null} (unbound
   * source) is the neutral placeholder.
   */
  private static void writeNonce(CborWriter w, Nonce nonce) {
    if (nonce == null || nonce.isNeutral()) {
      w.writeArrayHeader(1).writeUInt(0);
      return;
    }
    w.writeArrayHeader(2).writeUInt(1).writeBytes(nonce.value());
  }

  /** {@code ocertCounters} — the state's real per-issuer op-cert counters, or the empty map. */
  private byte[] ocertCountersOrEmpty() {
    byte[] c = state.ocertCountersCbor();
    return c != null ? c : new CborWriter().writeMapHeader(0).toByteArray();
  }

  /**
   * {@code QueryHardFork}: {@code [1]} (tag 0) GetInterpreter, {@code [1]} (tag 1) GetCurrentEra.
   */
  private byte[] queryHardFork(CborReader r) {
    long qLen = r.readArrayHeader();
    requireLen(qLen, 1, "QueryHardFork");
    int hf = readBoundedTag(r);
    return switch (hf) {
      case 0 -> interpreter(); // GetInterpreter (era history)
      // GetCurrentEra (bare era index) — the live tip era (Dijkstra after the hard fork).
      case 1 -> new CborWriter().writeUInt(currentEra.get().telescopeIndex()).toByteArray();
      default -> throw new UnsupportedOperationException("unsupported QueryHardFork tag " + hf);
    };
  }

  // ----- result encoders (bare; QueryHardFork / top-level results carry no [1,…] envelope) -----

  /**
   * {@code SystemStart} = {@code toCBOR UTCTime} = {@code [year, dayOfYear, picosecondsOfDay]}
   * (cardano-binary) — the network's genesis instant.
   *
   * <p>Reuses {@link SlotTime#forNetwork} (via {@link EpochSchedule#networkName}, the same
   * magic→network mapping {@link #interpreter} uses for the era history) instead of a second,
   * independently hand-rolled genesis-date table. That second table used to be wrong two ways: (1)
   * it dropped every network's time-of-day, understating Mainnet's real Byron genesis (per
   * cardano-node's {@code mainnet-byron-genesis.json}, {@code 2017-09-23T21:44:51Z}) by 21h44m51s,
   * which keeps {@code cardano-cli query tip}'s client-computed {@code syncProgress} (a wall-clock
   * ratio built from this reply + {@link #interpreter}) from ever reading a clean 100.00 at tip;
   * (2) on PreProd it used {@code 2022-06-21T00:00:00Z} — the Byron→Shelley <em>transition</em>
   * instant (absolute slot 86,400) — as if it were genesis, 20 days / 1,728,000s after the real
   * PreProd genesis {@code 2022-06-01T00:00:00Z}. Preview genuinely starts at midnight UTC with no
   * Byron prefix, so it is unaffected. See {@code Regression_n2c_syncprogress_byron_prefix}.
   */
  private byte[] systemStart() {
    return systemStartBytes(
        systemStartMs != null
            ? systemStartMs
            : SlotTime.forNetwork(EpochSchedule.networkName(networkMagic)).systemStartMs());
  }

  /** The {@code [year, dayOfYear, picosecondsOfDay]} encoding of a genesis instant. */
  private static byte[] systemStartBytes(long systemStartMs) {
    ZonedDateTime start = Instant.ofEpochMilli(systemStartMs).atZone(ZoneOffset.UTC);
    // picosecondsOfDay: exact for a millisecond-precision instant (ns are a multiple of 1e6, so the
    // ns→ps multiply below never loses precision).
    long picosecondsOfDay = start.toLocalTime().toNanoOfDay() * 1_000L;
    return new CborWriter()
        .writeArrayHeader(3)
        .writeUInt(start.getYear())
        .writeUInt(start.getDayOfYear())
        .writeUInt(picosecondsOfDay)
        .toByteArray();
  }

  /**
   * {@code WithOrigin BlockNo}: Origin {@code [0]}, or {@code At [1, blockNo]} at the chain tip.
   */
  private byte[] chainBlockNo() {
    Optional<Tip> tip = state.tip();
    return tip.isEmpty()
        ? new CborWriter().writeArrayHeader(1).writeUInt(0).toByteArray()
        : new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeUInt(tip.get().blockNo())
            .toByteArray();
  }

  /**
   * This dispatcher serves only the current tip's state, so an Acquire of a specific point is
   * accepted only when it names that tip ({@code []} at origin, else {@code [slot, hash]}). An
   * older slot is {@code PointTooOld}; anything else is {@code PointNotOnChain}
   * (ouroboros-consensus {@code AcquireFailure}; codes per local-state-query.cddl).
   */
  @Override
  public AcquireOutcome acquire(byte[] pointCbor) {
    Optional<Tip> tip = state.tip();
    long slot;
    byte[] hash;
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(pointCbor));
      long n = r.readArrayHeader();
      if (n == 0) {
        if (tip.isEmpty()) {
          return AcquireOutcome.ACQUIRED;
        }
        PastPointFallbacks.tipOnlyPastPointRefused.incrementAndGet(); // CN56 gate counter
        return AcquireOutcome.POINT_TOO_OLD;
      }
      if (n != 2) {
        return AcquireOutcome.POINT_NOT_ON_CHAIN;
      }
      slot = r.readUInt();
      hash = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
    } catch (RuntimeException malformed) {
      return AcquireOutcome.POINT_NOT_ON_CHAIN;
    }
    if (tip.isEmpty()) {
      return AcquireOutcome.POINT_NOT_ON_CHAIN;
    }
    long tipSlot = tip.get().point().slotNo();
    if (slot == tipSlot && java.util.Arrays.equals(hash, tip.get().point().hash())) {
      return AcquireOutcome.ACQUIRED;
    }
    if (slot < tipSlot) {
      PastPointFallbacks.tipOnlyPastPointRefused.incrementAndGet(); // CN56 gate counter
      return AcquireOutcome.POINT_TOO_OLD;
    }
    return AcquireOutcome.POINT_NOT_ON_CHAIN;
  }

  /**
   * HC21: {@code -Dcardano.bean.n2c.lsq.pastPoints=true} serves acquires of any point in the
   * window ({@link PastPointResolver}) and answers every query of a session at its point. Off (the
   * default) keeps the tip-only acquire below and, with a resolver bound, counts in the shadow
   * ({@link PastPointShadow}) whether pinned sessions answer as the live state does.
   */
  public static final String PAST_POINTS_PROPERTY = "cardano.bean.n2c.lsq.pastPoints";

  /**
   * HC21: opt in to the shadow ({@link PastPointShadow}) while {@link #PAST_POINTS_PROPERTY} is
   * off. Default off: with neither property set the node binds no resolver and records no typed
   * priors, so LocalStateQuery costs what it did before HC21.
   */
  public static final String SHADOW_PROPERTY = "cardano.bean.n2c.lsq.pastPointShadow";

  /** HC21: the past-point resolver, shared by this dispatcher and its per-connection copies. */
  private java.util.concurrent.atomic.AtomicReference<PastPointResolver> pastPoints =
      new java.util.concurrent.atomic.AtomicReference<>();

  /** HC21: bind the resolver once the ledger, governance and UTxO it pins exist. */
  public void bindPastPoints(PastPointResolver resolver) {
    pastPoints.set(resolver);
  }

  /**
   * The adoption ordering lock {@link #snapshotForSession()} captures (era, tip, parameters)
   * under — the same lock {@link PastPointResolver} acquires under. {@link
   * PastPointResolver.AdoptionOrdering#NONE} until bound (single-threaded fixtures and offline
   * tools); the boot wiring binds the coordinator's lock on every posture, past points or not.
   */
  private java.util.concurrent.atomic.AtomicReference<PastPointResolver.AdoptionOrdering>
      adoptionOrdering =
          new java.util.concurrent.atomic.AtomicReference<>(PastPointResolver.AdoptionOrdering.NONE);

  /** Bind the adoption ordering lock used to capture a tip session atomically. */
  public void bindAdoptionOrdering(PastPointResolver.AdoptionOrdering ordering) {
    adoptionOrdering.set(
        ordering == null ? PastPointResolver.AdoptionOrdering.NONE : ordering);
  }

  static boolean pastPointsEnabled() {
    return Boolean.getBoolean(PAST_POINTS_PROPERTY);
  }

  @Override
  public Acquisition acquireSession(byte[] pointCbor, boolean immutableTip) {
    PastPointResolver resolver = pastPoints.get();
    if (resolver == null || !resolver.serving()) {
      Acquisition live = LocalStateQueryHandler.super.acquireSession(pointCbor, immutableTip);
      return resolver == null
          ? live
          : PastPointShadow.observe(this, resolver, pointCbor, immutableTip, live);
    }
    PastPointResolver.Result r = resolver.acquire(pointCbor, immutableTip);
    if (r.fallback() != null) {
      // F4: the window point is lost (REALIGN restart, inexact rollback) or nothing is retained
      // yet: the tip-only path answers, as with past points off.
      PastPointFallbacks.count(r.fallback().target());
      return LocalStateQueryHandler.super.acquireSession(
          r.fallback().pointCbor(), r.fallback().immutableTip());
    }
    if (r.outcome() != AcquireOutcome.ACQUIRED) {
      if (r.lost()) {
        PastPointFallbacks.lostRefused.incrementAndGet();
      }
      return Acquisition.failed(r.outcome());
    }
    return new Acquisition(AcquireOutcome.ACQUIRED, sessionAt(r.capture()), r.capture().release());
  }

  /** HC21 Origin: the era this dispatcher answers in now. */
  public Era currentEra() {
    return currentEra.get();
  }

  /** HC21: the live tip this dispatcher's state names now (the shadow compares sessions at it). */
  Optional<Tip> liveTip() {
    return state.tip();
  }

  /** HC21: a session dispatcher answering every query at {@code capture}'s point. */
  LocalStateQueryDispatcher sessionAt(PastPointResolver.Capture capture) {
    Era era = capture.era();
    LocalStateQueryDispatcher session =
        new LocalStateQueryDispatcher(
            networkMagic,
            new PinnedTipState(
                capture.state(),
                // HC21 Origin: a session at Origin answers as a node at genesis (no tip:
                // GetChainPoint [], GetChainBlockNo Origin).
                capture.tip().point().isOrigin() ? Optional.empty() : Optional.of(capture.tip()),
                capture.protocolParameters()),
            () -> era,
            systemStartMs,
            epochScheduleOverride,
            generation,
            safeFromTipSlots,
            shelleySlotLengthMs,
            shelleyGenesis,
            nodeToClientVersion);
    session.pastPoints = pastPoints;
    session.adoptionOrdering = adoptionOrdering;
    return session;
  }

  /**
   * NET10-1: this dispatcher retains only the current tip's state, which equals the immutable tip
   * at origin ({@code []}) and is ahead of the immutable tip once the chain has advanced — so an
   * immutable-tip acquire succeeds only before any block is adopted.
   */
  @Override
  public AcquireOutcome acquireImmutableTip() {
    Optional<Tip> tip = state.tip();
    if (tip.isEmpty()) {
      return AcquireOutcome.ACQUIRED;
    }
    PastPointFallbacks.tipOnlyImmutableTipRefused.incrementAndGet(); // CN57 gate counter
    return AcquireOutcome.POINT_TOO_OLD;
  }

  /** {@code Point}: GenesisPoint {@code []}, or {@code [slot, hash]} at the chain tip. */
  private byte[] chainPoint() {
    Optional<Tip> tip = state.tip();
    if (tip.isEmpty()) {
      return new CborWriter().writeArrayHeader(0).toByteArray();
    }
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(tip.get().point().slotNo())
        .writeBytes(tip.get().point().hash())
        .toByteArray();
  }

  /**
   * {@code Interpreter} = {@code Summary} = a list of {@code EraSummary}, per-network, so {@code
   * cardano-cli} maps the tip slot to the <b>correct epoch</b> (via slot/epoch bounds) and computes
   * {@code syncProgress} (via the {@code time} field, {@code getProgress}/{@code slotToWallclock}
   * in {@code Ouroboros.Consensus.HardFork.History.Qry}).
   *
   * <p>Networks with a Byron prefix (PreProd, Mainnet) need <b>two</b> eras: Byron (21600-slot
   * epochs of 20 s, from genesis) up to the Shelley boundary, then a Shelley-onward era (the
   * 432000-slot, 1 s-slot Praos eras, collapsed — they share epoch size + slot length, so the slot
   * → epoch mapping is exact). Preview has no Byron prefix, so it is a single open-ended 86400-slot
   * era from genesis (the prior behaviour). The boundary anchors come from {@link EpochSchedule}
   * (the same per-network slot→epoch source the governance trigger uses), so the two never drift.
   *
   * <pre>
   *   EraSummary [ start Bound[time,slot,epoch], EraEnd (Bound | null), EraParams ]
   *   EraParams  [ epochSize, slotLengthMs, safeZone, genesisWindow ]
   * </pre>
   *
   * <p><b>Unit note (Bound.time is PICOSECONDS):</b> a {@code Bound}'s {@code time} field is a
   * {@code RelativeTime}, whose {@code cardano-slotting} CBOR instance is {@code toCBOR .
   * nominalDiffTimeToSeconds} — a {@code Pico} ({@code Data.Fixed E12}) whose {@code ToCBOR (Fixed
   * a)} instance ({@code cardano-binary}) emits the <b>raw mantissa integer, i.e. picoseconds</b>
   * (cardano-slotting {@code Time.hs}:79-87). This is <em>unlike</em> {@code EraParams.slotLength}
   * (a {@code SlotLength}, encoded as a plain integer of <b>milliseconds</b> via {@code
   * slotLengthToMillisec}). So one {@code EraSummary} mixes units: {@code Bound.time} =
   * picoseconds, {@code EraParams.slotLength} = milliseconds. We therefore emit {@code Bound.time}
   * as {@code seconds × 1e12} — a CBOR bignum (tag 2) once it exceeds {@code 2^64} (mainnet's
   * Shelley boundary is {@code 89,856,000 s = 8.9856e19 ps}), a bare uint otherwise. Writing it as
   * a plain integer of seconds (as this used to) understates every boundary by {@code 1e12}, so
   * cardano-cli reads the Byron→Shelley boundary as {@code ~0 s} — collapsing the entire Byron
   * era's wall-clock and making {@code query tip}'s client-computed {@code syncProgress} read
   * {@code ~67.72%} on mainnet even at tip (Byron's {@code 89,856,000 s} vanish from the tip time).
   * See {@code Regression_n2c_syncprogress_byron_prefix} and {@code
   * lode/research/ledger/n2c-syncprogress-rca.md}.
   */
  private byte[] interpreter() {
    EpochSchedule s = epochSchedule();
    CborWriter w = new CborWriter();
    long safeFromTip = safeFromTipSlots != null ? safeFromTipSlots : 25_920L;
    long shelleySlotMs = shelleySlotLengthMs != null ? shelleySlotLengthMs : 1_000L;
    if (!s.hasByronPrefix()) {
      // Preview, or a from-genesis devnet: a single open-ended Praos era from genesis.
      w.writeArrayHeader(1);
      writeEraSummary(w, 0, 0, 0, null, s.shelleyEpochLength(), shelleySlotMs, safeFromTip);
      return w.toByteArray();
    }
    // PreProd / Mainnet: Byron prefix, then the Shelley-onward era. Byron slots are 20 s, so the
    // boundary's Bound.time — in SECONDS (see the unit note above) — is shelleyFirstSlot × 20.
    long boundaryTimeSec = s.shelleyFirstSlot() * 20L;
    long[] boundary = {boundaryTimeSec, s.shelleyFirstSlot(), s.shelleyFirstEpoch()};
    w.writeArrayHeader(2);
    writeEraSummary(w, 0, 0, 0, boundary, s.byronSlotsPerEpoch(), 20_000, 25_920L); // Byron
    writeEraSummary(
        w,
        boundaryTimeSec,
        s.shelleyFirstSlot(),
        s.shelleyFirstEpoch(),
        null,
        s.shelleyEpochLength(),
        1_000,
        25_920L); // Shelley+
    return w.toByteArray();
  }

  /**
   * Picoseconds per second — the {@code Pico}/{@code Fixed E12} resolution {@code Bound.time} uses.
   */
  private static final BigInteger PICOSECONDS_PER_SECOND = BigInteger.valueOf(1_000_000_000_000L);

  /**
   * Write a {@code Bound.time} ({@code RelativeTime}) given the time in <b>seconds</b>, emitting it
   * as PICOSECONDS ({@code seconds × 1e12}) — see the unit note on {@link #interpreter}. Uses
   * {@link CborWriter#writeInteger} so mainnet's Shelley boundary ({@code 89,856,000 s = 8.9856e19
   * ps > 2^64}) goes out as the canonical CBOR bignum (tag 2), while a value that fits stays a bare
   * uint.
   */
  private static void writeBoundTimeSeconds(CborWriter w, long seconds) {
    w.writeInteger(PICOSECONDS_PER_SECOND.multiply(BigInteger.valueOf(seconds)));
  }

  /**
   * Append one {@code EraSummary}; {@code end == null} means {@code EraUnbounded}. {@code
   * startTime}/{@code end[0]} are Bound.time in <b>seconds</b> (emitted as picoseconds — see the
   * unit note on {@link #interpreter}); {@code slotLengthMs} is milliseconds.
   */
  private static void writeEraSummary(
      CborWriter w,
      long startTime,
      long startSlot,
      long startEpoch,
      long[] end,
      long epochSize,
      long slotLengthMs,
      long safeFromTip) {
    w.writeArrayHeader(3) // EraSummary [start, end, params]
        .writeArrayHeader(3); // start Bound [time, slot, epoch]
    writeBoundTimeSeconds(w, startTime); // RelativeTime — picoseconds on the wire
    w.writeUInt(startSlot).writeUInt(startEpoch);
    if (end == null) {
      w.writeNull(); // EraEnd = EraUnbounded
    } else {
      w.writeArrayHeader(3); // EraEnd = Bound [time, slot, epoch]
      writeBoundTimeSeconds(w, end[0]); // RelativeTime — picoseconds on the wire
      w.writeUInt(end[1]).writeUInt(end[2]);
    }
    w.writeArrayHeader(4) // EraParams [epochSize, slotLength, safeZone, genesisWindow]
        .writeUInt(epochSize)
        .writeUInt(slotLengthMs)
        .writeArrayHeader(3) // SafeZone = StandardSafeZone
        .writeUInt(0)
        .writeUInt(safeFromTip)
        .writeArrayHeader(1)
        .writeUInt(0) // encodeSafeBeforeEpoch (legacy compat)
        .writeUInt(129_600); // genesisWindow
  }
}
