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
package com.zw3rk.bean.plutus.uplc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * Verifies the vendored {@link CostModelParamOrder} against bean's actual variant-E cost model.
 *
 * <p>The deliverable's correctness check (task A2 step 5): every name in the canonical PlutusV3
 * order must reconcile <strong>byte-exactly</strong> with a parameter leaf in bean's vendored
 * variant-E JSON (the {@code CEK} machine costs + per-builtin cost functions), in both directions —
 * no orphan in the order and no orphan in bean's model. PlutusV3 (= the PV11 variant-E model bean
 * actually evaluates under) reconciles exactly; the V1/V2 orders reconcile except for the small,
 * <em>documented</em> set of integer-division leaves that use the legacy model <em>shape</em> (a
 * linear sub-model {@code model.arguments.{intercept,slope}} + a {@code memory.minimum}) which the
 * V3 model replaced with a quadratic sub-model — bean only vendors the V3/variant-E JSON, so those
 * legacy-shape leaves have no counterpart, and that is expected, not a bug.
 */
final class CostModelParamOrderTest {

  // ── 1. structural invariants of the vendored orders ───────────────────────

  @Test
  void perVersionParamCountsMatchUpstreamEnum() {
    // The full enum length at plutus 1.73.0.0 (V1/V2/V3 ParamName.hs: 351/351/369 constructors,
    // batch7 appended in each).
    assertEquals(351, CostModelParamOrder.count(PlutusLanguage.PLUTUS_V1), "PlutusV1 param count");
    assertEquals(351, CostModelParamOrder.count(PlutusLanguage.PLUTUS_V2), "PlutusV2 param count");
    assertEquals(369, CostModelParamOrder.count(PlutusLanguage.PLUTUS_V3), "PlutusV3 param count");
  }

  @Test
  void everyNameIsUniqueAndKebabCased() {
    // IsParamName must be injective (Common.ParamName), so no duplicates per version.
    for (PlutusLanguage l : PlutusLanguage.values()) {
      List<String> names = CostModelParamOrder.names(l);
      assertEquals(names.size(), Set.copyOf(names).size(), l + " has duplicate parameter names");
      for (String n : names) {
        assertTrue(Character.isLowerCase(n.charAt(0)), l + " name not lower-Kebab: " + n);
        assertTrue(n.indexOf('\'') < 0, l + " name still has a quote delimiter: " + n);
      }
    }
  }

  @Test
  void firstAndLastNamesAreStable() {
    // Anchor the order so an accidental re-sort/regeneration is caught.
    List<String> v3 = CostModelParamOrder.names(PlutusLanguage.PLUTUS_V3);
    assertEquals("addInteger-cpu-arguments-intercept", v3.get(0));
    assertEquals("dropPolicies-memory-arguments-slope", v3.get(v3.size() - 1));
    // The CEK machine costs sit in the contiguous block upstream places them in.
    assertTrue(v3.contains("cekStartupCost-exBudgetCPU"));
    assertTrue(v3.contains("cekConstrCost-exBudgetMemory"));
  }

  // ── 2. on-chain language-id mapping ───────────────────────────────────────

  @Test
  void languageIdsMatchOnChainCostModelsKeys() {
    assertEquals(0, PlutusLanguage.PLUTUS_V1.languageId());
    assertEquals(1, PlutusLanguage.PLUTUS_V2.languageId());
    assertEquals(2, PlutusLanguage.PLUTUS_V3.languageId());
    assertEquals(Optional.of(PlutusLanguage.PLUTUS_V3), PlutusLanguage.forId(2));
    // Negative: an unknown / future language id is absent rather than null.
    assertEquals(Optional.empty(), PlutusLanguage.forId(7));
    assertEquals(Optional.empty(), PlutusLanguage.forId(-1));
  }

  // ── 3. reconciliation against bean's variant-E model (the core check) ──────

  @Test
  void plutusV3ReconcilesExactlyWithBeanVariantE() {
    Set<String> beanLeaves = beanVariantELeaves();
    List<String> v3 = CostModelParamOrder.names(PlutusLanguage.PLUTUS_V3);

    Set<String> missingInBean = new TreeSet<>(v3);
    missingInBean.removeAll(beanLeaves);
    assertTrue(
        missingInBean.isEmpty(),
        "PlutusV3 order references params bean's variant-E model lacks: " + missingInBean);

    Set<String> orphanInBean = new TreeSet<>(beanLeaves);
    v3.forEach(orphanInBean::remove);
    assertTrue(
        orphanInBean.isEmpty(),
        "bean's variant-E model has params absent from the PlutusV3 order: " + orphanInBean);

    // Bijection ⇒ equal sizes (the variant-E JSON *is* the PV3 model).
    assertEquals(beanLeaves.size(), v3.size(), "PlutusV3 ↔ variant-E is not a bijection");
  }

  /**
   * V1/V2 reconcile against bean's variant-E model except for exactly the legacy integer-division
   * model-shape leaves. Asserting the divergence set is <em>exactly</em> this known set turns a
   * silent "different by N" into a guarded, documented difference: if upstream ever changes the
   * V1/V2 division shape, or bean's model gains/loses one of these, the test fails loudly.
   */
  @Test
  void v1AndV2DivergeOnlyOnLegacyDivisionShape() {
    Set<String> beanLeaves = beanVariantELeaves();
    // The legacy (V1/V2-era) integer-division leaves: a linear CPU sub-model
    // (model.arguments.{intercept,slope}) plus a memory `minimum` for mod/remainder.
    // V3/variant-E replaced these with a quadratic sub-model (c00..c20,minimum) and
    // dropped the mod/remainder memory minimum — so bean (variant-E only) lacks them.
    Set<String> legacyDivision =
        Set.of(
            "divideInteger-cpu-arguments-model-arguments-intercept",
            "divideInteger-cpu-arguments-model-arguments-slope",
            "modInteger-cpu-arguments-model-arguments-intercept",
            "modInteger-cpu-arguments-model-arguments-slope",
            "modInteger-memory-arguments-minimum",
            "quotientInteger-cpu-arguments-model-arguments-intercept",
            "quotientInteger-cpu-arguments-model-arguments-slope",
            "remainderInteger-cpu-arguments-model-arguments-intercept",
            "remainderInteger-cpu-arguments-model-arguments-slope",
            "remainderInteger-memory-arguments-minimum");

    for (PlutusLanguage l : List.of(PlutusLanguage.PLUTUS_V1, PlutusLanguage.PLUTUS_V2)) {
      Set<String> missingInBean = new TreeSet<>(CostModelParamOrder.names(l));
      missingInBean.removeAll(beanLeaves);
      assertEquals(
          new TreeSet<>(legacyDivision),
          missingInBean,
          l + " diverges from bean's variant-E model by more than the legacy division shape");
    }
  }

  // ── helpers: derive the leaf set bean's variant-E model actually defines ───

  /**
   * The set of flat parameter leaf names that bean's vendored variant-E model defines, built by the
   * SAME decomposition the on-chain mapping uses: a CEK machine cost key contributes {@code
   * <key>-exBudgetCPU}/{@code -exBudgetMemory}; a builtin contributes {@code
   * <builtin>-<cpu|memory>-arguments[...]} leaves walked from its JSON {@code arguments} shape
   * (recursing into a nested {@code model}).
   */
  private static Set<String> beanVariantELeaves() {
    Set<String> leaves = new LinkedHashSet<>();

    Map<String, Object> cek = MiniJson.parseObject(read("/cost-model/cekMachineCostsE.json"));
    for (var e : cek.entrySet()) {
      @SuppressWarnings("unchecked")
      Map<String, Object> b = (Map<String, Object>) e.getValue();
      for (String field : b.keySet()) { // exBudgetCPU, exBudgetMemory
        leaves.add(e.getKey() + "-" + field);
      }
    }

    Map<String, Object> builtins = MiniJson.parseObject(read("/cost-model/builtinCostModelE.json"));
    for (var e : builtins.entrySet()) {
      @SuppressWarnings("unchecked")
      Map<String, Object> spec = (Map<String, Object>) e.getValue();
      for (String dim : List.of("cpu", "memory")) {
        @SuppressWarnings("unchecked")
        Map<String, Object> d = (Map<String, Object>) spec.get(dim);
        addLeaves(leaves, d.get("arguments"), e.getKey() + "-" + dim + "-arguments");
      }
    }
    return leaves;
  }

  /**
   * Walk a JSON {@code arguments} value into flat leaf names. A scalar {@code arguments} is itself
   * the leaf ({@code bData-cpu-arguments}); an object contributes one leaf per scalar field, and
   * recurses through a nested {@code model} as {@code …-model-arguments-<field>} — exactly how
   * upstream's quoted constructor names decompose.
   */
  @SuppressWarnings("unchecked")
  private static void addLeaves(Set<String> out, Object args, String prefix) {
    if (args instanceof Map<?, ?> map) {
      for (var e : ((Map<String, Object>) map).entrySet()) {
        String k = e.getKey();
        if ("type".equals(k)) {
          continue; // the shape tag is not a parameter
        }
        if ("model".equals(k) && e.getValue() instanceof Map<?, ?> model) {
          addLeaves(
              out, ((Map<String, Object>) model).get("arguments"), prefix + "-model-arguments");
        } else if (e.getValue() instanceof Map<?, ?>) {
          addLeaves(out, e.getValue(), prefix + "-" + k);
        } else {
          out.add(prefix + "-" + k);
        }
      }
    } else {
      // scalar arguments (a constant_cost) — the prefix (…-arguments) is the leaf.
      out.add(prefix);
    }
  }

  private static String read(String resource) {
    try (InputStream in = CostModelParamOrderTest.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("resource not found: " + resource);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException ex) {
      throw new IllegalStateException("failed to read " + resource, ex);
    }
  }
}
