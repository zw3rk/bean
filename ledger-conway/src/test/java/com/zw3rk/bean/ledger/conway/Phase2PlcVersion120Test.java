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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import com.zw3rk.bean.plutus.uplc.PlutusRules;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatDecoder;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Plutus V4 step E1 (J4): a PlutusV1, V2 or V3 script may declare Plutus Core 1.2.0 only under the
 * plutus release rc-2026w41 links, at protocol version 12. On every live network (Conway at
 * protocol version 11 or below, the Leios testnet's W35/W36 at 12) it stays a phase-2 failure.
 *
 * <p><b>The rule.</b> plutus 1.71.0.0 ({@code 261766ad}) {@code
 * plutus-ledger-api/src/PlutusLedgerApi/Common/Versions.hs:362-385} introduces {@code
 * plcVersion120} for PlutusV1, V2 and V3 at {@code dijkstraPV} (12), checked in {@code
 * mkTermToEvaluate} ({@code Common/Eval.hs:124-128}), a phase-2 failure ({@code Eval.hs:326-331});
 * plutus 1.68.0.0 ({@code 0768946c}), linked by the live testnet's cardano-ledger {@code d93c6546},
 * has no 1.2.0 ({@code Versions.hs:362-382}, {@code PlutusCore/Version.hs:75-76}). The ledger hands
 * plutus its own protocol version (cardano-ledger {@code a8202cd7f3} {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Language.hs:521-577}; {@code :476-532} in the
 * relays' cardano-ledger-conway-1.22.1.0 tree), and the generation chooses the release ({@link
 * Phase2Validator#plutusRules}).
 */
final class Phase2PlcVersion120Test {

  private static final long BUDGET = 10_000_000L;

  @AfterEach
  void disarm() {
    LeiosPrototype.resetForTesting();
  }

  /**
   * (−) Under the release rc-2026w41 selects, at the protocol version it reads its tables at for a
   * ledger at 12, every language decodes a 1.2.0 program; under the live testnet's generations the
   * same program is refused.
   */
  @Test
  void onlyW41AtProtocolVersion12Admits120() {
    for (LeiosPrototype generation : LeiosPrototype.values()) {
      PlutusRules rules = Phase2Validator.plutusRules(generation);
      int pv = rules.protocolVersion(12);
      for (PlutusLanguage language : PlutusLanguage.values()) {
        byte[] flat = flat(language, UplcAst.Version.V1_2_0);
        String where = generation + " " + language + " at ledger PV 12";
        if (generation.atLeast(LeiosPrototype.W42)) {
          assertEquals(
              UplcAst.Version.V1_2_0,
              UplcFlatDecoder.decode(flat, language, pv, rules).version(),
              where);
        } else {
          IllegalArgumentException e =
              assertThrows(
                  IllegalArgumentException.class,
                  () -> UplcFlatDecoder.decode(flat, language, pv, rules),
                  where);
          assertTrue(e.getMessage().contains("Plutus Core language version"), e.getMessage());
        }
      }
    }
  }

  /** (+) At a Conway protocol version every generation refuses 1.2.0. */
  @Test
  void everyGenerationRefuses120AtAConwayProtocolVersion() {
    for (LeiosPrototype generation : LeiosPrototype.values()) {
      PlutusRules rules = Phase2Validator.plutusRules(generation);
      for (int ledgerPv = 5; ledgerPv <= 11; ledgerPv++) {
        int pv = rules.protocolVersion(ledgerPv);
        for (PlutusLanguage language : PlutusLanguage.values()) {
          byte[] flat = flat(language, UplcAst.Version.V1_2_0);
          assertThrows(
              IllegalArgumentException.class,
              () -> UplcFlatDecoder.decode(flat, language, pv, rules),
              generation + " " + language + " at PV " + ledgerPv);
        }
      }
    }
  }

  /**
   * (+) Through the real phase-2 path, unarmed (the default generation) and with W36 armed, a
   * PlutusV1, V2 or V3 script declaring 1.2.0 fails phase 2 at ledger protocol version 11 and 12,
   * on the version gate, while the same script declaring 1.1.0 passes.
   */
  @Test
  void onTheLiveNetworksA120ScriptFailsPhase2AndA110OnePasses() {
    for (boolean armW36 : new boolean[] {false, true}) {
      LeiosPrototype.resetForTesting();
      if (armW36) {
        LeiosPrototype.arm(LeiosPrototype.W36);
      }
      for (WitnessSet.PlutusScript.Language language :
          List.of(
              WitnessSet.PlutusScript.Language.V1,
              WitnessSet.PlutusScript.Language.V2,
              WitnessSet.PlutusScript.Language.V3)) {
        for (int pv : new int[] {11, 12}) {
          String where = language + " armW36=" + armW36 + " PV " + pv;
          Phase2Validator.Result refused =
              evaluateMint(script(language, UplcAst.Version.V1_2_0), pv);
          assertFalse(refused.valid(), where + " 1.2.0");
          assertTrue(
              refused.errors().stream().anyMatch(e -> e.contains("Plutus Core language version")),
              () -> where + ": " + refused.errors());
          assertFalse(
              logicallyValid(script(language, UplcAst.Version.V1_2_0), pv),
              where + " 1.2.0 counting");
          Phase2Validator.Result passed =
              evaluateMint(script(language, UplcAst.Version.V1_1_0), pv);
          assertTrue(passed.valid(), () -> where + " 1.1.0: " + passed.errors());
          assertTrue(
              logicallyValid(script(language, UplcAst.Version.V1_1_0), pv),
              where + " 1.1.0 counting");
        }
      }
    }
  }

  // ---- fixtures ------------------------------------------------------------------------------

  private static String program(boolean twoArguments, UplcAst.Version version) {
    String v = version.major() + "." + version.minor() + "." + version.patch();
    return twoArguments
        ? "(program " + v + " (lam r (lam ctx (con unit ()))))"
        : "(program " + v + " (lam ctx (con unit ())))";
  }

  private static byte[] flat(PlutusLanguage language, UplcAst.Version version) {
    return UplcFlatEncoder.encode(
        UplcParser.toDeBruijn(
            UplcParser.parse(program(language != PlutusLanguage.PLUTUS_V3, version))));
  }

  /** A mint validator of {@code language} declaring {@code version}; it accepts any context. */
  private static WitnessSet.PlutusScript script(
      WitnessSet.PlutusScript.Language language, UplcAst.Version version) {
    String text = program(language != WitnessSet.PlutusScript.Language.V3, version);
    byte[] flat = UplcFlatEncoder.encode(UplcParser.toDeBruijn(UplcParser.parse(text)));
    return new WitnessSet.PlutusScript(language, new CborWriter().writeBytes(flat).toByteArray());
  }

  /** The script as the only witness of a one-policy mint, with one MINT redeemer. */
  private static WitnessSet mintWitnesses(WitnessSet.PlutusScript script) {
    List<WitnessSet.PlutusScript> mine = List.of(script);
    List<WitnessSet.PlutusScript> none = List.of();
    WitnessSet.Redeemer redeemer =
        new WitnessSet.Redeemer(
            WitnessSet.Redeemer.Tag.MINT, 0, null, new byte[] {0x00}, BUDGET, BUDGET);
    return new WitnessSet(
        List.of(),
        List.of(),
        script.language() == WitnessSet.PlutusScript.Language.V1 ? mine : none,
        script.language() == WitnessSet.PlutusScript.Language.V2 ? mine : none,
        script.language() == WitnessSet.PlutusScript.Language.V3 ? mine : none,
        List.of(),
        List.of(redeemer));
  }

  private static Transaction mintTx(WitnessSet.PlutusScript script) {
    MultiAsset mint =
        new MultiAsset(Map.of(new AssetId(script.scriptHash(), new byte[] {'p'}), BigInteger.ONE));
    return new Transaction(
        filled(32, 0x51),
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

  private static Phase2Validator.Result evaluateMint(
      WitnessSet.PlutusScript script, int protocolMajor) {
    return Phase2Validator.evaluateScripts(
        mintTx(script), mintWitnesses(script), null, Map.of(), null, protocolMajor);
  }

  private static boolean logicallyValid(WitnessSet.PlutusScript script, int protocolMajor) {
    return Phase2Validator.logicallyValidCounting(
        mintTx(script), mintWitnesses(script), null, Map.of(), null, protocolMajor);
  }

  private static byte[] filled(int length, int value) {
    byte[] b = new byte[length];
    java.util.Arrays.fill(b, (byte) value);
    return b;
  }
}
