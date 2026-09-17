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
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PParamsScalars;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.node.genesis.ByronGenesis;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.ledger.conway.ConwayProtocolParams;
import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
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
 *
 * <p><b>QUARANTINE — off the production path (Bean Hardening Plan T11, finding F3).</b> Nothing
 * reachable from {@code FullNodeMain} calls this class; it is driven by {@link ChainDerivedCostModels}, itself driven only by {@link GenesisReplayMain}. Its output is
 * a derived cost-model table for that driver — a <b>harness result, not consensus evidence</b>: the node never consults it to
 * accept, reject, forge or serve anything, and a divergence here cannot by itself corrupt node
 * state.
 *
 * <p>Keep it that way. This package is a <em>second</em> implementation of ledger semantics that
 * has to track Conway/Dijkstra rule changes by hand, in the module with no ledger test depth, so
 * wiring it into a follow or resume path puts a shadow ledger on the consensus path — the exact
 * hazard F3 names. If a production path needs this rule, take it from {@code ledger-conway} (or
 * {@code ledger-dijkstra}) instead of reaching in here.
 */
public final class Phase2CostModelTracker implements Phase2GenesisSoak.PerEpochCostModelFold {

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
   * @param conwaySnapshotPParams a Conway snapshot's pparams CBOR — its deployed (stable) V1/V2
   *     cost models are merged into the base alongside the per-epoch V3 (FIX 1); {@code null} seeds
   *     only the conway-genesis {@code plutusV3CostModel} (V1/V2 then fall back to the variant-E
   *     default)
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
  @Override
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

  /**
   * The <b>enacted</b> protocol major version at the current (folded) epoch — read from the
   * gov-evolved served pparams ({@link GenesisStakingReplay#currentPParams()}). Used by {@link
   * ChainDerivedCostModels} to apply the authoritative vanRossem (PV ≥ 11) V1/V2 cost models at the
   * vanRossem boundary on a network with no vendored table. It is the enacted (not header) PV — the
   * served pparams carry only enacted governance — exactly the version the cost-model variant must
   * key off (the FIX-2 rationale).
   */
  public long enactedProtocolMajor() {
    return PParamsScalars.decode(replay.currentPParams()).protocolMajor();
  }

  /** The epoch the given absolute slot falls in (for the soak's per-block selection). */
  public long epochOf(long slot) {
    return epochs.epochOf(slot);
  }

  /**
   * The cost model active at the epoch the absolute {@code slot} falls in — the soak's per-slot
   * selection ({@link Phase2GenesisSoak.PerEpochCostModel}).
   */
  @Override
  public ProtocolParams forSlot(long slot) {
    return protocolParamsForEpoch(epochOf(slot));
  }

  /**
   * The Conway pparams base array whose {@code cost_models} (positional idx 15) carries the
   * deployed Plutus cost models the from-genesis soak phase-2-evaluates against (ADR-0027 G4 + Incr
   * 2.5).
   *
   * <p><b>V3 — the per-epoch base.</b> Always sourced from {@code conway-genesis.json}'s {@code
   * plutusV3CostModel} (the V3 model active at the Conway hard fork). The {@link GovernanceTracker}
   * fold then evolves it across the Conway boundaries (PV9→PV10→PV11 + {@code cost_models}
   * ParameterChange actions), so V3 tracks per epoch — exactly the G2.5 result that collapsed the
   * V3 residual. The V3 model deliberately does <em>not</em> come from a static snapshot (which
   * would freeze it at one epoch's value, the staleness the per-epoch tracking removes).
   *
   * <p><b>V1/V2 — the deployed (stable) vectors.</b> When a Conway snapshot's pparams is supplied
   * ({@code conwaySnapshotPParams}), its deployed PlutusV1 ({@code CostModels.forLanguage(0)}) and
   * PlutusV2 ({@code forLanguage(1)}) vectors are merged into the base alongside the per-epoch V3
   * (FIX 1). V1 (Alonzo-introduced) and V2 (Babbage-introduced) cost models are stable across
   * Conway, so the snapshot carries their deployed values — and seeding them here means {@code
   * Phase2Validator.costModelFor(V1/V2)} folds the <em>real deployed vector</em> onto the
   * protocol-version variant (G4), instead of falling back to {@link ConwayProtocolParams}'s empty
   * cost_models → the variant-E default, the over-strict path the from-genesis preprod soak's 66871
   * V2 + 5046 V1 safe-direction divergences came from (ADR-0027). The gov fold still tracks any
   * V1/V2 {@code cost_models} change, should one ever be enacted.
   *
   * <p>The combined {@code cost_models} map is overlaid onto the deployed-Conway base ({@link
   * ConwayProtocolParams}) via an {@link Enact} {@code cost_models} ParameterChange (key 18 → positional
   * idx 15). Without a snapshot, only the per-epoch V3 is seeded (the conway-genesis-only path).
   * Package-visible for the regression test.
   */
  static byte[] baseWithV3CostModel(String conwayGenesisJson, byte[] conwaySnapshotPParams) {
    // Build the combined cost_models in ascending language order (V1, V2, V3). V3 is ALWAYS the
    // per-epoch base (conway-genesis), never a static snapshot value, so the governance fold
    // remains the V3 authority across the era's boundaries (the G2.5 result).
    Map<Integer, long[]> models = new java.util.LinkedHashMap<>();
    // FIX 1: merge the snapshot's deployed (stable) V1/V2 vectors alongside the per-epoch V3, so
    // costModelFor(V1/V2) folds the real deployed coefficients (G4) rather than falling back to
    // ConwayProtocolParams' empty cost_models → the variant-E default (the over-strict path).
    if (conwaySnapshotPParams != null) {
      CostModels snapshot =
          SnapshotLoader.protocolParamsFromArray(conwaySnapshotPParams).costModels();
      snapshot
          .forLanguage(CostModels.PLUTUS_V1)
          .ifPresent(v -> models.put(CostModels.PLUTUS_V1, v));
      snapshot
          .forLanguage(CostModels.PLUTUS_V2)
          .ifPresent(v -> models.put(CostModels.PLUTUS_V2, v));
    }
    models.put(CostModels.PLUTUS_V3, plutusV3CostModel(conwayGenesisJson));
    CostModels cm = new CostModels(models);
    // Overlay the cost_models onto the deployed-Conway base via a protocol_param_update {18:
    // cost_models}; key 18 maps to the array's positional idx 15 (Enact.arrayIndexForUpdateKey).
    byte[] ppUpdate =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(18)
            .writeEncoded(cm.encodeCbor())
            .toByteArray();
    return Enact.applyParameterChange(ConwayProtocolParams.pparams(), ppUpdate);
  }

  /** The {@code plutusV3CostModel} integer vector from {@code conway-genesis.json}. */
  private static long[] plutusV3CostModel(String conwayGenesisJson) {
    Object root = DiagnosticsJson.parse(conwayGenesisJson);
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

}
