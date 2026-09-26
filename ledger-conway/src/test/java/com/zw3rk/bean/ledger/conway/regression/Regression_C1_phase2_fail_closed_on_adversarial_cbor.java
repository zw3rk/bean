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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Phase2Validator;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * Regression for C1 / DOS-01 / PLUTUS-3 at the {@code Phase2Validator} surface: an adversarial mint
 * validator {@code (lam ctx [(builtin serialiseData) (con data #5b800000007fffffff)])} drives the
 * malformed Data into {@link
 * com.zw3rk.bean.plutus.uplc.BuiltinCbor#decodeCborByteString} during evaluation. Before the
 * fix, the ~2&nbsp;GB over-allocation threw an {@code OutOfMemoryError} that — because eval runs on
 * the DeepStack, which rethrows {@code Error} — ESCAPED {@code evaluateScripts}' {@code catch
 * (Exception)} and aborted all phase-2 validation (the test JVM itself dies with "Requested array
 * size exceeds VM limit").
 *
 * <p>After the fix (the {@code decodeCborByteString} length guard + widening the catch to {@code
 * Throwable}), the script fails CLOSED: {@code evaluateScripts} returns a {@link
 * Phase2Validator.Result} with {@code valid == false} and the redeemer marked failed — no
 * {@code OutOfMemoryError} escapes. The script must RESOLVE (so the failure is an eval failure, not a
 * "no Plutus script found" resolution miss).
 *
 * <p><b>AR2-25 moved where the refusal happens.</b> {@code UplcFlatDecoder} now validates every
 * {@code con data} constant as upstream's {@code decodeData} does, so this vector is refused at
 * <em>decode</em> and no longer reaches {@code decodeCborByteString} at all. The subject of this
 * test is unchanged — the adversarial script fails closed at the {@code Phase2Validator} surface
 * with no escaping {@code Error} — and the anti-vacuity assertion is re-pointed at the decode-time
 * rejection of the same crafted length header. The {@code decodeCborByteString} guard itself, whose
 * only coverage this used to be, is pinned directly by {@code plutus-uplc}'s
 * {@code Regression_ar2_25_con_data_constant_validation}.
 */
final class Regression_C1_phase2_fail_closed_on_adversarial_cbor {

  /** A byte-string length header with the sign bit set — the exact review vector. */
  private static final byte[] ADVERSARIAL_DATA = HexFormat.of().parseHex("5b800000007fffffff");

  /** {@code (lam ctx [(builtin serialiseData) (con data #5b800000007fffffff)])}. */
  private static WitnessSet.PlutusScript adversarialValidator() {
    UplcAst.Program p =
        new UplcAst.Program(
            new UplcAst.Version(1, 1, 0),
            new UplcAst.Term.Lambda(
                UplcAst.Name.deBruijn(0),
                new UplcAst.Term.Apply(
                    new UplcAst.Term.Builtin(51), // SERIALISE_DATA
                    new UplcAst.Term.Constant(new UplcAst.Const.DataValue(ADVERSARIAL_DATA)))));
    return new WitnessSet.PlutusScript(
        WitnessSet.PlutusScript.Language.V3,
        new CborWriter().writeBytes(UplcFlatEncoder.encode(p)).toByteArray());
  }

  private static WitnessSet.Redeemer mint(int index) {
    return new WitnessSet.Redeemer(
        WitnessSet.Redeemer.Tag.MINT, index, null, new byte[] {0x00}, 100_000_000, 100_000_000);
  }

  @Test
  void adversarialSerialiseDataScriptFailsClosedNotOom() {
    WitnessSet.PlutusScript script = adversarialValidator();

    Map<AssetId, BigInteger> q = new LinkedHashMap<>();
    q.put(new AssetId(script.scriptHash(), new byte[] {(byte) 't'}), BigInteger.ONE);
    MultiAsset mintBundle = new MultiAsset(q);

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
            new Transaction.ValidityInterval(OptionalLong.empty(), OptionalLong.empty()),
            mintBundle,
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
            List.of(mint(0)));

    // Must return a Result (not throw / OOM the JVM) with the tx failing CLOSED.
    Phase2Validator.Result r = Phase2Validator.evaluateScripts(tx, ws, null, Map.of());

    assertFalse(r.valid(), "adversarial serialiseData script must fail closed (valid=false)");
    assertTrue(r.failedRedeemers().get(0), "the adversarial redeemer must be marked failed");
    assertFalse(
        r.errors().stream().anyMatch(e -> e.contains("no Plutus script found")),
        "the script must resolve — the failure is an eval failure, not a resolution miss");
    // Prove the adversarial path was actually reached and refused, not that "some error occurred".
    // Since AR2-25 the refusal happens at flat decode, in PlutusDataValidator: the crafted 8-byte
    // length header IS parsed (0x5b + 800000007fffffff), found to declare a payload the constant
    // does not carry, and rejected before anything allocates. Both halves are asserted — the
    // redeemer this failure belongs to, and the specific rejection that proves the vector was
    // driven all the way into the Data decoder.
    assertTrue(
        r.errors().stream().anyMatch(e -> e.contains("redeemer 0 (V3 MINT)")),
        "the failure must be attributed to the adversarial redeemer, got: " + r.errors());
    assertTrue(
        r.errors().stream()
            .anyMatch(e -> e.contains("data: end of input reading bytestring payload")),
        "expected the con-data length-header rejection, got: " + r.errors());
  }
}
