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

import static com.zw3rk.bean.ledger.conway.NdcWellFormedFixture.V1;
import static com.zw3rk.bean.ledger.conway.NdcWellFormedFixture.V2;
import static com.zw3rk.bean.ledger.conway.NdcWellFormedFixture.V3;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.plutus.uplc.UplcAst;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * NDC-2: {@link ScriptWellFormedness} is upstream's {@code validateScriptsWellFormed}
 * (cardano-ledger {@code a8202cd7f3} {@code Babbage/Rules/Utxow.hs:249-290}) over a transaction's
 * witness-set scripts and its output / collateral-return reference scripts, with "valid" meaning
 * plutus' {@code deserialiseScript} ({@code SerialisedScript.hs:244-275}).
 */
final class ScriptWellFormednessTest {

  private static final int PV10 = 10;
  private static final LeiosPrototype GENERATION = LeiosPrototype.NONE; // plutus 1.68 rules

  private static Transaction.Output outputWith(WitnessSet.PlutusScript reference) {
    return new Transaction.Output(
        NdcWellFormedFixture.filled(29, 0x61), Transaction.Value.ada(2_000_000), 0, reference);
  }

  private static Transaction tx(
      List<Transaction.Output> outputs, Transaction.Output collateralReturn) {
    Transaction.Collateral collateral =
        collateralReturn == null
            ? Transaction.Collateral.NONE
            : new Transaction.Collateral(
                List.of(new Transaction.Input(NdcWellFormedFixture.filled(32, 9), 0)),
                collateralReturn,
                0);
    return new Transaction(
        NdcWellFormedFixture.filled(32, 1),
        List.of(new Transaction.Input(NdcWellFormedFixture.filled(32, 2), 0)),
        outputs,
        0,
        0,
        0,
        Certificates.NONE,
        collateral);
  }

  private static Transaction txWithOutputReference(WitnessSet.PlutusScript reference) {
    return tx(List.of(outputWith(reference)), null);
  }

  private static WitnessSet witnesses(WitnessSet.PlutusScript... scripts) {
    List<WitnessSet.PlutusScript> v1 = new ArrayList<>();
    List<WitnessSet.PlutusScript> v2 = new ArrayList<>();
    List<WitnessSet.PlutusScript> v3 = new ArrayList<>();
    for (WitnessSet.PlutusScript s : scripts) {
      (switch (s.language()) {
            case V1 -> v1;
            case V2 -> v2;
            default -> v3;
          })
          .add(s);
    }
    return new WitnessSet(List.of(), List.of(), v1, v2, v3, List.of(), List.of());
  }

  private static ScriptWellFormedness.Verdict judge(Transaction tx, WitnessSet ws) {
    return ScriptWellFormedness.judge(tx, ws, PV10, GENERATION);
  }

  private static boolean wellFormed(WitnessSet.PlutusScript script) {
    ScriptWellFormedness.Verdict v = judge(txWithOutputReference(null), witnesses(script));
    return v.malformedWitnesses().isEmpty();
  }

  // ---- + : well-formed scripts pass -------------------------------------------------------------

  @Test
  void aWellFormedScriptOfEveryLanguagePasses() {
    assertTrue(wellFormed(NdcWellFormedFixture.good(V1)));
    assertTrue(wellFormed(NdcWellFormedFixture.good(V2)));
    assertTrue(wellFormed(NdcWellFormedFixture.good(V3)));
    ScriptWellFormedness.Verdict v =
        judge(
            txWithOutputReference(null),
            witnesses(
                NdcWellFormedFixture.good(V1),
                NdcWellFormedFixture.good(V2),
                NdcWellFormedFixture.good(V3)));
    assertEquals(3, v.judged());
    assertFalse(v.malformed());
  }

  @Test
  void aV4ScriptIsJudgedAsV3() {
    // The ledger deserialises PlutusV4 through PlutusV3's deserialiser (Language.hs:582-601).
    WitnessSet.PlutusScript v4 =
        NdcWellFormedFixture.script(
            WitnessSet.PlutusScript.Language.V4, NdcWellFormedFixture.good(V3).cbor());
    assertFalse(judge(txWithOutputReference(v4), witnesses()).malformed());
    WitnessSet.PlutusScript v4WithRemainder =
        NdcWellFormedFixture.script(
            WitnessSet.PlutusScript.Language.V4,
            withTrailingByte(NdcWellFormedFixture.good(V3).cbor()));
    assertEquals(
        1,
        judge(txWithOutputReference(v4WithRemainder), witnesses())
            .malformedReferenceScripts()
            .size());
  }

  private static byte[] withTrailingByte(byte[] cbor) {
    byte[] longer = Arrays.copyOf(cbor, cbor.length + 1);
    longer[cbor.length] = 0x00;
    return longer;
  }

  @Test
  void v1AndV2ScriptsWithARemainderPass() {
    // scriptCBORDecoder refuses a remainder for V3 only (SerialisedScript.hs:263-264).
    assertTrue(
        wellFormed(
            NdcWellFormedFixture.script(
                V1, withTrailingByte(NdcWellFormedFixture.good(V1).cbor()))));
    assertTrue(
        wellFormed(
            NdcWellFormedFixture.script(
                V2, withTrailingByte(NdcWellFormedFixture.good(V2).cbor()))));
  }

  @Test
  void aV3ScriptAtTheDeclaredVersionOneDotOneWithConstrPasses() {
    // Constr/Case need program version >= 1.1.0 and are available to V3 from Chang.
    WitnessSet.PlutusScript s =
        NdcWellFormedFixture.script(
            V3, NdcWellFormedFixture.program(1, 1, 0, NdcWellFormedFixture.constr()));
    assertTrue(wellFormed(s));
  }

  @Test
  void aProgramWhoseDeclaredPlcVersionIsUnavailableButWhichDecodesIsWellFormed() {
    // The phase boundary: 1.2.0 is plutus 1.71's, so at plutus 1.68 / PV10 mkTermToEvaluate fails
    // it in PHASE 2 (Eval.hs:311-316). deserialiseScript, the phase-1 judge, accepts it. Calling
    // it malformed would turn a canonical is_valid=false block into a phase-1 rejection.
    for (int[] v : new int[][] {{1, 2, 0}, {2, 0, 0}, {0, 0, 0}, {999, 0, 0}}) {
      WitnessSet.PlutusScript s =
          NdcWellFormedFixture.script(
              V3, NdcWellFormedFixture.program(v[0], v[1], v[2], NdcWellFormedFixture.unit()));
      assertTrue(wellFormed(s), "version " + Arrays.toString(v) + " is a phase-2 failure");
    }
  }

  @Test
  void aBuiltinTheLanguageEnablesAtThisVersionPasses() {
    // serialiseData (51) is batch 2: PlutusV2 from Vasil, V3 from Chang; V1 never until the newest.
    assertTrue(
        wellFormed(
            NdcWellFormedFixture.script(
                V2, NdcWellFormedFixture.program(1, 0, 0, NdcWellFormedFixture.builtin(51)))));
    assertTrue(
        wellFormed(
            NdcWellFormedFixture.script(
                V3, NdcWellFormedFixture.program(1, 0, 0, NdcWellFormedFixture.builtin(51)))));
  }

  @Test
  void aNativeOrAbsentReferenceScriptIsNeverJudged() {
    // referenceScript() is null for a native reference script and for an output with none.
    ScriptWellFormedness.Verdict v = judge(txWithOutputReference(null), witnesses());
    assertEquals(0, v.judged());
    assertFalse(v.malformed());
  }

  @Test
  void aTransactionBelowBabbageIsNotJudged() {
    // Alonzo's UTXOW has no such rule (protocol major < 7).
    ScriptWellFormedness.Verdict v =
        ScriptWellFormedness.judge(
            txWithOutputReference(NdcWellFormedFixture.truncated(V3, 0)),
            witnesses(NdcWellFormedFixture.truncated(V3, 1)),
            6,
            GENERATION);
    assertEquals(0, v.judged());
    assertFalse(v.malformed());
    assertFalse(
        ScriptWellFormedness.judge(
                txWithOutputReference(NdcWellFormedFixture.truncated(V3, 0)),
                witnesses(),
                ScriptWellFormedness.FIRST_PROTOCOL_MAJOR,
                GENERATION)
            .malformedReferenceScripts()
            .isEmpty());
  }

  // ---- - : malformed scripts are reported -------------------------------------------------------

  @Test
  void aTruncatedFlatIsMalformed() {
    // 00256: "plutus witness script that cannot be flat decoded".
    for (int variant = 0; variant < 3; variant++) {
      assertFalse(wellFormed(NdcWellFormedFixture.truncated(V3, variant)), "variant " + variant);
    }
    assertFalse(wellFormed(NdcWellFormedFixture.truncated(V1, 0)));
    assertFalse(wellFormed(NdcWellFormedFixture.truncated(V2, 0)));
  }

  @Test
  void aRawFlatWithoutTheCborWrapperIsMalformed() {
    byte[] raw = NdcWellFormedFixture.flat(NdcWellFormedFixture.PASS);
    assertFalse(wellFormed(NdcWellFormedFixture.script(V3, raw)));
    assertFalse(wellFormed(NdcWellFormedFixture.script(V2, raw)));
  }

  @Test
  void aV3ScriptWithARemainderIsMalformed() {
    assertFalse(
        wellFormed(
            NdcWellFormedFixture.script(
                V3, withTrailingByte(NdcWellFormedFixture.good(V3).cbor()))));
  }

  @Test
  void aBuiltinTheLanguageDoesNotEnableAtThisVersionIsMalformed() {
    // serialiseData (batch 2) is not a PlutusV1 builtin at PV10; expModInteger (batch 6) is not
    // enabled for PlutusV3 at PV10 either (Versions.hs maxBoundsByPV / builtinsAvailableIn).
    assertFalse(
        wellFormed(
            NdcWellFormedFixture.script(
                V1, NdcWellFormedFixture.program(1, 0, 0, NdcWellFormedFixture.builtin(51)))));
    assertFalse(
        wellFormed(
            NdcWellFormedFixture.script(
                V3, NdcWellFormedFixture.program(1, 0, 0, NdcWellFormedFixture.builtin(87)))));
  }

  @Test
  void aConstrInAOneDotZeroProgramIsMalformed() {
    assertFalse(
        wellFormed(
            NdcWellFormedFixture.script(
                V3, NdcWellFormedFixture.program(1, 0, 0, NdcWellFormedFixture.constr()))));
  }

  @Test
  void anUnavailablePlcVersionAndATruncatedTermIsMalformed() {
    // Both defects: the version is a phase-2 matter but the term is not decodable, which is phase
    // 1.
    byte[] header = {0x02, 0x00, 0x00}; // 2.0.0, no term
    assertFalse(wellFormed(NdcWellFormedFixture.script(V3, NdcWellFormedFixture.wrapped(header))));
  }

  @Test
  void aBlsG1ConstantIsMalformed() {
    // 00151: "reference script carrying a bare BLS G1 element value". BLS constants never
    // flat-decode, whichever bytes follow.
    UplcAst.Term term =
        new UplcAst.Term.Constant(new UplcAst.Const.Bls12_381_G1_Element(new byte[48]));
    byte[] script;
    try {
      script = NdcWellFormedFixture.program(1, 0, 0, term);
    } catch (RuntimeException unencodable) {
      return; // the encoder refuses to write one: nothing to decode
    }
    assertFalse(wellFormed(NdcWellFormedFixture.script(V3, script)));
  }

  // ---- the verdict's shape ------------------------------------------------------------------

  @Test
  void duplicatesCollapseToOneHash() {
    WitnessSet.PlutusScript bad = NdcWellFormedFixture.truncated(V3, 0);
    ScriptWellFormedness.Verdict v = judge(txWithOutputReference(null), witnesses(bad, bad));
    assertEquals(1, v.malformedWitnesses().size());
    assertArrayEquals(bad.scriptHash(), v.malformedWitnesses().get(0));
    assertEquals(1, v.judged());
  }

  @Test
  void aScriptInBothSetsIsReportedInEachAndDecodedOnce() {
    WitnessSet.PlutusScript bad = NdcWellFormedFixture.truncated(V3, 0);
    ScriptWellFormedness.Verdict v = judge(txWithOutputReference(bad), witnesses(bad));
    assertEquals(1, v.malformedWitnesses().size());
    assertEquals(1, v.malformedReferenceScripts().size());
    assertEquals(1, v.judged());
  }

  @Test
  void hashesAreSortedBytewiseAscending() {
    WitnessSet.PlutusScript a = NdcWellFormedFixture.truncated(V3, 0);
    WitnessSet.PlutusScript b = NdcWellFormedFixture.truncated(V3, 1);
    WitnessSet.PlutusScript c = NdcWellFormedFixture.truncated(V3, 2);
    List<byte[]> expected =
        new ArrayList<>(List.of(a.scriptHash(), b.scriptHash(), c.scriptHash()));
    expected.sort(Arrays::compareUnsigned);
    for (WitnessSet.PlutusScript[] order :
        new WitnessSet.PlutusScript[][] {{a, b, c}, {c, b, a}, {b, c, a}}) {
      List<byte[]> got = judge(txWithOutputReference(null), witnesses(order)).malformedWitnesses();
      assertEquals(3, got.size());
      for (int i = 0; i < 3; i++) {
        assertArrayEquals(expected.get(i), got.get(i));
      }
    }
  }

  @Test
  void bothSetsAreReportedAndTheCollateralReturnIsJudged() {
    WitnessSet.PlutusScript witnessBad = NdcWellFormedFixture.truncated(V3, 0);
    WitnessSet.PlutusScript outputBad = NdcWellFormedFixture.truncated(V3, 1);
    WitnessSet.PlutusScript collateralBad = NdcWellFormedFixture.truncated(V3, 2);
    Transaction tx =
        tx(
            List.of(outputWith(outputBad), outputWith(NdcWellFormedFixture.good(V3))),
            outputWith(collateralBad));
    ScriptWellFormedness.Verdict v =
        judge(tx, witnesses(witnessBad, NdcWellFormedFixture.good(V2)));
    assertEquals(1, v.malformedWitnesses().size());
    assertEquals(2, v.malformedReferenceScripts().size());
    assertEquals(5, v.judged());
  }

  @Test
  void aCollateralReturnReferenceScriptAloneIsReported() {
    Transaction tx =
        tx(List.of(outputWith(null)), outputWith(NdcWellFormedFixture.truncated(V3, 0)));
    ScriptWellFormedness.Verdict v = judge(tx, witnesses());
    assertEquals(1, v.malformedReferenceScripts().size());
    assertTrue(v.malformedWitnesses().isEmpty());
  }

  // ---- the structured failure --------------------------------------------------------------

  @Test
  void aMalformedWitnessRaisesSum16EvenWhenAReferenceScriptIsAlsoMalformed() {
    Transaction tx = txWithOutputReference(NdcWellFormedFixture.truncated(V3, 1));
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () ->
                ScriptWellFormedness.require(
                    tx, witnesses(NdcWellFormedFixture.truncated(V3, 0)), PV10, GENERATION));
    ConwayApplyTxErr.MalformedScripts err =
        assertInstanceOf(
            ConwayApplyTxErr.MalformedScripts.class, e.structuredError().orElseThrow());
    assertEquals(1, err.scriptHashes().size());
    assertTrue(e.getMessage().contains("MalformedReferenceScripts"), e.getMessage());
  }

  @Test
  void aMalformedReferenceScriptAloneRaisesSum17() {
    Transaction tx = txWithOutputReference(NdcWellFormedFixture.truncated(V3, 1));
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> ScriptWellFormedness.require(tx, witnesses(), PV10, GENERATION));
    ConwayApplyTxErr.MalformedReferenceScripts err =
        assertInstanceOf(
            ConwayApplyTxErr.MalformedReferenceScripts.class, e.structuredError().orElseThrow());
    assertArrayEquals(
        NdcWellFormedFixture.truncated(V3, 1).scriptHash(), err.scriptHashes().get(0));
  }

  /**
   * CN99: with both sets malformed, upstream's {@code sequenceA_} reports MalformedScriptWitnesses
   * (Sum 16) and MalformedReferenceScripts (Sum 17), in that order: the witness failure is the
   * primary and the reference failure rides beside it. A single set still yields a single failure.
   */
  @Test
  void cn99BothMalformedSetsAreReportedSixteenThenSeventeen() {
    WitnessSet.PlutusScript witnessBad = NdcWellFormedFixture.truncated(V3, 0);
    WitnessSet.PlutusScript outputBad = NdcWellFormedFixture.truncated(V3, 1);
    Transaction tx = txWithOutputReference(outputBad);
    ValidationException both =
        assertThrows(
            ValidationException.class,
            () -> ScriptWellFormedness.require(tx, witnesses(witnessBad), PV10, GENERATION));
    assertInstanceOf(ConwayApplyTxErr.MalformedScripts.class, both.structuredError().orElseThrow());
    List<ConwayApplyTxErr> all = both.allStructuredErrors();
    assertEquals(2, all.size(), all.toString());
    assertInstanceOf(ConwayApplyTxErr.MalformedScripts.class, all.get(0));
    ConwayApplyTxErr.MalformedReferenceScripts reference =
        assertInstanceOf(ConwayApplyTxErr.MalformedReferenceScripts.class, all.get(1));
    assertArrayEquals(outputBad.scriptHash(), reference.scriptHashes().get(0));

    // a single malformed set: exactly one failure, as before
    ValidationException witnessOnly =
        assertThrows(
            ValidationException.class,
            () ->
                ScriptWellFormedness.require(
                    txWithOutputReference(NdcWellFormedFixture.good(V3)),
                    witnesses(witnessBad),
                    PV10,
                    GENERATION));
    assertEquals(1, witnessOnly.allStructuredErrors().size());
    ValidationException referenceOnly =
        assertThrows(
            ValidationException.class,
            () -> ScriptWellFormedness.require(tx, witnesses(), PV10, GENERATION));
    assertEquals(1, referenceOnly.allStructuredErrors().size());
  }

  @Test
  void aWellFormedTransactionRaisesNothing() {
    Transaction tx = txWithOutputReference(NdcWellFormedFixture.good(V3));
    ScriptWellFormedness.Verdict v =
        ScriptWellFormedness.require(
            tx, witnesses(NdcWellFormedFixture.good(V2)), PV10, GENERATION);
    assertEquals(2, v.judged());
  }

  // ---- NDC-2 review: bean-only decode bounds are not phase-1 refusals
  // -----------------------------

  private static final BigInteger TWO_32_PLUS_1 = BigInteger.ONE.shiftLeft(32).add(BigInteger.ONE);

  @Test
  void aVersionComponentAboveIntMaxIsWellFormedUpstreamAndHere() {
    // Upstream decodes the version as three unbounded Naturals and refuses an unavailable one only
    // in mkTermToEvaluate (Eval.hs:118-122): phase 2. So deserialiseScript accepts it.
    for (BigInteger huge : List.of(TWO_32_PLUS_1, BigInteger.ONE.shiftLeft(70))) {
      for (byte[] flat :
          List.of(
              NdcWellFormedFixture.flatUnitProgram(huge, BigInteger.ZERO, BigInteger.ZERO),
              NdcWellFormedFixture.flatUnitProgram(BigInteger.ONE, huge, BigInteger.ZERO),
              NdcWellFormedFixture.flatUnitProgram(BigInteger.ONE, BigInteger.ZERO, huge))) {
        WitnessSet.PlutusScript script =
            NdcWellFormedFixture.script(V3, NdcWellFormedFixture.wrapped(flat));
        assertTrue(wellFormed(script), "witness, " + huge);
        ScriptWellFormedness.Verdict asReference =
            judge(txWithOutputReference(script), witnesses());
        assertFalse(asReference.malformed(), "output scriptRef, " + huge);
        assertEquals(1, asReference.judged());
      }
    }
  }

  @Test
  void aHugeVersionDoesNotExcuseAnUndecodableTerm() {
    byte[] truncated = new byte[] {0x01, 0x00, 0x00}; // header only
    // 4294967297.0.0 written by hand, then no term at all.
    byte[] hugeHeaderOnly =
        Arrays.copyOf(
            NdcWellFormedFixture.flatUnitProgram(TWO_32_PLUS_1, BigInteger.ZERO, BigInteger.ZERO),
            7); // the three naturals of the header (5 + 1 + 1 bytes), the CONST term cut off
    assertFalse(
        wellFormed(NdcWellFormedFixture.script(V3, NdcWellFormedFixture.wrapped(hugeHeaderOnly))));
    assertFalse(
        wellFormed(NdcWellFormedFixture.script(V3, NdcWellFormedFixture.wrapped(truncated))));
  }

  @Test
  void aDeBruijnIndexAboveIntMaxIsWellFormedUpstreamAndHere() {
    // Upstream's Index is a Word64; a free variable is refused by checkScope in phase 2 only.
    BigInteger word64Max = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);
    for (BigInteger index : List.of(BigInteger.ONE.shiftLeft(31), TWO_32_PLUS_1, word64Max)) {
      WitnessSet.PlutusScript script =
          NdcWellFormedFixture.script(
              V3, NdcWellFormedFixture.wrapped(NdcWellFormedFixture.flatVariableProgram(index)));
      assertTrue(wellFormed(script), "witness, index " + index);
      assertFalse(
          judge(txWithOutputReference(script), witnesses()).malformed(),
          "output scriptRef, index " + index);
    }
  }

  @Test
  void aZeroPaddedIndexOfUpToTenChunksIsWellFormed() {
    // dWord64 (Strict.hs:165-183, lastStep :228-239): a zero tenth payload decodes.
    for (int chunks : new int[] {2, 9, 10}) {
      WitnessSet.PlutusScript script =
          NdcWellFormedFixture.script(
              V3,
              NdcWellFormedFixture.wrapped(
                  NdcWellFormedFixture.flatVariableProgramPadded(BigInteger.ONE, chunks)));
      assertTrue(wellFormed(script), chunks + " chunks");
    }
  }

  @Test
  void anIndexWrittenInElevenChunksIsMalformedAsAWitnessAndAsAnOutputReference() {
    // The review's admission false accept: value 1 as 80 80 80 80 80 80 80 80 80 80 01 is refused
    // by upstream's dWord64 ("Unexpected extra byte"), so deserialiseScript fails: phase 1.
    WitnessSet.PlutusScript script =
        NdcWellFormedFixture.script(
            V3,
            NdcWellFormedFixture.wrapped(
                NdcWellFormedFixture.flatVariableProgramPadded(BigInteger.ONE, 11)));
    assertFalse(wellFormed(script), "witness");
    ScriptWellFormedness.Verdict v = judge(txWithOutputReference(script), witnesses());
    assertTrue(v.malformed(), "output scriptRef");
    assertEquals(1, v.malformedReferenceScripts().size());
    assertTrue(v.malformedWitnesses().isEmpty());
  }

  @Test
  void anIndexWiderThanWord64IsMalformed() {
    WitnessSet.PlutusScript script =
        NdcWellFormedFixture.script(
            V3,
            NdcWellFormedFixture.wrapped(
                NdcWellFormedFixture.flatVariableProgram(BigInteger.ONE.shiftLeft(64))));
    assertFalse(wellFormed(script));
  }

  // ---- PlutusV4 witness scripts (witness-set key 8; WitnessSet does not carry them) -------------

  private static WitnessSet.PlutusScript v4(byte[] cbor) {
    return NdcWellFormedFixture.script(WitnessSet.PlutusScript.Language.V4, cbor);
  }

  private static ScriptWellFormedness.Verdict judgeWithV4(
      Transaction tx, WitnessSet ws, WitnessSet.PlutusScript... v4Witnesses) {
    return ScriptWellFormedness.judge(tx, ws, List.of(v4Witnesses), PV10, GENERATION);
  }

  @Test
  void aMalformedV4WitnessScriptIsReportedAsAMalformedWitness() {
    WitnessSet.PlutusScript bad = v4(NdcWellFormedFixture.truncated(V3, 0).cbor());
    ScriptWellFormedness.Verdict v = judgeWithV4(txWithOutputReference(null), witnesses(), bad);
    assertEquals(1, v.malformedWitnesses().size());
    assertArrayEquals(bad.scriptHash(), v.malformedWitnesses().get(0));
    assertTrue(v.malformedReferenceScripts().isEmpty());
    assertEquals(1, v.judged());
  }

  @Test
  void aWellFormedV4WitnessScriptPasses() {
    WitnessSet.PlutusScript good = v4(NdcWellFormedFixture.good(V3).cbor());
    ScriptWellFormedness.Verdict v = judgeWithV4(txWithOutputReference(null), witnesses(), good);
    assertFalse(v.malformed());
    assertEquals(1, v.judged());
  }

  @Test
  void aV4WitnessScriptAlsoUsedAsAnOutputReferenceIsJudgedOnce() {
    WitnessSet.PlutusScript bad = v4(NdcWellFormedFixture.truncated(V3, 0).cbor());
    ScriptWellFormedness.Verdict v = judgeWithV4(txWithOutputReference(bad), witnesses(), bad);
    assertEquals(1, v.judged(), "one decode for a script in both sets");
    assertEquals(1, v.malformedWitnesses().size());
    assertEquals(1, v.malformedReferenceScripts().size());
  }

  @Test
  void withoutV4WitnessScriptsTheVerdictIsTheOldOne() {
    assertEquals(
        judge(txWithOutputReference(null), witnesses(NdcWellFormedFixture.good(V3))).judged(),
        judgeWithV4(txWithOutputReference(null), witnesses(NdcWellFormedFixture.good(V3)))
            .judged());
  }
}
