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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * PLT24-1: phase 2 must run upstream's {@code UPLC.checkScope} on the applied term before CEK
 * evaluation in all three entry points ({@link Phase2Validator#evaluateScripts}, {@link
 * Phase2Validator#logicallyValidCounting}, {@link Phase2Validator#evaluateWithArguments}).
 *
 * <p>A dormant free variable — one the executed path never forces, e.g. inside an unevaluated
 * {@code Delay} or an unused argument — must still fail phase 2 (upstream {@code
 * PlutusLedgerApi/Common/Eval.hs:270-275} runs {@code checkScope} before {@code
 * evaluateScriptRestricting} and {@code evaluateScriptCounting}; {@code
 * plutus-ledger-api/test/Spec/Eval.hs:109-122} pins {@code delay0} and {@code fun0var0} as
 * failures). Without the check the CEK machine never looks the variable up and the script wrongly
 * succeeds.
 */
final class Regression_plt24_1_phase2_check_scope_before_cek {

  private static final byte[] UNIT = {(byte) 0xd8, 0x79, (byte) 0x80};
  private static final long BUDGET = 10_000_000L;

  /** A Plutus V3 validator body returning {@code ()} while ignoring its inner branch. */
  private static WitnessSet.PlutusScript v3Script(String body) {
    return v3Script("1.0.0", body);
  }

  private static WitnessSet.PlutusScript v3Script(String version, String body) {
    UplcAst.Program program =
        UplcParser.toDeBruijn(UplcParser.parse("(program " + version + " (lam ctx " + body + "))"));
    return v3Script(program);
  }

  private static WitnessSet.PlutusScript v3Script(UplcAst.Program program) {
    byte[] flat = UplcFlatEncoder.encode(program);
    return new WitnessSet.PlutusScript(
        WitnessSet.PlutusScript.Language.V3, new CborWriter().writeBytes(flat).toByteArray());
  }

  private record MintFixture(Transaction tx, WitnessSet ws, ProtocolParams pparams) {}

  private static MintFixture mintFixture(WitnessSet.PlutusScript script) {
    MultiAsset mint =
        new MultiAsset(Map.of(new AssetId(script.scriptHash(), new byte[] {'x'}), BigInteger.ONE));
    Transaction tx =
        new Transaction(
            new byte[32],
            List.of(),
            List.of(),
            0,
            0,
            0,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            new Transaction.ValidityInterval(
                java.util.OptionalLong.empty(), java.util.OptionalLong.empty()),
            mint,
            List.of(),
            0,
            -1,
            List.of(),
            List.of());
    WitnessSet ws =
        new WitnessSet(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(script),
            List.of(),
            List.of(
                new WitnessSet.Redeemer(
                    WitnessSet.Redeemer.Tag.MINT, 0, null, UNIT, BUDGET, BUDGET)));
    // Counting-mode ceiling: mainnet-scale maxTxExUnits, not the omega test's 100k pin.
    ProtocolParams pparams =
        new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 10_000_000_000L, 14_000_000L);
    return new MintFixture(tx, ws, pparams);
  }

  private static ProtocolParams deployedV3Params() {
    long[] v3 =
        CostModelFromFlat.flatten(
            CostModelParamOrder.PlutusLanguage.PLUTUS_V3,
            CostModelFromFlat.CostModelTemplate.VARIANT_E);
    Map<Integer, long[]> models = new java.util.HashMap<>();
    models.put(CostModels.PLUTUS_V3, v3);
    return new ProtocolParams(
        0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0, 0, new CostModels(models));
  }

  private static void assertFailsAllThree(WitnessSet.PlutusScript script, MintFixture fixture) {
    Phase2Validator.Result result =
        Phase2Validator.evaluateScripts(
            fixture.tx(),
            fixture.ws(),
            fixture.pparams(),
            Map.of(),
            null,
            Phase2Validator.DEFAULT_PROTOCOL_MAJOR);
    assertFalse(result.valid(), "dormant free variable must fail phase-2 evaluation");
    assertTrue(result.planValid(), "scope failure is ordinary phase-2 failure, not planInvalid");
    assertFalse(result.failedRedeemers().isEmpty(), "the failing redeemer must be marked");

    assertFalse(
        Phase2Validator.logicallyValidCounting(
            fixture.tx(),
            fixture.ws(),
            fixture.pparams(),
            Map.of(),
            null,
            Phase2Validator.DEFAULT_PROTOCOL_MAJOR),
        "dormant free variable must fail counting mode");

    Phase2Validator.ScriptRun run =
        Phase2Validator.evaluateWithArguments(
            script,
            List.of(UNIT),
            BUDGET,
            BUDGET,
            deployedV3Params(),
            Phase2Validator.DEFAULT_PROTOCOL_MAJOR,
            LeiosPrototype.W42);
    assertFalse(run.passed(), "dormant free variable must fail evaluateWithArguments");
  }

  private static void assertSucceedsAllThree(WitnessSet.PlutusScript script, MintFixture fixture) {
    Phase2Validator.Result result =
        Phase2Validator.evaluateScripts(
            fixture.tx(),
            fixture.ws(),
            fixture.pparams(),
            Map.of(),
            null,
            Phase2Validator.DEFAULT_PROTOCOL_MAJOR);
    assertTrue(result.valid(), "well-scoped script must pass phase-2: " + result.errors());

    assertTrue(
        Phase2Validator.logicallyValidCounting(
            fixture.tx(),
            fixture.ws(),
            fixture.pparams(),
            Map.of(),
            null,
            Phase2Validator.DEFAULT_PROTOCOL_MAJOR),
        "well-scoped script must pass counting mode");

    Phase2Validator.ScriptRun run =
        Phase2Validator.evaluateWithArguments(
            script,
            List.of(UNIT),
            BUDGET,
            BUDGET,
            deployedV3Params(),
            Phase2Validator.DEFAULT_PROTOCOL_MAJOR,
            LeiosPrototype.W42);
    assertTrue(run.passed(), "well-scoped script must pass evaluateWithArguments: " + run.error());
  }

  /** (-) Dormant free variable inside an unevaluated {@code Delay} fails all three entries. */
  @Test
  void dormantFreeVariableInDelayFailsAllThreeEntries() {
    WitnessSet.PlutusScript script = v3Script("[(lam unused (con unit ())) (delay 99)]");
    assertFailsAllThree(script, mintFixture(script));
  }

  /** (-) A dormant {@code Var(0)} inside {@code Delay} is rejected across all three entries. */
  @Test
  void dormantVarZeroInDelayRejectedAllThreeEntries() {
    // Built as an AST: the text parser refuses index 0 (1-based, ZD232), but flat can carry it.
    UplcAst.Term unit = new UplcAst.Term.Constant(new UplcAst.Const.UnitValue());
    UplcAst.Term dormant =
        new UplcAst.Term.Delay(new UplcAst.Term.Variable(UplcAst.Name.deBruijn(0)));
    UplcAst.Term body =
        new UplcAst.Term.Lambda(
            UplcAst.Name.deBruijn(0),
            new UplcAst.Term.Apply(
                new UplcAst.Term.Lambda(UplcAst.Name.deBruijn(0), unit), dormant));
    WitnessSet.PlutusScript script =
        v3Script(new UplcAst.Program(new UplcAst.Version(1, 0, 0), body));
    assertFailsAllThree(script, mintFixture(script));
  }

  /** (-) Free variable in an unused lambda argument fails all three entries. */
  @Test
  void freeVariableInUnusedLambdaArgumentFailsAllThreeEntries() {
    WitnessSet.PlutusScript script = v3Script("[(lam x (con unit ())) (lam y 5)]");
    assertFailsAllThree(script, mintFixture(script));
  }

  /** (+) The same validator with a well-scoped bound variable in the {@code Delay} succeeds. */
  @Test
  void wellScopedDelayVariableSucceedsAllThreeEntries() {
    WitnessSet.PlutusScript script = v3Script("[(lam unused (con unit ())) (delay 1)]");
    assertSucceedsAllThree(script, mintFixture(script));
  }

  /**
   * (+) A dormant free variable inside a {@code Constr} subtree is NOT rejected below {@code
   * dijkstraPV}: upstream's {@code NoCaseConstr} check does not traverse {@code Constr}/{@code
   * Case}, and neither do we. (The {@code Constr} sits inside an unforced {@code Delay} so the
   * script still evaluates to {@code ()}: this CEK machine evaluates {@code Apply} arguments
   * strictly.) All three entries run at {@link Phase2Validator#DEFAULT_PROTOCOL_MAJOR} (11).
   */
  @Test
  void dormantFreeVariableInConstrSubtreeIsNotRejected() {
    WitnessSet.PlutusScript script =
        v3Script("1.1.0", "[(lam unused (con unit ())) (delay (constr 0 99))]");
    assertSucceedsAllThree(script, mintFixture(script));
  }

  /**
   * (-) The same dormant variable IS rejected at protocol 12 under the W49 (plutus 1.73) rules:
   * {@code Full} mode traverses the {@code Constr} field ({@code
   * PlutusLedgerApi/Common/Eval.hs:130-134} at 1.73.0.0).
   */
  @Test
  void dormantFreeVariableInConstrSubtreeFailsAtPv12UnderW49() {
    WitnessSet.PlutusScript script =
        v3Script("1.1.0", "[(lam unused (con unit ())) (delay (constr 0 99))]");
    Phase2Validator.ScriptRun run =
        Phase2Validator.evaluateWithArguments(
            script, List.of(UNIT), BUDGET, BUDGET, deployedV3Params(), 12, LeiosPrototype.W49);
    assertFalse(run.passed(), "Full scope mode must reject the hidden variable: " + run.error());
  }

  /**
   * (+) ... while at protocol 11 even the W49 rules accept it ({@code NoCaseConstr} below {@code
   * dijkstraPV}).
   */
  @Test
  void dormantFreeVariableInConstrSubtreePassesAtPv11UnderW49() {
    WitnessSet.PlutusScript script =
        v3Script("1.1.0", "[(lam unused (con unit ())) (delay (constr 0 99))]");
    Phase2Validator.ScriptRun run =
        Phase2Validator.evaluateWithArguments(
            script, List.of(UNIT), BUDGET, BUDGET, deployedV3Params(), 11, LeiosPrototype.W49);
    assertTrue(run.passed(), "NoCaseConstr must accept the hidden variable: " + run.error());
  }
}
