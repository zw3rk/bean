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
import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.EpochSchedule;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.node.localclient.ConwayDefaults;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * The <b>chain-derived</b> per-epoch Plutus {@code cost_models} source for the from-genesis phase-2
 * soak (ADR-0027 G2.5/G4) — the principled, network-agnostic replacement for the vendored koios
 * tables ({@link EpochCostModelTable}). The cost models are <em>on the chain</em> (in its genesis
 * configuration and its on-chain protocol-parameter updates / governance), and the soak already
 * replays the chain from genesis — so it <b>folds them</b>, rather than vendoring a per-network
 * table.
 *
 * <p>This is a {@link Phase2GenesisSoak.PerEpochCostModelFold}: the soak feeds every segwit block
 * into {@link #applyBlock} in chain order, then selects the model for a block's epoch with {@link
 * #forSlot}. It composes the chain's three cost-model mechanisms across the era boundaries — and it
 * <b>discovers the era boundaries from the observed block arms</b> (Alonzo arm {@value
 * Era#ALONZO}/Conway arm) during the fold, so it needs no per-network era-boundary epoch constants:
 *
 * <ol>
 *   <li><b>PlutusV1 — the Alonzo hard-fork seed.</b> V1 activates at the Alonzo HF; its initial
 *       value is part of the chain's genesis configuration ({@code alonzo-genesis.json}'s {@code
 *       costModels.PlutusV1}, flattened by {@link AlonzoGenesisCostModels} into the canonical wire
 *       order). It is seeded the first time an Alonzo block is observed. Available on any network —
 *       no koios table.
 *   <li><b>PlutusV1/V2 — the deployed (stable) vectors.</b> V1 (Alonzo) and V2 (Babbage) cost
 *       models are <em>stable</em> after their final pre-Conway value (the "Valentine" pv8 update),
 *       so a Conway snapshot's deployed {@code cost_models} carries their settled values — a
 *       chain-state source (FIX 1, the same one {@link Phase2CostModelTracker} uses). When a
 *       snapshot is supplied, its V1/V2 take over at the <b>Babbage HF</b> (the first Babbage block
 *       observed): the Alonzo segment keeps its alonzo-genesis V1 (Alonzo V1 ≠ Babbage V1), and
 *       from Babbage on the stable V1/V2 are used (byte-exact from pv8; a safe over-strict
 *       approximation across the narrow Babbage-pv7 window).
 *   <li><b>PlutusV3 + all Conway changes — the on-chain governance fold.</b> V3 activates at the
 *       Conway HF ({@code conway-genesis.json}'s {@code plutusV3CostModel}); thereafter every
 *       cost-model change is an on-chain Conway governance {@code ParameterChange}. The inner
 *       {@link Phase2CostModelTracker} folds exactly that state machine from genesis (the same one
 *       the live follow uses), so the Conway-onward models are byte-exact and fully chain-derived.
 *   <li><b>Pre-Conway on-chain {@code update} PPUs.</b> Should a Shelley→Babbage block carry a
 *       {@code protocol_param_update} with a {@code cost_models} entry (txbody key 6 → update; key
 *       18 = cost_models), the genesis-quorum (UPEC) winner is applied at its target epoch boundary
 *       ({@link PreConwayPParamUpdate}). The mechanism is correct for any network; empirically
 *       preprod's pre-Conway cost-model changes are delivered by the hard fork (a node-config
 *       constant), not by on-chain updates, so this fold finds none there (the {@code update} field
 *       only carries the HF trigger (key 14) + the {@code d} parameter (key 12)) — see {@code
 *       ChainDerivedCostModelsTest} and the soak report.
 * </ol>
 *
 * <p><b>What it cannot derive from the chain alone.</b> The intra-Babbage cost-model values — the
 * Babbage-pv7 V1/V2 introduced at the Babbage HF and the pv8 "Valentine" V1/V2 — are hard-fork
 * config constants that live in the node binary, not in any genesis file or on-chain tx. So for the
 * narrow pre-stable Babbage window (between the Babbage HF and the snapshot's settled value) V1/V2
 * are approximated by the deployed (stable) values; this can only cause <em>safe-direction</em>
 * divergences (bean too strict), never <em>dangerous</em> ones, so the soak's HARD safety gate (0
 * dangerous) is unaffected. The byte-exact TARGET over that window still needs those HF constants
 * (the vendored {@link EpochCostModelTable} remains available as the optional exact source).
 *
 * <p><b>Not thread-safe.</b> A replay is a sequential fold; feed blocks from the one replay thread.
 */
public final class ChainDerivedCostModels implements Phase2GenesisSoak.PerEpochCostModelFold {

  private static final int ALONZO_ARM = Era.ALONZO.blockArm();
  private static final int BABBAGE_ARM = Era.BABBAGE.blockArm();
  private static final int CONWAY_ARM = Era.CONWAY.blockArm();

  private final EpochSchedule epochs;

  /**
   * The inner gov-tracked source — the V3 + Conway authority (folds the same gov state machine).
   */
  private final Phase2CostModelTracker conwayTracker;

  /** The genesis-key quorum (Shelley {@code updateQuorum}) for adopting a pre-Conway update. */
  private final long updateQuorum;

  /** The pre-Conway PlutusV1 cost model from {@code alonzo-genesis.json} (the Alonzo HF seed). */
  private final long[] alonzoV1;

  /**
   * The deployed (stable) V1/V2 cost vectors from a Conway snapshot, applied across the pre-Conway
   * phase-2 window (V1/V2 never change after the pre-Conway pv8 update). Empty if no snapshot
   * given.
   */
  private final Map<Integer, long[]> stableV1V2;

  /**
   * The pre-Conway on-chain {@code cost_models} updates accumulated by target epoch — each maps the
   * proposing genesis key's verbatim {@code protocol_param_update} bytes, for the UPEC quorum
   * grouping at the boundary. Bounded: entries are removed as their epoch is applied.
   */
  private final Map<Long, Map<String, byte[]>> pendingCostModelUpdates = new HashMap<>();

  // ── the evolving pre-Conway state (discovered from the observed block arms) ──
  /** The cost_models active right now (pre-Conway); empty pre-Alonzo, gains V1/V2 as observed. */
  private final Map<Integer, long[]> activePreConway = new LinkedHashMap<>();

  /** The first epoch an Alonzo block was observed — the Alonzo HF (the V1 seed activates here). */
  private long alonzoEpoch = Long.MAX_VALUE;

  /**
   * The first epoch a Babbage block was observed — the Babbage HF, where V2 appears and the
   * deployed (stable) V1/V2 take over from the Alonzo-genesis V1. (Alonzo V1 ≠ Babbage V1, so the
   * stable vectors must NOT overwrite the Alonzo segment — only from Babbage on.)
   */
  private long babbageEpoch = Long.MAX_VALUE;

  /** The first epoch a Conway block was observed — at/after it the gov tracker is the authority. */
  private long conwayEpoch = Long.MAX_VALUE;

  /** The highest epoch boundary advanced to (so pre-Conway updates apply once, in order). */
  private long currentEpoch = -1;

  // The cached per-epoch pre-Conway ProtocolParams (rebuilt only when the epoch/state advances).
  private ProtocolParams cachedParams;
  private long cachedEpoch = -1;

  private ChainDerivedCostModels(
      EpochSchedule epochs,
      Phase2CostModelTracker conwayTracker,
      long updateQuorum,
      long[] alonzoV1,
      Map<Integer, long[]> stableV1V2) {
    this.epochs = epochs;
    this.conwayTracker = conwayTracker;
    this.updateQuorum = updateQuorum;
    this.alonzoV1 = alonzoV1;
    this.stableV1V2 = stableV1V2;
  }

  /**
   * Build the chain-derived source from the genesis files (the self-contained path — no vendored
   * cost-model table). Seeds V1 from {@code alonzo-genesis.json} and hands Conway off to a {@link
   * Phase2CostModelTracker} seeded from {@code conway-genesis.json} (V3) + the optional Conway
   * snapshot's deployed V1/V2.
   *
   * @param shelleyGenesisJson shelley-genesis.json (the genesis {@code updateQuorum} + reward
   *     params)
   * @param byronGenesisJson byron-genesis.json (the genesis-funded ADA → initial reserves)
   * @param alonzoGenesisJson alonzo-genesis.json (the Alonzo PlutusV1 cost model — the V1 seed)
   * @param conwayGenesisJson conway-genesis.json (the Conway scalars + the {@code
   *     plutusV3CostModel})
   * @param network preview | preprod | mainnet (the epoch schedule)
   * @param conwayProtocolMajor the deployed-Conway PV at the Conway boundary
   * @param conwaySnapshotPParams a Conway snapshot's pparams CBOR (its deployed V1/V2 are the
   *     stable pre-Conway vectors), or {@code null} to seed only the Alonzo-genesis V1 +
   *     conway-genesis V3
   */
  public static ChainDerivedCostModels fromGenesis(
      String shelleyGenesisJson,
      String byronGenesisJson,
      String alonzoGenesisJson,
      String conwayGenesisJson,
      String network,
      long conwayProtocolMajor,
      byte[] conwaySnapshotPParams) {
    ShelleyGenesis shelley = ShelleyGenesis.parse(shelleyGenesisJson);
    EpochSchedule epochs = EpochSchedule.forNetwork(network);
    Phase2CostModelTracker conwayTracker =
        Phase2CostModelTracker.fromGenesis(
            shelleyGenesisJson,
            byronGenesisJson,
            alonzoGenesisJson,
            conwayGenesisJson,
            network,
            conwayProtocolMajor,
            conwaySnapshotPParams);

    long[] v1 = AlonzoGenesisCostModels.plutusV1(alonzoGenesisJson).orElse(null);

    // The deployed (stable) V1/V2 from the snapshot (chain state) — the FIX-1 vectors. A snapshot
    // is
    // a Conway-era state, so its V1/V2 are the values in force across all of Conway and back to the
    // pre-Conway pv8 "Valentine" update (V1/V2 do not change after it).
    Map<Integer, long[]> stableV1V2 = new LinkedHashMap<>();
    if (conwaySnapshotPParams != null) {
      CostModels deployed =
          SnapshotLoader.protocolParamsFromArray(conwaySnapshotPParams).costModels();
      deployed
          .forLanguage(CostModels.PLUTUS_V1)
          .ifPresent(v -> stableV1V2.put(CostModels.PLUTUS_V1, v));
      deployed
          .forLanguage(CostModels.PLUTUS_V2)
          .ifPresent(v -> stableV1V2.put(CostModels.PLUTUS_V2, v));
    }

    return new ChainDerivedCostModels(
        epochs, conwayTracker, shelley.updateQuorum(), v1, Map.copyOf(stableV1V2));
  }

  /**
   * Fold one block (in chain order): note its era (discovering the Alonzo/Conway HF epochs),
   * advance any epoch boundary it crosses (applying the pre-Conway cost-model update winner), and
   * feed the block to the inner Conway tracker so its governance enactment stays in lock-step.
   * Pre-Conway blocks additionally have their {@code update} field (key 6) scanned for a {@code
   * cost_models} (key 18) entry, accumulated by target epoch.
   */
  @Override
  public void applyBlock(LedgerPoint point, byte[] rawBlock) {
    long epoch = epochs.epochOf(point.slot());
    SegwitBlock block = SegwitBlock.decode(rawBlock);
    int arm = block.blockArm();
    // Discover the era boundaries from the observed arms — fully chain-derived, no network
    // constants.
    if (arm == ALONZO_ARM && epoch < alonzoEpoch) {
      alonzoEpoch = epoch;
    }
    if (arm == BABBAGE_ARM && epoch < babbageEpoch) {
      babbageEpoch = epoch;
    }
    if (arm >= CONWAY_ARM && epoch < conwayEpoch) {
      conwayEpoch = epoch;
    }
    advanceEpochTo(epoch);
    // The inner gov tracker folds EVERY segwit block (it skips pre-Conway gov itself) so the Conway
    // enactment advances cost_models across each Conway boundary before that boundary is phase-2'd.
    conwayTracker.applyBlock(point, rawBlock);
    if (arm < CONWAY_ARM) {
      foldPreConwayCostModelUpdate(block);
    }
  }

  /**
   * Accumulate a pre-Conway block's {@code cost_models} {@code update} (txbody key 6, ppupdate key
   * 18) by its target epoch. A no-op for blocks proposing no cost-model change.
   */
  private void foldPreConwayCostModelUpdate(SegwitBlock block) {
    for (byte[] body : ConwayTx.rawItems(block.segments().get(0))) {
      PreConwayPParamUpdate.decode(body)
          .ifPresent(
              p -> {
                // Group the verbatim ppupdate bytes (UPEC quorum is over the whole update), but
                // only
                // track this target epoch if at least one proposal carries a cost_models (key 18).
                Map<String, byte[]> withCm = new LinkedHashMap<>();
                for (var e : p.byGenesisKey().entrySet()) {
                  if (PreConwayPParamUpdate.costModelsDelta(e.getValue()).isPresent()) {
                    withCm.put(e.getKey(), e.getValue());
                  }
                }
                if (!withCm.isEmpty()) {
                  pendingCostModelUpdates
                      .computeIfAbsent(p.targetEpoch(), k -> new LinkedHashMap<>())
                      .putAll(withCm);
                }
              });
    }
  }

  /**
   * Advance the pre-Conway cost-model state across every epoch boundary up to {@code targetEpoch}:
   * at each boundary, seed/override V1/V2 (Alonzo-genesis V1 from the Alonzo HF; the
   * snapshot-stable V1/V2) and apply any pre-Conway on-chain cost-model update targeting this epoch
   * (the genesis-quorum winner). The inner Conway tracker advances its own boundaries via {@link
   * #applyBlock}.
   */
  private void advanceEpochTo(long targetEpoch) {
    if (currentEpoch < 0) {
      currentEpoch = targetEpoch; // first block — bring the state up to its epoch directly
    } else {
      while (currentEpoch < targetEpoch) {
        currentEpoch++;
        seedForEpoch(currentEpoch);
        applyPendingUpdatesThrough(currentEpoch);
      }
    }
    seedForEpoch(currentEpoch);
    applyPendingUpdatesThrough(currentEpoch);
    invalidateCache();
  }

  /**
   * Apply the cost-model seeds as their effective epoch is reached:
   *
   * <ul>
   *   <li><b>Alonzo segment</b> (e ≥ alonzoEpoch, before Babbage): the alonzo-genesis V1 — the
   *       chain config value for the V1-only era. Byte-exact (Alonzo V1 ≠ Babbage V1).
   *   <li><b>Babbage onward</b> (e ≥ babbageEpoch): the deployed (stable) V1/V2 from the snapshot
   *       override the Alonzo V1 (V2 appears here; V1 changes to the Babbage value). Byte-exact
   *       from the pv8 "Valentine" stable point; a safe over-strict approximation across the narrow
   *       Babbage-pv7 window (e13-50) whose HF-config V1/V2 are not on the chain (the documented
   *       residue).
   * </ul>
   */
  private void seedForEpoch(long epoch) {
    if (epoch >= conwayEpoch) {
      return; // Conway+: the gov tracker is the authority
    }
    if (alonzoV1 != null && epoch >= alonzoEpoch) {
      activePreConway.putIfAbsent(CostModels.PLUTUS_V1, alonzoV1);
    }
    // The deployed stable V1/V2 take over at the Babbage HF (NOT the Alonzo HF — Alonzo V1 differs
    // from the Babbage stable V1, so they must not overwrite the Alonzo segment).
    if (epoch >= babbageEpoch) {
      activePreConway.putAll(stableV1V2);
    }
  }

  /** Apply every pending pre-Conway cost-model update whose target epoch is ≤ {@code epoch}. */
  private void applyPendingUpdatesThrough(long epoch) {
    // Ascending target-epoch order so a later update wins over an earlier one.
    for (Long target : new TreeMap<>(pendingCostModelUpdates).keySet()) {
      if (target > epoch) {
        break;
      }
      Map<String, byte[]> proposals = pendingCostModelUpdates.remove(target);
      PreConwayPParamUpdate.quorumWinner(
              new PreConwayPParamUpdate.Proposals(proposals, target), updateQuorum)
          .flatMap(PreConwayPParamUpdate::costModelsDelta)
          .ifPresent(cm -> cm.byLanguage().forEach(activePreConway::put));
    }
  }

  private void invalidateCache() {
    cachedParams = null;
    cachedEpoch = -1;
  }

  /**
   * The {@link ProtocolParams} (carrying the {@code cost_models} active at the epoch the absolute
   * {@code slot} falls in) the soak should phase-2-evaluate against. At/after the (observed) Conway
   * HF this is the inner gov tracker's per-epoch model (byte-exact, fully chain-derived); before
   * it, the pre-Conway state assembled here (the Alonzo-genesis V1 + snapshot-stable V1/V2 + any
   * on-chain cost-model update).
   */
  @Override
  public ProtocolParams forSlot(long slot) {
    long epoch = epochs.epochOf(slot);
    if (epoch >= conwayEpoch) {
      return conwayTracker.forSlot(slot); // Conway+: the gov-tracked authority
    }
    if (cachedParams != null && cachedEpoch == epoch) {
      return cachedParams;
    }
    cachedParams = preConwayParams();
    cachedEpoch = epoch;
    return cachedParams;
  }

  /**
   * Build the pre-Conway {@link ProtocolParams} carrying {@link #activePreConway}'s cost models.
   */
  private ProtocolParams preConwayParams() {
    return paramsForCostModels(activePreConway);
  }

  /**
   * The {@link ProtocolParams} carrying a {@code cost_models} map, overlaid onto the
   * deployed-Conway base via a {@code protocol_param_update {18: cost_models}} (key 18 → positional
   * idx 15) — the same overlay {@link EpochCostModelTable}/{@link Phase2CostModelTracker} use —
   * re-parsed back to {@link ProtocolParams}. An empty map (Shelley→Mary, pre-Alonzo) yields the
   * base's empty models (no Plutus to evaluate there anyway). Package-visible so the regression can
   * assert the overlay.
   */
  static ProtocolParams paramsForCostModels(Map<Integer, long[]> costModels) {
    CostModels cm = new CostModels(costModels);
    byte[] ppUpdate =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(18)
            .writeEncoded(Phase2CostModelTracker.encodeCostModels(cm))
            .toByteArray();
    byte[] base = Enact.applyParameterChange(ConwayDefaults.pparams(), ppUpdate);
    return SnapshotLoader.protocolParamsFromArray(base);
  }

  /**
   * The cost models active at {@code epoch} (for tests/diagnostics): Conway via the gov tracker;
   * pre-Conway the assembled state. {@code epoch} must be ≤ the highest epoch folded so far for the
   * pre-Conway answer to be meaningful (the state advances monotonically with the fold).
   */
  public CostModels costModelsForEpoch(long epoch) {
    if (epoch >= conwayEpoch) {
      return conwayTracker.protocolParamsForEpoch(epoch).costModels();
    }
    return forSlot(epochs.firstSlotOf(epoch)).costModels();
  }

  /** The Alonzo-genesis V1 seed (for the regression). */
  Optional<long[]> alonzoV1Seed() {
    return alonzoV1 == null ? Optional.empty() : Optional.of(alonzoV1.clone());
  }
}
