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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.plutus.uplc.CostModel;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat.CostModelTemplate;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import com.zw3rk.bean.plutus.uplc.ExBudget;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * The A4 real-data cross-check — the leg A3 explicitly deferred (it needs the {@code ledger-conway}
 * dependency to load a snapshot, which {@code plutus-uplc} deliberately does not have).
 *
 * <p>Loads the <em>actual</em> deployed PlutusV3 cost vector out of a local Conway snapshot ({@link
 * SnapshotLoader#loadProtocolParams}{@code .costModels().forLanguage(PLUTUS_V3)}), rebuilds a cost
 * model from it via {@link CostModel#fromFlatList}, and asserts it charges the <strong>same
 * execution budget</strong> as bean's default variant-E model over a representative sweep of CEK
 * machine steps and saturated builtins. On the current protocol version (PV11) variant-E IS the
 * deployed PlutusV3 model, so a divergence here would be a real consensus fault: scripts would be
 * costed against the wrong numbers.
 *
 * <p>Gated on a local snapshot existing ({@link Assumptions#assumeTrue}) so it skips cleanly in CI
 * or a bare checkout, exactly like {@link
 * CostModelsTest#decodesTheDeployedCostModelsOfALocalConwaySnapshot}.
 */
final class DeployedCostModelCrossCheckTest {

  @Test
  void deployedV3VectorChargesTheSameBudgetAsVariantE() throws IOException {
    Optional<Path> state = findLocalSnapshotState();
    Assumptions.assumeTrue(
        state.isPresent(),
        "no local snapshot state — skipping the real-data cost-model crosscheck");

    CostModels cm = SnapshotLoader.loadProtocolParams(Files.readAllBytes(state.get())).costModels();
    long[] v3 =
        cm.forLanguage(CostModels.PLUTUS_V3)
            .orElseThrow(() -> new AssertionError("snapshot carries no deployed PlutusV3 model"));
    assertTrue(v3.length > 100, "deployed V3 vector implausibly short: " + v3.length);

    // Build the consensus-correct model from the on-chain vector (the A4 entry point).
    CostModel.fromFlatList(PlutusLanguage.PLUTUS_V3, v3, CostModelTemplate.VARIANT_E); // builds

    // Over the sweep, every machine step and every builtin must charge byte-exactly what the
    // variant-E default charges — the deployed model and variant-E are the same PV11 PlutusV3
    // model.
    for (StepCase step : STEP_SWEEP) {
      assertEquals(
          spendOf(deployed(v3), step),
          spendOf(defaultModel(), step),
          () -> "machine step " + step.label + " diverges between deployed-V3 and variant-E");
    }
    for (BuiltinCase b : BUILTIN_SWEEP) {
      assertEquals(
          spendOfBuiltin(deployed(v3), b),
          spendOfBuiltin(defaultModel(), b),
          () -> "builtin " + b.builtin + " diverges between deployed-V3 and variant-E");
    }
  }

  // ── sweep drivers ──────────────────────────────────────────────────────────

  private static CostModel deployed(long[] v3) {
    return new CostModel(
        CostModel.fromFlatList(PlutusLanguage.PLUTUS_V3, v3, CostModelTemplate.VARIANT_E),
        HUGE,
        CostModelTemplate.VARIANT_E);
  }

  private static CostModel defaultModel() {
    return new CostModel(HUGE);
  }

  private static final ExBudget HUGE = new ExBudget(Long.MAX_VALUE, Long.MAX_VALUE);

  /** A single term node, charged via {@link CostModel#addTermCost}. */
  private record StepCase(String label, UplcAst.Term term) {}

  private static ExBudget spendOf(CostModel cost, StepCase step) {
    cost.chargeStartup();
    cost.addTermCost(step.term);
    return cost.total();
  }

  /** A saturated builtin with concrete arguments, charged via {@link CostModel#addBuiltinCost}. */
  private record BuiltinCase(UplcAst.BuiltinFunction builtin, List<UplcAst.Const> args) {}

  private static ExBudget spendOfBuiltin(CostModel cost, BuiltinCase b) {
    cost.addBuiltinCost(b.builtin, b.args);
    return cost.total();
  }

  // Every reducible term node — exercises each CEK machine step cost.
  private static final List<StepCase> STEP_SWEEP =
      List.of(
          new StepCase("Variable", new UplcAst.Term.Variable(new UplcAst.Name("x", 1))),
          new StepCase(
              "Constant",
              new UplcAst.Term.Constant(new UplcAst.Const.IntegerValue(BigInteger.ONE))),
          new StepCase(
              "Lambda",
              new UplcAst.Term.Lambda(
                  new UplcAst.Name("x", 1), new UplcAst.Term.Variable(new UplcAst.Name("x", 1)))),
          new StepCase("Builtin", new UplcAst.Term.Builtin(0)),
          new StepCase(
              "Delay",
              new UplcAst.Term.Delay(
                  new UplcAst.Term.Constant(new UplcAst.Const.IntegerValue(BigInteger.ZERO)))),
          new StepCase(
              "Force",
              new UplcAst.Term.Force(
                  new UplcAst.Term.Constant(new UplcAst.Const.IntegerValue(BigInteger.ZERO)))),
          new StepCase(
              "Apply",
              new UplcAst.Term.Apply(
                  new UplcAst.Term.Builtin(0),
                  new UplcAst.Term.Constant(new UplcAst.Const.IntegerValue(BigInteger.ONE)))),
          new StepCase("Error", new UplcAst.Term.Error()),
          new StepCase("Constr", new UplcAst.Term.Constr(BigInteger.ZERO, List.of())),
          new StepCase(
              "Case",
              new UplcAst.Term.Case(
                  new UplcAst.Term.Constant(new UplcAst.Const.IntegerValue(BigInteger.ZERO)),
                  List.of())));

  // A spread of builtins across cost-function shapes (constant, linear, diagonal) with concrete
  // args, so equal spend proves both the coefficients AND the shape match.
  private static final List<BuiltinCase> BUILTIN_SWEEP = builtinSweep();

  private static List<BuiltinCase> builtinSweep() {
    UplcAst.Const i7 = new UplcAst.Const.IntegerValue(BigInteger.valueOf(7));
    UplcAst.Const i11 = new UplcAst.Const.IntegerValue(BigInteger.valueOf(11));
    UplcAst.Const bs = new UplcAst.Const.ByteStringValue(new byte[] {1, 2, 3, 4, 5});
    UplcAst.Const bs2 = new UplcAst.Const.ByteStringValue(new byte[] {9, 8, 7});
    List<BuiltinCase> out = new ArrayList<>();
    out.add(new BuiltinCase(UplcAst.BuiltinFunction.ADD_INTEGER, List.of(i7, i11)));
    out.add(new BuiltinCase(UplcAst.BuiltinFunction.SUBTRACT_INTEGER, List.of(i7, i11)));
    out.add(new BuiltinCase(UplcAst.BuiltinFunction.MULTIPLY_INTEGER, List.of(i7, i11)));
    out.add(new BuiltinCase(UplcAst.BuiltinFunction.EQUALS_INTEGER, List.of(i7, i11)));
    out.add(new BuiltinCase(UplcAst.BuiltinFunction.LESS_THAN_INTEGER, List.of(i7, i11)));
    out.add(new BuiltinCase(UplcAst.BuiltinFunction.APPEND_BYTESTRING, List.of(bs, bs2)));
    out.add(new BuiltinCase(UplcAst.BuiltinFunction.EQUALS_BYTESTRING, List.of(bs, bs2)));
    out.add(new BuiltinCase(UplcAst.BuiltinFunction.LENGTH_OF_BYTESTRING, List.of(bs)));
    out.add(new BuiltinCase(UplcAst.BuiltinFunction.SHA2_256, List.of(bs)));
    out.add(new BuiltinCase(UplcAst.BuiltinFunction.BLAKE2B_256, List.of(bs)));
    return out;
  }

  /** Walk up from the test CWD to a repo root, then probe the known local snapshot dirs. */
  private static Optional<Path> findLocalSnapshotState() throws IOException {
    for (Path root = Path.of("").toAbsolutePath(); root != null; root = root.getParent()) {
      for (String net : new String[] {"preview", "preprod"}) {
        Path ledger = root.resolve("db").resolve(net).resolve("db").resolve("ledger");
        if (Files.isDirectory(ledger)) {
          try (var dirs = Files.list(ledger)) {
            Optional<Path> st =
                dirs.map(d -> d.resolve("state")).filter(Files::isRegularFile).findFirst();
            if (st.isPresent()) {
              return st;
            }
          }
        }
      }
    }
    return Optional.empty();
  }
}
