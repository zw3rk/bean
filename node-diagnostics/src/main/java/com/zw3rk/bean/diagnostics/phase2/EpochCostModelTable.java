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
package com.zw3rk.bean.diagnostics.phase2;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import com.zw3rk.bean.ledger.conway.ConwayProtocolParams;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The <b>exact</b> on-chain {@code cost_models} per epoch — across <b>all phase-2 eras</b>
 * (PlutusV1 from Alonzo, V1/V2 from Babbage, V1/V2/V3 from Conway — ADR-0027 G3, the pre-Conway
 * backfill), vendored from koios {@code epoch_params} (ground truth) — the byte-exact per-epoch
 * cost-model source for the from-genesis phase-2 soak (ADR-0027 G2.5/G4).
 *
 * <p>A run-length segment carries only the languages active at that epoch ({@code PlutusV1} alone
 * in the Alonzo segment; {@code PlutusV1}+{@code PlutusV2} in the Babbage segments; all three in
 * the Conway segments) — {@link #paramsFor} skips an absent language, so an Alonzo block resolves
 * its V1 model and a Babbage block its V1/V2, exactly as the chain had them.
 *
 * <p><b>Why this exists.</b> The node's phase-2 cost-model tracker folds the live-follow governance
 * state machine from genesis to <em>derive</em> the per-epoch {@code cost_models}, seeding V3 from
 * {@code conway-genesis.json} and V1/V2 from a snapshot's deployed vectors. That derivation is
 * <em>approximate</em> for historical blocks: it misses {@code cost_models} changes the governance
 * fold cannot reconstruct from the genesis seed — the hard-fork-introduced coefficient additions
 * (preprod e289: V1 166→332, V2 175→332, V3 297→350, the vanRossem builtins deployed under pv10
 * ahead of the pv11 hard fork) and the intra-pv9 V3 growth (e180: V3 251→297). The soak's residual
 * safe-direction divergences (V2 53975 / V1 4039 / V3 2687, all the safe direction, 0 dangerous,
 * mem exact, a systematic small cpu over-charge) are <em>purely</em> this historical-value
 * mismatch. Feeding the soak the <b>exact captured on-chain flats per epoch</b> removes it.
 *
 * <p><b>This is a SOAK-HARNESS concern, not a production one.</b> The live-follow path follows the
 * tip and tracks the tip's current {@code cost_models} via governance, so it is already byte-exact;
 * this table only supplies the exact <em>historical</em> values the settled-history replay needs.
 * It does not touch the production path.
 *
 * <p><b>The selection.</b> Each block's epoch (from its slot, via the network {@link
 * EpochSchedule}) selects the {@code cost_models} active at that epoch; the cost vectors are
 * overlaid onto the deployed-Conway base ({@link ConwayProtocolParams}) via a {@code cost_models}
 * {@link Enact} {@code ParameterChange} (the same overlay the live cost-model tracker builds),
 * re-parsed into the {@link ProtocolParams} the soak passes to {@code
 * Phase2Validator.evaluateScripts}. The cost-function <em>shape</em> (variant A/B/D/E) is still
 * selected per-block by the protocol major the caller passes (FIX 2) inside {@code Phase2Validator}
 * — the ENACTED major from the vendored schedule, not the header's advertised one; this table
 * supplies only the exact per-epoch <em>coefficients</em> that fold onto that shape.
 *
 * <p><b>Run-length form.</b> {@code cost_models} change rarely (3 distinct sets across all of
 * preprod Conway), so the vendored file stores only the change points — each carries the full
 * V1/V2/V3 and applies from {@code effectiveFromEpoch} through {@code throughEpoch} inclusive. The
 * table pre-computes one {@link ProtocolParams} per change point and binary-search-free selects by
 * epoch (the segments are few and ascending).
 *
 * <p><b>Immutable + thread-confined.</b> The pre-computed segments are immutable; {@link #forSlot}
 * is a pure lookup. A replay is a sequential fold, but the table is safe to share.
 */
public final class EpochCostModelTable {

  // Not public: resolved only by resourceFor below, and unreferenced anywhere else in-tree (no
  // caller — in node-app or node-diagnostics — names either resource path directly; they always go
  // through forNetwork).

  /** The classpath resource of the vendored preprod per-epoch cost models. */
  private static final String PREPROD_RESOURCE = "/cost-model/preprod-epoch-cost-models.json";

  /**
   * The classpath resource of the vendored Preview per-epoch cost models. Preview launched directly
   * in Alonzo (pv6) at epoch 0 — no Byron/Shelley/Allegra/Mary/pv5 prefix — so its
   * era/PV/cost-model change points differ entirely from preprod's (7 segments: Alonzo e0, Babbage
   * e9/e22/e107, Conway e646/e736/e1270). Captured from koios across the full e0-1341 history.
   */
  private static final String PREVIEW_RESOURCE = "/cost-model/preview-epoch-cost-models.json";

  /** One run-length segment: the {@link ProtocolParams} active across an inclusive epoch range. */
  private record Segment(long fromEpoch, long throughEpoch, ProtocolParams params) {}

  private final EpochSchedule epochs;

  /** The pre-computed segments, ascending by {@code fromEpoch}. */
  private final List<Segment> segments;

  private EpochCostModelTable(EpochSchedule epochs, List<Segment> segments) {
    this.epochs = epochs;
    this.segments = List.copyOf(segments);
  }

  /**
   * Load the vendored exact per-epoch cost-model table for {@code network} from the classpath, or
   * {@code null} if no table is vendored for that network. {@code preprod} and {@code preview} are
   * vendored (the from-genesis soak networks); other networks return {@code null} so the caller
   * falls back to the node's governance-derived cost-model path.
   */
  public static EpochCostModelTable forNetwork(String network) {
    String resource = resourceFor(network);
    if (resource == null) {
      return null;
    }
    try (InputStream in = EpochCostModelTable.class.getResourceAsStream(resource)) {
      if (in == null) {
        return null; // not vendored on the classpath
      }
      String json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
      return parse(network, json);
    } catch (IOException e) {
      throw new UncheckedIOException("reading vendored cost-model table " + resource, e);
    }
  }

  /**
   * Whether an EXACT per-epoch cost-model table is vendored for {@code network}. When {@code true},
   * the from-genesis replay is an oracle for ALL eras; when {@code false}, only Conway-onward is
   * trustworthy — the gov-derived fallback folds Conway {@code ParameterChange} actions but CANNOT
   * reconstruct PRE-CONWAY (Alonzo/Babbage) cost-model history, which predates on-chain governance.
   * So on a non-vendored network a pre-Conway safe-direction phase-2 divergence is a
   * cost-model-table artifact, not a bean bug. {@code preprod} and {@code preview} are vendored;
   * {@code mainnet} still needs a vendored table (koios per-epoch {@code cost_models}) before its
   * pre-Conway phase-2 replay is oracle-grade.
   */
  public static boolean isVendored(String network) {
    return resourceFor(network) != null;
  }

  /** The vendored classpath resource for a network, or {@code null} if none is vendored. */
  private static String resourceFor(String network) {
    if (network == null) {
      return null;
    }
    return switch (network) {
      case "preprod" -> PREPROD_RESOURCE;
      case "preview" -> PREVIEW_RESOURCE;
      default -> null;
    };
  }

  /**
   * Parse a vendored cost-model table JSON (the {@code preprod-epoch-cost-models.json} shape) for
   * {@code network}: the {@code epochCostModels} array of {@code {effectiveFromEpoch, throughEpoch,
   * costModels:{PlutusV1,PlutusV2,PlutusV3}}} run-length segments. Package-visible for the
   * regression (which feeds a fixture JSON).
   */
  static EpochCostModelTable parse(String network, String json) {
    Object root = DiagnosticsJson.parse(json);
    if (!(root instanceof Map<?, ?> m) || !(m.get("epochCostModels") instanceof List<?> entries)) {
      throw new IllegalArgumentException("cost-model table: missing 'epochCostModels' array");
    }
    EpochSchedule schedule = EpochSchedule.forNetwork(network);
    List<Segment> out = new ArrayList<>();
    for (Object entryObj : entries) {
      if (!(entryObj instanceof Map<?, ?> entry)) {
        throw new IllegalArgumentException(
            "cost-model table: 'epochCostModels' entry is not an object");
      }
      long fromEpoch = longField(entry, "effectiveFromEpoch");
      long throughEpoch = longField(entry, "throughEpoch");
      if (!(entry.get("costModels") instanceof Map<?, ?> cm)) {
        throw new IllegalArgumentException(
            "cost-model table: entry effectiveFromEpoch=" + fromEpoch + " has no 'costModels' map");
      }
      out.add(new Segment(fromEpoch, throughEpoch, paramsFor(network, cm)));
    }
    if (out.isEmpty()) {
      throw new IllegalArgumentException("cost-model table: 'epochCostModels' is empty");
    }
    // Verify the segments are ascending + non-overlapping so the per-epoch lookup is unambiguous.
    for (int i = 1; i < out.size(); i++) {
      if (out.get(i).fromEpoch() <= out.get(i - 1).fromEpoch()) {
        throw new IllegalArgumentException(
            "cost-model table: 'epochCostModels' must be ascending by effectiveFromEpoch");
      }
      // AD156: contiguous, non-overlapping — each segment starts right after the previous ends, or
      // forEpoch would silently serve the wrong epoch's cost models for a gap/overlap.
      if (out.get(i).fromEpoch() != out.get(i - 1).throughEpoch() + 1) {
        throw new IllegalArgumentException(
            "cost-model table: segment effectiveFromEpoch="
                + out.get(i).fromEpoch()
                + " is not contiguous with the previous throughEpoch="
                + out.get(i - 1).throughEpoch());
      }
    }
    for (Segment seg : out) {
      if (seg.throughEpoch() < seg.fromEpoch()) {
        throw new IllegalArgumentException(
            "cost-model table: segment effectiveFromEpoch="
                + seg.fromEpoch()
                + " has throughEpoch="
                + seg.throughEpoch()
                + " before it");
      }
    }
    return new EpochCostModelTable(schedule, out);
  }

  /**
   * Build the {@link ProtocolParams} carrying one segment's exact V1/V2/V3 cost models, overlaid
   * onto the deployed-Conway base ({@link ConwayProtocolParams}) via a {@code cost_models} {@link
   * Enact} {@code ParameterChange} — the same overlay the live cost-model tracker uses, so the
   * re-parsed {@link CostModels} carry exactly the captured on-chain flats.
   *
   * <p>Each language entry is EITHER an inline integer array (the koios-residue historical vectors)
   * OR a <b>string reference</b> to an authoritative upstream source ({@link
   * AuthoritativeCostModels} — cardano-playground genesis / plutus variant flatten), resolved per
   * {@code network}. Task #128 dropped the koios values the authoritative sources cover; the
   * residue stays inline.
   */
  private static ProtocolParams paramsFor(String network, Map<?, ?> costModelsJson) {
    // Build the cost_models map in ascending language order (V1, V2, V3) — canonical map order.
    Map<Integer, long[]> models = new LinkedHashMap<>();
    putIfPresent(network, models, costModelsJson, "PlutusV1", CostModels.PLUTUS_V1);
    putIfPresent(network, models, costModelsJson, "PlutusV2", CostModels.PLUTUS_V2);
    putIfPresent(network, models, costModelsJson, "PlutusV3", CostModels.PLUTUS_V3);
    if (models.isEmpty()) {
      throw new IllegalArgumentException("cost-model table: a segment has no Plutus cost vectors");
    }
    CostModels cm = new CostModels(models);
    // Overlay onto the deployed-Conway base via a protocol_param_update {18: cost_models}; key 18
    // maps to the PParams array's positional idx 15 (Enact.arrayIndexForUpdateKey), then re-parse
    // back to a ProtocolParams — the same round-trip the soak's gov-tracker path takes.
    byte[] ppUpdate =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(18)
            .writeEncoded(cm.encodeCbor())
            .toByteArray();
    byte[] base = Enact.applyParameterChange(ConwayProtocolParams.pparams(), ppUpdate);
    return SnapshotLoader.protocolParamsFromArray(base);
  }

  /**
   * Read the named language's cost vector from the costModels JSON into {@code models}. Accepts two
   * forms: an inline integer array (a koios-residue historical vector) or a string reference to an
   * authoritative source ({@link AuthoritativeCostModels#forRef}, resolved per {@code network}).
   */
  private static void putIfPresent(
      String network,
      Map<Integer, long[]> models,
      Map<?, ?> costModelsJson,
      String name,
      int langId) {
    Object v = costModelsJson.get(name);
    if (v == null) {
      return; // a language absent at this epoch (e.g. V3 before Conway) — skip it
    }
    if (v instanceof String ref) {
      // An authoritative reference — resolve it from AuthoritativeCostModels for this network.
      models.put(langId, AuthoritativeCostModels.forRef(ref, network));
      return;
    }
    if (!(v instanceof List<?> list)) {
      throw new IllegalArgumentException(
          "cost-model table: '" + name + "' is neither an array nor an authoritative ref string");
    }
    long[] flat = new long[list.size()];
    for (int i = 0; i < flat.length; i++) {
      if (!(list.get(i) instanceof Number n)) {
        throw new IllegalArgumentException(
            "cost-model table: '" + name + "' has a non-integer at " + i);
      }
      flat[i] = CostModelNumbers.exactLong(n, "cost-model table: '" + name + "' entry " + i);
    }
    models.put(langId, flat);
  }

  private static long longField(Map<?, ?> m, String key) {
    if (!(m.get(key) instanceof Number n)) {
      throw new IllegalArgumentException("cost-model table: missing integer field '" + key + "'");
    }
    return CostModelNumbers.exactLong(n, "cost-model table field '" + key + "'");
  }

  /**
   * The {@link ProtocolParams} (carrying the exact on-chain {@code cost_models}) active at the
   * epoch the absolute {@code slot} falls in — the soak's per-slot selection.
   *
   * <p>A slot whose epoch is before the first vendored segment maps to the first segment (the
   * Conway-start cost model — the earliest a phase-2 script can appear); after the last segment,
   * the last segment (the cost model stays in force until the next change, which is the captured
   * tip).
   */
  public ProtocolParams forSlot(long slot) {
    return forEpoch(epochs.epochOf(slot));
  }

  /** The {@link ProtocolParams} active at {@code epoch} (the run-length segment containing it). */
  public ProtocolParams forEpoch(long epoch) {
    Segment selected = segments.getFirst();
    for (Segment s : segments) {
      if (s.fromEpoch() <= epoch) {
        selected = s; // segments are ascending; keep the last whose fromEpoch ≤ epoch
      } else {
        break;
      }
    }
    return selected.params();
  }

  /** The number of run-length segments (change points) in the table — for diagnostics/tests. */
  public int segmentCount() {
    return segments.size();
  }

  /**
   * The inclusive epoch range covered by the table (first segment's start → last segment's end).
   */
  public long firstEpoch() {
    return segments.getFirst().fromEpoch();
  }

  public long lastEpoch() {
    return segments.getLast().throughEpoch();
  }
}
