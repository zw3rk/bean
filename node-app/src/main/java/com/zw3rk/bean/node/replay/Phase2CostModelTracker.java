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
package com.zw3rk.bean.node.replay;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.node.EpochSchedule;
import com.zw3rk.bean.node.GovernanceTracker;
import com.zw3rk.bean.node.genesis.ByronGenesis;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.node.localclient.ConwayDefaults;
import com.zw3rk.bean.node.mithril.MithrilJson;
import java.util.Map;

/**
 * Per-epoch {@code cost_models} sourcing for the from-genesis phase-2 soak (ADR-0027, Incr 2.5).
 * The G2 soak seeded <b>one static</b> V3 cost model from a Conway snapshot and applied it to every
 * Conway block; but {@code cost_models} evolved across Conway (PV9→PV10→PV11 + governance {@code
 * ParameterChange} actions), so script txs at earlier epochs diverged (safe-direction) because they
 * were phase-2'd against the wrong-epoch model. This tracker fixes the staleness: it folds the
 * <b>same governance state machine the live follow uses</b> across the replay's Conway blocks and,
 * at each epoch boundary, exposes the cost model active at that epoch.
 *
 * <p><b>Self-contained seed (no external snapshot needed).</b> At the Conway boundary the gov
 * state/pparams are seeded from the genesis files exactly as {@link GenesisStakingReplayMain} does
 * ({@link GenesisStakingReplay#enableSelfContainedRatify}): Shelley scalars + the Alonzo/Conway
 * hard-fork additions, overlaid onto a Conway pparams base whose {@code cost_models} (positional
 * index 15) carries the deployed V3 model — taken from {@code conway-genesis.json}'s {@code
 * plutusV3CostModel} (the V3 model active at the Conway hard fork), or from the optional Conway
 * {@code --conway-snapshot} pparams override/fallback. A {@link
 * GovernanceTracker#forMonotonicReplay monotonic} {@link GovernanceTracker} is folded across the
 * replay's blocks (the same fold {@link GenesisStakingReplayMain} runs); at every Conway epoch
 * boundary {@link GenesisStakingReplay#advanceEpochTo} runs the recurring enactment, applying any
 * ratified {@code cost_models} ParameterChange (the updatable Conway pparam {@link Enact} handles)
 * to the served pparams array. {@link GenesisStakingReplay#currentPParams()} then carries the cost
 * model active at the current epoch, which we re-parse via {@link
 * SnapshotLoader#protocolParamsFromArray} into the {@link ProtocolParams} the soak passes to {@code
 * Phase2Validator.evaluateScripts}.
 *
 * <p><b>Cached per epoch.</b> {@code currentPParams()} is re-parsed only when the epoch advances —
 * the per-block hot path then just returns the cached {@link ProtocolParams} for the block's epoch.
 *
 * <p><b>Not thread-safe.</b> A replay is a sequential fold; feed blocks from the one replay thread,
 * the same thread {@link Phase2GenesisSoak} folds on.
 */
public final class Phase2CostModelTracker {

  /**
   * The from-genesis staking + governance fold (the same composition GenesisStakingReplayMain
   * uses).
   */
  private final GenesisStakingReplay replay;

  private final EpochSchedule epochs;

  /**
   * The cost model active at the current epoch, re-parsed from {@code currentPParams()} on advance.
   */
  private ProtocolParams currentEpochParams;

  /** The epoch {@link #currentEpochParams} was parsed for (-1 = not yet computed). */
  private long currentEpochParamsEpoch = -1;

  private Phase2CostModelTracker(GenesisStakingReplay replay, EpochSchedule epochs) {
    this.replay = replay;
    this.epochs = epochs;
  }

  /**
   * Build a tracker from the genesis files (the self-contained path). The Conway pparams base
   * carries the deployed V3 cost model, sourced — in priority order — from {@code conwaySnapshotV3}
   * (a Conway snapshot's pparams, the optional override) then from {@code conway-genesis.json}'s
   * {@code plutusV3CostModel}.
   *
   * @param shelleyGenesisJson shelley-genesis.json (maxSupply, epoch length, reward params)
   * @param byronGenesisJson byron-genesis.json (the genesis-funded ADA → initial reserves)
   * @param alonzoGenesisJson alonzo-genesis.json (the Alonzo scalar additions)
   * @param conwayGenesisJson conway-genesis.json (the Conway scalars + initial {@code
   *     plutusV3CostModel})
   * @param network preview | preprod | mainnet (the epoch schedule)
   * @param conwayProtocolMajor the deployed-Conway PV at the Conway boundary
   * @param conwaySnapshotPParams a Conway snapshot's pparams CBOR carrying the V3 cost model, or
   *     {@code null} to use the conway-genesis {@code plutusV3CostModel}
   */
  public static Phase2CostModelTracker fromGenesis(
      String shelleyGenesisJson,
      String byronGenesisJson,
      String alonzoGenesisJson,
      String conwayGenesisJson,
      String network,
      long conwayProtocolMajor,
      byte[] conwaySnapshotPParams) {
    ShelleyGenesis shelley = ShelleyGenesis.parse(shelleyGenesisJson);
    ByronGenesis byron = ByronGenesis.parse(byronGenesisJson);
    EpochSchedule epochs = EpochSchedule.forNetwork(network);

    // The genesis money pots (reserves at the Byron→Shelley boundary) + reward params — the reward
    // tick is what rotates the snapshots so the recurring enactment has live RATIFY inputs (mirrors
    // GenesisStakingReplayMain). Phase-2 does not depend on the reward amounts; we wire them only
    // so
    // the boundary rotation + enactment run, which is what advances cost_models across epochs.
    long reserves = shelley.maxLovelaceSupply() - byron.totalGenesisLovelace();
    Pots genesisPots = new Pots(0L, reserves, 0L);

    LedgerState ledger = new LedgerState();
    GovernanceTracker governance = GovernanceTracker.forMonotonicReplay();
    GenesisStakingReplay replay = new GenesisStakingReplay(ledger, governance, epochs);
    replay.seedGenesis();
    replay.enableRewards(
        shelley.slotCoeffInverse(),
        shelley.epochLength(),
        shelley.maxLovelaceSupply(),
        shelley.rewardParams(),
        genesisPots);

    // The Conway pparams base whose cost_models (idx 15) carries the deployed V3 model. The
    // recurring enactment runs from the FIRST epoch boundary (bootstrap = -1: enactment from epoch
    // 0+1=… actually epoch 0 onward) so cost_models tracks every Conway boundary from genesis.
    byte[] base = baseWithV3CostModel(conwayGenesisJson, conwaySnapshotPParams);
    replay.enableSelfContainedRatify(
        shelley,
        alonzoGenesisJson,
        conwayGenesisJson,
        /* bootstrapEpoch (enactment from bootstrap+1) */ -1L,
        conwayProtocolMajor,
        base);
    return new Phase2CostModelTracker(replay, epochs);
  }

  /**
   * Fold one block (in chain order), advancing the governance state machine across any epoch
   * boundary it passes — which applies any ratified {@code cost_models} ParameterChange to the
   * served pparams (the next call to {@link #protocolParamsForEpoch} on the new epoch picks it up).
   * Call this for every segwit-era block, in the same chain order the soak observes, so the gov
   * fold stays in lock-step with the phase-2 cross-check.
   */
  public void applyBlock(LedgerPoint point, byte[] rawBlock) {
    replay.applyBlock(point, rawBlock);
  }

  /**
   * The {@link ProtocolParams} — including the {@code cost_models} active at {@code epoch} — the
   * soak should phase-2-evaluate {@code epoch}'s blocks against. Re-parses {@link
   * GenesisStakingReplay#currentPParams()} (the served pparams as evolved by enacted governance)
   * only when the epoch advances; otherwise returns the cached value.
   */
  public ProtocolParams protocolParamsForEpoch(long epoch) {
    if (currentEpochParamsEpoch == epoch && currentEpochParams != null) {
      return currentEpochParams;
    }
    byte[] pparams = replay.currentPParams();
    currentEpochParams = SnapshotLoader.protocolParamsFromArray(pparams);
    currentEpochParamsEpoch = epoch;
    return currentEpochParams;
  }

  /** The epoch the given absolute slot falls in (for the soak's per-block selection). */
  public long epochOf(long slot) {
    return epochs.epochOf(slot);
  }

  /**
   * The cost model active at the epoch the absolute {@code slot} falls in — the soak's per-slot
   * selection ({@link Phase2GenesisSoak.PerEpochCostModel}).
   */
  public ProtocolParams forSlot(long slot) {
    return protocolParamsForEpoch(epochOf(slot));
  }

  /**
   * The Conway pparams base array whose {@code cost_models} (positional idx 15) carries the
   * deployed V3 model. Priority: a supplied Conway snapshot's pparams (its full cost-model
   * surround), else the built-in deployed-Conway default ({@link ConwayDefaults}) with {@code
   * conway-genesis.json}'s {@code plutusV3CostModel} overlaid at idx 15 (via an {@code Enact}
   * {@code cost_models} ParameterChange, key 18 → idx 15). Package-visible for the regression test.
   */
  static byte[] baseWithV3CostModel(String conwayGenesisJson, byte[] conwaySnapshotPParams) {
    if (conwaySnapshotPParams != null) {
      return conwaySnapshotPParams.clone();
    }
    long[] v3 = plutusV3CostModel(conwayGenesisJson);
    CostModels cm = new CostModels(Map.of(CostModels.PLUTUS_V3, v3));
    // Overlay the cost_models onto the deployed-Conway base via a protocol_param_update {18:
    // cost_models}; key 18 maps to the array's positional idx 15 (Enact.arrayIndexForUpdateKey).
    byte[] ppUpdate =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(18)
            .writeEncoded(encodeCostModels(cm))
            .toByteArray();
    return Enact.applyParameterChange(ConwayDefaults.pparams(), ppUpdate);
  }

  /** The {@code plutusV3CostModel} integer vector from {@code conway-genesis.json}. */
  private static long[] plutusV3CostModel(String conwayGenesisJson) {
    Object root = MithrilJson.parse(conwayGenesisJson);
    if (!(root instanceof Map<?, ?> g) || !(g.get("plutusV3CostModel") instanceof Iterable<?> v)) {
      throw new IllegalArgumentException(
          "conway-genesis.json: missing or non-array 'plutusV3CostModel'");
    }
    java.util.List<Long> values = new java.util.ArrayList<>();
    for (Object e : v) {
      if (!(e instanceof Number n)) {
        throw new IllegalArgumentException("plutusV3CostModel: expected integers");
      }
      values.add(n.longValue());
    }
    long[] out = new long[values.size()];
    for (int i = 0; i < out.length; i++) {
      out[i] = values.get(i);
    }
    return out;
  }

  /**
   * Encode a {@link CostModels} as the Conway {@code cost_models} CBOR map {@code { language :
   * [int...] }} (the form {@link CostModels#decode} reads). Definite-length map + definite-length
   * vectors; values are signed ints per the CDDL (some cost params are negative).
   */
  static byte[] encodeCostModels(CostModels cm) {
    Map<Integer, long[]> byLang = cm.byLanguage();
    CborWriter w = new CborWriter().writeMapHeader(byLang.size());
    for (Map.Entry<Integer, long[]> e : byLang.entrySet()) {
      w.writeUInt(e.getKey());
      long[] v = e.getValue();
      w.writeArrayHeader(v.length);
      for (long c : v) {
        w.writeInt(c);
      }
    }
    return w.toByteArray();
  }
}
