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
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.cbor.TxPartGrammar;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * PLT41-1: a {@code PlutusV3} reference script on a historical Babbage block (protocol major 7 or
 * 8) is refused, not well-formed. Upstream's {@code ledgerLanguageIntroducedIn} is Chang (9) for V3
 * ({@code PlutusLedgerApi/Common/SerialisedScript.hs:256-259}), so {@code deserialiseScript} raises
 * {@code LedgerLanguageNotAvailableError} there — a phase-1 failure, not the phase-2 version case
 * ({@code PlcVersionUnavailableException}) that {@link ScriptWellFormedness} lets through.
 *
 * <p>(-) cases fail before the fix (accepted as well-formed) and pass after; (+) cases hold on
 * both.
 */
final class Regression_plt41_1_v3_reference_script_before_chang {

  private static final int BABBAGE_MAJOR = 8;
  private static final int BABBAGE_DECODER_VERSION = 8;
  private static final LeiosPrototype GENERATION = LeiosPrototype.NONE;

  /** {@code [3, h'0102']}: a PlutusV3 {@code script_ref} payload. */
  private static final byte[] V3_REF = HexFormat.of().parseHex("8203420102");

  /** {@code [1, h'0102']}: a PlutusV1 {@code script_ref} payload. */
  private static final byte[] V1_REF = HexFormat.of().parseHex("8201420102");

  private static Transaction.Output outputWith(WitnessSet.PlutusScript reference) {
    return new Transaction.Output(
        NdcWellFormedFixture.filled(29, 0x61), Transaction.Value.ada(2_000_000), 0, reference);
  }

  private static Transaction txWithReference(WitnessSet.PlutusScript reference) {
    return new Transaction(
        NdcWellFormedFixture.filled(32, 1),
        List.of(new Transaction.Input(NdcWellFormedFixture.filled(32, 2), 0)),
        List.of(outputWith(reference)),
        0,
        0,
        0,
        Certificates.NONE,
        Transaction.Collateral.NONE);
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

  /** (-) A Babbage {@code script_ref} carrying PlutusV3 is refused at decode. */
  @Test
  void babbageScriptRefWithPlutusV3Refused() {
    CborException refused =
        assertThrows(
            CborException.class,
            () -> TxPartGrammar.checkScriptRefContent(V3_REF, BABBAGE_DECODER_VERSION));
    assertTrue(refused.getMessage().contains("PlutusV3"), refused.getMessage());
  }

  /** (+) The same payload decodes at Conway (9) and Dijkstra (12). */
  @Test
  void conwayScriptRefWithPlutusV3Accepted() {
    assertDoesNotThrow(
        () -> TxPartGrammar.checkScriptRefContent(V3_REF, TxEnvelope.CONWAY_DECODER_VERSION));
    assertDoesNotThrow(
        () -> TxPartGrammar.checkScriptRefContent(V3_REF, TxEnvelope.DIJKSTRA_DECODER_VERSION));
  }

  /** (+) PlutusV1 on Babbage still decodes (the gate is V3-only). */
  @Test
  void babbageScriptRefWithPlutusV1Accepted() {
    assertDoesNotThrow(() -> TxPartGrammar.checkScriptRefContent(V1_REF, BABBAGE_DECODER_VERSION));
  }

  /** (-) A V3 reference script judges malformed at protocol major 8. */
  @Test
  void v3ReferenceScriptMalformedBeforeChang() {
    WitnessSet.PlutusScript v3 = NdcWellFormedFixture.good(V3);
    ScriptWellFormedness.Verdict atBabbage =
        ScriptWellFormedness.judge(txWithReference(v3), witnesses(), BABBAGE_MAJOR, GENERATION);
    assertFalse(atBabbage.malformedReferenceScripts().isEmpty());
    ScriptWellFormedness.Verdict witnessAtBabbage =
        ScriptWellFormedness.judge(txWithReference(null), witnesses(v3), BABBAGE_MAJOR, GENERATION);
    assertFalse(witnessAtBabbage.malformedWitnesses().isEmpty());
    assertThrows(
        ValidationException.class,
        () ->
            ScriptWellFormedness.require(
                txWithReference(v3), witnesses(), BABBAGE_MAJOR, GENERATION));
  }

  /** (+) The same V3 script judges well-formed at protocol major 9. */
  @Test
  void v3ReferenceScriptWellFormedAtChang() {
    WitnessSet.PlutusScript v3 = NdcWellFormedFixture.good(V3);
    assertFalse(
        ScriptWellFormedness.judge(
                txWithReference(v3), witnesses(), TxEnvelope.CONWAY_DECODER_VERSION, GENERATION)
            .malformed());
    assertFalse(
        ScriptWellFormedness.judge(
                txWithReference(null), witnesses(v3), TxEnvelope.CONWAY_DECODER_VERSION, GENERATION)
            .malformed());
  }

  /** (+) V1/V2 scripts still judge well-formed at protocol major 8. */
  @Test
  void v1AndV2ScriptsWellFormedBeforeChang() {
    assertFalse(
        ScriptWellFormedness.judge(
                txWithReference(NdcWellFormedFixture.good(V1)),
                witnesses(NdcWellFormedFixture.good(V2)),
                BABBAGE_MAJOR,
                GENERATION)
            .malformed());
  }
}
