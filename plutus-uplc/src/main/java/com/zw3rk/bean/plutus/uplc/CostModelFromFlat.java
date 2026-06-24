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

import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reconstructs a usable Plutus cost model from an on-chain <em>flat</em> {@code cost_models}
 * vector.
 *
 * <p>On-chain, the Conway {@code cost_models} field is a map {@code {language_id -> [Int64]}} whose
 * value is an <strong>ordered, unnamed</strong> list of cost-model parameter <em>values</em>. The
 * meaning of position {@code i} is fixed by {@link CostModelParamOrder#names(PlutusLanguage)} — the
 * vendored upstream {@code ParamName} order (A2). This class performs the A3 step: it pairs the
 * {@code i}-th name with the {@code i}-th value (the upstream {@code tagWithParamNames} zip), then
 * folds that flat-name → value map back into the <em>nested</em> cost-model shape that {@link
 * CostModel.CekMachineCosts#load} and {@link BuiltinCostModel#load} consume.
 *
 * <p><strong>Why a template is needed.</strong> The flat list carries only the numeric
 * <em>coefficients</em>; it does <em>not</em> carry the cost-function <em>shape</em> (the JSON
 * {@code type} tag — {@code max_size}, {@code above_and_below_diagonal}, …). The shape is fixed per
 * language version and is exactly what the vendored variant-E JSON encodes (variant-E <em>is</em>
 * the PV11 PlutusV3 model — see {@code cost-model-param-order.md}: PlutusV3's 350 names form an
 * exact bijection with the variant-E JSON leaves). So we use the vendored JSON as the structural
 * <em>template</em> and overwrite only its scalar leaves with the on-chain values, mirroring
 * exactly how upstream keeps the {@code BuiltinCostModelBase} shape fixed and threads the ledger
 * params in.
 *
 * <p>This is the inverse of {@code CostModelParamOrderTest}'s leaf decomposition: there, the
 * template is walked to <em>emit</em> flat names; here, the template is walked to <em>consume</em>
 * flat values keyed by those same names. Walking the one shared template in both directions
 * guarantees the name↔leaf correspondence is identical.
 *
 * <p><strong>Truncation / surplus (upstream {@code zip}).</strong> The on-chain vector may be
 * shorter than {@link CostModelParamOrder#count} (a deployed protocol version activating only a
 * prefix) or longer (a forward-compatible surplus). We pair to the shorter of the two: surplus
 * values are ignored, and any flat name with no value defaults to {@code maxBound} ({@link
 * Long#MAX_VALUE}) — matching upstream's {@code tagWithParamNames}, which left-pads missing params
 * with {@code maxBound}.
 */
public final class CostModelFromFlat {

  private CostModelFromFlat() {}

  /** {@code maxBound :: CostingInteger} — the upstream default for a missing flat param. */
  static final long MAX_BOUND = Long.MAX_VALUE;

  /**
   * The two reconstructed cost-model halves: the CEK machine step costs and the per-builtin cost
   * functions. Together they are everything {@link CostModel} needs to charge an evaluation; A4
   * wires them into the CEK machine in place of the static variant-E defaults.
   */
  public record CostModelParts(CostModel.CekMachineCosts machine, BuiltinCostModel builtins) {}

  /**
   * Build a cost model from an on-chain flat vector for {@code language}.
   *
   * <p>The {@code flatValues} array is the on-chain {@code cost_models[language_id]} list. It is
   * paired positionally with {@link CostModelParamOrder#names(PlutusLanguage)}; missing entries
   * default to {@link #MAX_BOUND}; surplus entries are ignored. The defensive copy of the (possibly
   * caller-owned) array is taken before use.
   *
   * @param language the on-chain Plutus language (selects the param order + the structural
   *     template)
   * @param flatValues the on-chain ordered parameter values (defensively copied)
   * @return the reconstructed CEK machine costs + per-builtin cost functions
   */
  public static CostModelParts fromFlatList(PlutusLanguage language, long[] flatValues) {
    NestedModel nested = reconstructNested(language, flatValues);
    // Reuse the proven parse path — feed the reconstructed nested objects through the same
    // load/fromJson code the vendored JSON goes through, so there is no second cost-shape encoder.
    return new CostModelParts(
        CostModel.CekMachineCosts.fromObject(nested.machine()),
        BuiltinCostModel.fromObject(nested.builtins()));
  }

  /**
   * The two reconstructed nested cost-model objects, in the same {@code Map}/{@code Long} shape
   * {@link MiniJson} produces from the vendored JSON. Exposed so the cross-check can assert
   * <em>byte-exact</em> structural equality against the parsed variant-E template (a {@code Map} of
   * {@code Long}/{@code String} has value-based {@code equals}, unlike the lambda-holding {@link
   * BuiltinCostModel}).
   */
  record NestedModel(Map<String, Object> machine, Map<String, Object> builtins) {}

  /** Rebuild the nested {@code cekMachineCosts} + per-builtin objects from a flat vector. */
  static NestedModel reconstructNested(PlutusLanguage language, long[] flatValues) {
    long[] values = flatValues.clone(); // never trust a caller-owned array (rule: defensive copy)
    Map<String, Long> byName = tagWithParamNames(language, values);

    // The vendored variant-E JSON supplies the structural shapes (the `type` tags) for the PV11
    // PlutusV3 model. V1/V2 reuse the same template; their 10 legacy integer-division leaves lack a
    // variant-E counterpart (see cost-model-param-order.md), so those on-chain values go unused —
    // byte-exactness is asserted only for V3, a total bijection with the variant-E leaves.
    Map<String, Object> machineTemplate =
        MiniJson.parseObject(readResource("/cost-model/cekMachineCostsE.json"));
    Map<String, Object> builtinsTemplate =
        MiniJson.parseObject(readResource("/cost-model/builtinCostModelE.json"));

    return new NestedModel(
        fillMachine(machineTemplate, byName), fillBuiltins(builtinsTemplate, byName));
  }

  /**
   * Flatten the vendored variant-E model into a vector in {@code language}'s canonical order — the
   * inverse of {@link #fromFlatList}. Reads each leaf value out of the variant-E template JSON
   * keyed by the flat name at each position; a name with no variant-E counterpart (the V1/V2 legacy
   * integer-division leaves) is emitted as {@link #MAX_BOUND}.
   *
   * <p>Primarily the round-trip cross-check's witness: {@code fromFlatList(L, flattenVariantE(L))}
   * must rebuild the variant-E model byte-exactly for the language whose order is a bijection with
   * the variant-E leaves (PlutusV3).
   *
   * @return a vector of length {@code CostModelParamOrder.count(language)}
   */
  public static long[] flattenVariantE(PlutusLanguage language) {
    Map<String, Long> leafValues = new LinkedHashMap<>();
    collectMachineLeaves(
        MiniJson.parseObject(readResource("/cost-model/cekMachineCostsE.json")), leafValues);
    collectBuiltinLeaves(
        MiniJson.parseObject(readResource("/cost-model/builtinCostModelE.json")), leafValues);

    List<String> names = CostModelParamOrder.names(language);
    long[] out = new long[names.size()];
    for (int i = 0; i < names.size(); i++) {
      out[i] = leafValues.getOrDefault(names.get(i), MAX_BOUND);
    }
    return out;
  }

  /** Collect {@code <key>-<field>} → value for every CEK machine-cost leaf. */
  private static void collectMachineLeaves(Map<String, Object> machine, Map<String, Long> out) {
    for (var entry : machine.entrySet()) {
      @SuppressWarnings("unchecked")
      Map<String, Object> pair = (Map<String, Object>) entry.getValue();
      for (var f : pair.entrySet()) {
        out.put(entry.getKey() + "-" + f.getKey(), ((Number) f.getValue()).longValue());
      }
    }
  }

  /** Collect {@code <builtin>-<cpu|memory>-arguments[…]} → value for every builtin leaf. */
  private static void collectBuiltinLeaves(Map<String, Object> builtins, Map<String, Long> out) {
    for (var entry : builtins.entrySet()) {
      @SuppressWarnings("unchecked")
      Map<String, Object> spec = (Map<String, Object>) entry.getValue();
      for (String dim : List.of("cpu", "memory")) {
        @SuppressWarnings("unchecked")
        Map<String, Object> fn = (Map<String, Object>) spec.get(dim);
        collectArgLeaves(fn.get("arguments"), entry.getKey() + "-" + dim + "-arguments", out);
      }
    }
  }

  /** The value-collecting twin of {@link #fillArgs} (matches {@code addLeaves} in the A2 test). */
  private static void collectArgLeaves(Object args, String prefix, Map<String, Long> out) {
    if (!(args instanceof Map<?, ?> map)) {
      out.put(prefix, ((Number) args).longValue()); // scalar arguments (constant_cost)
      return;
    }
    @SuppressWarnings("unchecked")
    Map<String, Object> obj = (Map<String, Object>) map;
    for (var e : obj.entrySet()) {
      String k = e.getKey();
      if ("type".equals(k)) {
        continue; // shape tag — not a parameter
      }
      if ("model".equals(k) && e.getValue() instanceof Map<?, ?> model) {
        @SuppressWarnings("unchecked")
        Map<String, Object> m = (Map<String, Object>) model;
        collectArgLeaves(m.get("arguments"), prefix + "-model-arguments", out);
      } else if (e.getValue() instanceof Map<?, ?>) {
        collectArgLeaves(e.getValue(), prefix + "-" + k, out);
      } else {
        out.put(prefix + "-" + k, ((Number) e.getValue()).longValue());
      }
    }
  }

  // ── the flat-list ↔ name zip (upstream tagWithParamNames) ───────────────────

  /**
   * Pair each name in {@code language}'s canonical order with the value at the same index,
   * defaulting to {@link #MAX_BOUND} where the vector is shorter (upstream's {@code maxBound} pad)
   * and ignoring any surplus values beyond the name list.
   */
  private static Map<String, Long> tagWithParamNames(PlutusLanguage language, long[] values) {
    List<String> names = CostModelParamOrder.names(language);
    Map<String, Long> out = new LinkedHashMap<>(names.size() * 2);
    for (int i = 0; i < names.size(); i++) {
      out.put(names.get(i), i < values.length ? values[i] : MAX_BOUND);
    }
    return out;
  }

  // ── nested-object reconstruction (the inverse of the A2 leaf decomposition) ──

  /**
   * Rebuild the CEK machine-cost object. Each top-level key (e.g. {@code cekStartupCost}) carries
   * an {@code exBudgetCPU} / {@code exBudgetMemory} pair; the flat name of each is {@code
   * <key>-<field>}.
   */
  private static Map<String, Object> fillMachine(
      Map<String, Object> template, Map<String, Long> byName) {
    Map<String, Object> out = new LinkedHashMap<>();
    for (var entry : template.entrySet()) {
      String key = entry.getKey();
      @SuppressWarnings("unchecked")
      Map<String, Object> pair = (Map<String, Object>) entry.getValue();
      Map<String, Object> filled = new LinkedHashMap<>();
      for (String field : pair.keySet()) { // exBudgetCPU, exBudgetMemory
        filled.put(field, value(byName, key + "-" + field));
      }
      out.put(key, filled);
    }
    return out;
  }

  /**
   * Rebuild the per-builtin object. Each builtin has a {@code cpu} and a {@code memory} cost
   * function, whose scalar leaves carry flat names {@code <builtin>-<cpu|memory>-arguments[…]} —
   * walked from the template's {@code arguments} shape (recursing through a nested {@code model}),
   * preserving the {@code type} tag verbatim from the template.
   */
  private static Map<String, Object> fillBuiltins(
      Map<String, Object> template, Map<String, Long> byName) {
    Map<String, Object> out = new LinkedHashMap<>();
    for (var entry : template.entrySet()) {
      String builtin = entry.getKey();
      @SuppressWarnings("unchecked")
      Map<String, Object> spec = (Map<String, Object>) entry.getValue();
      Map<String, Object> filled = new LinkedHashMap<>();
      for (String dim : List.of("cpu", "memory")) {
        @SuppressWarnings("unchecked")
        Map<String, Object> fn = (Map<String, Object>) spec.get(dim);
        filled.put(dim, fillFunction(fn, byName, builtin + "-" + dim + "-arguments"));
      }
      out.put(builtin, filled);
    }
    return out;
  }

  /**
   * Rebuild one {@code {type, arguments}} cost function. The {@code type} tag is copied verbatim
   * from the template (it is shape, not a parameter); {@code arguments} is rebuilt by {@link
   * #fillArgs}.
   */
  private static Map<String, Object> fillFunction(
      Map<String, Object> fn, Map<String, Long> byName, String argsPrefix) {
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("type", fn.get("type")); // structural — never a flat param
    out.put("arguments", fillArgs(fn.get("arguments"), byName, argsPrefix));
    return out;
  }

  /**
   * Walk a template {@code arguments} value, substituting scalar leaves with their on-chain values
   * keyed by the flat name built from {@code prefix}. This is the exact inverse of the A2 test's
   * {@code addLeaves} walk:
   *
   * <ul>
   *   <li>a scalar {@code arguments} (a {@code constant_cost}) is itself the leaf — flat name
   *       {@code prefix};
   *   <li>an object contributes one leaf per scalar field ({@code prefix-<field>}), and recurses
   *       through a nested {@code model} as {@code prefix-model-arguments-…}, keeping the nested
   *       {@code type} tag verbatim.
   * </ul>
   */
  private static Object fillArgs(Object args, Map<String, Long> byName, String prefix) {
    if (!(args instanceof Map<?, ?> map)) {
      return value(byName, prefix); // scalar arguments — the prefix itself is the leaf
    }
    @SuppressWarnings("unchecked")
    Map<String, Object> obj = (Map<String, Object>) map;
    Map<String, Object> out = new LinkedHashMap<>();
    for (var e : obj.entrySet()) {
      String k = e.getKey();
      if ("type".equals(k)) {
        out.put(k, e.getValue()); // shape tag inside a nested model — verbatim
      } else if ("model".equals(k) && e.getValue() instanceof Map<?, ?> model) {
        @SuppressWarnings("unchecked")
        Map<String, Object> m = (Map<String, Object>) model;
        Map<String, Object> filledModel = new LinkedHashMap<>();
        filledModel.put("type", m.get("type"));
        filledModel.put(
            "arguments", fillArgs(m.get("arguments"), byName, prefix + "-model-arguments"));
        out.put(k, filledModel);
      } else if (e.getValue() instanceof Map<?, ?>) {
        out.put(k, fillArgs(e.getValue(), byName, prefix + "-" + k));
      } else {
        out.put(k, value(byName, prefix + "-" + k)); // scalar leaf
      }
    }
    return out;
  }

  /**
   * The on-chain value for a flat name, or {@link #MAX_BOUND} when the vector did not supply it.
   */
  private static Long value(Map<String, Long> byName, String flatName) {
    return byName.getOrDefault(flatName, MAX_BOUND);
  }

  private static String readResource(String resource) {
    try (var in = CostModelFromFlat.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("cost-model resource not found: " + resource);
      }
      return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
    } catch (java.io.IOException ex) {
      throw new IllegalStateException("failed to read cost-model resource " + resource, ex);
    }
  }
}
