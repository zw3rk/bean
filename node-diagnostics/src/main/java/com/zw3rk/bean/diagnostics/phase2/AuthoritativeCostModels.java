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

import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat.CostModelTemplate;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder;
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
 * <p><b>The historical pre-vanRossem V1/V2 vectors (formerly the koios residue) — now also
 * authoritative.</b> The genuinely historical, version-pinned intra-Babbage / Conway-pv9 V1/V2
 * vectors — Babbage-pv7 V1/V2, the pv8 "Valentine" V1/V2, the intra-pv8 SECP-enabled V2, and the
 * Conway-pv9 (Chang) V1/V2 — were previously kept inline as the "irreducible koios residue". An
 * upstream git-history sweep (branch {@code work/variant-ab-costmodels}) found a byte-exact
 * authoritative source for every one:
 *
 * <ol>
 *   <li>The five Vasil/Valentine V1/V2 vectors are the on-chain SECP cost-model <b>update
 *       proposals</b>, published verbatim in <b>cardano-playground</b> ({@code
 *       docs/resources/plutus-costmodels-secp256k1-3.json} = disabled, {@code
 *       plutus-costmodels-secp256k1-enabled.json}, {@code cost-model-secp-preprod-mainnet.json} =
 *       Valentine), vendored under {@code cost-model/secp-update-proposals/} and flattened by
 *       {@link #flattenSecpFixture} ({@link #BABBAGE_PV7_V1}/{@link #BABBAGE_PV7_V2}/{@link
 *       #PV8_SECP_ENABLED_V2}/{@link #PV8_VALENTINE_V1}/{@link #PV8_VALENTINE_V2}).
 *   <li>The two Conway-pv9 (Chang) V1/V2 vectors are the V1/V2 flatten prefix of the vendored
 *       {@code 252301c} variant-B JSON ({@link #CONWAY_PV9_V1}/{@link #CONWAY_PV9_V2}).
 * </ol>
 *
 * <p>So <b>no koios value remains inline</b> — every per-epoch vector is now a named authoritative
 * reference; see {@code cost-model/README-koios.md}.
 *
 * <p><b>Immutable.</b> All vectors are computed once into immutable arrays; accessors return
 * defensive copies (the arrays feed mutable cost-model overlays downstream).
 */
public final class AuthoritativeCostModels {

  private AuthoritativeCostModels() {}

  /** The vendored cardano-playground genesis directory on the classpath. */
  private static final String GENESIS_DIR = "/cost-model/genesis/";

  // ── source-reference identifiers (the koios table's "<lang>Ref" values) ──────

  // Package-visible, not public: resolved only through forRef (below) internally and by
  // AuthoritativeCostModelsTest (same package). node-app never references these by name — it reads
  // vanRossemV1()/V2() (defensive copies).

  /** {@code "alonzo-genesis"} — {@link #alonzoV1ForNetwork}. */
  static final String REF_ALONZO_V1 = "alonzo-genesis";

  /** {@code "conway-genesis"} — {@link #conwayV3Initial} (V3 251). */
  static final String REF_CONWAY_V3 = "conway-genesis";

  /** {@code "v3-growth-297"} — {@link #v3Growth297ForNetwork} (the intra-pv9 251→297 growth). */
  static final String REF_V3_GROWTH_297 = "v3-growth-297";

  /** {@code "vanRossem-V1"} — {@link #VAN_ROSSEM_V1} (variant-D flatten, 332). */
  static final String REF_VAN_ROSSEM_V1 = "vanRossem-V1";

  /** {@code "vanRossem-V2"} — {@link #VAN_ROSSEM_V2} (variant-D flatten, 332). */
  static final String REF_VAN_ROSSEM_V2 = "vanRossem-V2";

  /** {@code "vanRossem-V3"} — {@link #VAN_ROSSEM_V3} (variant-E flatten, 350). */
  static final String REF_VAN_ROSSEM_V3 = "vanRossem-V3";

  /** {@code "babbage-pv7-V1"} — {@link #BABBAGE_PV7_V1} (Vasil-deployed V1, 166). */
  static final String REF_BABBAGE_PV7_V1 = "babbage-pv7-V1";

  /**
   * {@code "babbage-pv7-V2"} — {@link #BABBAGE_PV7_V2} (Vasil-deployed V2 w/ SECP disabled, 175).
   */
  static final String REF_BABBAGE_PV7_V2 = "babbage-pv7-V2";

  /** {@code "pv8-valentine-V1"} — {@link #PV8_VALENTINE_V1} (Valentine-deployed V1, 166). */
  static final String REF_PV8_VALENTINE_V1 = "pv8-valentine-V1";

  /** {@code "pv8-valentine-V2"} — {@link #PV8_VALENTINE_V2} (Valentine-deployed V2, 175). */
  static final String REF_PV8_VALENTINE_V2 = "pv8-valentine-V2";

  /** {@code "pv8-secp-enabled-V2"} — {@link #PV8_SECP_ENABLED_V2} (intra-pv8 V2, SECP on, 175). */
  static final String REF_PV8_SECP_ENABLED_V2 = "pv8-secp-enabled-V2";

  /** {@code "conway-pv9-V1"} — {@link #CONWAY_PV9_V1} (Chang-deployed V1, 166). */
  static final String REF_CONWAY_PV9_V1 = "conway-pv9-V1";

  /** {@code "conway-pv9-V2"} — {@link #CONWAY_PV9_V2} (Chang-deployed V2, 175). */
  static final String REF_CONWAY_PV9_V2 = "conway-pv9-V2";

  // ── semantics-variant flattens (current deployed / vanRossem defaults) ───────

  /**
   * PlutusV1 vanRossem (PV11) — the deployed 332-coefficient on-chain vector (frozen history, not
   * the live template): plutus 1.71.0.0 variant-D values in the canonical V1 ParamName order.
   * Upstream's {@code defaultCostModelParamsForVariant DefaultFunSemanticsVariantD} for V1.
   *
   * <p>Read from the vendored {@code vanrossem-v1.json} flat vector rather than flattened from the
   * live template: plutus 1.73.0.0 changed 15 old-builtin coefficients and appended 19 batch-7
   * leaves, so the current template flattens to a 351-vector that does not match the deployed
   * chain. History must not follow the live template.
   *
   * <p>Private (AD155): read through {@link #vanRossemV1()}, which returns a defensive copy.
   */
  private static final long[] VAN_ROSSEM_V1 = readDeployedVector("vanrossem-v1.json", 332);

  /**
   * PlutusV2 vanRossem (PV11) — the deployed 332-coefficient on-chain vector (frozen history):
   * plutus 1.71.0.0 variant-D values in the canonical V2 ParamName order. Read from the vendored
   * {@code vanrossem-v2.json} flat vector, for the same reason as {@link #VAN_ROSSEM_V1}.
   *
   * <p>Private for the same reason as {@link #VAN_ROSSEM_V1}; see {@link #vanRossemV2()}.
   */
  private static final long[] VAN_ROSSEM_V2 = readDeployedVector("vanrossem-v2.json", 332);

  /**
   * PlutusV3 vanRossem (PV11) — the deployed 350-coefficient on-chain vector (frozen history):
   * plutus 1.71.0.0 variant-E values in the canonical V3 ParamName order. Read from the vendored
   * {@code vanrossem-v3.json} flat vector, for the same reason as {@link #VAN_ROSSEM_V1}.
   *
   * <p>Private like V1/V2 (AD155); {@code node-app} W42 fixture tests build their synthetic pparams
   * from {@link #vanRossemV3()}.
   */
  private static final long[] VAN_ROSSEM_V3 = readDeployedVector("vanrossem-v3.json", 350);

  /** A defensive copy of the deployed PlutusV1 vanRossem vector (AD155). */
  public static long[] vanRossemV1() {
    return VAN_ROSSEM_V1.clone();
  }

  /** A defensive copy of the deployed PlutusV2 vanRossem vector (AD155). */
  public static long[] vanRossemV2() {
    return VAN_ROSSEM_V2.clone();
  }

  /** A defensive copy of the deployed PlutusV3 vanRossem vector (AD155). */
  public static long[] vanRossemV3() {
    return VAN_ROSSEM_V3.clone();
  }

  /**
   * Read a vendored frozen deployed vector ({@code {"params": [...]}}) from the {@code cost-model}
   * resources, asserting its exact length — a corrupt or regenerated file fails fast instead of
   * silently serving the wrong history.
   */
  private static long[] readDeployedVector(String name, int expectedLength) {
    String resource = "/cost-model/" + name;
    Object root;
    try (InputStream in = AuthoritativeCostModels.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("vendored deployed vector not found: " + resource);
      }
      root = DiagnosticsJson.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
    } catch (IOException e) {
      throw new UncheckedIOException("reading vendored deployed vector " + resource, e);
    }
    if (!(root instanceof Map<?, ?> doc) || !(doc.get("params") instanceof List<?> params)) {
      throw new IllegalStateException(
          "vendored deployed vector " + resource + " is not a {\"params\": [...]} document");
    }
    if (params.size() != expectedLength) {
      throw new IllegalStateException(
          "vendored deployed vector "
              + resource
              + " has "
              + params.size()
              + " params, expected "
              + expectedLength);
    }
    long[] out = new long[params.size()];
    for (int i = 0; i < out.length; i++) {
      if (!(params.get(i) instanceof Number n)) {
        throw new IllegalStateException(
            "vendored deployed vector " + resource + ": non-integer entry at " + i);
      }
      out[i] = CostModelNumbers.exactLong(n, resource + " entry " + i);
    }
    return out;
  }

  /**
   * The variant-E V3 flatten — the structural source for the {@link #v3Growth297ForNetwork} tail
   * (its positions 251-296 are the 46 builtins the intra-pv9 growth appended onto the Conway-HF
   * V3-251). Identical reference to {@link #VAN_ROSSEM_V3}.
   */
  private static final long[] V3_VARIANT_E = VAN_ROSSEM_V3;

  // ── historical pre-vanRossem V1/V2 vectors (the former koios residue) ─────────
  //
  // The genuinely historical, version-pinned intra-Babbage / Conway-pv9 V1/V2 cost models deployed
  // at the Vasil (Babbage-pv7), "Valentine" (pv8) and Chang (Conway-pv9) hard forks. The owner's
  // upstream sweep (branch work/variant-ab-costmodels) found each is reproducible BYTE-EXACT from a
  // single authoritative IOG source — no koios value, no derived overlay:
  //
  //   • The five Vasil/Valentine V1/V2 vectors are the actual on-chain SECP cost-model UPDATE
  //     PROPOSALS, published verbatim in input-output-hk/cardano-playground (the IOG network-config
  //     repo bean already vendors genesis from). These are NAMED PlutusV{1,2} cost-model objects;
  //     flattening them in the canonical ParamName order (as AlonzoGenesisCostModels does for the
  //     Alonzo seed) reproduces the on-chain vector exactly:
  //       – secp256k1-disabled.json  → babbage-pv7 V1 + V2 (Vasil; SECP present but disabled with
  //         the prohibitive 2e10 placeholder cost — the documented Vasil disable, see the file).
  //       – secp256k1-enabled.json   → the intra-pv8 V2 with SECP enabled (real benchmarked costs)
  //         but Ed25519 still at the Vasil value (covers preview e22).
  //       – secp-preprod-mainnet.json→ pv8 "Valentine" V1 + V2 (SECP enabled + Ed25519 re-benched;
  //         the cost-model update that accompanied the Valentine PV8 intra-era HF un-gating SECP).
  //   • The two Conway-pv9 (Chang) V1/V2 vectors are the V1/V2 flatten PREFIX of the vendored
  //     252301c variant-B builtinCostModel JSON (the same file the PV9/PV10 protocol-version path
  //     folds onto; its first-166/175 leaves are stable from plutus 1.29.0.0 and equal the deployed
  //     Chang coefficients byte-exact).
  //
  // The on-chain cost_models carries only the activated PREFIX of the full ParamName order (V1 166,
  // V2 175). For the named playground fixtures we take exactly the names they carry, in canonical
  // order (a prefix); for the variant-B flatten we truncate. Every vector is gated byte-exact vs
  // the
  // frozen koios oracle by AuthoritativeCostModelsTest +
  // SlimmedCostModelTableEqualsKoiosOracleTest.

  /** Deployed V2 (PlutusV2) param count at Babbage/Conway pre-vanRossem — the on-chain prefix. */
  private static final int DEPLOYED_V2_LEN = 175;

  /** The vendored cardano-playground SECP cost-model update-proposal fixtures, on the classpath. */
  private static final String SECP_DIR = "/cost-model/secp-update-proposals/";

  // The eight fields below are resolved only through forRef (internally) / by EpochCostModelTable
  // (same package, via forRef) and AuthoritativeCostModelsTest (same package) — node-app never
  // reaches these by name, so package-visible is enough (see the VAN_ROSSEM_V3 note above).

  /** Babbage-pv7 (Vasil) PlutusV1 (166) — secp256k1-disabled.json PlutusV1, flattened. */
  static final long[] BABBAGE_PV7_V1 =
      flattenSecpFixture("secp256k1-disabled.json", PlutusLanguage.PLUTUS_V1);

  /**
   * Babbage-pv7 (Vasil) PlutusV2 (175) — secp256k1-disabled.json PlutusV2 (SECP off), flattened.
   */
  static final long[] BABBAGE_PV7_V2 =
      flattenSecpFixture("secp256k1-disabled.json", PlutusLanguage.PLUTUS_V2);

  /**
   * Intra-pv8 PlutusV2 (175) with SECP enabled, Ed25519 still Vasil — secp256k1-enabled.json V2.
   */
  static final long[] PV8_SECP_ENABLED_V2 =
      flattenSecpFixture("secp256k1-enabled.json", PlutusLanguage.PLUTUS_V2);

  /** pv8 "Valentine" PlutusV1 (166) — secp-preprod-mainnet.json PlutusV1, flattened. */
  static final long[] PV8_VALENTINE_V1 =
      flattenSecpFixture("secp-preprod-mainnet.json", PlutusLanguage.PLUTUS_V1);

  /** pv8 "Valentine" PlutusV2 (175) — secp-preprod-mainnet.json PlutusV2, flattened. */
  static final long[] PV8_VALENTINE_V2 =
      flattenSecpFixture("secp-preprod-mainnet.json", PlutusLanguage.PLUTUS_V2);

  /** Conway-pv9 (Chang) PlutusV1 (166) — the variant-B V1 flatten, truncated. */
  static final long[] CONWAY_PV9_V1 =
      Arrays.copyOf(
          CostModelFromFlat.flatten(PlutusLanguage.PLUTUS_V1, CostModelTemplate.VARIANT_B), 166);

  /** Conway-pv9 (Chang) PlutusV2 (175) — the variant-B V2 flatten, truncated. */
  static final long[] CONWAY_PV9_V2 =
      Arrays.copyOf(
          CostModelFromFlat.flatten(PlutusLanguage.PLUTUS_V2, CostModelTemplate.VARIANT_B),
          DEPLOYED_V2_LEN);

  /**
   * Flatten a vendored cardano-playground SECP update-proposal fixture's named PlutusV{1,2}
   * cost-model object into the canonical {@link CostModelParamOrder} (the on-chain wire order) —
   * the same {@code zip(order, values)} the ledger applies, taking exactly the (prefix of) names
   * the fixture carries. Fixtures use the current lowerKebab param names, so no legacy aliasing is
   * needed.
   */
  private static long[] flattenSecpFixture(String fixture, PlutusLanguage language) {
    String json = readSecpFixture(fixture);
    Object root = DiagnosticsJson.parse(json);
    String langKey =
        switch (language) {
          case PLUTUS_V1 -> "PlutusV1";
          case PLUTUS_V2 -> "PlutusV2";
          case PLUTUS_V3 -> "PlutusV3";
        };
    if (!(root instanceof Map<?, ?> m) || !(m.get(langKey) instanceof Map<?, ?> named)) {
      throw new IllegalStateException(
          "vendored SECP fixture " + fixture + ": missing/non-object '" + langKey + "'");
    }
    List<String> order = CostModelParamOrder.names(language);
    long[] out = new long[named.size()];
    int n = 0;
    for (String name : order) {
      Object value = named.get(name);
      if (value == null) {
        continue; // a canonical-order param not present in this (prefix) fixture — skip it
      }
      if (!(value instanceof Number num)) {
        throw new IllegalStateException(
            "SECP fixture " + fixture + " " + langKey + ": non-integer for '" + name + "'");
      }
      if (n == out.length) {
        throw new IllegalStateException(
            "SECP fixture " + fixture + " " + langKey + ": more matched params than entries");
      }
      out[n++] = CostModelNumbers.exactLong(num, "SECP fixture " + fixture + " '" + name + "'");
    }
    if (n != out.length) {
      throw new IllegalStateException(
          "SECP fixture "
              + fixture
              + " "
              + langKey
              + ": "
              + (named.size() - n)
              + " param(s) not in the canonical order (unrecognized name?)");
    }
    return out;
  }

  /** Read a vendored SECP update-proposal fixture from the classpath, or throw if absent. */
  private static String readSecpFixture(String name) {
    String resource = SECP_DIR + name;
    try (InputStream in = AuthoritativeCostModels.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("vendored SECP fixture not found: " + resource);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException("reading vendored SECP fixture " + resource, e);
    }
  }

  // ── package-visible accessors (defensive copies) ─────────────────────────────
  // Not public: node-app never resolves by ref/network directly — only EpochCostModelTable (same
  // package) does, on behalf of its own per-epoch table. AuthoritativeCostModelsTest (same
  // package) exercises all four directly.

  /**
   * Resolve an authoritative cost vector by its {@code ref} id, for {@code network}
   * (genesis-sourced refs are per-network; variant flattens are network-agnostic). Returns a fresh
   * array.
   */
  static long[] forRef(String ref, String network) {
    return switch (ref) {
      case REF_ALONZO_V1 -> alonzoV1ForNetwork(network);
      case REF_CONWAY_V3 -> conwayV3Initial(network);
      case REF_V3_GROWTH_297 -> v3Growth297ForNetwork(network);
      case REF_VAN_ROSSEM_V1 -> VAN_ROSSEM_V1.clone();
      case REF_VAN_ROSSEM_V2 -> VAN_ROSSEM_V2.clone();
      case REF_VAN_ROSSEM_V3 -> VAN_ROSSEM_V3.clone();
      case REF_BABBAGE_PV7_V1 -> BABBAGE_PV7_V1.clone();
      case REF_BABBAGE_PV7_V2 -> BABBAGE_PV7_V2.clone();
      case REF_PV8_VALENTINE_V1 -> PV8_VALENTINE_V1.clone();
      case REF_PV8_VALENTINE_V2 -> PV8_VALENTINE_V2.clone();
      case REF_PV8_SECP_ENABLED_V2 -> PV8_SECP_ENABLED_V2.clone();
      case REF_CONWAY_PV9_V1 -> CONWAY_PV9_V1.clone();
      case REF_CONWAY_PV9_V2 -> CONWAY_PV9_V2.clone();
      default -> throw new IllegalArgumentException("unknown authoritative cost-model ref: " + ref);
    };
  }

  /** The Alonzo-HF PlutusV1 seed (166), flattened from {@code <network>-alonzo-genesis.json}. */
  static long[] alonzoV1ForNetwork(String network) {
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
  static long[] conwayV3Initial(String network) {
    String json = readGenesis(network + "-conway-genesis.json");
    Object root = DiagnosticsJson.parse(json);
    if (!(root instanceof Map<?, ?> g) || !(g.get("plutusV3CostModel") instanceof List<?> v)) {
      throw new IllegalStateException(
          "vendored " + network + "-conway-genesis.json: missing/non-array 'plutusV3CostModel'");
    }
    long[] out = new long[v.size()];
    for (int i = 0; i < out.length; i++) {
      if (!(v.get(i) instanceof Number n)) {
        throw new IllegalStateException("plutusV3CostModel: non-integer entry at " + i);
      }
      out[i] = CostModelNumbers.exactLong(n, "plutusV3CostModel entry " + i);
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
  static long[] v3Growth297ForNetwork(String network) {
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
