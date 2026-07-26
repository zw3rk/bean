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

import com.zw3rk.bean.ledger.conway.ConwayProtocolParams;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryHandler;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Optional;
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

  private final long networkMagic;
  private final NodeQueryState state;

  /**
   * The era of the chain tip — Conway before the Conway→Dijkstra hard fork, Dijkstra after. Drives
   * {@code GetCurrentEra} (so a cardano-cli builds a tx in the right era) and which {@code
   * QueryIfCurrent} era the dispatcher serves. A function so it tracks the live tip as the node
   * crosses the fork; defaults to Conway for the snapshot/stub paths.
   */
  private final Supplier<Era> currentEra;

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
    this.networkMagic = networkMagic;
    this.state = state;
    this.currentEra = currentEra;
  }

  @Override
  public byte[] answer(byte[] queryCbor) {
    CborReader r = new CborReader(MemorySegment.ofArray(queryCbor));
    r.readArrayHeader();
    long tag = r.readUInt();
    return switch ((int) tag) {
      case 1 -> systemStart(); // GetSystemStart
      case 2 -> chainBlockNo(); // GetChainBlockNo
      case 3 -> chainPoint(); // GetChainPoint
      case 0 -> blockQuery(r); // BlockQuery → HardFork dispatch
      default -> throw new UnsupportedOperationException("unsupported top-level query tag " + tag);
    };
  }

  /**
   * Dispatch a HardFork block query: {@code [2, hfq]} QueryHardFork / {@code [0, ns]} IfCurrent.
   */
  private byte[] blockQuery(CborReader r) {
    r.readArrayHeader();
    long arm = r.readUInt();
    return switch ((int) arm) {
      case 2 -> queryHardFork(r);
      case 0 -> queryIfCurrent(r);
      default -> throw new UnsupportedOperationException("unsupported HardFork query arm " + arm);
    };
  }

  /**
   * {@code QueryIfCurrent}: {@code [2, eraIndex, innerEraQuery]} — an era-specific (Conway) query.
   * The inner Shelley query is {@code [2, 6, addrs]} GetUTxOByAddress / {@code [2, 15, txins]}
   * GetUTxOByTxIn / {@code [2, 10, creds]} GetFilteredDelegationsAndRewardAccounts / {@code [1,
   * 16]} GetStakePools / {@code [2, 22, creds]} GetStakeDelegDeposits / {@code [2, 17, poolIds]}
   * GetStakePoolParams / {@code [1, 37]} GetStakeDistribution2 / {@code [2, 28, creds]}
   * GetFilteredVoteDelegatees / {@code [2, 31, gids]} GetProposals / {@code [2, 9, inner]} GetCBOR
   * (wrapping {@code GetPoolState} 19 / {@code GetStakeSnapshots} 20) / {@code [1, 3]}
   * GetCurrentPParams. Results carry the current-era success envelope {@code [1, result]}
   * (encodeEitherMismatch Right with the HardFork enabled). Conway (index 6) and Dijkstra (index 7)
   * are served — Dijkstra reuses the Conway query surface (#99); any other era is rejected (a clear
   * failure, not a wrong answer).
   */
  private byte[] queryIfCurrent(CborReader r) {
    r.readArrayHeader(); // [eraIndex, innerEraQuery]  (encodeNS)
    long eraIndex = r.readUInt();
    // The inner Shelley query (pparams/utxo/deleg/staking) is era-independent, so we serve both
    // Conway (6) and Dijkstra (7) — Dijkstra reuses the Conway query surface, the only wire
    // difference being the era index in the envelope (#99). A from-genesis / snapshot follower's
    // currentEra defaults to Conway, yet a Dijkstra-aware cardano-cli wraps the same query in the
    // era-7 envelope; we accept it regardless of the tracked tip era. We also keep accepting the
    // live tip era explicitly, so a future era the tip reports is served as it lands. Any other era
    // is rejected — a clear failure (the server turns it into MsgFailure), not a wrong answer.
    if (eraIndex != CONWAY_ERA_INDEX
        && eraIndex != DIJKSTRA_ERA_INDEX
        && eraIndex != currentEra.get().telescopeIndex()) {
      throw new UnsupportedOperationException(
          "only Conway / Dijkstra / current-era ("
              + currentEra.get().displayName()
              + ") queries are served; era "
              + eraIndex);
    }
    long innerLen = r.readArrayHeader(); // inner Shelley query: [tag] or [tag, arg]
    long tag = r.readUInt();
    byte[] arg = innerLen >= 2 ? r.readRawItem().toArray(ValueLayout.JAVA_BYTE) : null;
    byte[] result =
        switch ((int) tag) {
          case 3 -> protocolParameters(); // GetCurrentPParams
          // GetUTxOByAddress / GetUTxOByTxIn: the node's UTxO at the queried addresses/inputs (a
          // synced node), else an empty map — what an unfunded / no-ledger node holds.
          case 6 -> utxoOrEmpty(state.utxoByAddressCbor(arg));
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
          // is
          // PoolDistr = [map<poolId, IndividualPoolStake>, totalActiveStake].
          case 37 -> poolDistrOrEmpty(state.stakeDistributionCbor());
          // GetFilteredVoteDelegatees — the 3rd query `query stake-address-info` fires (Conway).
          // The
          // result is map<credential, DRep> (the vote delegatee per stake cred); empty means none
          // of
          // the queried creds delegate their vote (the common case). bean's query source does not
          // track per-cred vote delegation, so it answers empty (see NodeQueryState).
          case 28 -> voteDelegateesOrEmpty(state.voteDelegateesCbor(arg));
          // GetProposals — the 4th query `query stake-address-info` fires (Conway), to size the
          // gov-
          // action-deposit column. The result is seq<GovActionState>; bean does not expose the full
          // GovActionState, so it answers the empty sequence — a shape-correct reply the cli
          // accepts.
          case 31 -> proposalsOrEmpty(state.proposalsCbor(arg));
          // GetCBOR — `query pool-state` (19) / `query stake-snapshot` (20) are wrapped in GetCBOR;
          // the inner query is the arg, and the result is a CBOR bytestring (mkSerialised).
          case 9 -> getCbor(arg);
          default ->
              throw new UnsupportedOperationException(
                  "Conway query tag " + tag + " needs a loaded ledger (not yet served)");
        };
    // QueryIfCurrent success (current era) = [1, result].
    return new CborWriter().writeArrayHeader(1).writeEncoded(result).toByteArray();
  }

  private static byte[] utxoOrEmpty(byte[] utxo) {
    return utxo != null ? utxo : new CborWriter().writeMapHeader(0).toByteArray();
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
    return dr != null
        ? dr
        : new CborWriter().writeArrayHeader(2).writeMapHeader(0).writeMapHeader(0).toByteArray();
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
    return deposits != null ? deposits : new CborWriter().writeMapHeader(0).toByteArray();
  }

  /**
   * {@code GetStakePoolParams} result = {@code map<poolId, StakePoolParams>} (params per queried,
   * registered pool). A node that does not track the pool state answers an <b>empty map</b>.
   */
  private static byte[] poolParamsOrEmpty(byte[] params) {
    return params != null ? params : new CborWriter().writeMapHeader(0).toByteArray();
  }

  /**
   * {@code GetStakeDistribution2} result = {@code PoolDistr = [map<poolId, IndividualPoolStake>,
   * totalActiveStake]}. An unsynced node answers the empty distribution {@code [{}, 0]}.
   */
  private static byte[] poolDistrOrEmpty(byte[] distr) {
    return distr != null
        ? distr
        : new CborWriter().writeArrayHeader(2).writeMapHeader(0).writeUInt(0).toByteArray();
  }

  /**
   * {@code GetFilteredVoteDelegatees} result = {@code map<credential, DRep>}. A node not tracking
   * per-credential vote delegation (bean's query source) answers the <b>empty map</b> {@code {}} —
   * "none of the queried credentials delegate their vote", correct for the common case and
   * sufficient for {@code query stake-address-info} to complete.
   */
  private static byte[] voteDelegateesOrEmpty(byte[] delegatees) {
    return delegatees != null ? delegatees : new CborWriter().writeMapHeader(0).toByteArray();
  }

  /**
   * {@code GetProposals} result = {@code seq<GovActionState>}. bean does not expose the full
   * GovActionState, so it answers the <b>empty sequence</b> {@code []} — a spec-valid,
   * shape-correct reply (an empty Seq is a definite-length zero array) that {@code query
   * stake-address-info} accepts for an address with no proposals.
   */
  private static byte[] proposalsOrEmpty(byte[] proposals) {
    return proposals != null ? proposals : new CborWriter().writeArrayHeader(0).toByteArray();
  }

  /**
   * {@code GetCBOR query} ({@code Ouroboros.Consensus.Shelley.Ledger.Query} tag 9): the inner query
   * is the argument, and the reply is its result re-serialised as a single CBOR byte string ({@code
   * mkSerialised}). bean serves the two GetCBOR-wrapped staking queries here — {@code GetPoolState}
   * (19) and {@code GetStakeSnapshots} (20) — whose {@link NodeQueryState} methods already return
   * the bytestring-wrapped result; an unsynced node returns the empty inner result, wrapped.
   *
   * @param innerQueryCbor the wrapped inner query {@code [tag, Maybe(set<poolId>)]}
   */
  private byte[] getCbor(byte[] innerQueryCbor) {
    CborReader r = new CborReader(MemorySegment.ofArray(innerQueryCbor));
    long len = r.readArrayHeader(); // [tag] or [tag, arg]
    long tag = r.readUInt();
    byte[] arg = len >= 2 ? r.readRawItem().toArray(ValueLayout.JAVA_BYTE) : null;
    return switch ((int) tag) {
      case 19 -> poolStateOrEmpty(state.poolStateCbor(arg));
      case 20 -> stakeSnapshotsOrEmpty(state.stakeSnapshotsCbor(arg));
      default ->
          throw new UnsupportedOperationException("unsupported GetCBOR-wrapped query tag " + tag);
    };
  }

  /**
   * {@code GetPoolState} reply = a CBOR bytestring holding {@code QueryPoolStateResult =
   * [registered, future, retiring, deposits]}. The empty form (unsynced) is the four-empty-map
   * struct wrapped as a bytestring.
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
    return new CborWriter().writeBytes(empty).toByteArray();
  }

  /**
   * {@code GetStakeSnapshots} reply = a CBOR bytestring holding {@code StakeSnapshots = [perPool,
   * markTotal, setTotal, goTotal]}. The empty form (unsynced) is an empty per-pool map + zero
   * totals, wrapped as a bytestring.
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
    return new CborWriter().writeBytes(empty).toByteArray();
  }

  /** The synced node's real protocol parameters, else the built-in deployed-Conway default. */
  private byte[] protocolParameters() {
    byte[] real = state.protocolParametersCbor();
    return real != null ? real : ConwayProtocolParams.pparams();
  }

  /**
   * {@code QueryHardFork}: {@code [1]} (tag 0) GetInterpreter, {@code [1]} (tag 1) GetCurrentEra.
   */
  private byte[] queryHardFork(CborReader r) {
    r.readArrayHeader();
    long hf = r.readUInt();
    return switch ((int) hf) {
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
    ZonedDateTime start =
        Instant.ofEpochMilli(
                SlotTime.forNetwork(EpochSchedule.networkName(networkMagic)).systemStartMs())
            .atZone(ZoneOffset.UTC);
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
    EpochSchedule s = EpochSchedule.forMagic(networkMagic);
    CborWriter w = new CborWriter();
    if (!s.hasByronPrefix()) {
      // Preview: a single open-ended Praos era from genesis.
      w.writeArrayHeader(1);
      writeEraSummary(w, 0, 0, 0, null, s.shelleyEpochLength(), 1_000);
      return w.toByteArray();
    }
    // PreProd / Mainnet: Byron prefix, then the Shelley-onward era. Byron slots are 20 s, so the
    // boundary's Bound.time — in SECONDS (see the unit note above) — is shelleyFirstSlot × 20.
    long boundaryTimeSec = s.shelleyFirstSlot() * 20L;
    long[] boundary = {boundaryTimeSec, s.shelleyFirstSlot(), s.shelleyFirstEpoch()};
    w.writeArrayHeader(2);
    writeEraSummary(w, 0, 0, 0, boundary, s.byronSlotsPerEpoch(), 20_000); // Byron
    writeEraSummary(
        w,
        boundaryTimeSec,
        s.shelleyFirstSlot(),
        s.shelleyFirstEpoch(),
        null,
        s.shelleyEpochLength(),
        1_000); // Shelley+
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
      long slotLengthMs) {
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
        .writeUInt(25_920)
        .writeArrayHeader(1)
        .writeUInt(0) // encodeSafeBeforeEpoch (legacy compat)
        .writeUInt(129_600); // genesisWindow
  }
}
