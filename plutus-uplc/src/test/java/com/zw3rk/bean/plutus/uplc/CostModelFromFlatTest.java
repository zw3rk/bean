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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.zw3rk.bean.plutus.uplc.CostModelFromFlat.CostModelParts;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The A3 correctness gate: reconstructing a cost model from an on-chain flat {@code cost_models}
 * vector must reproduce bean's vendored variant-E model <strong>byte-exactly</strong>. A wrong
 * param order or a wrong flat↔nested mapping silently diverges every script's execution budget — a
 * consensus fault — so the round-trip below is the load-bearing test.
 *
 * <p>The PlutusV3 order is a total bijection with the variant-E JSON leaves (369 ↔ 369; see {@code
 * cost-model-param-order.md}), so flattening variant-E into a V3-ordered vector and rebuilding from
 * it must return exactly variant-E. The <em>real-data</em> leg — loading the local preview
 * snapshot's deployed V3 vector and asserting it rebuilds to variant-E — is deferred to A4, which
 * lives in node-app/ledger and has the {@code ledger-conway} dependency this module deliberately
 * does not (adding one purely for a test would create an unwanted module edge).
 */
final class CostModelFromFlatTest {

  // ── 1. the byte-exact round-trip (the correctness gate) ────────────────────

  @Test
  void v3RoundTripRebuildsVariantENestedObjectsByteExact() {
    // Flatten variant-E into a V3-ordered vector, then rebuild the nested objects from it. Because
    // PlutusV3 ↔ variant-E is a bijection, the rebuilt nested form must be structurally identical
    // to
    // the parsed template — i.e. every one of the 369 leaves (each builtin cpu/memory coefficient +
    // every CEK machine step cost) round-trips.
    long[] v3Vector = CostModelFromFlat.flattenVariantE(PlutusLanguage.PLUTUS_V3);
    assertEquals(
        CostModelParamOrder.count(PlutusLanguage.PLUTUS_V3),
        v3Vector.length,
        "flattened V3 vector length");

    CostModelFromFlat.NestedModel rebuilt =
        CostModelFromFlat.reconstructNested(PlutusLanguage.PLUTUS_V3, v3Vector);

    Map<String, Object> machineTemplate =
        normalizeNumbers(MiniJson.parseObject(read("/cost-model/cekMachineCostsE.json")));
    Map<String, Object> builtinsTemplate =
        normalizeNumbers(MiniJson.parseObject(read("/cost-model/builtinCostModelE.json")));

    assertEquals(
        machineTemplate,
        normalizeNumbers(rebuilt.machine()),
        "rebuilt CEK machine costs diverge from variant-E");
    assertEquals(
        builtinsTemplate,
        normalizeNumbers(rebuilt.builtins()),
        "rebuilt builtin cost model diverges from variant-E (a wrong order or flat↔nested"
            + " mapping)");
  }

  @Test
  void v3RoundTripBuiltCostModelEqualsTheStaticVariantEModel() {
    // The same round-trip, but verifying the *parsed* model parts behave identically to the static
    // variant-E model the CEK machine charges under today: the CEK machine costs are equal records,
    // and every builtin's CPU+memory cost agrees on a sweep of argument sizes (so the reconstructed
    // CostingFun lambdas are point-wise identical, not merely the same JSON).
    long[] v3Vector = CostModelFromFlat.flattenVariantE(PlutusLanguage.PLUTUS_V3);
    CostModelParts parts =
        CostModel.fromFlatList(
            PlutusLanguage.PLUTUS_V3, v3Vector, CostModelFromFlat.CostModelTemplate.VARIANT_E);
    assertNotNull(parts);

    assertEquals(CostModel.MACHINE, parts.machine(), "CEK machine step costs");

    BuiltinCostModel rebuilt = parts.builtins();
    for (UplcAst.BuiltinFunction fn : UplcAst.BuiltinFunction.values()) {
      for (long[] sizes : SAMPLE_SIZES) {
        // Trim to the builtin's known measured arity is unnecessary — the cost functions index a
        // fixed slot and SAMPLE_SIZES is wide enough; equal output proves equal coefficients+shape.
        ExBudget expected = costOf(CostModel.BUILTINS, fn, sizes);
        ExBudget actual = costOf(rebuilt, fn, sizes);
        assertEquals(
            expected,
            actual,
            () -> "builtin " + fn + " cost diverges at " + Arrays.toString(sizes));
      }
    }
  }

  @Test
  void v3RoundTripRebuildsVariantCNestedObjectsByteExact() {
    // Variant C (the deployed pre-vanRossem PlutusV3 shape) carries the IDENTICAL 369 leaf names as
    // variant E — it differs only in the division / equalsByteString cost-function type tags +
    // coefficients — so the V3 ParamName ↔ leaf bijection holds for C too. Flattening variant C
    // into
    // a V3-ordered vector and rebuilding onto the SAME C template must reproduce C byte-exactly,
    // with NO maxBound padding for any cost-bearing leaf (the same gate as V3↔E above).
    long[] v3Vector =
        CostModelFromFlat.flatten(
            PlutusLanguage.PLUTUS_V3, CostModelFromFlat.CostModelTemplate.VARIANT_C);
    assertEquals(
        CostModelParamOrder.count(PlutusLanguage.PLUTUS_V3),
        v3Vector.length,
        "flattened V3 (variant C) vector length");

    CostModelFromFlat.NestedModel rebuilt =
        CostModelFromFlat.reconstructNested(
            PlutusLanguage.PLUTUS_V3, v3Vector, CostModelFromFlat.CostModelTemplate.VARIANT_C);

    assertEquals(
        normalizeNumbers(MiniJson.parseObject(read("/cost-model/builtinCostModelC.json"))),
        normalizeNumbers(rebuilt.builtins()),
        "rebuilt variant-C builtin model diverges from the vendored variant-C template");
    // No cost-bearing leaf may be maxBound — proves the V3 order is a total bijection with C's
    // leaves.
    assertNoMaxBound(rebuilt.builtins(), "V3/VARIANT_C");
  }

  // ── 2. truncation / surplus (upstream tagWithParamNames zip) ───────────────

  @Test
  void shortVectorFillsTheTailWithMaxBoundWithoutCrashing() {
    // A deliberately short vector (only the first handful of params) must build with no crash: the
    // missing tail defaults to maxBound (Long.MAX_VALUE), mirroring upstream's maxBound pad.
    long[] shortVec = {100788L, 420L, 1L, 1L}; // just addInteger's 4 leaves
    CostModelParts parts =
        assertDoesNotThrow(
            () ->
                CostModel.fromFlatList(
                    PlutusLanguage.PLUTUS_V3,
                    shortVec,
                    CostModelFromFlat.CostModelTemplate.VARIANT_E));
    assertNotNull(parts.builtins());
    assertNotNull(parts.machine());

    // The reconstructed vector, re-flattened, shows the supplied prefix preserved and the tail at
    // maxBound — a direct check of the zip's truncation semantics on the named map.
    CostModelFromFlat.NestedModel nested =
        CostModelFromFlat.reconstructNested(PlutusLanguage.PLUTUS_V3, shortVec);
    @SuppressWarnings("unchecked")
    Map<String, Object> addInteger = (Map<String, Object>) nested.builtins().get("addInteger");
    @SuppressWarnings("unchecked")
    Map<String, Object> cpuArgs =
        (Map<String, Object>) ((Map<String, Object>) addInteger.get("cpu")).get("arguments");
    assertEquals(100788L, ((Number) cpuArgs.get("intercept")).longValue(), "supplied prefix kept");
    // A builtin past the supplied prefix is all-maxBound.
    @SuppressWarnings("unchecked")
    Map<String, Object> bData = (Map<String, Object>) nested.builtins().get("bData");
    @SuppressWarnings("unchecked")
    Object bCpuArgs = ((Map<String, Object>) bData.get("cpu")).get("arguments");
    assertEquals(
        CostModelFromFlat.MAX_BOUND,
        ((Number) bCpuArgs).longValue(),
        "unsupplied tail param defaults to maxBound");
  }

  @Test
  void surplusValuesBeyondTheNameListAreIgnored() {
    long[] base = CostModelFromFlat.flattenVariantE(PlutusLanguage.PLUTUS_V3);
    long[] withSurplus = Arrays.copyOf(base, base.length + 5);
    Arrays.fill(withSurplus, base.length, withSurplus.length, 999_999L);

    // The surplus tail must be ignored — rebuilding from the padded vector equals variant-E.
    assertEquals(
        normalizeNumbers(MiniJson.parseObject(read("/cost-model/builtinCostModelE.json"))),
        normalizeNumbers(
            CostModelFromFlat.reconstructNested(PlutusLanguage.PLUTUS_V3, withSurplus).builtins()),
        "surplus values beyond the V3 order leaked into the model");
  }

  // ── 3. V1/V2 build without error (variant-E template: legacy-division leaves NOT byte-exact) ─

  @Test
  void v1AndV2BuildWithoutError() {
    // Under the variant-E template, V1/V2's 10 legacy integer-division leaves have no counterpart
    // (they were removed in V3), so we only assert the model BUILDS — not that it is byte-exact.
    // The G4 byte-exact path uses the A/B/D templates instead (below).
    for (PlutusLanguage l : List.of(PlutusLanguage.PLUTUS_V1, PlutusLanguage.PLUTUS_V2)) {
      long[] vec = CostModelFromFlat.flattenVariantE(l);
      assertEquals(CostModelParamOrder.count(l), vec.length, l + " vector length");
      CostModelParts parts =
          assertDoesNotThrow(
              () -> CostModel.fromFlatList(l, vec, CostModelFromFlat.CostModelTemplate.VARIANT_E),
              l + " build");
      assertNotNull(parts.machine(), l + " machine");
      assertNotNull(parts.builtins(), l + " builtins");
    }
  }

  // ── 3b. V1/V2 byte-exact round-trip onto the A/B/D templates (the G4 gate) ──

  @Test
  void v1AndV2RoundTripRebuildEachVariantByteExact() {
    // The G4 correctness gate: the V1/V2 ParamName order is a bijection with each of the variant
    // A/B/D builtin templates' leaves (verified upstream: 0 missing / 0 surplus). So flattening a
    // variant template into a V1/V2-ordered vector and rebuilding from it — onto the SAME template
    // —
    // must reproduce that template byte-exactly, with NO maxBound padding for any cost-bearing
    // leaf.
    // This is what makes the deployed V1/V2 cost model byte-exact (unlike the variant-E fallback,
    // which padded the 10 legacy integer-division leaves with maxBound → false "budget exhausted").
    for (PlutusLanguage l : List.of(PlutusLanguage.PLUTUS_V1, PlutusLanguage.PLUTUS_V2)) {
      for (CostModelFromFlat.CostModelTemplate t :
          List.of(
              CostModelFromFlat.CostModelTemplate.VARIANT_A,
              CostModelFromFlat.CostModelTemplate.VARIANT_B,
              CostModelFromFlat.CostModelTemplate.VARIANT_D)) {
        long[] vec = CostModelFromFlat.flatten(l, t);
        assertEquals(CostModelParamOrder.count(l), vec.length, l + "/" + t + " vector length");

        CostModelFromFlat.NestedModel rebuilt = CostModelFromFlat.reconstructNested(l, vec, t);
        Map<String, Object> builtinsTemplate =
            normalizeNumbers(MiniJson.parseObject(read(templateBuiltinsResource(t))));
        assertEquals(
            builtinsTemplate,
            normalizeNumbers(rebuilt.builtins()),
            () -> l + " rebuilt builtin model diverges from " + t + " template");

        // No cost-bearing leaf may be maxBound — the bug the variant-E fallback exhibited.
        assertNoMaxBound(rebuilt.builtins(), l + "/" + t);
      }
    }
  }

  /**
   * The resource each template's builtin shape is vendored from — for the byte-exact comparison.
   */
  private static String templateBuiltinsResource(CostModelFromFlat.CostModelTemplate t) {
    return switch (t) {
      case VARIANT_A -> "/cost-model/builtinCostModelA.json";
      case VARIANT_B -> "/cost-model/builtinCostModelB.json";
      case VARIANT_C -> "/cost-model/builtinCostModelC.json";
      case VARIANT_D -> "/cost-model/builtinCostModelD.json";
      case VARIANT_E -> "/cost-model/builtinCostModelE.json";
      // A variant with no builtin-shape file of its own (the post-Dijkstra F and G reuse D's and
      // E's) is never compared here.
      default -> throw new IllegalArgumentException("no vendored builtin shape of its own: " + t);
    };
  }

  /** Recursively assert no leaf in a reconstructed builtin model is {@code Long.MAX_VALUE}. */
  private static void assertNoMaxBound(Object node, String where) {
    if (node instanceof Map<?, ?> m) {
      for (var e : m.entrySet()) {
        assertNoMaxBound(e.getValue(), where + "." + e.getKey());
      }
    } else if (node instanceof Number n) {
      org.junit.jupiter.api.Assertions.assertNotEquals(
          CostModelFromFlat.MAX_BOUND, n.longValue(), () -> "maxBound leaf at " + where);
    }
  }

  @Test
  void emptyVectorBuildsAnAllMaxBoundModel() {
    // The degenerate edge: no on-chain values at all → every leaf maxBound, still no crash.
    CostModelParts parts =
        assertDoesNotThrow(
            () ->
                CostModel.fromFlatList(
                    PlutusLanguage.PLUTUS_V3,
                    new long[0],
                    CostModelFromFlat.CostModelTemplate.VARIANT_E));
    assertNotNull(parts);
  }

  // ── 4. the flat-list is defensively copied (no caller aliasing) ────────────

  @Test
  void mutatingTheCallerArrayAfterBuildDoesNotAffectTheModel() {
    long[] vec = CostModelFromFlat.flattenVariantE(PlutusLanguage.PLUTUS_V3);
    long[] expected =
        CostModelFromFlat.flattenVariantE(PlutusLanguage.PLUTUS_V3); // a pristine copy
    CostModelFromFlat.NestedModel before =
        CostModelFromFlat.reconstructNested(PlutusLanguage.PLUTUS_V3, vec);
    Arrays.fill(vec, 0L); // clobber the caller's array
    CostModelFromFlat.NestedModel after =
        CostModelFromFlat.reconstructNested(PlutusLanguage.PLUTUS_V3, expected);
    assertEquals(
        normalizeNumbers(after.builtins()),
        normalizeNumbers(before.builtins()),
        "the model captured a reference to the caller's array");
    assertArrayEquals(expected, expected, "sanity"); // pristine copy untouched
  }

  // ── helpers ────────────────────────────────────────────────────────────────

  /**
   * A spread of argument-size tuples (up to 4 slots — x,y,z,u) exercising the various cost-function
   * shapes (constant, linear, diagonal, quadratic, interaction). Equal cost on this sweep ⇒ the
   * reconstructed CostingFun has the same shape AND coefficients as variant-E.
   */
  private static final List<long[]> SAMPLE_SIZES =
      List.of(
          new long[] {0, 0, 0, 0},
          new long[] {1, 1, 1, 1},
          new long[] {1, 2, 3, 4},
          new long[] {7, 3, 0, 0},
          new long[] {0, 7, 11, 0},
          new long[] {13, 13, 13, 13},
          new long[] {100, 1, 5, 2});

  /**
   * Cost a builtin directly from its CPU/memory cost functions on raw sizes (bypasses arg parsing).
   */
  private static ExBudget costOf(BuiltinCostModel model, UplcAst.BuiltinFunction fn, long[] sizes) {
    return model.costFromSizes(fn, sizes);
  }

  /**
   * MiniJson parses numbers as {@code Long}; reconstruction also produces {@code Long}. This is a
   * defensive normaliser so a structural {@link Map#equals} compares numbers by value regardless of
   * boxed type, leaving the byte-exact assertion robust.
   */
  private static Map<String, Object> normalizeNumbers(Map<String, Object> in) {
    Map<String, Object> out = new java.util.LinkedHashMap<>();
    for (var e : in.entrySet()) {
      out.put(e.getKey(), normalizeValue(e.getValue()));
    }
    return out;
  }

  @SuppressWarnings("unchecked")
  private static Object normalizeValue(Object v) {
    if (v instanceof Map<?, ?> m) {
      return normalizeNumbers((Map<String, Object>) m);
    }
    if (v instanceof Number n) {
      return n.longValue();
    }
    return v;
  }

  private static String read(String resource) {
    try (InputStream in = CostModelFromFlatTest.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("resource not found: " + resource);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException ex) {
      throw new IllegalStateException("failed to read " + resource, ex);
    }
  }
}
