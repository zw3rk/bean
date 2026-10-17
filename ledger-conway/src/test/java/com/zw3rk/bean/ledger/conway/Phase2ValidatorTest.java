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

import static org.junit.jupiter.api.Assertions.*;

import com.zw3rk.bean.plutus.uplc.*;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * End-to-end test of the phase-2 script evaluation pipeline: UPLC program → parser → CEK evaluator
 * → result verification.
 */
class Phase2ValidatorTest {

  private static final HexFormat HEX = HexFormat.of();

  @Test
  void alwaysTrueSpendingValidator() {
    // A Plutus spending validator that always returns True:
    //   (lam datum (lam redeemer (lam ctx (con bool True))))
    String program = "(program 1.0.0 (lam d (lam r (lam ctx (con bool True)))))";
    UplcAst.Program parsed = UplcParser.parse(program);
    parsed = UplcParser.toDeBruijn(parsed);

    // Simulate applying the validator to dummy datum/redeemer/context.
    // In real phase-2, the CEK machine applies these as arguments.
    // Here we test by wrapping in applications:
    //   [[[validator dummyDatum] dummyRedeemer] dummyContext]
    UplcAst.Term applied =
        new UplcAst.Term.Apply(
            new UplcAst.Term.Apply(
                new UplcAst.Term.Apply(
                    parsed.term(),
                    new UplcAst.Term.Constant(
                        new UplcAst.Const.IntegerValue(BigInteger.ZERO))), // datum
                new UplcAst.Term.Constant(
                    new UplcAst.Const.IntegerValue(BigInteger.ZERO))), // redeemer
            new UplcAst.Term.Constant(new UplcAst.Const.UnitValue())); // context

    CekMachine.EvalResult result = CekMachine.evaluateWithBudget(applied);
    assertInstanceOf(CekMachine.CekValue.Con.class, result.value());
    UplcAst.Const val = ((CekMachine.CekValue.Con) result.value()).value();
    assertInstanceOf(UplcAst.Const.BoolValue.class, val);
    assertTrue(((UplcAst.Const.BoolValue) val).value(), "Always-true validator must return True");

    // Verify cost tracking produced non-zero budget
    assertTrue(result.budget().cpu() > 0, "CPU budget should be non-zero");
    assertTrue(result.budget().memory() > 0, "Memory budget should be non-zero");
  }

  @Test
  void scriptContextEncodingRoundtrips() {
    // Verify ScriptContextBuilder produces non-empty Data CBOR. (Byte-exact structure is asserted
    // in ScriptContextBuilderTest via decode-back.)
    Transaction.Input in = new Transaction.Input(new byte[32], 0);
    Transaction tx = new Transaction(new byte[32], List.of(in), List.of(), 0);
    WitnessSet ws =
        new WitnessSet(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(
                new WitnessSet.Redeemer(
                    WitnessSet.Redeemer.Tag.SPEND, 0, new byte[0], new byte[] {0x00}, 1, 1)));
    byte[] ctxCbor =
        ScriptContextBuilder.buildContext(
            WitnessSet.PlutusScript.Language.V3,
            ws.redeemers().getFirst(),
            tx,
            ws,
            java.util.Map.of(
                in, new UtxoEntry(0, Credential.keyHash(new byte[28]), MultiAsset.EMPTY)));

    assertNotNull(ctxCbor);
    assertTrue(ctxCbor.length > 0);
  }

  @Test
  void logicallyValidCountingBoundsNonTerminatingScriptByMaxTxExUnits() {
    UplcAst.Program omega =
        UplcParser.toDeBruijn(
            UplcParser.parse("(program 1.0.0 (lam ctx [(lam x [x x]) (lam x [x x])]))"));
    WitnessSet.PlutusScript script =
        new WitnessSet.PlutusScript(
            WitnessSet.PlutusScript.Language.V3,
            new com.zw3rk.bean.cbor.CborWriter()
                .writeBytes(UplcFlatEncoder.encode(omega))
                .toByteArray());
    MultiAsset mint =
        new MultiAsset(
            java.util.Map.of(new AssetId(script.scriptHash(), new byte[] {'x'}), BigInteger.ONE));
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
                    WitnessSet.Redeemer.Tag.MINT,
                    0,
                    null,
                    new byte[] {(byte) 0xd8, 0x79, (byte) 0x80},
                    10_000,
                    10_000)));
    ProtocolParams pparams =
        new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 100_000L, 100_000L);

    boolean valid =
        assertTimeoutPreemptively(
            java.time.Duration.ofSeconds(2),
            () ->
                Phase2Validator.logicallyValidCounting(
                    tx,
                    ws,
                    pparams,
                    java.util.Map.of(),
                    null,
                    Phase2Validator.DEFAULT_PROTOCOL_MAJOR));
    assertFalse(valid, "non-terminating UPLC loop must fail closed within maxTxExUnits ceiling");
  }
}
