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
package com.zw3rk.bean.plutus.uplc.regression;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatDecoder;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import org.junit.jupiter.api.Test;

/**
 * Regression (A-MED-26): the flat decoder had <b>no per-language builtin-availability gate</b>.
 * {@code decodeBuiltinIndex} accepted any canonical tag 0..100 whatever Plutus ledger language the
 * script was submitted under, so a PlutusV1 script naming {@code serialiseData} (tag 51, a batch-2
 * builtin PlutusV1 does not get until van Rossem/PV11) or a BLS builtin (tag 54+) decoded and
 * evaluated here while cardano-node rejects it inside script deserialisation — a <em>phase-1</em>
 * rejection upstream, so bean could return {@code is_valid = true} for a transaction the network
 * refuses outright.
 *
 * <p>The verdicts previously coincided only by accident of cost-vector length: bean's V1 order
 * over-includes those builtins, mainnet deploys a shorter V1 vector, so the corresponding leaves
 * were {@code maxBound}-padded, the cost saturated and {@code BudgetExhausted} failed the redeemer.
 * A deployed vector supplying those positions with finite values removes the masking entirely.
 *
 * <p>Oracle: upstream {@code plutus-ledger-api/test/Spec/Versions.hs testPermittedBuiltins} at
 * {@code 252301cbb76fab8b764f26338e9c0682275b05a4}. Scripts here are built exactly like upstream's
 * {@code mkScriptForBuiltin} — {@code UPLC.Program () plcVersion100 $ builtin () fun}.
 */
final class Regression_v1_builtin_availability_gate {

  private static final int PLOMIN = 10; // the deployed mainnet major protocol version
  private static final int VAN_ROSSEM = 11;

  private static final int SERIALISE_DATA = 51; // batch2
  private static final int VERIFY_ECDSA = 52; // batch3
  private static final int BLS12_381_G1_ADD = 54; // batch4a
  private static final int INTEGER_TO_BYTE_STRING = 73; // batch4b
  private static final int AND_BYTE_STRING = 75; // batch5
  private static final int EXP_MOD_INTEGER = 87; // batch6

  /** {@code (program 1.0.0 (builtin <tag>))}, flat-encoded — upstream's mkScriptForBuiltin. */
  private static byte[] scriptFor(int tag) {
    return UplcFlatEncoder.encode(
        new UplcAst.Program(new UplcAst.Version(1, 0, 0), new UplcAst.Term.Builtin(tag)));
  }

  private static void expectRejected(int tag, PlutusLanguage language, int pv) {
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> UplcFlatDecoder.decode(scriptFor(tag), language, pv),
            "builtin tag " + tag + " must not decode as " + language + " @PV" + pv);
    assertNotNull(e.getMessage());
    assertTrue(
        e.getMessage().contains(String.valueOf(pv)) && e.getMessage().contains(language.name()),
        "the rejection must name the language and protocol version, got: " + e.getMessage());
  }

  private static void expectAccepted(int tag, PlutusLanguage language, int pv) {
    assertDoesNotThrow(
        () -> UplcFlatDecoder.decode(scriptFor(tag), language, pv),
        "builtin tag " + tag + " must still decode as " + language + " @PV" + pv);
  }

  // ── the defect: a V1 script naming a builtin V1 does not have ────────────────────────────────

  @Test
  void v1ScriptNamingAPostBatch1BuiltinIsRejectedAtDecode() {
    for (int tag :
        new int[] {
          SERIALISE_DATA,
          VERIFY_ECDSA,
          BLS12_381_G1_ADD,
          INTEGER_TO_BYTE_STRING,
          AND_BYTE_STRING,
          EXP_MOD_INTEGER
        }) {
      expectRejected(tag, PlutusLanguage.PLUTUS_V1, PLOMIN);
    }
  }

  @Test
  void theSameBuiltinsStillDecodeWhereTheLanguageAndVersionEnableThem() {
    // PlutusV3 has had batch2/3/4a/4b since Chang and batch5 since Plomin.
    for (int tag :
        new int[] {
          SERIALISE_DATA, VERIFY_ECDSA, BLS12_381_G1_ADD, INTEGER_TO_BYTE_STRING, AND_BYTE_STRING
        }) {
      expectAccepted(tag, PlutusLanguage.PLUTUS_V3, PLOMIN);
    }
    // PlutusV2: serialiseData since Vasil, secp256k1 since Valentine, batch4b since Plomin.
    expectAccepted(SERIALISE_DATA, PlutusLanguage.PLUTUS_V2, 7);
    expectAccepted(VERIFY_ECDSA, PlutusLanguage.PLUTUS_V2, 8);
    expectAccepted(INTEGER_TO_BYTE_STRING, PlutusLanguage.PLUTUS_V2, PLOMIN);
    // …but BLS and the bitwise batch do not reach PlutusV2 until van Rossem.
    expectRejected(BLS12_381_G1_ADD, PlutusLanguage.PLUTUS_V2, PLOMIN);
    expectRejected(AND_BYTE_STRING, PlutusLanguage.PLUTUS_V2, PLOMIN);
    expectAccepted(BLS12_381_G1_ADD, PlutusLanguage.PLUTUS_V2, VAN_ROSSEM);
    expectAccepted(AND_BYTE_STRING, PlutusLanguage.PLUTUS_V2, VAN_ROSSEM);
    // batch6 is van-Rossem-only in every language, including V3.
    expectRejected(EXP_MOD_INTEGER, PlutusLanguage.PLUTUS_V3, PLOMIN);
    expectAccepted(EXP_MOD_INTEGER, PlutusLanguage.PLUTUS_V3, VAN_ROSSEM);
  }

  // ── no over-rejection: the gate must not fail-close a valid script ──────────────────────────

  @Test
  void everyBuiltinAvailableInV1StillDecodesUnderV1() {
    // batch1 = tags 0..50 (AddInteger .. MkNilPairData), available in PlutusV1 from Alonzo on.
    for (int tag = 0; tag <= 50; tag++) {
      for (int pv : new int[] {5, 7, 8, 9, PLOMIN, VAN_ROSSEM}) {
        expectAccepted(tag, PlutusLanguage.PLUTUS_V1, pv);
      }
    }
  }

  @Test
  void theGateIsANoOpAtVanRossemForEveryLanguageAndTag() {
    // Upstream enables every builtin in every ledger language at van Rossem, so the gate must not
    // reject a single canonical tag there — the strongest guard against an over-tight table.
    for (PlutusLanguage language : PlutusLanguage.values()) {
      for (int tag = 0; tag <= 100; tag++) {
        expectAccepted(tag, language, VAN_ROSSEM);
      }
    }
  }

  @Test
  void gatingAppliesToNestedBuiltinOccurrences() {
    // The gate must fire wherever a builtin term appears, not just at the program root.
    byte[] nested =
        UplcFlatEncoder.encode(
            new UplcAst.Program(
                new UplcAst.Version(1, 0, 0),
                new UplcAst.Term.Apply(
                    new UplcAst.Term.Builtin(SERIALISE_DATA),
                    new UplcAst.Term.Delay(new UplcAst.Term.Error()))));
    assertThrows(
        IllegalArgumentException.class,
        () -> UplcFlatDecoder.decode(nested, PlutusLanguage.PLUTUS_V1, PLOMIN),
        "a nested unavailable builtin must be rejected too");
    assertDoesNotThrow(() -> UplcFlatDecoder.decode(nested, PlutusLanguage.PLUTUS_V3, PLOMIN));
  }

  // ── the ungated overload stays permissive by design ─────────────────────────────────────────

  @Test
  void theLanguageAgnosticOverloadRemainsUngated() {
    // decode(byte[]) is the tooling / round-trip / conformance path: it has no language to gate on
    // and must keep accepting every canonical tag. Consensus callers must use the 3-arg overload;
    // this assertion documents that the 1-arg one is NOT a consensus decode.
    for (int tag : new int[] {SERIALISE_DATA, BLS12_381_G1_ADD, EXP_MOD_INTEGER}) {
      assertDoesNotThrow(() -> UplcFlatDecoder.decode(scriptFor(tag)));
    }
  }
}
