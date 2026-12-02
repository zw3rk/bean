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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.math.BigInteger;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/** Host failures must escape phase 2, including the DeepStack handoff, unchanged. */
final class Phase2HostErrorPropagationTest {
  private static final long BUDGET = 10_000_000L;

  @Test
  void transactionEvaluationPropagatesHostErrors() {
    Fixture fixture = fixture("(lam ctx (con unit ()))");
    for (Error failure : hostErrors()) {
      assertSame(
          failure,
          assertThrows(Error.class, () -> evaluate(fixture, failingMap(failure))));
    }
  }

  @Test
  void explicitArgumentsPropagateHostErrors() {
    Fixture fixture = fixture("(lam ctx (con unit ()))");
    for (Error failure : hostErrors()) {
      Map<WitnessSet.PlutusScript, UplcAst.Program> programs = failingMap(failure);
      assertSame(
          failure,
          assertThrows(
              Error.class,
              () ->
                  Phase2Validator.evaluateWithArguments(
                      fixture.script(),
                      List.of(new byte[] {0}),
                      BUDGET,
                      BUDGET,
                      params(),
                      11,
                      LeiosPrototype.W42,
                      programs)));
    }
  }

  @Test
  void deterministicFailuresRemainScriptFailures() {
    Fixture fixture = fixture("(lam ctx (con unit ()))");
    Phase2Validator.Result runtimeFailure =
        evaluate(fixture, failingMap(new IllegalArgumentException("deterministic failure")));
    assertFalse(runtimeFailure.valid());
    assertTrue(runtimeFailure.errors().getFirst().contains("deterministic failure"));

    Fixture scriptFailure = fixture("(lam ctx (error))");
    Phase2Validator.Result result =
        evaluate(
            scriptFailure,
            Map.of(
                scriptFailure.input(),
                new UtxoEntry(1, Credential.keyHash(new byte[28]), MultiAsset.EMPTY)));
    assertFalse(result.valid());
    assertTrue(result.planValid());
  }

  private static List<Error> hostErrors() {
    // Synthetic failures: no actual heap exhaustion or recursive stack overflow.
    return List.of(
        new OutOfMemoryError("host heap"),
        new StackOverflowError("host stack"),
        new LinkageError("host linkage"));
  }

  private static <K, V> Map<K, V> failingMap(Throwable failure) {
    return new HashMap<>() {
      @Override
      public V get(Object key) {
        if (failure instanceof Error error) {
          throw error;
        }
        throw (RuntimeException) failure;
      }
    };
  }

  private static Phase2Validator.Result evaluate(
      Fixture fixture, Map<Transaction.Input, UtxoEntry> utxo) {
    // An already-collected plan avoids reference-script lookup before the protected body.
    return Phase2Validator.evaluateScripts(
        fixture.tx(), fixture.witnesses(), params(), utxo, null, 11, fixture.plan());
  }

  private static ProtocolParams params() {
    long[] model =
        CostModelFromFlat.flatten(
            PlutusLanguage.PLUTUS_V3, CostModelFromFlat.CostModelTemplate.VARIANT_E);
    return new ProtocolParams(
        0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0, 0,
        new CostModels(Map.of(CostModels.PLUTUS_V3, model)));
  }

  private record Fixture(
      Transaction tx,
      Transaction.Input input,
      WitnessSet witnesses,
      WitnessSet.PlutusScript script,
      ScriptPurposePlan.Plan plan) {}

  private static Fixture fixture(String body) {
    byte[] flat =
        UplcFlatEncoder.encode(
            UplcParser.toDeBruijn(UplcParser.parse("(program 1.1.0 " + body + ")")));
    WitnessSet.PlutusScript script =
        new WitnessSet.PlutusScript(
            WitnessSet.PlutusScript.Language.V3,
            new CborWriter().writeBytes(flat).toByteArray());
    Transaction.Input input = new Transaction.Input(new byte[32], 0);
    Transaction tx =
        new Transaction(
            new byte[32],
            List.of(input),
            List.of(),
            0,
            0,
            0,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            new Transaction.ValidityInterval(OptionalLong.empty(), OptionalLong.empty()),
            new MultiAsset(
                Map.of(new AssetId(script.scriptHash(), new byte[] {1}), BigInteger.ONE)),
            List.of(),
            0,
            -1,
            List.of(),
            List.of());
    WitnessSet.Redeemer redeemer =
        new WitnessSet.Redeemer(
            WitnessSet.Redeemer.Tag.MINT, 0, null, new byte[] {0}, BUDGET, BUDGET);
    WitnessSet witnesses =
        new WitnessSet(
            List.of(), List.of(), List.of(), List.of(), List.of(script), List.of(), List.of(redeemer));
    ScriptPurposePlan.Provider provider =
        new ScriptPurposePlan.Provider(
            ScriptPurposePlan.ProviderSource.WITNESS, script, null, script.scriptHash());
    ScriptPurposePlan.Plan plan =
        new ScriptPurposePlan.Plan(
            List.of(
                new ScriptPurposePlan.Purpose(
                    redeemer.tag(), 0, script.scriptHash(), provider, redeemer, null)));
    return new Fixture(tx, input, witnesses, script, plan);
  }
}
