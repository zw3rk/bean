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
import com.zw3rk.bean.ledger.conway.WitnessSet.PlutusScript.Language;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat.CostModelTemplate;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * X57: through the real phase-2 path, a PlutusV3 script at protocol version 10 (semantics variant
 * C) that shifts or rotates a bytestring by an amount beyond 64 bits is valid; from protocol
 * version 11 (variant E) the same script fails.
 *
 * <p><b>The rule.</b> cardano-ledger hands plutus its major protocol version ({@code a8202cd7f3}
 * {@code libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Language.hs:565-577}; {@code :520-532}
 * in the relays' cardano-ledger-conway-1.22.1.0 tree). plutus 1.68.0.0 ({@code 0768946c}): PlutusV3
 * has {@code shiftByteString}/{@code rotateByteString} from protocol version 10 ({@code
 * plutus-ledger-api/src/PlutusLedgerApi/Common/Versions.hs:340}), evaluates under C before 11 and E
 * from 11 ({@code V3/EvaluationContext.hs:55-59}), and takes the amount as an unbounded {@code
 * IntegerCostedLiterally} under C, as an {@code Int} under E ({@code
 * plutus-core/plutus-core/src/PlutusCore/Default/Builtins.hs:2234-2263}, {@code ensurable} {@code
 * :2767-2772}). plutus 1.63.0.0 ({@code f92b7d7d}, the relays) has the same ({@code
 * Builtins.hs:2229-2258}).
 */
final class Phase2ShiftAmountPv10Test {

  private static final long CPU = 10_000_000_000L;
  private static final long MEM = 10_000_000L;

  private static final BigInteger TWO_63 = BigInteger.ONE.shiftLeft(63);

  private static ProtocolParams deployed() {
    long[] v3 = CostModelFromFlat.flattenVariantE(PlutusLanguage.PLUTUS_V3);
    CostModels cm =
        new CostModels(
            Map.of(
                CostModels.PLUTUS_V1,
                CostModelFromFlat.flatten(PlutusLanguage.PLUTUS_V1, CostModelTemplate.VARIANT_D),
                CostModels.PLUTUS_V2,
                CostModelFromFlat.flatten(PlutusLanguage.PLUTUS_V2, CostModelTemplate.VARIANT_D),
                CostModels.PLUTUS_V3,
                v3));
    return new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0, 0, cm);
  }

  /** A PlutusV3 validator that applies {@code builtin} to {@code #0102} and {@code amount}. */
  private static String moving(String builtin, BigInteger amount) {
    return "(program 1.0.0 (lam ctx [(lam x (con unit ())) [[(builtin "
        + builtin
        + ") (con bytestring #0102)] (con integer "
        + amount
        + ")]]))";
  }

  /**
   * The phase-2 verdict, restricting and counting, of a V3 mint validator at protocol {@code pv}.
   */
  private static boolean valid(String program, int pv) {
    WitnessSet.PlutusScript script = script(program);
    Phase2Validator.Result r =
        Phase2Validator.evaluateScripts(
            mintTx(script), mintWitnesses(script), deployed(), Map.of(), null, pv);
    boolean counting =
        Phase2Validator.logicallyValidCounting(
            mintTx(script), mintWitnesses(script), deployed(), Map.of(), null, pv);
    if (r.valid() != counting) {
      throw new AssertionError("restricting " + r.valid() + " but counting " + counting);
    }
    return r.valid();
  }

  /**
   * (−) At protocol version 10 a V3 script shifting or rotating by {@code 2^63} or {@code -2^63 -
   * 1} is valid.
   */
  @Test
  void atProtocolVersion10AnAmountBeyond64BitsIsValid() {
    for (BigInteger amount : List.of(TWO_63, TWO_63.negate().subtract(BigInteger.ONE))) {
      assertTrue(valid(moving("shiftByteString", amount), 10), "PV 10 shift by " + amount);
      assertTrue(valid(moving("rotateByteString", amount), 10), "PV 10 rotate by " + amount);
    }
  }

  /**
   * (+) At protocol version 11 the same scripts fail, and within 64 bits ({@code 2^63 - 1}) they
   * are valid at both protocol versions.
   */
  @Test
  void atProtocolVersion11OnlyAnAmountWithin64BitsIsValid() {
    for (BigInteger amount : List.of(TWO_63, TWO_63.negate().subtract(BigInteger.ONE))) {
      assertFalse(valid(moving("shiftByteString", amount), 11), "PV 11 shift by " + amount);
      assertFalse(valid(moving("rotateByteString", amount), 11), "PV 11 rotate by " + amount);
    }
    BigInteger max = TWO_63.subtract(BigInteger.ONE);
    for (int pv : new int[] {10, 11}) {
      assertTrue(valid(moving("shiftByteString", max), pv), "PV " + pv + " shift by 2^63-1");
      assertTrue(valid(moving("rotateByteString", max), pv), "PV " + pv + " rotate by 2^63-1");
    }
  }

  // ---- fixtures ------------------------------------------------------------------------------

  private static WitnessSet.PlutusScript script(String program) {
    byte[] flat = UplcFlatEncoder.encode(UplcParser.toDeBruijn(UplcParser.parse(program)));
    return new WitnessSet.PlutusScript(
        Language.V3, new CborWriter().writeBytes(flat).toByteArray());
  }

  private static WitnessSet mintWitnesses(WitnessSet.PlutusScript script) {
    WitnessSet.Redeemer redeemer =
        new WitnessSet.Redeemer(WitnessSet.Redeemer.Tag.MINT, 0, null, new byte[] {0x00}, MEM, CPU);
    return new WitnessSet(
        List.of(), List.of(), List.of(), List.of(), List.of(script), List.of(), List.of(redeemer));
  }

  private static Transaction mintTx(WitnessSet.PlutusScript script) {
    MultiAsset mint =
        new MultiAsset(Map.of(new AssetId(script.scriptHash(), new byte[] {'p'}), BigInteger.ONE));
    return new Transaction(
        filled(32, 0x53),
        List.of(),
        List.of(),
        0,
        0,
        0,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        new Transaction.ValidityInterval(OptionalLong.empty(), OptionalLong.empty()),
        mint,
        List.of(),
        0,
        -1,
        List.of(),
        List.of());
  }

  private static byte[] filled(int length, int value) {
    byte[] b = new byte[length];
    Arrays.fill(b, (byte) value);
    return b;
  }
}
