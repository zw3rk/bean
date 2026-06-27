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

import com.zw3rk.bean.node.mithril.MithrilJson;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat.CostModelTemplate;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * The per-epoch Plutus cost-model vectors sourced <b>authoritatively from upstream IOG / ledger</b>
 * (cardano-playground genesis + the IntersectMBO/plutus semantics-variant cost-model JSONs) — the
 * principled replacement (task #128) for the third-party koios-vendored per-epoch tables ({@link
 * EpochCostModelTable}), to the extent the authoritative sources cover them.
 *
 * <p>Every value here was verified <b>byte-identical</b> to the koios-captured ground truth at its
 * change point (the {@code AuthoritativeCostModelsTest} gate), so {@link EpochCostModelTable} no
 * longer carries these vectors — it references them by name ({@code "<lang>Ref"}), and the loader
 * resolves them here. Two source classes:
 *
 * <ol>
 *   <li><b>Genesis-config seeds</b> — the hard-fork <em>initial</em> cost models, part of the
 *       chain's genesis configuration, vendored from cardano-playground (commit {@code e18bf63…};
 *       see {@code cost-model/genesis/README.md}):
 *       <ul>
 *         <li>{@link #alonzoV1ForNetwork} — {@code alonzo-genesis.json}'s {@code
 *             costModels.PlutusV1}, flattened to the canonical wire order ({@link
 *             AlonzoGenesisCostModels}). 166 params. Covers preprod e7 / preview e0.
 *         <li>{@link #conwayV3Initial} — {@code conway-genesis.json}'s {@code plutusV3CostModel}
 *             (the V3 model at the Conway/Chang HF). 251 params. Covers preprod e163 / preview
 *             e646.
 *       </ul>
 *   <li><b>Semantics-variant flattens</b> — the <em>current deployed</em> (vanRossem / PV11)
 *       defaults, flattened directly from the vendored upstream plutus variant JSONs ({@code
 *       builtinCostModel{D,E}.json} @ {@code 252301c}) via {@link CostModelFromFlat#flatten} — the
 *       same forward map upstream's {@code defaultCostModelParamsForVariant} computes (V1/V2 →
 *       variant D, V3 → variant E; see {@code dump-cost-model-parameters}). No vendored data — the
 *       shape <em>is</em> the source:
 *       <ul>
 *         <li>{@link #VAN_ROSSEM_V1}/{@link #VAN_ROSSEM_V2} — 332 params each. Covers preprod e289
 *             / preview e1270.
 *         <li>{@link #VAN_ROSSEM_V3} — 350 params. Covers preprod e289 / preview e1270.
 *         <li>{@link #v3Growth297ForNetwork} — the intra-pv9 V3 growth (251→297): the Conway-HF
 *             V3-251 ({@link #conwayV3Initial}) with the 46 builtins added by the on-chain growth
 *             appended, those 46 taken from the vanRossem V3 (variant-E) flatten positions 251-296
 *             (verified byte-exact: the growth re-used the canonical V3 ParamName tail). Covers
 *             preprod e180 / preview e736.
 *       </ul>
 * </ol>
 *
 * <p><b>What is NOT here (the koios residue).</b> The genuinely historical, version-pinned
 * intra-Babbage / Conway-pv9 V1/V2 vectors — Babbage-pv7 V1/V2, the pv8 "Valentine" V1/V2, the
 * preview-specific intra-pv8 V2, and the Conway-pv9 (Chang) V1/V2 — are <em>not</em> derivable from
 * any current upstream source. They were the cost models deployed by specific past plutus releases
 * (the {@code builtinCostModel} JSON at those commits), which current source no longer carries (the
 * variant JSONs carry only the latest defaults; cardano-ledger sources cost models as upstream
 * {@code costModelParamsForTesting}, explicitly <em>not</em> the deployed values). So those stay in
 * the slimmed koios tables (the documented irreducible residue); see {@code
 * cost-model/README-koios.md}.
 *
 * <p><b>Immutable.</b> All vectors are computed once into immutable arrays; accessors return
 * defensive copies (the arrays feed mutable cost-model overlays downstream).
 */
public final class AuthoritativeCostModels {

  private AuthoritativeCostModels() {}

  /** The vendored cardano-playground genesis directory on the classpath. */
  private static final String GENESIS_DIR = "/cost-model/genesis/";

  // ── source-reference identifiers (the koios table's "<lang>Ref" values) ──────

  /** {@code "alonzo-genesis"} — {@link #alonzoV1ForNetwork}. */
  public static final String REF_ALONZO_V1 = "alonzo-genesis";

  /** {@code "conway-genesis"} — {@link #conwayV3Initial} (V3 251). */
  public static final String REF_CONWAY_V3 = "conway-genesis";

  /** {@code "v3-growth-297"} — {@link #v3Growth297ForNetwork} (the intra-pv9 251→297 growth). */
  public static final String REF_V3_GROWTH_297 = "v3-growth-297";

  /** {@code "vanRossem-V1"} — {@link #VAN_ROSSEM_V1} (variant-D flatten, 332). */
  public static final String REF_VAN_ROSSEM_V1 = "vanRossem-V1";

  /** {@code "vanRossem-V2"} — {@link #VAN_ROSSEM_V2} (variant-D flatten, 332). */
  public static final String REF_VAN_ROSSEM_V2 = "vanRossem-V2";

  /** {@code "vanRossem-V3"} — {@link #VAN_ROSSEM_V3} (variant-E flatten, 350). */
  public static final String REF_VAN_ROSSEM_V3 = "vanRossem-V3";

  // ── semantics-variant flattens (current deployed / vanRossem defaults) ───────

  /**
   * PlutusV1 vanRossem (PV11) — the variant-D flatten in the canonical V1 order (332). Upstream's
   * {@code defaultCostModelParamsForVariant DefaultFunSemanticsVariantD} for V1.
   */
  public static final long[] VAN_ROSSEM_V1 =
      CostModelFromFlat.flatten(PlutusLanguage.PLUTUS_V1, CostModelTemplate.VARIANT_D);

  /** PlutusV2 vanRossem (PV11) — the variant-D flatten in the canonical V2 order (332). */
  public static final long[] VAN_ROSSEM_V2 =
      CostModelFromFlat.flatten(PlutusLanguage.PLUTUS_V2, CostModelTemplate.VARIANT_D);

  /**
   * PlutusV3 vanRossem (PV11) — the variant-E flatten in the canonical V3 order (350). Upstream's
   * {@code defaultCostModelParamsForVariant DefaultFunSemanticsVariantE} for V3 (the conformance
   * default).
   */
  public static final long[] VAN_ROSSEM_V3 =
      CostModelFromFlat.flatten(PlutusLanguage.PLUTUS_V3, CostModelTemplate.VARIANT_E);

  /**
   * The variant-E V3 flatten — the structural source for the {@link #v3Growth297ForNetwork} tail
   * (its positions 251-296 are the 46 builtins the intra-pv9 growth appended onto the Conway-HF
   * V3-251). Identical reference to {@link #VAN_ROSSEM_V3}.
   */
  private static final long[] V3_VARIANT_E = VAN_ROSSEM_V3;

  // ── public accessors (defensive copies) ──────────────────────────────────────

  /**
   * Resolve an authoritative cost vector by its {@code ref} id, for {@code network}
   * (genesis-sourced refs are per-network; variant flattens are network-agnostic). Returns a fresh
   * array.
   */
  public static long[] forRef(String ref, String network) {
    return switch (ref) {
      case REF_ALONZO_V1 -> alonzoV1ForNetwork(network);
      case REF_CONWAY_V3 -> conwayV3Initial(network);
      case REF_V3_GROWTH_297 -> v3Growth297ForNetwork(network);
      case REF_VAN_ROSSEM_V1 -> VAN_ROSSEM_V1.clone();
      case REF_VAN_ROSSEM_V2 -> VAN_ROSSEM_V2.clone();
      case REF_VAN_ROSSEM_V3 -> VAN_ROSSEM_V3.clone();
      default -> throw new IllegalArgumentException("unknown authoritative cost-model ref: " + ref);
    };
  }

  /** The Alonzo-HF PlutusV1 seed (166), flattened from {@code <network>-alonzo-genesis.json}. */
  public static long[] alonzoV1ForNetwork(String network) {
    String json = readGenesis(network + "-alonzo-genesis.json");
    return AlonzoGenesisCostModels.plutusV1(json)
        .orElseThrow(
            () ->
                new IllegalStateException(
                    "vendored " + network + "-alonzo-genesis.json carries no costModels.PlutusV1"));
  }

  /**
   * The Conway/Chang-HF PlutusV3 seed (251), read from {@code <network>-conway-genesis.json}'s
   * {@code plutusV3CostModel}.
   */
  public static long[] conwayV3Initial(String network) {
    String json = readGenesis(network + "-conway-genesis.json");
    Object root = MithrilJson.parse(json);
    if (!(root instanceof Map<?, ?> g) || !(g.get("plutusV3CostModel") instanceof List<?> v)) {
      throw new IllegalStateException(
          "vendored " + network + "-conway-genesis.json: missing/non-array 'plutusV3CostModel'");
    }
    long[] out = new long[v.size()];
    for (int i = 0; i < out.length; i++) {
      if (!(v.get(i) instanceof Number n)) {
        throw new IllegalStateException("plutusV3CostModel: non-integer entry at " + i);
      }
      out[i] = n.longValue();
    }
    return out;
  }

  /**
   * The intra-pv9 V3 growth model (297): the Conway-HF V3-251 ({@link #conwayV3Initial}) with the
   * 46 builtins added by the on-chain growth appended — those 46 taken verbatim from the vanRossem
   * V3 (variant-E) flatten positions 251-296. Verified byte-exact vs the koios e180/e736 V3 vector:
   * the growth extended the V3 model along its canonical ParamName order (it did NOT re-set the
   * first 251, unlike the later vanRossem update), so the appended tail is exactly the variant-E
   * tail.
   */
  public static long[] v3Growth297ForNetwork(String network) {
    long[] initial = conwayV3Initial(network); // 251
    int growLen = 297;
    long[] out = Arrays.copyOf(initial, growLen);
    // positions 251..296 = variant-E V3 positions 251..296 (the canonical ParamName tail).
    System.arraycopy(V3_VARIANT_E, initial.length, out, initial.length, growLen - initial.length);
    return out;
  }

  /** Read a vendored genesis resource from the classpath, or throw if absent. */
  private static String readGenesis(String name) {
    String resource = GENESIS_DIR + name;
    try (InputStream in = AuthoritativeCostModels.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("vendored genesis resource not found: " + resource);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException("reading vendored genesis " + resource, e);
    }
  }
}
