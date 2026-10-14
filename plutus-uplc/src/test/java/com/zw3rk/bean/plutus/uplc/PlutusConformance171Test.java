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
import static org.junit.jupiter.api.Assertions.fail;

import com.zw3rk.bean.plutus.uplc.CostModelFromFlat.CostModelTemplate;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/**
 * Plutus V4 step E4 (J4): the UPLC evaluation conformance corpus of plutus 1.71.0.0, run the way
 * upstream runs it — the evaluator line of the W41 profile (plutus 1.71 at protocol version 12).
 *
 * <p><b>The corpus</b> is {@code plutus-conformance/test-cases/uplc/evaluation} of {@code
 * IntersectMBO/plutus} at {@code 261766ad1d582bce8c86bad1af7a3b0e5355b21c} (release 1.71.0.0),
 * vendored verbatim under {@code plutus-uplc/conformance/plutus-1.71.0.0/} beside the {@code
 * 252301cb} corpus that {@link ConformanceTest} runs (which stays as it is). Every case is a
 * directory holding {@code <case>.uplc}, its evaluation golden {@code <case>.uplc.expected} and its
 * budget golden {@code <case>.budget.expected}; 906 of the 1009 also hold the flat encoding {@code
 * <case>.flat} and its golden {@code <case>.flat.expected}.
 *
 * <p><b>The rule</b> is upstream's runner at that revision:
 *
 * <ul>
 *   <li>{@code plutus-conformance/src/PlutusConformance/CekEvaluator.hs:47-62}: the machine runs
 *       under semantics variant {@code def} with the builtin caser {@code defaultCaserBuiltinFor
 *       newestPV v}, {@code v} the program's declared Plutus Core version. {@code def = maxBound} =
 *       {@code DefaultFunSemanticsVariantG} ({@code
 *       plutus-core/plutus-core/src/PlutusCore/Default/Builtins.hs:2564-2565}); {@code newestPV =
 *       dijkstraPV = 12} ({@code
 *       plutus-ledger-api/src/PlutusLedgerApi/Common/ProtocolVersions.hs:89-91, 114-115}); the
 *       caser is {@code plutus-ledger-api/src/PlutusLedgerApi/Common/Eval.hs:144-148}. In bean:
 *       {@link PlutusRules#DIJKSTRA_1_71} at protocol version 12 with the program's version ({@link
 *       CekMachine.MachineParameters}), and {@link CostModelTemplate#VARIANT_G}.
 *   <li>The cost parameters are {@code defaultCostModelParamsForTesting = defaultCostModelParamsE}
 *       ({@code plutus-core/plutus-core/src/PlutusCore/Evaluation/Machine/ExBudgetingDefaults.hs:
 *       301-302}, taken by {@code plutus-conformance/src/PlutusConformance/Common.hs:520}), applied
 *       to variant G's model, which is variant E's ({@code ExBudgetingDefaults.hs:159}). They are
 *       the 1.71 {@code builtinCostModelE.json} and {@code cekMachineCostsE.json} of {@code
 *       plutus-core/cost-model/data/}, vendored beside the corpus; bean's own variant-E resources
 *       are {@code 252301cb}'s, whose defaults for {@code insertCoin}, {@code scaleValue}, {@code
 *       unValueData} and {@code unionValue} differ. They are folded the way phase 2 folds a
 *       deployed vector: in PlutusV3 parameter order onto the variant-G template ({@link
 *       CostModelFromFlat#fromFlatList(PlutusLanguage, long[], CostModelTemplate)}).
 *   <li>{@code Common.hs:177-277} ({@code discoverTests}): one evaluation test and one budget test
 *       per case; {@code :244-256} the evaluation golden is {@code <case>.<format>.expected},
 *       {@code :257-267} the budget golden is {@code <case>.budget.expected} for every case,
 *       failures included. {@code :70-80}: a program that does not parse (or, from flat, decode) is
 *       {@code parse/decode error}, a failed evaluation is {@code evaluation failure}; {@code
 *       :374-417} a free variable is a decode error, an empty {@code .flat} a parse error. {@code
 *       haskell/Spec.hs:19-28}: upstream expects no case to fail.
 * </ul>
 *
 * <p>Two routes: the textual route ({@code .uplc}, upstream's default format, {@code
 * Common.hs:106-120}) is the gate of the 1009 cases; the flat route ({@code .flat}, upstream's
 * {@code --format=flat}) runs the 906 flat cases through bean's flat decoder and must reach the
 * same value and budget, with {@code .flat.expected} decoding to a program of the expected version
 * or carrying the same failure marker.
 *
 * <p>The ledger runs PlutusV4 as PlutusV3 at the ledger's protocol version (cardano-ledger {@code
 * 505fa722} {@code libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Language.hs:582-601}), so
 * this corpus judges the evaluator every PlutusV3 and PlutusV4 script of the W41 generation runs
 * on. Both ledger trees bean follows hand plutus their own protocol version unchanged
 * (cardano-ledger {@code a8202cd7f3} {@code Language.hs:565-577}, the relays'
 * cardano-ledger-conway-1.22.1.0 tree {@code :520-532}) and link a plutus without a
 * protocol-version-12 row, which is why this profile is reachable only under {@link
 * PlutusRules#DIJKSTRA_1_71}.
 */
final class PlutusConformance171Test {

  /** The plutus revision the corpus and the cost parameters were vendored from. */
  static final String REVISION = "261766ad1d582bce8c86bad1af7a3b0e5355b21c";

  /** Cases in the corpus at {@link #REVISION}, and how many of them carry a flat encoding. */
  private static final int CASES = 1009;

  private static final int FLAT_CASES = 906;

  /**
   * Upstream's failure markers, {@code plutus-conformance/src/PlutusConformance/Common.hs:74-80}.
   */
  static final String PARSE_ERROR = "parse/decode error";

  static final String EVALUATION_FAILURE = "evaluation failure";

  /**
   * Cases excluded from the textual gate, by corpus path, with the reason. Empty: all 1009 cases
   * pass.
   */
  private static final Map<String, String> EXCLUDED = Map.of();

  /**
   * Why the {@link #FLAT_EXCLUDED} cases are left out of the flat route. Their program or their
   * result carries a {@code value} constant, and bean's flat decoder does not read upstream's
   * encoding of one: plutus 1.71.0.0 encodes a Value as {@code Flat.encode} of its nested map, a
   * flat list of currencies each with a flat list of (token, quantity) pairs and no type tags
   * ({@code plutus-core/plutus-core/src/PlutusCore/Value.hs:229-240}, built through {@code
   * buildValueWith}, {@code :692-757}; the same at 1.68.0.0 {@code :217-228} and 1.63.0.0 {@code
   * :209-220}), while {@code UplcFlatDecoder} reads a nested typed constant there (its "provisional
   * tag" 13). That decoder is the phase-2 decoder of every protocol version, so the fix changes
   * verdicts on the live networks and is not part of this step; the textual route judges these
   * cases' evaluation and budget, and all of them pass there.
   */
  static final String FLAT_VALUE_CONSTANT =
      "bean's flat decoder does not read plutus's Value constant encoding (Value.hs:229-240)";

  /** The flat-route exclusions: the 57 cases whose program or result carries a Value constant. */
  private static final Set<String> FLAT_EXCLUDED =
      Set.of(
          "builtin/semantics/insertCoin/key-too-long-1",
          "builtin/semantics/insertCoin/key-too-long-2",
          "builtin/semantics/insertCoin/long-key-zero-1",
          "builtin/semantics/insertCoin/long-key-zero-2",
          "builtin/semantics/insertCoin/multi-ccy-empty",
          "builtin/semantics/insertCoin/multi-ccy-nonempty",
          "builtin/semantics/insertCoin/multi-token",
          "builtin/semantics/insertCoin/negative-empty",
          "builtin/semantics/insertCoin/no-overflow",
          "builtin/semantics/insertCoin/no-underflow",
          "builtin/semantics/insertCoin/overflow",
          "builtin/semantics/insertCoin/positive-empty",
          "builtin/semantics/insertCoin/positive-nonempty",
          "builtin/semantics/insertCoin/underflow",
          "builtin/semantics/insertCoin/zero-positive",
          "builtin/semantics/lookupCoin/absent",
          "builtin/semantics/lookupCoin/present",
          "builtin/semantics/scaleValue/by-neg",
          "builtin/semantics/scaleValue/by-pos",
          "builtin/semantics/scaleValue/by-zero",
          "builtin/semantics/scaleValue/no-overflow",
          "builtin/semantics/scaleValue/no-underflow",
          "builtin/semantics/scaleValue/overflow",
          "builtin/semantics/scaleValue/underflow",
          "builtin/semantics/unValueData/empty",
          "builtin/semantics/unValueData/max-key-len",
          "builtin/semantics/unValueData/multi-currency",
          "builtin/semantics/unValueData/multi-token",
          "builtin/semantics/unValueData/negative-quantity",
          "builtin/semantics/unValueData/single-entry",
          "builtin/semantics/unionValue/cancel-01",
          "builtin/semantics/unionValue/cancel-02",
          "builtin/semantics/unionValue/combine",
          "builtin/semantics/unionValue/no-overflow",
          "builtin/semantics/unionValue/no-underflow",
          "builtin/semantics/unionValue/overflow",
          "builtin/semantics/unionValue/underflow",
          "builtin/semantics/unionValue/unitl",
          "builtin/semantics/unionValue/unitr",
          "builtin/semantics/valueContains/ccy-missing",
          "builtin/semantics/valueContains/multi-insufficient",
          "builtin/semantics/valueContains/multi-sufficient",
          "builtin/semantics/valueContains/neg-empty",
          "builtin/semantics/valueContains/neg-neg-eq",
          "builtin/semantics/valueContains/neg-neg-gt",
          "builtin/semantics/valueContains/neg-neg-lt",
          "builtin/semantics/valueContains/neg-pos",
          "builtin/semantics/valueContains/pos-empty",
          "builtin/semantics/valueContains/pos-neg",
          "builtin/semantics/valueContains/reflexive",
          "builtin/semantics/valueContains/token-missing",
          "builtin/semantics/valueData/empty",
          "builtin/semantics/valueData/multi-currency",
          "builtin/semantics/valueData/multi-token",
          "builtin/semantics/valueData/negative-quantity",
          "builtin/semantics/valueData/roundtrip-from-value",
          "builtin/semantics/valueData/single-entry");

  /** The protocol version upstream's runner selects the caser at ({@code newestPV}). */
  private static final int NEWEST_PV = 12;

  /** The vendored release directory, from {@code plutus-uplc/build.gradle.kts}. */
  private static Path release() {
    String dir = System.getProperty("pluc.conformance171.dir");
    if (dir == null || dir.isBlank()) {
      fail("pluc.conformance171.dir is unset: plutus-uplc/build.gradle.kts supplies it");
    }
    Path release = Path.of(dir);
    assertTrue(Files.isDirectory(release), "vendored plutus 1.71 corpus missing at " + release);
    return release;
  }

  private static Path corpus() {
    return release().resolve("uplc/evaluation");
  }

  // ── the gate: the textual route ─────────────────────────────────────────

  /**
   * (+) Each of the 1009 cases, from its {@code .uplc} text, gives upstream's result and upstream's
   * budget (or upstream's failure marker) under the 1.71 profile at protocol version 12.
   */
  @TestFactory
  List<DynamicTest> everyCaseFromItsTextMatchesUpstream() throws IOException {
    Path corpus = corpus();
    CostModelFromFlat.CostModelParts parameters = costParameters();
    return cases(corpus).stream()
        .filter(c -> !EXCLUDED.containsKey(c.path()))
        .map(
            c ->
                DynamicTest.dynamicTest(
                    c.path(),
                    () -> {
                      Outcome expected = c.expectedFromText();
                      Outcome actual = evaluate(() -> fromText(c.program()), parameters);
                      assertEquals(expected, actual, c.path() + " (.uplc)");
                    }))
        .toList();
  }

  /**
   * (+) The second route: each of the 906 cases with a flat encoding but the {@link #FLAT_EXCLUDED}
   * 57, decoded from its {@code .flat} bytes by bean's flat decoder, reaches the same value and
   * budget as the textual golden; its {@code .flat.expected} carries the same failure marker, or
   * decodes to a program of the expected Plutus Core version.
   */
  @TestFactory
  List<DynamicTest> everyCaseFromItsFlatEncodingMatchesUpstream() throws IOException {
    Path corpus = corpus();
    CostModelFromFlat.CostModelParts parameters = costParameters();
    return cases(corpus).stream()
        .filter(Case::hasFlat)
        .filter(c -> !EXCLUDED.containsKey(c.path()) && !FLAT_EXCLUDED.contains(c.path()))
        .map(
            c ->
                DynamicTest.dynamicTest(
                    c.path(),
                    () -> {
                      Outcome expected = c.expectedFromFlat();
                      Outcome actual = evaluate(() -> fromFlat(c.flat()), parameters);
                      assertEquals(expected, actual, c.path() + " (.flat)");
                    }))
        .toList();
  }

  /**
   * The corpus is the one pinned: 1009 cases, every one with both goldens, 906 with a flat pair,
   * and nothing excluded silently (each exclusion names a case that exists).
   */
  @Test
  void theVendoredCorpusIsUpstreamsAtTheRelease() throws IOException {
    List<Case> cases = cases(corpus());
    assertEquals(CASES, cases.size(), "cases in the vendored 1.71 corpus");
    assertEquals(FLAT_CASES, cases.stream().filter(Case::hasFlat).count(), "cases with .flat");
    Set<String> paths = new java.util.HashSet<>();
    cases.forEach(c -> paths.add(c.path()));
    for (String excluded : EXCLUDED.keySet()) {
      assertTrue(paths.contains(excluded), "exclusion names no case: " + excluded);
    }
    assertEquals(57, FLAT_EXCLUDED.size(), "flat-route exclusions");
    for (String excluded : FLAT_EXCLUDED) {
      assertTrue(
          cases.stream().anyMatch(c -> c.path().equals(excluded) && c.hasFlat()),
          "flat exclusion (" + FLAT_VALUE_CONSTANT + ") names no flat case: " + excluded);
    }
    String readme = Files.readString(release().resolve("README.md"));
    assertTrue(readme.contains(REVISION), "README.md names the vendored revision " + REVISION);
  }

  /**
   * The cost parameters fold onto bean's variant-G template into exactly upstream's 1.71 variant-E
   * model: every leaf of the PlutusV3 parameter order has a value in the vendored JSON, and the
   * reconstructed machine costs and builtin cost functions (shapes and numbers) equal the vendored
   * JSON for every builtin bean prices — the five batch-7 builtins plutus 1.71 adds beyond bean's
   * 350-name order ({@code assetCount}, {@code dropPolicies}, {@code keepPolicies}, {@code
   * multiIndexArray}, {@code policies}) are the only entries left out, and no case uses them.
   */
  @Test
  void theCostParametersAreUpstreamsVariantEAtTheRelease() throws IOException {
    Map<String, Object> machine = json("cekMachineCostsE.json");
    Map<String, Object> builtins = json("builtinCostModelE.json");
    CostModelFromFlat.NestedModel folded =
        CostModelFromFlat.reconstructNested(
            PlutusLanguage.PLUTUS_V3,
            parameterVector(machine, builtins),
            CostModelTemplate.VARIANT_G);
    assertEquals(machine, folded.machine(), "CEK machine costs");
    Map<String, Object> priced = new TreeMap<>(builtins);
    Set<String> batch7 =
        Set.of("assetCount", "dropPolicies", "keepPolicies", "multiIndexArray", "policies");
    assertTrue(priced.keySet().containsAll(batch7), "1.71 prices the batch-7 builtins");
    priced.keySet().removeAll(batch7);
    assertEquals(priced, new TreeMap<>(folded.builtins()), "builtin cost functions");
  }

  // ── evaluation under the 1.71 profile ───────────────────────────────────

  /**
   * What a case gives: a value (its Plutus Core version, its printed form, its budget) or one of
   * upstream's failure markers.
   */
  sealed interface Outcome {
    record Value(UplcAst.Version version, String printed, ExBudget budget) implements Outcome {}

    record Failure(String marker) implements Outcome {}
  }

  /**
   * Load a program and evaluate it as upstream's runner does: a load failure is a parse/decode
   * error; a machine failure ({@link CekMachine.CekException}) is an evaluation failure; anything
   * else thrown is a defect of the evaluator and fails the test.
   */
  static Outcome evaluate(
      Supplier<UplcAst.Program> load, CostModelFromFlat.CostModelParts parameters) {
    UplcAst.Program program;
    try {
      program = load.get();
    } catch (RuntimeException e) {
      return new Outcome.Failure(PARSE_ERROR);
    }
    CostModel cost = new CostModel(parameters, null, CostModelTemplate.VARIANT_G);
    CekMachine.MachineParameters machine =
        new CekMachine.MachineParameters(PlutusRules.DIJKSTRA_1_71, NEWEST_PV, program.version());
    CekMachine.EvalResult result;
    try {
      result = CekMachine.evaluateWithinBudget(program.term(), cost, machine);
    } catch (CekMachine.CekException e) {
      return new Outcome.Failure(EVALUATION_FAILURE);
    }
    return new Outcome.Value(
        program.version(),
        ConformanceTest.normalize(ConformanceTest.formatValue(result.value())),
        result.budget());
  }

  /**
   * A {@code .uplc} program as plutus 1.71's textual parser reads it ({@link
   * UplcParser#parse(String, PlutusRules)}), in de Bruijn form; a free variable fails here, as
   * upstream's runner makes it a decode error ({@code CekEvaluator.hs:57-58}).
   */
  private static UplcAst.Program fromText(String text) {
    return UplcParser.toDeBruijn(UplcParser.parse(text, PlutusRules.DIJKSTRA_1_71));
  }

  /**
   * A {@code .flat} program as upstream's runner decodes it ({@code Common.hs:556-575}): without
   * the per-language builtin and version gate ({@code UnrestrictedProgram}; bean's {@link
   * UplcFlatDecoder#decode(byte[])}), and a decode error when a variable is free ({@code
   * unDeBruijnProgram}).
   */
  private static UplcAst.Program fromFlat(byte[] bytes) {
    UplcAst.Program program = UplcFlatDecoder.decode(bytes);
    requireClosed(program.term(), 0);
    return program;
  }

  /** Fail on a de Bruijn index (1 = innermost binder) beyond the {@code depth} binders in scope. */
  private static void requireClosed(UplcAst.Term term, int depth) {
    switch (term) {
      case UplcAst.Term.Variable(var name) -> {
        int index = name.deBruijnIndex();
        if (index < 1 || index > depth) {
          throw new IllegalArgumentException("free variable " + index + " at depth " + depth);
        }
      }
      case UplcAst.Term.Lambda(var name, var body) -> requireClosed(body, depth + 1);
      case UplcAst.Term.Apply(var function, var argument) -> {
        requireClosed(function, depth);
        requireClosed(argument, depth);
      }
      case UplcAst.Term.Delay(var body) -> requireClosed(body, depth);
      case UplcAst.Term.Force(var body) -> requireClosed(body, depth);
      case UplcAst.Term.Constr(var tag, var fields) -> fields.forEach(f -> requireClosed(f, depth));
      case UplcAst.Term.Case(var scrutinee, var branches) -> {
        requireClosed(scrutinee, depth);
        branches.forEach(b -> requireClosed(b.body(), depth + b.bindings().size()));
      }
      case UplcAst.Term.Constant c -> {}
      case UplcAst.Term.Builtin b -> {}
      case UplcAst.Term.Error e -> {}
    }
  }

  // ── the cost parameters ─────────────────────────────────────────────────

  private static CostModelFromFlat.CostModelParts costParameters() throws IOException {
    return CostModelFromFlat.fromFlatList(
        PlutusLanguage.PLUTUS_V3,
        parameterVector(json("cekMachineCostsE.json"), json("builtinCostModelE.json")),
        CostModelTemplate.VARIANT_G);
  }

  private static Map<String, Object> json(String file) throws IOException {
    return MiniJson.parseObject(Files.readString(release().resolve("cost-model").resolve(file)));
  }

  /**
   * The vendored model as a flat vector in PlutusV3 parameter order — upstream's {@code
   * extractCostModelParams} names ({@code <key>-<field>} for machine costs, {@code
   * <builtin>-<cpu|memory>-arguments[-…]} for builtins). A name the JSON does not carry fails here
   * rather than being padded with {@code maxBound}.
   */
  private static long[] parameterVector(Map<String, Object> machine, Map<String, Object> builtins) {
    Map<String, Long> leaves = new LinkedHashMap<>();
    for (var entry : machine.entrySet()) {
      @SuppressWarnings("unchecked")
      Map<String, Object> pair = (Map<String, Object>) entry.getValue();
      pair.forEach(
          (field, v) -> leaves.put(entry.getKey() + "-" + field, ((Number) v).longValue()));
    }
    for (var entry : builtins.entrySet()) {
      @SuppressWarnings("unchecked")
      Map<String, Object> spec = (Map<String, Object>) entry.getValue();
      for (String dim : List.of("cpu", "memory")) {
        @SuppressWarnings("unchecked")
        Map<String, Object> fn = (Map<String, Object>) spec.get(dim);
        addLeaves(fn.get("arguments"), entry.getKey() + "-" + dim + "-arguments", leaves);
      }
    }
    List<String> names = CostModelParamOrder.names(PlutusLanguage.PLUTUS_V3);
    long[] vector = new long[names.size()];
    for (int i = 0; i < names.size(); i++) {
      Long v = leaves.get(names.get(i));
      if (v == null) {
        fail("plutus 1.71 variant E has no parameter " + names.get(i));
      }
      vector[i] = v;
    }
    return vector;
  }

  private static void addLeaves(Object args, String prefix, Map<String, Long> out) {
    if (!(args instanceof Map<?, ?> map)) {
      out.put(prefix, ((Number) args).longValue());
      return;
    }
    for (var e : map.entrySet()) {
      String k = (String) e.getKey();
      if ("type".equals(k)) {
        continue;
      }
      if ("model".equals(k) && e.getValue() instanceof Map<?, ?> model) {
        addLeaves(model.get("arguments"), prefix + "-model-arguments", out);
      } else if (e.getValue() instanceof Map<?, ?>) {
        addLeaves(e.getValue(), prefix + "-" + k, out);
      } else {
        out.put(prefix + "-" + k, ((Number) e.getValue()).longValue());
      }
    }
  }

  // ── the corpus ──────────────────────────────────────────────────────────

  /** A case directory and its files; {@link #path} is relative to the corpus root. */
  record Case(Path dir, String path) {

    private Path file(String suffix) {
      return dir.resolve(dir.getFileName() + suffix);
    }

    String program() {
      return read(file(".uplc"));
    }

    boolean hasFlat() {
      return Files.exists(file(".flat"));
    }

    byte[] flat() {
      return bytes(file(".flat"));
    }

    /** The expected outcome from {@code .uplc.expected} and {@code .budget.expected}. */
    Outcome expectedFromText() {
      return expected(read(file(".uplc.expected")).strip());
    }

    /**
     * The expected outcome of the flat route: {@code .flat.expected}'s failure marker, or the value
     * of the textual golden after checking that {@code .flat.expected} decodes to a program of its
     * Plutus Core version.
     */
    Outcome expectedFromFlat() {
      byte[] golden = bytes(file(".flat.expected"));
      String text = new String(golden, StandardCharsets.UTF_8);
      Outcome textual = expectedFromText();
      if (text.equals(PARSE_ERROR) || text.equals(EVALUATION_FAILURE)) {
        assertEquals(text, budgetText(), path + ": the budget golden repeats the failure marker");
        return new Outcome.Failure(text);
      }
      UplcAst.Program decoded = UplcFlatDecoder.decode(golden);
      if (!(textual instanceof Outcome.Value value)) {
        throw new AssertionError(
            path + ": .flat.expected is a program but .uplc.expected is " + textual);
      }
      assertEquals(value.version(), decoded.version(), path + ": .flat.expected version");
      return textual;
    }

    private String budgetText() {
      return read(file(".budget.expected")).strip();
    }

    private Outcome expected(String golden) {
      String budget = budgetText();
      if (golden.equals(PARSE_ERROR) || golden.equals(EVALUATION_FAILURE)) {
        assertEquals(golden, budget, path + ": the budget golden repeats the failure marker");
        return new Outcome.Failure(golden);
      }
      Matcher v = VERSION.matcher(golden);
      if (!v.find()) {
        throw new AssertionError(path + ": .uplc.expected is neither a program nor a marker");
      }
      Matcher b = BUDGET.matcher(budget);
      if (!b.matches()) {
        throw new AssertionError(path + ": unreadable budget golden " + budget);
      }
      return new Outcome.Value(
          new UplcAst.Version(
              Integer.parseInt(v.group(1)),
              Integer.parseInt(v.group(2)),
              Integer.parseInt(v.group(3))),
          ConformanceTest.normalize(ConformanceTest.extractTerm(golden)),
          new ExBudget(Long.parseLong(b.group(1)), Long.parseLong(b.group(2))));
    }
  }

  private static final Pattern VERSION =
      Pattern.compile("^\\(\\s*program\\s+(\\d+)\\.(\\d+)\\.(\\d+)\\b");

  /** Budget golden format, {@code ({cpu: N | mem: M})} with any whitespace. */
  private static final Pattern BUDGET =
      Pattern.compile("\\(\\{\\s*cpu:\\s*(\\d+)\\s*\\|\\s*mem:\\s*(\\d+)\\s*\\}\\)");

  /** Every case directory (one holding {@code <dir>.uplc}), in path order. */
  static List<Case> cases(Path corpus) throws IOException {
    List<Case> out = new ArrayList<>();
    try (Stream<Path> files = Files.walk(corpus)) {
      files
          .filter(p -> p.getFileName().toString().endsWith(".uplc"))
          .sorted()
          .forEach(
              p -> {
                Path dir = p.getParent();
                if (!p.getFileName().toString().equals(dir.getFileName() + ".uplc")) {
                  throw new AssertionError("case file not named after its directory: " + p);
                }
                out.add(new Case(dir, corpus.relativize(dir).toString().replace('\\', '/')));
              });
    }
    return out;
  }

  private static String read(Path file) {
    return new String(bytes(file), StandardCharsets.UTF_8);
  }

  private static byte[] bytes(Path file) {
    try {
      return Files.readAllBytes(file);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
