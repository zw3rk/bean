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
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryHandler;
import com.zw3rk.bean.node.EpochSchedule;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Optional;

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

  private final long networkMagic;
  private final NodeQueryState state;

  /** A stub node (genesis tip, empty UTxO, default pparams). */
  public LocalStateQueryDispatcher(long networkMagic) {
    this(networkMagic, NodeQueryState.GENESIS);
  }

  /**
   * Serve from {@code state} — a chain-following / snapshot-loaded node's real tip/UTxO/pparams.
   */
  public LocalStateQueryDispatcher(long networkMagic, NodeQueryState state) {
    this.networkMagic = networkMagic;
    this.state = state;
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
   * GetUTxOByTxIn / {@code [2, 10, creds]} GetFilteredDelegationsAndRewardAccounts / {@code [1, 3]}
   * GetCurrentPParams. Results carry the current-era success envelope {@code [1, result]}
   * (encodeEitherMismatch Right with the HardFork enabled).
   */
  private byte[] queryIfCurrent(CborReader r) {
    r.readArrayHeader(); // [eraIndex, innerEraQuery]  (encodeNS)
    long eraIndex = r.readUInt();
    if (eraIndex != CONWAY_ERA_INDEX) {
      throw new UnsupportedOperationException(
          "only Conway-era queries are served; era " + eraIndex);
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
          // GetFilteredDelegationsAndRewardAccounts — `transaction build` issues this for a tx with
          // stake certs/withdrawals, to learn whether the stake credentials are already registered
          // (so it can size the key deposit). The result is [delegations, rewardAccounts].
          case 10 -> delegationsAndRewardsOrEmpty(state.delegationsAndRewardsCbor(arg));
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

  /** The synced node's real protocol parameters, else the built-in deployed-Conway default. */
  private byte[] protocolParameters() {
    byte[] real = state.protocolParametersCbor();
    return real != null ? real : defaultConwayPParams();
  }

  /**
   * A CBOR rational ({@code UnitInterval}/{@code NonNegativeInterval}) = tag 30 {@code [num, den]}.
   */
  private static void ratio(CborWriter w, long num, long den) {
    w.writeTag(30).writeArrayHeader(2).writeUInt(num).writeUInt(den);
  }

  /**
   * A complete <b>deployed-Conway</b> {@code PParams} — the <b>31</b>-field positional array {@code
   * cardano-cli 10.15.1} expects (verified live), with plausible Preview-like values and an
   * <em>empty</em> cost-model map (no Plutus cost models; enough for {@code query
   * protocol-parameters} and non-script fee calc). Coin/size/count fields are bare uints; intervals
   * are tag-30 ratios; protocol version is {@code [major, minor]}; ex-units are {@code [mem,
   * steps]}; poolVotingThresholds is 5 unit intervals (incl. ppSecurityGroup) and
   * drepVotingThresholds 10; a trailing {@code minFeeRefScriptCostPerByte} (a NonNegativeInterval)
   * is field 31. (The current cardano-ledger HEAD {@code Conway/PParams.hs} encodes a newer,
   * divergent 30-field layout — poolVT 4, no ref-script field — so we follow the live wire here.)
   */
  private static byte[] defaultConwayPParams() {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    w.writeUInt(44); // 1 minFeeA
    w.writeUInt(155_381); // 2 minFeeB
    w.writeUInt(90_112); // 3 maxBlockBodySize
    w.writeUInt(16_384); // 4 maxTxSize
    w.writeUInt(1_100); // 5 maxBlockHeaderSize
    w.writeUInt(2_000_000); // 6 keyDeposit
    w.writeUInt(500_000_000); // 7 poolDeposit
    w.writeUInt(18); // 8 eMax (poolRetireMaxEpoch)
    w.writeUInt(500); // 9 nOpt (stakePoolTargetNum)
    ratio(w, 3, 10); // 10 a0 (poolPledgeInfluence)
    ratio(w, 3, 1_000); // 11 rho (monetaryExpansion)
    ratio(w, 2, 10); // 12 tau (treasuryCut)
    w.writeArrayHeader(2).writeUInt(10).writeUInt(0); // 13 protocolVersion [major, minor]
    w.writeUInt(170_000_000); // 14 minPoolCost
    w.writeUInt(4_310); // 15 coinsPerUTxOByte
    w.writeMapHeader(0); // 16 costModels (empty)
    w.writeArrayHeader(2); // 17 prices [mem, steps]
    ratio(w, 577, 10_000);
    ratio(w, 721, 10_000_000);
    w.writeArrayHeader(2).writeUInt(14_000_000).writeUInt(10_000_000_000L); // 18 maxTxExUnits
    w.writeArrayHeader(2).writeUInt(62_000_000).writeUInt(20_000_000_000L); // 19 maxBlockExUnits
    w.writeUInt(5_000); // 20 maxValSize
    w.writeUInt(150); // 21 collateralPercentage
    w.writeUInt(3); // 22 maxCollateralInputs
    w.writeArrayHeader(5); // 23 poolVotingThresholds (5 incl. ppSecurityGroup — deployed Conway)
    for (int i = 0; i < 5; i++) {
      ratio(w, 51, 100);
    }
    w.writeArrayHeader(10); // 24 drepVotingThresholds (10 unit intervals)
    for (int i = 0; i < 10; i++) {
      ratio(w, 51, 100);
    }
    w.writeUInt(0); // 25 committeeMinSize
    w.writeUInt(146); // 26 committeeMaxTermLength
    w.writeUInt(6); // 27 govActionLifetime
    w.writeUInt(100_000_000_000L); // 28 govActionDeposit
    w.writeUInt(500_000_000); // 29 drepDeposit
    w.writeUInt(20); // 30 drepActivity
    ratio(w, 15, 1); // 31 minFeeRefScriptCostPerByte (NonNegativeInterval; deployed Conway, PV9+)
    return w.toByteArray();
  }

  /**
   * {@code QueryHardFork}: {@code [1]} (tag 0) GetInterpreter, {@code [1]} (tag 1) GetCurrentEra.
   */
  private byte[] queryHardFork(CborReader r) {
    r.readArrayHeader();
    long hf = r.readUInt();
    return switch ((int) hf) {
      case 0 -> interpreter(); // GetInterpreter (era history)
      case 1 -> new CborWriter().writeUInt(CONWAY_ERA_INDEX).toByteArray(); // GetCurrentEra (bare)
      default -> throw new UnsupportedOperationException("unsupported QueryHardFork tag " + hf);
    };
  }

  // ----- result encoders (bare; QueryHardFork / top-level results carry no [1,…] envelope) -----

  /**
   * {@code SystemStart} = {@code toCBOR UTCTime} = {@code [year, dayOfYear, picosecondsOfDay]}
   * (cardano-binary). Network system starts are midnight UTC (picoseconds 0).
   */
  private byte[] systemStart() {
    LocalDate start = systemStartDate();
    return new CborWriter()
        .writeArrayHeader(3)
        .writeUInt(start.getYear())
        .writeUInt(start.getDayOfYear())
        .writeUInt(0)
        .toByteArray();
  }

  private LocalDate systemStartDate() {
    // The genesis system start per network (midnight UTC); Preview is the default.
    ZonedDateTime z =
        switch ((int) networkMagic) {
          case 1 -> ZonedDateTime.of(2022, 6, 21, 0, 0, 0, 0, ZoneOffset.UTC); // Preprod
          case 764824073 -> ZonedDateTime.of(2017, 9, 23, 0, 0, 0, 0, ZoneOffset.UTC); // Mainnet
          default -> ZonedDateTime.of(2022, 10, 25, 0, 0, 0, 0, ZoneOffset.UTC); // Preview
        };
    return z.toLocalDate();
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
   * cardano-cli} maps the tip slot to the <b>correct epoch</b>. {@code cardano-cli} finds the era
   * whose slot range contains the tip and computes {@code epoch = eraStartEpoch + (slot −
   * eraStartSlot) / eraEpochSize} — so the epoch is fixed by the eras' slot/epoch bounds + epoch
   * sizes (the {@code time} field only feeds wall-clock sync %).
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
    // boundary's relative time is shelleyFirstSlot × 20000 ms (kept consistent with slotLength).
    long boundaryTimeMs = s.shelleyFirstSlot() * 20_000L;
    long[] boundary = {boundaryTimeMs, s.shelleyFirstSlot(), s.shelleyFirstEpoch()};
    w.writeArrayHeader(2);
    writeEraSummary(w, 0, 0, 0, boundary, s.byronSlotsPerEpoch(), 20_000); // Byron
    writeEraSummary(
        w,
        boundaryTimeMs,
        s.shelleyFirstSlot(),
        s.shelleyFirstEpoch(),
        null,
        s.shelleyEpochLength(),
        1_000); // Shelley+
    return w.toByteArray();
  }

  /** Append one {@code EraSummary}; {@code end == null} means {@code EraUnbounded}. */
  private static void writeEraSummary(
      CborWriter w,
      long startTime,
      long startSlot,
      long startEpoch,
      long[] end,
      long epochSize,
      long slotLengthMs) {
    w.writeArrayHeader(3) // EraSummary [start, end, params]
        .writeArrayHeader(3) // start Bound [time, slot, epoch]
        .writeUInt(startTime)
        .writeUInt(startSlot)
        .writeUInt(startEpoch);
    if (end == null) {
      w.writeNull(); // EraEnd = EraUnbounded
    } else {
      w.writeArrayHeader(3) // EraEnd = Bound [time, slot, epoch]
          .writeUInt(end[0])
          .writeUInt(end[1])
          .writeUInt(end[2]);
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
