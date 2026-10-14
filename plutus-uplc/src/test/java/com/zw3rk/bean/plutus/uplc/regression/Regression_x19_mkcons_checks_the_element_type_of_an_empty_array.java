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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.plutus.uplc.Builtins;
import com.zw3rk.bean.plutus.uplc.CekMachine;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import com.zw3rk.bean.plutus.uplc.ExBudget;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatDecoder;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Regression X19 (arrays): {@code mkCons} checks an array head against the element type of its list
 * also when the array is <em>empty</em>.
 *
 * <p>The rule, in IntersectMBO/plutus at 1.67.0.0 (cardano-ledger a8202cd7f3 builds against {@code
 * plutus-ledger-api >=1.67}, {@code libs/cardano-ledger-core/cardano-ledger-core.cabal:143}, and
 * fails a script on any evaluation error, {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Evaluate.hs:378-380}):
 *
 * <ul>
 *   <li>{@code MkCons}, {@code
 *       plutus-core/plutus-core/src/PlutusCore/Default/Builtins.hs:1672-1690}: {@code case uniA
 *       `geq` uniA'}, and on {@code Nothing} "The type of the value does not match the type of
 *       elements in the list";
 *   <li>the type of an array is {@code DefaultUniProtoArray `DefaultUniApply` a}, compared by its
 *       element type {@code a} ({@code geqL}, {@code
 *       plutus-core/plutus-core/src/PlutusCore/Default/Universe.hs:179-182}; {@code geq}, {@code
 *       :207-273}), not by its elements: {@code array integer} is not {@code array data}, whatever
 *       the array holds, the empty array too;
 *   <li>a constant read from a script keeps the type it was written with, {@code
 *       plutus-core/plutus-core/src/PlutusCore/FlatInstances.hs:153-161}; {@code ListToArray} gives
 *       the array the element type of its list, {@code fromValueOf (DefaultUniArray uniA)}, {@code
 *       Builtins.hs:2381-2389}; {@code IndexArray} and {@code HeadList} hand out an element with
 *       the element type of their argument ({@code :2390-2404}, {@code :1691-1702}).
 * </ul>
 *
 * The same code is at plutus 1.63.0.0, which cardano-node 11.0.1 (the operator's relays,
 * cardano-ledger-conway 1.22.1.0, {@code plutus-ledger-api >=1.56}) builds against: {@code
 * Builtins.hs:1669-1687}, {@code :2378-2386}, {@code :2387-2401}, {@code :1688-1699}, {@code
 * Universe.hs:179-182} and {@code :207-273}, {@code FlatInstances.hs:153-161}; the ledger verdict
 * is {@code Evaluate.hs:390-392} there.
 *
 * <p>The defect. bean's array constant did not record its element type: {@code mkCons} read it off
 * the first element, so an empty array was taken as an array of any type, and {@code listToArray}
 * dropped the type of its list. The reference fails such a script and bean evaluated it: a phase-2
 * verdict that differs from the network's. An array constant needs no protocol version of its own
 * ({@code checkConstant} only bounds the size of a type from protocol version 11, {@code
 * plutus-ledger-api/src/PlutusLedgerApi/Common/SerialisedScript.hs:207-214}, {@code
 * Versions.hs:379-384}) and {@code mkCons} is in the first batch of builtins, so this is reachable
 * in every Plutus language at protocol version 10.
 *
 * <p>Every (−) program is one the reference evaluator fails; every (+) program is its valid
 * neighbour, which must keep evaluating. Each runs from the textual syntax and from flat bytes
 * decoded the way the ledger decodes a PlutusV3 script at the stated protocol version; the first
 * tests assemble the flat bytes by hand.
 */
final class Regression_x19_mkcons_checks_the_element_type_of_an_empty_array {

  private static final ExBudget BUDGET = new ExBudget(10_000_000_000L, 14_000_000L);

  // ── Flat bytes assembled by hand ────────────────────────────────────────

  /** A flat bit stream written most significant bit first. */
  private static final class Bits {
    private final StringBuilder bits = new StringBuilder();

    /** Append the given bits; blanks only group them for the reader. */
    Bits add(String zerosAndOnes) {
      bits.append(zerosAndOnes.replace(" ", ""));
      return this;
    }

    /** The program's bytes: the bits so far and the closing filler (zeros, then a one). */
    byte[] program() {
      while ((bits.length() + 1) % 8 != 0) {
        bits.append('0');
      }
      bits.append('1');
      byte[] out = new byte[bits.length() / 8];
      for (int i = 0; i < out.length; i++) {
        out[i] = (byte) Integer.parseInt(bits.substring(i * 8, i * 8 + 8), 2);
      }
      return out;
    }
  }

  // Term tags (4 bits) and the builtin tag of mkCons (7 bits, DefaultFun tag 32).
  private static final String VERSION_1_0_0 = "00000001 00000000 00000000";
  private static final String APPLY = "0011";
  private static final String FORCE = "0101";
  private static final String BUILTIN_MK_CONS = "0111 0100000";
  private static final String CONST = "0100";
  // Constant types: 4-bit tags, each after a 1 bit, closed by a 0 bit. Tag 7 applies a type
  // constructor; 5 is list, 12 array, 0 integer, 8 data.
  private static final String TYPE_ARRAY_OF_INTEGER = "1 0111 1 1100 1 0000 0";
  private static final String TYPE_ARRAY_OF_DATA = "1 0111 1 1100 1 1000 0";
  private static final String TYPE_LIST_OF_ARRAYS_OF_DATA = "1 0111 1 0101 1 0111 1 1100 1 1000 0";
  // An empty list or array value: no element, the closing 0 bit.
  private static final String EMPTY = "0";

  /** {@code (program 1.0.0 [ [ (force (builtin mkCons)) (con <headType> []) ] <list> ])}. */
  private static byte[] emptyArrayOntoEmptyListOfArraysOfData(String headType) {
    return new Bits()
        .add(VERSION_1_0_0)
        .add(APPLY)
        .add(APPLY)
        .add(FORCE)
        .add(BUILTIN_MK_CONS)
        .add(CONST)
        .add(headType)
        .add(EMPTY)
        .add(CONST)
        .add(TYPE_LIST_OF_ARRAYS_OF_DATA)
        .add(EMPTY)
        .program();
  }

  /** Decode as the ledger does for {@code language} at protocol version 10, then evaluate. */
  private static CekMachine.EvalResult evalAtProtocolVersion10(
      byte[] flat, PlutusLanguage language) {
    return CekMachine.evaluateWithinBudget(
        UplcFlatDecoder.decode(flat, language, 10).term(), BUDGET);
  }

  private static void assertFailsInMkCons(Runnable evaluation) {
    var e = assertThrows(CekMachine.CekException.class, evaluation::run);
    assertTrue(
        e.getMessage().contains("element type mismatch"),
        "evaluation must fail in mkCons on the element type, got: " + e.getMessage());
  }

  private static List<UplcAst.Const> listResult(CekMachine.EvalResult result) {
    var con = assertInstanceOf(CekMachine.CekValue.Con.class, result.value());
    return assertInstanceOf(UplcAst.Const.ProtoList.class, con.value()).elements();
  }

  @ParameterizedTest(name = "{0} at protocol version 10")
  @EnumSource(PlutusLanguage.class)
  @DisplayName("(−) flat: the empty array of integers does not cons onto a list of arrays of data")
  void flatEmptyArrayOfIntegersOntoListOfArraysOfDataFails(PlutusLanguage language) {
    assertFailsInMkCons(
        () ->
            evalAtProtocolVersion10(
                emptyArrayOntoEmptyListOfArraysOfData(TYPE_ARRAY_OF_INTEGER), language));
  }

  @ParameterizedTest(name = "{0} at protocol version 10")
  @EnumSource(PlutusLanguage.class)
  @DisplayName("(+) flat: the empty array of data conses onto a list of arrays of data")
  void flatEmptyArrayOfDataOntoListOfArraysOfDataSucceeds(PlutusLanguage language) {
    var elements =
        listResult(
            evalAtProtocolVersion10(
                emptyArrayOntoEmptyListOfArraysOfData(TYPE_ARRAY_OF_DATA), language));
    assertEquals(1, elements.size());
    var head = assertInstanceOf(UplcAst.Const.ProtoArray.class, elements.get(0));
    assertTrue(head.elements().isEmpty());
  }

  @Test
  @DisplayName("(+) the encoder writes the element type of an empty array, not integer")
  void encoderWritesTheElementTypeOfAnEmptyArray() {
    // The textual (con (array data) []) must reach the flat bytes as an array of data. Written as
    // an array of integers, it would come back from flat as another type.
    assertArrayEquals(
        emptyArrayOntoEmptyListOfArraysOfData(TYPE_ARRAY_OF_DATA),
        UplcFlatEncoder.encode(
            deBruijn(program(cons("(con (array data) [])", "(con (list (array data)) [])")))));
    assertArrayEquals(
        emptyArrayOntoEmptyListOfArraysOfData(TYPE_ARRAY_OF_INTEGER),
        UplcFlatEncoder.encode(
            deBruijn(program(cons("(con (array integer) [])", "(con (list (array data)) [])")))));
  }

  // ── Programs, from the textual syntax and from flat ─────────────────────

  /**
   * A program, the protocol version from which its builtins are available, and the length of the
   * list it evaluates to (for a program the reference accepts).
   */
  private record Program(String name, int protocolMajor, String source, int resultSize) {
    Program(String name, int protocolMajor, String source) {
      this(name, protocolMajor, source, 1);
    }

    @Override
    public String toString() {
      return name;
    }
  }

  private static final String LIST_OF_ARRAYS_OF_DATA = "(con (list (array data)) [])";
  private static final String LIST_OF_ARRAYS_OF_INTEGERS = "(con (list (array integer)) [])";

  private static String cons(String head, String list) {
    return "[ [ (force (builtin mkCons)) " + head + " ] " + list + " ]";
  }

  private static String listToArray(String list) {
    return "[ (force (builtin listToArray)) " + list + " ]";
  }

  private static String indexArray(String array, int index) {
    return "[ [ (force (builtin indexArray)) " + array + " ] (con integer " + index + ") ]";
  }

  private static String headList(String list) {
    return "[ (force (builtin headList)) " + list + " ]";
  }

  private static String program(String term) {
    return "(program 1.0.0 " + term + ")";
  }

  static Stream<Program> programsTheReferenceFails() {
    return Stream.of(
        // Arrays the script carries as constants.
        new Program(
            "the empty array of integers onto a list of arrays of data",
            10,
            program(cons("(con (array integer) [])", LIST_OF_ARRAYS_OF_DATA))),
        new Program(
            "the empty array of data onto a list of arrays of integers",
            10,
            program(cons("(con (array data) [])", LIST_OF_ARRAYS_OF_INTEGERS))),
        new Program(
            "the empty array of data onto a non-empty list of arrays of integers",
            10,
            program(cons("(con (array data) [])", "(con (list (array integer)) [[1]])"))),
        new Program(
            "the empty array of lists of integers onto a list of arrays of lists of data",
            10,
            program(
                cons("(con (array (list integer)) [])", "(con (list (array (list data))) [])"))),
        new Program(
            "a pair holding the empty array of integers onto a list of pairs holding arrays of"
                + " data",
            10,
            program(
                cons(
                    "(con (pair integer (array integer)) (1, []))",
                    "(con (list (pair integer (array data))) [])"))),
        // Arrays taken out of a list or an array.
        new Program(
            "the empty array of integers out of a list onto a list of arrays of data",
            10,
            program(cons(headList("(con (list (array integer)) [[]])"), LIST_OF_ARRAYS_OF_DATA))),
        new Program(
            "the empty array of integers out of an array onto a list of arrays of data",
            11,
            program(
                cons(indexArray("(con (array (array integer)) [[]])", 0), LIST_OF_ARRAYS_OF_DATA))),
        // Arrays listToArray makes.
        new Program(
            "listToArray of the empty list of data onto a list of arrays of integers",
            11,
            program(cons(listToArray("(con (list data) [])"), LIST_OF_ARRAYS_OF_INTEGERS))),
        new Program(
            "listToArray of mkNilData onto a list of arrays of integers",
            11,
            program(
                cons(
                    listToArray("[ (builtin mkNilData) (con unit ()) ]"),
                    LIST_OF_ARRAYS_OF_INTEGERS))),
        new Program(
            "listToArray of the empty list of integers onto a list of arrays of data",
            11,
            program(cons(listToArray("(con (list integer) [])"), LIST_OF_ARRAYS_OF_DATA))));
  }

  static Stream<Program> programsTheReferenceAccepts() {
    return Stream.of(
        new Program(
            "the empty array of data onto a list of arrays of data",
            10,
            program(cons("(con (array data) [])", LIST_OF_ARRAYS_OF_DATA))),
        new Program(
            "the empty array of integers onto a list of arrays of integers",
            10,
            program(cons("(con (array integer) [])", LIST_OF_ARRAYS_OF_INTEGERS))),
        new Program(
            "the empty array of integers onto a non-empty list of arrays of integers",
            10,
            program(cons("(con (array integer) [])", "(con (list (array integer)) [[1]])")),
            2),
        new Program(
            "an array of integers onto a list of arrays of integers",
            10,
            program(cons("(con (array integer) [1])", LIST_OF_ARRAYS_OF_INTEGERS))),
        new Program(
            "the empty array of lists of data onto a list of arrays of lists of data",
            10,
            program(cons("(con (array (list data)) [])", "(con (list (array (list data))) [])"))),
        new Program(
            "a pair holding the empty array of data onto a list of pairs holding arrays of data",
            10,
            program(
                cons(
                    "(con (pair integer (array data)) (1, []))",
                    "(con (list (pair integer (array data))) [])"))),
        new Program(
            "the empty array of data out of a list onto a list of arrays of data",
            10,
            program(cons(headList("(con (list (array data)) [[]])"), LIST_OF_ARRAYS_OF_DATA))),
        new Program(
            "the empty array of data out of an array onto a list of arrays of data",
            11,
            program(
                cons(indexArray("(con (array (array data)) [[]])", 0), LIST_OF_ARRAYS_OF_DATA))),
        new Program(
            "listToArray of the empty list of data onto a list of arrays of data",
            11,
            program(cons(listToArray("(con (list data) [])"), LIST_OF_ARRAYS_OF_DATA))),
        new Program(
            "listToArray of mkNilData onto a list of arrays of data",
            11,
            program(
                cons(
                    listToArray("[ (builtin mkNilData) (con unit ()) ]"), LIST_OF_ARRAYS_OF_DATA))),
        new Program(
            "listToArray of the empty list of integers onto a list of arrays of integers",
            11,
            program(cons(listToArray("(con (list integer) [])"), LIST_OF_ARRAYS_OF_INTEGERS))));
  }

  private static UplcAst.Program deBruijn(String source) {
    return UplcParser.toDeBruijn(UplcParser.parse(source));
  }

  private static CekMachine.EvalResult evalTextual(Program p) {
    return CekMachine.evaluateWithinBudget(deBruijn(p.source()).term(), BUDGET);
  }

  /**
   * Evaluate the program from flat bytes, decoded as the ledger decodes a PlutusV3 script at the
   * program's protocol version.
   */
  private static CekMachine.EvalResult evalFlat(Program p) {
    byte[] flat = UplcFlatEncoder.encode(deBruijn(p.source()));
    return CekMachine.evaluateWithinBudget(
        UplcFlatDecoder.decode(flat, PlutusLanguage.PLUTUS_V3, p.protocolMajor()).term(), BUDGET);
  }

  @ParameterizedTest(name = "(−) textual: {0}")
  @MethodSource("programsTheReferenceFails")
  void textualProgramTheReferenceFailsIsRefused(Program p) {
    assertFailsInMkCons(() -> evalTextual(p));
  }

  @ParameterizedTest(name = "(−) flat, PlutusV3: {0}")
  @MethodSource("programsTheReferenceFails")
  void flatProgramTheReferenceFailsIsRefused(Program p) {
    assertFailsInMkCons(() -> evalFlat(p));
  }

  @ParameterizedTest(name = "(+) textual: {0}")
  @MethodSource("programsTheReferenceAccepts")
  void textualProgramTheReferenceAcceptsEvaluates(Program p) {
    assertEquals(p.resultSize(), listResult(evalTextual(p)).size());
  }

  @ParameterizedTest(name = "(+) flat, PlutusV3: {0}")
  @MethodSource("programsTheReferenceAccepts")
  void flatProgramTheReferenceAcceptsEvaluates(Program p) {
    assertEquals(p.resultSize(), listResult(evalFlat(p)).size());
  }

  // ── The builtins on their own ───────────────────────────────────────────

  private static UplcAst.Const call(UplcAst.BuiltinFunction f, UplcAst.Const... args) {
    return Builtins.evaluateBuiltin(f, List.of(args));
  }

  /** The empty list of {@code array <element>}, as a script's constant carries it. */
  private static UplcAst.Const emptyListOfArraysOf(UplcAst.Type element) {
    return new UplcAst.Const.ProtoList(new UplcAst.Type.ArrayOf(element), List.of());
  }

  /** {@code listToArray (unListData (List []))}: CBOR 80 is the Data {@code List []}. */
  private static UplcAst.Const emptyArrayOfData() {
    var emptyListOfData =
        call(
            UplcAst.BuiltinFunction.UN_LIST_DATA,
            new UplcAst.Const.DataValue(HexFormat.of().parseHex("80")));
    return call(UplcAst.BuiltinFunction.LIST_TO_ARRAY, emptyListOfData);
  }

  @Test
  @DisplayName("(−) mkCons refuses listToArray of an empty list of data for arrays of integers")
  void mkConsRefusesAnEmptyArrayOfDataForAListOfArraysOfIntegers() {
    var e =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                call(
                    UplcAst.BuiltinFunction.MK_CONS,
                    emptyArrayOfData(),
                    emptyListOfArraysOf(UplcAst.Type.INTEGER)));
    assertTrue(
        e.getMessage().contains("element type mismatch"),
        "mkCons must fail on the element type, got: " + e.getMessage());
  }

  @Test
  @DisplayName("(+) mkCons takes listToArray of an empty list of data for arrays of data")
  void mkConsTakesAnEmptyArrayOfDataForAListOfArraysOfData() {
    var result =
        call(
            UplcAst.BuiltinFunction.MK_CONS,
            emptyArrayOfData(),
            emptyListOfArraysOf(UplcAst.Type.DATA));
    assertEquals(1, assertInstanceOf(UplcAst.Const.ProtoList.class, result).elements().size());
  }
}
