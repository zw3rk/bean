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
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * X56: through the real phase-2 path, a PlutusV3 script at protocol version 11 fails when it passes
 * a builtin a bytestring argument longer than 65,536 bytes or an integer argument beyond {@code
 * ±2^262143}, as plutus's semantics variant E does; at protocol version 10 (variant C) the same
 * script passes.
 *
 * <p><b>The rule.</b> cardano-ledger hands plutus its major protocol version ({@code a8202cd7f3}
 * {@code libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Language.hs:565-577}; {@code :520-532}
 * in the relays' cardano-ledger-conway-1.22.1.0 tree). plutus 1.68.0.0 ({@code 0768946c}, the pin's
 * {@code >=1.67}) selects E for V3 from protocol version 11 ({@code
 * plutus-ledger-api/src/PlutusLedgerApi/V3/EvaluationContext.hs:55-59}) and bounds E's arguments:
 * {@code plutus-core/plutus-core/src/PlutusCore/Default/Builtins.hs:2767-2772} ({@code ensurable} =
 * D, E), the {@code CByteString}/{@code CInteger} arguments of {@code :1096-2298}, {@code
 * Universe.hs:842-853, 868-879}, {@code Universe/Cardano.hs:9-18}. plutus 1.63.0.0 ({@code
 * f92b7d7d}), which the relays' cardano-node 11.0.1 links, has the same rule ({@code
 * Builtins.hs:2725-2730}, {@code Universe.hs:822-833, 848-859}). The live Leios testnet's ledger
 * ({@code d93c6546}, {@code plutus-ledger-api >=1.68}) reads protocol version 12 with 1.68's table,
 * so E applies there too.
 */
final class Phase2ArgumentBoundsPv11Test {

  private static final long CPU = 10_000_000_000L;
  private static final long MEM = 10_000_000L;
  private static final HexFormat HEX = HexFormat.of();

  private static final BigInteger MAX_INTEGER =
      BigInteger.ONE.shiftLeft(262_143).subtract(BigInteger.ONE);

  @AfterEach
  void disarm() {
    LeiosPrototype.resetForTesting();
  }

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

  /** A PlutusV3 validator that applies {@code call} and ends in unit. */
  private static String validator(String call) {
    return "(program 1.0.0 (lam ctx [(lam x (con unit ())) " + call + "]))";
  }

  /** {@code sha2_256} of {@code length} bytes. */
  private static String hashing(int length) {
    return validator(
        "[(builtin sha2_256) (con bytestring #" + HEX.formatHex(filled(length, 'a')) + ")]");
  }

  /** {@code addInteger n 0}. */
  private static String adding(BigInteger n) {
    return validator("[[(builtin addInteger) (con integer " + n + ")] (con integer 0)]");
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
   * (−) At protocol version 11, unarmed and with W36 armed (and with W36 at 12, which the Leios
   * testnet reads as 11), a V3 script hashing 65,537 bytes or adding {@code 2^262143} is invalid.
   */
  @Test
  void atProtocolVersion11AV3ScriptBeyondABoundIsInvalid() {
    String overBytes = hashing(65_537);
    String overInteger = adding(MAX_INTEGER.add(BigInteger.ONE));
    for (boolean armW36 : new boolean[] {false, true}) {
      LeiosPrototype.resetForTesting();
      if (armW36) {
        LeiosPrototype.arm(LeiosPrototype.W36);
      }
      for (int pv : armW36 ? new int[] {11, 12} : new int[] {11}) {
        String where = "armW36=" + armW36 + " PV " + pv;
        assertFalse(valid(overBytes, pv), where + " sha2_256 of 65,537 bytes");
        assertFalse(valid(overInteger, pv), where + " addInteger 2^262143");
      }
    }
  }

  /**
   * (+) At protocol version 11 the bounds themselves pass (65,536 bytes, {@code 2^262143 - 1}); at
   * protocol version 10 (variant C) the scripts beyond them pass as before.
   */
  @Test
  void theBoundsPassAt11AndNothingIsBoundedAt10() {
    assertTrue(valid(hashing(65_536), 11), "PV 11 sha2_256 of 65,536 bytes");
    assertTrue(valid(adding(MAX_INTEGER), 11), "PV 11 addInteger 2^262143 - 1");
    assertTrue(valid(hashing(65_537), 10), "PV 10 sha2_256 of 65,537 bytes");
    assertTrue(valid(adding(MAX_INTEGER.add(BigInteger.ONE)), 10), "PV 10 addInteger 2^262143");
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
