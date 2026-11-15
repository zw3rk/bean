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
package com.zw3rk.bean.plutus.uplc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.plutus.uplc.CostModelFromFlat.CostModelTemplate;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/**
 * Plutus V4 step E2 (J4): {@code case} on a {@code Data} constant under plutus 1.71.0.0 at protocol
 * version 12 for a program that declares Plutus Core 1.2.0.
 *
 * <p><b>The rule.</b> plutus 1.71.0.0 ({@code 261766ad}) selects the builtin caser once per
 * evaluation, {@code plutus-ledger-api/src/PlutusLedgerApi/Common/Eval.hs:144-148}:
 *
 * <pre>
 * defaultCaserBuiltinFor pv plcVersion
 *   | pv &lt; vanRossemPV = unavailableCaserBuiltin $ getMajorProtocolVersion pv
 *   | pv &lt; dijkstraPV || plcVersion &lt; plcVersion120 = CaserBuiltin caseBuiltinNoData
 *   | otherwise = CaserBuiltin caseBuiltin
 * </pre>
 *
 * and {@code caseBuiltin}'s Data arm is {@code caseBuiltinData}, {@code
 * plutus-core/plutus-core/src/PlutusCore/Default/Universe.hs:1035-1054} (dispatched at {@code
 * :1005}): only {@code Data.Constr tag fields} with {@code 0 <= tag < #branches}, whose branch
 * {@code tag} is applied to <em>one</em> argument, the fields as a {@code (list data)} constant;
 * any other Data shape is a {@code HeadError} ("Casing on data only supports Data.Constr values"),
 * an evaluation failure ({@code UntypedPlutusCore/Evaluation/Machine/Cek/Internal.hs:946-949}).
 * {@code caseBuiltinNoData} ({@code Universe.hs:1027-1033}) fails every Data scrutinee, and plutus
 * 1.68.0.0 ({@code 0768946c}, the live Leios testnet's) has no Data arm at all ({@code
 * Universe.hs:914-947}).
 *
 * <p>The ledger hands plutus its own protocol version, unchanged, in both trees bean follows:
 * cardano-ledger {@code a8202cd7f3} {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Language.hs:566-577} (PlutusV3) and the
 * relays' cardano-ledger-conway-1.22.1.0 tree {@code :521-532}; neither links a plutus with a Data
 * arm, and under 1.71 nothing changes below protocol version 12.
 *
 * <p><b>The vectors</b> are upstream's conformance cases {@code
 * plutus-conformance/test-cases/uplc/evaluation/term/constant-case/data/data-0{1..5}} at {@code
 * 261766ad}: each program as its {@code .uplc} text and as its {@code .flat} bytes (two routes),
 * with the expected result of {@code .uplc.expected} and {@code .flat.expected} and the budget of
 * {@code .budget.expected}.
 */
final class CaseOnDataTest {

  private static final HexFormat HEX = HexFormat.of();

  /** One upstream conformance case; {@code expected*} are {@code null} for "evaluation failure". */
  private record Vector(
      String name,
      String uplc,
      String flatHex,
      String expectedUplc,
      String expectedFlatHex,
      long cpu,
      long mem) {

    boolean fails() {
      return expectedUplc == null;
    }
  }

  private static final List<Vector> VECTORS =
      List.of(
          // data-01: case on Data.Constr with no fields
          new Vector(
              "data-01",
              "(program 1.2.0 (case (con data (Constr 0 [])) (lam fields (con integer 42))))",
              "01020094c103d87980009240a801",
              "(program 1.2.0 (con integer 42))",
              "010200481501",
              64100,
              500),
          // data-02: select the second Data.Constr branch and pass its fields to the handler
          new Vector(
              "data-02",
              "(program 1.2.0 (case (con data (Constr 1 [I 42, B #abcd, List [I 7]]))"
                  + " (lam fields (con integer 0)) (lam fields fields)))",
              "01020094c10cd87a9f182a42abcd9f07ffff00924001200101",
              "(program 1.2.0 (con (list data) [I 42, B #abcd, List [I 7]]))",
              "0102004bd70902182a00810342abcd0081039f07ff0001",
              64100,
              500),
          // data-03: Data.Constr tag is out of bounds
          new Vector(
              "data-03",
              "(program 1.2.0 (case (con data (Constr 2 [])) (lam fields fields)"
                  + " (lam fields fields)))",
              "01020094c103d87b80009000c80041",
              null,
              null,
              0,
              0),
          // data-04: the selected handler must accept the Data.Constr fields
          new Vector(
              "data-04",
              "(program 1.2.0 (case (con data (Constr 0 [])) (con integer 42)))",
              "01020094c103d8798000a40a81",
              null,
              null,
              0,
              0),
          // data-05: case on Data only supports Data.Constr values
          new Vector(
              "data-05",
              "(program 1.2.0 (case (con data (I 42)) (lam fields fields)))",
              "01020094c102182a00900081",
              null,
              null,
              0,
              0));

  /** The machine of a PlutusV3 (and so PlutusV4) phase-2 evaluation under 1.71 at PV 12. */
  private static final CekMachine.MachineParameters W41_PV12_V120 =
      new CekMachine.MachineParameters(PlutusRules.DIJKSTRA_1_71, 12, UplcAst.Version.V1_2_0);

  /**
   * (+) Under plutus 1.71 at protocol version 12, a Plutus Core 1.2.0 program cases on a {@code
   * Data.Constr}: data-01 and data-02 give upstream's value and budget by both routes; data-03 (tag
   * out of range), data-04 (the branch is not a function) and data-05 (an {@code I}) fail.
   */
  @Test
  void upstreamCaseOnDataVectorsUnderPlutus171AtProtocolVersion12() {
    for (Vector v : VECTORS) {
      for (UplcAst.Program program : List.of(fromText(v.uplc()), fromFlat(v.flatHex(), 12))) {
        assertEquals(UplcAst.Version.V1_2_0, program.version(), v.name());
        CekMachine.MachineParameters parameters =
            new CekMachine.MachineParameters(PlutusRules.DIJKSTRA_1_71, 12, program.version());
        if (v.fails()) {
          assertThrows(
              CekMachine.CekException.class,
              () -> CekMachine.evaluateWithinBudget(program.term(), v3Cost(), parameters),
              v.name() + " must fail");
          continue;
        }
        CekMachine.EvalResult result =
            CekMachine.evaluateWithinBudget(program.term(), v3Cost(), parameters);
        UplcAst.Const actual =
            assertInstanceOf(CekMachine.CekValue.Con.class, result.value()).value();
        assertSameConst(constantOf(fromText(v.expectedUplc())), actual, v.name() + " (.uplc)");
        assertSameConst(
            constantOf(UplcFlatDecoder.decode(HEX.parseHex(v.expectedFlatHex()))),
            actual,
            v.name() + " (.flat)");
        assertEquals(new ExBudget(v.cpu(), v.mem()), result.budget(), v.name() + " budget");
      }
    }
  }

  /**
   * (+) The fields reach the branch as a {@code (list data)} whose element type is {@code data}: a
   * {@code mkCons} of a Data onto it succeeds, and the head is the first field.
   */
  @Test
  void theFieldsArriveAsAListOfData() {
    UplcAst.Program program =
        fromText(
            "(program 1.2.0 (case (con data (Constr 0 [I 5, B #00]))"
                + " (lam fields [(force (builtin headList))"
                + " [(force (builtin mkCons)) (con data (I 9)) fields]])))");
    CekMachine.EvalResult result =
        CekMachine.evaluateWithinBudget(program.term(), v3Cost(), W41_PV12_V120);
    UplcAst.Const head = assertInstanceOf(CekMachine.CekValue.Con.class, result.value()).value();
    assertSameConst(constantOf(fromText("(program 1.2.0 (con data (I 9)))")), head, "mkCons head");
  }

  /**
   * (−) Upstream's other caser rows are unchanged: the same programs fail when the program declares
   * Plutus Core 1.1.0 at protocol version 12 ({@code caseBuiltinNoData}), at protocol version 11
   * under either release ({@code caseBuiltinNoData}), and through the parameter-less entry (the
   * bare conformance / diagnostics path, whose rules are the PV 11 caser's).
   */
  @Test
  void caseOnDataFailsBelowPlutusCore120OrBelowProtocolVersion12() {
    List<CekMachine.MachineParameters> withoutDataArm =
        List.of(
            new CekMachine.MachineParameters(PlutusRules.DIJKSTRA_1_71, 12, UplcAst.Version.V1_1_0),
            new CekMachine.MachineParameters(PlutusRules.DIJKSTRA_1_71, 11, UplcAst.Version.V1_2_0),
            new CekMachine.MachineParameters(PlutusRules.LEGACY_1_68, 11, UplcAst.Version.V1_2_0),
            new CekMachine.MachineParameters(PlutusRules.LEGACY_1_68, 11, UplcAst.Version.V1_1_0));
    for (Vector v : VECTORS) {
      UplcAst.Term term = fromText(v.uplc()).term();
      for (CekMachine.MachineParameters parameters : withoutDataArm) {
        assertThrows(
            CekMachine.CekException.class,
            () -> CekMachine.evaluateWithinBudget(term, v3Cost(), parameters),
            v.name() + " under " + parameters);
      }
      assertThrows(
          CekMachine.CekException.class,
          () -> CekMachine.evaluateWithinBudget(term, v3Cost()),
          v.name() + " without machine parameters");
      assertThrows(
          CekMachine.CekException.class,
          () -> CekMachine.evaluateWithBudget(term),
          v.name() + " in counting mode");
      // The same program declaring 1.1.0, as the phase-2 path would hand it to the machine.
      UplcAst.Program at110 = fromText(v.uplc().replace("program 1.2.0", "program 1.1.0"));
      assertEquals(UplcAst.Version.V1_1_0, at110.version());
      assertThrows(
          CekMachine.CekException.class,
          () ->
              CekMachine.evaluateWithinBudget(
                  at110.term(),
                  v3Cost(),
                  new CekMachine.MachineParameters(PlutusRules.DIJKSTRA_1_71, 12, at110.version())),
          v.name() + " at 1.1.0");
    }
  }

  /**
   * (+) The valid neighbour: {@code case} on every other builtin type keeps its value and budget
   * under 1.71 at protocol version 12 with Plutus Core 1.2.0, the same as through the
   * parameter-less entry, and the same refusals (a two-branch pair, an empty list with one branch).
   */
  @Test
  void caseOnOtherBuiltinTypesIsUnchangedUnderTheDataArm() {
    List<String> programs =
        List.of(
            "(program 1.2.0 (case (con bool True) (con integer 0) (con integer 1)))",
            "(program 1.2.0 (case (con bool False) (con integer 0)))",
            "(program 1.2.0 (case (con unit ()) (con integer 42)))",
            "(program 1.2.0 (case (con integer 1) (con integer 7) (con integer 8)))",
            "(program 1.2.0 (case (con integer 2) (con integer 7) (con integer 8)))",
            "(program 1.2.0 (case (con (list integer) [1, 2]) (lam h (lam t h))))",
            "(program 1.2.0 (case (con (list integer) []) (lam h (lam t h))))",
            "(program 1.2.0 (case (con (list integer) []) (lam h (lam t h)) (con integer 3)))",
            "(program 1.2.0 (case (con (pair integer bool) (4, True)) (lam a (lam b a))))",
            "(program 1.2.0 (case (con (pair integer bool) (4, True)) (lam a (lam b a))"
                + " (con integer 0)))",
            "(program 1.2.0 (case (con bytestring #00) (con integer 0)))",
            "(program 1.2.0 (case (constr 1 (con integer 5)) (con integer 0) (lam x x)))");
    for (String source : programs) {
      UplcAst.Term term = fromText(source).term();
      String without = outcome(() -> CekMachine.evaluateWithinBudget(term, v3Cost()));
      String with = outcome(() -> CekMachine.evaluateWithinBudget(term, v3Cost(), W41_PV12_V120));
      assertEquals(without, with, source);
    }
  }

  // ── helpers ────────────────────────────────────────────────────────────

  private static UplcAst.Program fromText(String source) {
    return UplcParser.toDeBruijn(UplcParser.parse(source));
  }

  /** The phase-2 decode: PlutusV3 under 1.71 at {@code pv}, which admits 1.2.0 from PV 12. */
  private static UplcAst.Program fromFlat(String hex, int pv) {
    return UplcFlatDecoder.decode(
        HEX.parseHex(hex), PlutusLanguage.PLUTUS_V3, pv, PlutusRules.DIJKSTRA_1_71);
  }

  private static UplcAst.Const constantOf(UplcAst.Program program) {
    return assertInstanceOf(UplcAst.Term.Constant.class, program.term()).value();
  }

  /**
   * Structural equality of two result constants; a {@code data} value compares as Data (derived
   * {@code Eq Data}), not by its CBOR bytes.
   */
  private static void assertSameConst(UplcAst.Const expected, UplcAst.Const actual, String what) {
    switch (expected) {
      case UplcAst.Const.DataValue ev -> {
        byte[] e = ev.cbor();
        UplcAst.Const.DataValue a = assertInstanceOf(UplcAst.Const.DataValue.class, actual, what);
        assertTrue(
            BuiltinData.dataStructEquals(e, a.cbor()),
            () -> what + ": data " + HEX.formatHex(e) + " vs " + HEX.formatHex(a.cbor()));
      }
      case UplcAst.Const.ProtoList(var type, var elements) -> {
        UplcAst.Const.ProtoList a = assertInstanceOf(UplcAst.Const.ProtoList.class, actual, what);
        assertEquals(type, a.elementType(), what + ": element type");
        assertEquals(elements.size(), a.elements().size(), what + ": length");
        for (int i = 0; i < elements.size(); i++) {
          assertSameConst(elements.get(i), a.elements().get(i), what + "[" + i + "]");
        }
      }
      default -> assertEquals(expected, actual, what);
    }
  }

  /** The value and budget of an evaluation, or the class and message of its failure. */
  private static String outcome(Supplier<CekMachine.EvalResult> evaluation) {
    try {
      CekMachine.EvalResult r = evaluation.get();
      return "ok " + r.value() + " " + r.budget();
    } catch (RuntimeException e) {
      return "fail " + e.getClass().getName() + " " + e.getMessage();
    }
  }

  /** A fresh PlutusV3 variant-E model (the template 1.71 gives PlutusV3 at PV 12 before E3). */
  private static CostModel v3Cost() {
    PlutusLanguage language = PlutusLanguage.PLUTUS_V3;
    CostModelTemplate variant = CostModelTemplate.VARIANT_E;
    return new CostModel(
        CostModel.fromFlatList(language, CostModelFromFlat.flatten(language, variant), variant),
        new ExBudget(10_000_000_000L, 10_000_000L),
        variant);
  }
}
