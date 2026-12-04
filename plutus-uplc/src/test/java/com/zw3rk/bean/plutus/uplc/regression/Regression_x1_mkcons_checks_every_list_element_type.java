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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Regression X1: {@code mkCons} checks its head against the element type of <em>every</em> list,
 * wherever the list was made.
 *
 * <p>The rule. Every built-in constant carries its type, and {@code mkCons} compares the type of
 * its head with the element type of its list. In IntersectMBO/plutus at 1.67.0.0 (cardano-ledger
 * a8202cd7f3 builds against {@code plutus-ledger-api >=1.67}, {@code
 * libs/cardano-ledger-core/cardano-ledger-core.cabal:143}, and calls the evaluator at {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Language.hs:529, :549, :569}):
 *
 * <ul>
 *   <li>{@code MkCons}, {@code
 *       plutus-core/plutus-core/src/PlutusCore/Default/Builtins.hs:1672-1690}: {@code
 *       DefaultUniList uniA' -> case uniA `geq` uniA' of}, and on {@code Nothing} it throws "The
 *       type of the value does not match the type of elements in the list";
 *   <li>{@code geq} is structural, {@code
 *       plutus-core/plutus-core/src/PlutusCore/Default/Universe.hs:207-273}: two applied types are
 *       equal only when their constructors and all their arguments are ({@code goStep
 *       (DefaultUniApply f1 x1) a2}, {@code :250-254}), so {@code list (pair integer integer)} is
 *       not {@code list (pair data data)};
 *   <li>a constant read from a script is {@code Some (ValueOf uni x)} with the type decoded first,
 *       {@code plutus-core/plutus-core/src/PlutusCore/FlatInstances.hs:153-161};
 *   <li>{@code UnConstrData :: Data -> (Integer, [Data])}, {@code UnMapData :: Data -> [(Data,
 *       Data)]}, {@code UnListData :: Data -> [Data]}, {@code Builtins.hs:1783-1815};
 *   <li>{@code TailList} rewraps with the type of its argument, {@code fromValueOf uniListA xs'},
 *       {@code Builtins.hs:1703-1715}, and so does {@code DropList}, {@code :2323-2372}; {@code
 *       HeadList} and {@code SndPair} hand out a component with the component's type ({@code
 *       :1691-1702}, {@code :1645-1656});
 *   <li>{@code case} on a list gives its branch the tail with the type of the list, {@code
 *       someValueOf uni ys}, {@code Universe.hs:929-937}.
 * </ul>
 *
 * The same code is at 1.63.0.0, which cardano-node 11.0.1 (the relays) builds against ({@code
 * plutus-ledger-api ^>=1.63}): {@code Builtins.hs:1669-1687} ({@code MkCons}), {@code :1780-1812},
 * {@code :1700-1712}, {@code :2320-2369}, {@code Universe.hs:207-273} and {@code :909-917}, {@code
 * FlatInstances.hs:153-161}; cardano-ledger-conway 1.22.1.0 calls the evaluator at {@code
 * Language.hs:484, :504, :524}. It is also the code at plutus 252301cbb7, the revision this
 * repository's conformance corpus and cost model are taken from. The ledger does not read the
 * script's value: an evaluation error fails the script and anything else passes it ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Evaluate.hs:378-380} at a8202cd7f3, {@code
 * :390-392} at 1.22.1.0).
 *
 * <p>The defect. bean knew the element type only of a list that started at {@code mkNilData} or
 * {@code mkNilPairData}, and only coarsely (a pair was a pair, whatever its components). A list
 * constant, the result of {@code unListData}, {@code unMapData} or {@code unConstrData}, and the
 * tail a {@code case} hands its branch had no type at all, so {@code mkCons} put a head of any type
 * onto them where the reference evaluator fails the script: a phase-2 verdict that differs from the
 * network's, at the protocol version mainnet runs.
 *
 * <p>Every (−) program is one the reference evaluator fails; every (+) program is its valid
 * neighbour, which the reference accepts and which must keep evaluating. Each runs from the textual
 * syntax and from flat bytes decoded the way the ledger decodes a PlutusV3 script at the stated
 * protocol version. The first tests assemble the flat bytes by hand, bit by bit, so that they
 * depend on no encoder.
 */
final class Regression_x1_mkcons_checks_every_list_element_type {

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

    /** The flat filler: zero bits and a final one bit, up to the next byte boundary. */
    Bits filler() {
      while ((bits.length() + 1) % 8 != 0) {
        bits.append('0');
      }
      bits.append('1');
      return this;
    }

    /**
     * A bytestring or Data value of fewer than 256 bytes: the filler, one chunk (its length, its
     * bytes) and the empty chunk that ends the value.
     */
    Bits bytes(String hex) {
      byte[] value = HexFormat.of().parseHex(hex);
      filler();
      add(byteBits(value.length));
      for (byte b : value) {
        add(byteBits(b & 0xFF));
      }
      return add(byteBits(0));
    }

    private static String byteBits(int b) {
      return String.format("%8s", Integer.toBinaryString(b)).replace(' ', '0');
    }

    /** The program's bytes: the bits so far and the closing filler. */
    byte[] program() {
      filler();
      byte[] out = new byte[bits.length() / 8];
      for (int i = 0; i < out.length; i++) {
        out[i] = (byte) Integer.parseInt(bits.substring(i * 8, i * 8 + 8), 2);
      }
      return out;
    }
  }

  // Term tags (4 bits) and the builtin tag of mkCons (7 bits, DefaultFun tag 32).
  private static final String APPLY = "0011";
  private static final String FORCE = "0101";
  private static final String BUILTIN_MK_CONS = "0111 0100000";
  private static final String CONST = "0100";
  // Constant types: a list of 4-bit tags, each after a 1 bit, closed by a 0 bit. Tag 7 applies a
  // type constructor, 5 is list, 0 integer, 1 bytestring, 8 data.
  private static final String TYPE_INTEGER = "1 0000 0";
  private static final String TYPE_BYTESTRING = "1 0001 0";
  private static final String TYPE_DATA = "1 1000 0";
  private static final String TYPE_LIST_OF_INTEGER = "1 0111 1 0101 1 0000 0";
  private static final String TYPE_LIST_OF_DATA = "1 0111 1 0101 1 1000 0";
  // A list value: a 1 bit before each element, a 0 bit after the last.
  private static final String NIL = "0";
  private static final String CONS = "1";

  /** {@code (program 1.0.0 [ [ (force (builtin mkCons)) <head> ] <list> ])} up to the head. */
  private static Bits mkConsProgram() {
    return new Bits()
        .add("00000001 00000000 00000000") // version 1.0.0
        .add(APPLY)
        .add(APPLY)
        .add(FORCE)
        .add(BUILTIN_MK_CONS);
  }

  /** {@code (con integer 3)}: the zigzag of 3 is 6, in one 7-bit group. */
  private static Bits integerThree(Bits b) {
    return b.add(CONST).add(TYPE_INTEGER).add("00000110");
  }

  /** {@code mkCons (con integer 3) (con (list data) [])}. */
  private static byte[] integerOntoEmptyDataList() {
    return integerThree(mkConsProgram()).add(CONST).add(TYPE_LIST_OF_DATA).add(NIL).program();
  }

  /** {@code mkCons (con integer 3) (con (list data) [I 1])}; the Data {@code I 1} is CBOR 01. */
  private static byte[] integerOntoDataList() {
    return integerThree(mkConsProgram())
        .add(CONST)
        .add(TYPE_LIST_OF_DATA)
        .add(CONS)
        .bytes("01")
        .add(NIL)
        .program();
  }

  /** {@code mkCons (con bytestring #00) (con (list integer) [])}. */
  private static byte[] byteStringOntoEmptyIntegerList() {
    return mkConsProgram()
        .add(CONST)
        .add(TYPE_BYTESTRING)
        .bytes("00")
        .add(CONST)
        .add(TYPE_LIST_OF_INTEGER)
        .add(NIL)
        .program();
  }

  /** {@code mkCons (con data (I 7)) (con (list data) [])}; the Data {@code I 7} is CBOR 07. */
  private static byte[] dataOntoEmptyDataList() {
    return mkConsProgram()
        .add(CONST)
        .add(TYPE_DATA)
        .bytes("07")
        .add(CONST)
        .add(TYPE_LIST_OF_DATA)
        .add(NIL)
        .program();
  }

  /** {@code mkCons (con integer 3) (con (list integer) [])}: conformance {@code mkCons-01}. */
  private static byte[] integerOntoEmptyIntegerList() {
    return integerThree(mkConsProgram()).add(CONST).add(TYPE_LIST_OF_INTEGER).add(NIL).program();
  }

  /** Decode as the ledger does for {@code language} at protocol version 10, then evaluate. */
  private static CekMachine.EvalResult evalAtProtocolVersion10(
      byte[] flat, PlutusLanguage language) {
    return CekMachine.evaluateWithinBudget(
        UplcFlatDecoder.decode(flat, language, 10).term(), BUDGET);
  }

  /** Decode through the ungated tooling path (no 32-tag type bound), then evaluate. */
  private static CekMachine.EvalResult evalUngated(byte[] flat) {
    return CekMachine.evaluateWithinBudget(UplcFlatDecoder.decode(flat).term(), BUDGET);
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
  @DisplayName("(−) flat: an integer does not cons onto the empty list constant of data")
  void flatIntegerOntoEmptyDataListFails(PlutusLanguage language) {
    assertFailsInMkCons(() -> evalAtProtocolVersion10(integerOntoEmptyDataList(), language));
  }

  @ParameterizedTest(name = "{0} at protocol version 10")
  @EnumSource(PlutusLanguage.class)
  @DisplayName("(−) flat: an integer does not cons onto a list constant of data")
  void flatIntegerOntoDataListFails(PlutusLanguage language) {
    assertFailsInMkCons(() -> evalAtProtocolVersion10(integerOntoDataList(), language));
  }

  @ParameterizedTest(name = "{0} at protocol version 10")
  @EnumSource(PlutusLanguage.class)
  @DisplayName("(−) flat: a bytestring does not cons onto the empty list constant of integers")
  void flatByteStringOntoEmptyIntegerListFails(PlutusLanguage language) {
    assertFailsInMkCons(() -> evalAtProtocolVersion10(byteStringOntoEmptyIntegerList(), language));
  }

  @ParameterizedTest(name = "{0} at protocol version 10")
  @EnumSource(PlutusLanguage.class)
  @DisplayName("(+) flat: a Data conses onto the empty list constant of data")
  void flatDataOntoEmptyDataListSucceeds(PlutusLanguage language) {
    var elements = listResult(evalAtProtocolVersion10(dataOntoEmptyDataList(), language));
    assertEquals(1, elements.size());
    var head = assertInstanceOf(UplcAst.Const.DataValue.class, elements.get(0));
    assertArrayEquals(new byte[] {0x07}, head.cbor());
  }

  @ParameterizedTest(name = "{0} at protocol version 10")
  @EnumSource(PlutusLanguage.class)
  @DisplayName("(+) flat: an integer conses onto the empty list constant of integers")
  void flatIntegerOntoEmptyIntegerListSucceeds(PlutusLanguage language) {
    var elements = listResult(evalAtProtocolVersion10(integerOntoEmptyIntegerList(), language));
    assertEquals(List.of(new UplcAst.Const.IntegerValue(BigInteger.valueOf(3))), elements);
  }

  @Test
  @DisplayName("(+) the encoder writes the element type of an empty list, not integer")
  void encoderWritesTheElementTypeOfAnEmptyList() {
    // The textual (con (list data) []) must reach the flat bytes as a list of data. Written as a
    // list of integers, it would take the integer after a flat round trip and refuse a Data.
    assertArrayEquals(
        integerOntoEmptyDataList(),
        UplcFlatEncoder.encode(deBruijn(program(cons("(con integer 3)", "(con (list data) [])")))));
    assertArrayEquals(
        integerOntoEmptyIntegerList(),
        UplcFlatEncoder.encode(
            deBruijn(program(cons("(con integer 3)", "(con (list integer) [])")))));
  }

  // ── A type nested as deep as a script can make it ───────────────────────

  /**
   * How many lists deep the types of the next two tests nest. A script chooses the types of its
   * constants; the gated ledger decoder bounds a type to 32 tags (at every protocol version under
   * the 1.73 rules, from protocol 11 under older ones), so these two tests decode through the
   * ungated tooling path, which still reads up to 100 000 tags. A type this deep has 2 × 45 000 + 1
   * tags. Comparing two such types must neither overflow the evaluator's stack nor print them whole
   * into the failure.
   */
  private static final int DEEP = 45_000;

  /** The type {@code list (list (… (list <leaf>)))}, {@code lists} lists deep, as flat tags. */
  private static String nestedLists(int lists, String leafTag) {
    var tags = new StringBuilder();
    for (int i = 0; i < lists; i++) {
      tags.append("1 0111 1 0101 ");
    }
    return tags.append("1 ").append(leafTag).append(" 0").toString();
  }

  /** {@code mkCons (con <headType> []) (con <listType> [])}: both constants are empty lists. */
  private static byte[] emptyListOntoEmptyList(String headType, String listType) {
    return mkConsProgram()
        .add(CONST)
        .add(headType)
        .add(NIL)
        .add(CONST)
        .add(listType)
        .add(NIL)
        .program();
  }

  @Test
  @DisplayName("(+) a head whose type nests 45 000 lists deep conses onto the list of that type")
  void deeplyNestedHeadOfTheElementTypeSucceeds() {
    byte[] flat = emptyListOntoEmptyList(nestedLists(DEEP - 1, "0000"), nestedLists(DEEP, "0000"));
    assertEquals(1, listResult(evalUngated(flat)).size());
  }

  @Test
  @DisplayName("(−) a head whose type differs 45 000 lists down does not, and the failure is short")
  void deeplyNestedHeadOfAnotherTypeFails() {
    // list (… (list bytestring)) onto a list of list (… (list integer)): only the leaves differ.
    byte[] flat = emptyListOntoEmptyList(nestedLists(DEEP - 1, "0001"), nestedLists(DEEP, "0000"));
    var e = assertThrows(CekMachine.CekException.class, () -> evalUngated(flat));
    assertTrue(
        e.getMessage().contains("element type mismatch"),
        "evaluation must fail in mkCons on the element type, got: " + e.getMessage());
    assertTrue(
        e.getMessage().length() < 500,
        "the failure must not print the whole type: " + e.getMessage().length() + " characters");
  }

  // ── Programs, from the textual syntax and from flat ─────────────────────

  /** A program and the protocol version from which its builtins and terms are available. */
  private record Program(String name, int protocolMajor, String source, int resultSize) {
    Program(String name, int protocolMajor, String source) {
      this(name, protocolMajor, source, -1);
    }

    @Override
    public String toString() {
      return name;
    }
  }

  private static final String INTEGER = "(con integer 3)";
  private static final String DATA = "(con data (I 7))";
  private static final String PAIR_OF_INTEGERS = "(con (pair integer integer) (1, 2))";
  private static final String ARRAY_OF_INTEGERS = "(con (array integer) [1])";
  private static final String NIL_DATA = "[ (builtin mkNilData) (con unit ()) ]";
  private static final String NIL_PAIR_DATA = "[ (builtin mkNilPairData) (con unit ()) ]";
  private static final String PAIR_OF_DATA =
      "[ [ (builtin mkPairData) (con data (I 1)) ] (con data (I 2)) ]";
  private static final String UN_LIST_EMPTY = "[ (builtin unListData) (con data (List [])) ]";
  private static final String UN_LIST_ONE = "[ (builtin unListData) (con data (List [I 1])) ]";
  private static final String UN_MAP_EMPTY = "[ (builtin unMapData) (con data (Map [])) ]";
  private static final String FIRST_MAP_ENTRY =
      "[ (force (builtin headList)) [ (builtin unMapData) (con data (Map [(I 1, I 2)])) ] ]";
  private static final String CONSTR_FIELDS =
      "[ (force (force (builtin sndPair))) [ (builtin unConstrData) (con data (Constr 0 [])) ] ]";
  private static final String TAIL_OF_DATA_LIST =
      "[ (force (builtin tailList)) (con (list data) [I 1]) ]";
  private static final String DROP_NONE_OF_DATA_LIST =
      "[ [ (force (builtin dropList)) (con integer 0) ] (con (list data) []) ]";
  private static final String INNER_LIST_OF_DATA =
      "[ (force (builtin headList)) (con (list (list data)) [[]]) ]";
  private static final String LIST_INSIDE_A_PAIR =
      "[ (force (force (builtin sndPair))) (con (pair integer (list data)) (1, [])) ]";
  // The compressed point at infinity of G1.
  private static final String G1_ELEMENT =
      "[ (builtin bls12_381_G1_uncompress) (con bytestring #c0" + "00".repeat(47) + ") ]";

  private static String cons(String head, String list) {
    return "[ [ (force (builtin mkCons)) " + head + " ] " + list + " ]";
  }

  private static String program(String term) {
    return "(program 1.0.0 " + term + ")";
  }

  /**
   * {@code case} on a one-element list of data; the cons branch puts {@code head} onto the tail it
   * is handed. Case on a constant is available from protocol version 11.
   */
  private static String consOntoCaseTail(String head) {
    return "(program 1.1.0 (case "
        + cons("(con data (I 1))", NIL_DATA)
        + " (lam h (lam t "
        + cons(head, "t")
        + ")) (con unit ())))";
  }

  static Stream<Program> programsTheReferenceFails() {
    return Stream.of(
        // Lists the script carries as constants.
        new Program(
            "an integer onto the empty list constant of data",
            10,
            program(cons(INTEGER, "(con (list data) [])"))),
        new Program(
            "an integer onto a list constant of data",
            10,
            program(cons(INTEGER, "(con (list data) [I 1])"))),
        new Program(
            "a bytestring onto the empty list constant of integers",
            10,
            program(cons("(con bytestring #00)", "(con (list integer) [])"))),
        new Program(
            "an integer onto a list constant of bytestrings",
            10,
            program(cons(INTEGER, "(con (list bytestring) [#00])"))),
        new Program(
            "an integer onto the empty list constant of G1 elements",
            10,
            program(cons(INTEGER, "(con (list bls12_381_G1_element) [])"))),
        // Lists a builtin takes out of a Data.
        new Program(
            "an integer onto unListData of the empty list",
            10,
            program(cons(INTEGER, UN_LIST_EMPTY))),
        new Program(
            "an integer onto unListData of a list", 10, program(cons(INTEGER, UN_LIST_ONE))),
        new Program(
            "an integer onto unMapData of the empty map", 10, program(cons(INTEGER, UN_MAP_EMPTY))),
        new Program(
            "a Data onto unMapData of the empty map", 10, program(cons(DATA, UN_MAP_EMPTY))),
        new Program(
            "an integer onto the fields of unConstrData",
            10,
            program(cons(INTEGER, CONSTR_FIELDS))),
        // Lists taken out of another list or pair, or built by a builtin.
        new Program(
            "an integer onto the tail of a list constant of data",
            10,
            program(cons(INTEGER, TAIL_OF_DATA_LIST))),
        new Program(
            "an integer onto dropList 0 of the empty list constant of data",
            11,
            program(cons(INTEGER, DROP_NONE_OF_DATA_LIST))),
        new Program(
            "an integer onto the inner list of a list of lists of data",
            10,
            program(cons(INTEGER, INNER_LIST_OF_DATA))),
        new Program(
            "an integer onto the list inside a pair constant",
            10,
            program(cons(INTEGER, LIST_INSIDE_A_PAIR))),
        new Program(
            "an integer onto a list mkCons built on a list constant of data",
            10,
            program(cons(INTEGER, cons(DATA, "(con (list data) [])")))),
        new Program(
            "an integer onto the tail a case hands its branch", 11, consOntoCaseTail(INTEGER)),
        // Types that differ below the outermost constructor.
        new Program(
            "a pair of integers onto mkNilPairData",
            10,
            program(cons(PAIR_OF_INTEGERS, NIL_PAIR_DATA))),
        new Program(
            "a pair of integers onto the empty list constant of pairs of data",
            10,
            program(cons(PAIR_OF_INTEGERS, "(con (list (pair data data)) [])"))),
        new Program(
            "a pair of integers onto unMapData of the empty map",
            10,
            program(cons(PAIR_OF_INTEGERS, UN_MAP_EMPTY))),
        new Program(
            "an entry of unMapData onto the empty list constant of pairs of integers",
            10,
            program(cons(FIRST_MAP_ENTRY, "(con (list (pair integer integer)) [])"))),
        new Program(
            "a pair holding a list of integers onto a list of pairs holding a list of data",
            10,
            program(
                cons(
                    "(con (pair integer (list integer)) (1, []))",
                    "(con (list (pair integer (list data))) [])"))),
        new Program(
            "a list of integers onto the empty list constant of lists of data",
            10,
            program(cons("(con (list integer) [])", "(con (list (list data)) [])"))),
        new Program(
            "a list of data onto the empty list constant of data",
            10,
            program(cons("(con (list data) [])", "(con (list data) [])"))),
        new Program(
            "an array of integers onto the empty list constant of arrays of data",
            10,
            program(cons(ARRAY_OF_INTEGERS, "(con (list (array data)) [])"))),
        new Program(
            "an array of integers onto the empty list constant of integers",
            10,
            program(cons(ARRAY_OF_INTEGERS, "(con (list integer) [])"))));
  }

  static Stream<Program> programsTheReferenceAccepts() {
    return Stream.of(
        new Program(
            "a Data onto the empty list constant of data",
            10,
            program(cons(DATA, "(con (list data) [])")),
            1),
        new Program(
            "a Data onto a list constant of data",
            10,
            program(cons(DATA, "(con (list data) [I 1])")),
            2),
        new Program(
            "an integer onto the empty list constant of integers",
            10,
            program(cons(INTEGER, "(con (list integer) [])")),
            1),
        new Program(
            "a bytestring onto a list constant of bytestrings",
            10,
            program(cons("(con bytestring #01)", "(con (list bytestring) [#00])")),
            2),
        new Program(
            "a G1 element onto the empty list constant of G1 elements",
            10,
            program(cons(G1_ELEMENT, "(con (list bls12_381_G1_element) [])")),
            1),
        new Program(
            "a Data onto unListData of the empty list", 10, program(cons(DATA, UN_LIST_EMPTY)), 1),
        new Program("a Data onto unListData of a list", 10, program(cons(DATA, UN_LIST_ONE)), 2),
        new Program(
            "a pair of data onto unMapData of the empty map",
            10,
            program(cons(PAIR_OF_DATA, UN_MAP_EMPTY)),
            1),
        new Program(
            "an entry of unMapData onto mkNilPairData",
            10,
            program(cons(FIRST_MAP_ENTRY, NIL_PAIR_DATA)),
            1),
        new Program(
            "a Data onto the fields of unConstrData", 10, program(cons(DATA, CONSTR_FIELDS)), 1),
        new Program(
            "a Data onto the tail of a list constant of data",
            10,
            program(cons(DATA, TAIL_OF_DATA_LIST)),
            1),
        new Program(
            "a Data onto dropList 0 of the empty list constant of data",
            11,
            program(cons(DATA, DROP_NONE_OF_DATA_LIST)),
            1),
        new Program(
            "a Data onto the inner list of a list of lists of data",
            10,
            program(cons(DATA, INNER_LIST_OF_DATA)),
            1),
        new Program(
            "a Data onto the list inside a pair constant",
            10,
            program(cons(DATA, LIST_INSIDE_A_PAIR)),
            1),
        new Program(
            "a Data onto a list mkCons built on a list constant of data",
            10,
            program(cons(DATA, cons(DATA, "(con (list data) [])"))),
            2),
        new Program("a Data onto the tail a case hands its branch", 11, consOntoCaseTail(DATA), 1),
        new Program(
            "a pair constant of data onto mkNilPairData",
            10,
            program(cons("(con (pair data data) (I 1, I 2))", NIL_PAIR_DATA)),
            1),
        new Program(
            "a pair of data onto the empty list constant of pairs of data",
            10,
            program(cons(PAIR_OF_DATA, "(con (list (pair data data)) [])")),
            1),
        new Program(
            "a pair of integers onto the empty list constant of pairs of integers",
            10,
            program(cons(PAIR_OF_INTEGERS, "(con (list (pair integer integer)) [])")),
            1),
        new Program(
            "a pair holding a list of data onto a list of pairs holding a list of data",
            10,
            program(
                cons(
                    "(con (pair integer (list data)) (1, []))",
                    "(con (list (pair integer (list data))) [])")),
            1),
        new Program(
            "a list of data onto the empty list constant of lists of data",
            10,
            program(cons("(con (list data) [])", "(con (list (list data)) [])")),
            1),
        new Program(
            "unListData of a list onto the empty list constant of lists of data",
            10,
            program(cons(UN_LIST_ONE, "(con (list (list data)) [])")),
            1),
        new Program(
            "an array of integers onto the empty list constant of arrays of integers",
            10,
            program(cons(ARRAY_OF_INTEGERS, "(con (list (array integer)) [])")),
            1),
        new Program(
            "an array of integers onto a list constant of arrays of integers",
            10,
            program(cons(ARRAY_OF_INTEGERS, "(con (list (array integer)) [[2]])")),
            2));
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

  // ── The builtin on its own ──────────────────────────────────────────────

  private static UplcAst.Const call(UplcAst.BuiltinFunction f, UplcAst.Const... args) {
    return Builtins.evaluateBuiltin(f, List.of(args));
  }

  private static UplcAst.Const data(String cborHex) {
    return new UplcAst.Const.DataValue(HexFormat.of().parseHex(cborHex));
  }

  private static final UplcAst.Const THREE = new UplcAst.Const.IntegerValue(BigInteger.valueOf(3));

  private static void assertConsRefused(UplcAst.Const head, UplcAst.Const list) {
    var e =
        assertThrows(
            IllegalArgumentException.class,
            () -> call(UplcAst.BuiltinFunction.MK_CONS, head, list));
    assertTrue(
        e.getMessage().contains("element type mismatch"),
        "mkCons must fail on the element type, got: " + e.getMessage());
  }

  @Test
  @DisplayName("(−) mkCons refuses an integer for the list of unListData, unMapData, unConstrData")
  void mkConsRefusesAnIntegerForAListTakenOutOfAData() {
    // CBOR: 80 is List [], a0 is Map [], d87980 is Constr 0 [].
    assertConsRefused(THREE, call(UplcAst.BuiltinFunction.UN_LIST_DATA, data("80")));
    assertConsRefused(THREE, call(UplcAst.BuiltinFunction.UN_MAP_DATA, data("a0")));
    var constr = call(UplcAst.BuiltinFunction.UN_CONSTR_DATA, data("d87980"));
    assertConsRefused(THREE, call(UplcAst.BuiltinFunction.SND_PAIR, constr));
  }

  @Test
  @DisplayName("(+) mkCons takes a Data for the list of unListData and of unConstrData")
  void mkConsTakesADataForAListTakenOutOfAData() {
    var seven = data("07");
    var onList =
        call(
            UplcAst.BuiltinFunction.MK_CONS,
            seven,
            call(UplcAst.BuiltinFunction.UN_LIST_DATA, data("80")));
    assertEquals(1, ((UplcAst.Const.ProtoList) onList).elements().size());
    var constr = call(UplcAst.BuiltinFunction.UN_CONSTR_DATA, data("d87980"));
    var onFields =
        call(
            UplcAst.BuiltinFunction.MK_CONS, seven, call(UplcAst.BuiltinFunction.SND_PAIR, constr));
    assertEquals(1, ((UplcAst.Const.ProtoList) onFields).elements().size());
  }

  // ── The element type itself ─────────────────────────────────────────────

  private static UplcAst.Const.ProtoList list(UplcAst.Const c) {
    return assertInstanceOf(UplcAst.Const.ProtoList.class, c);
  }

  /** The constant of a one-constant program, as the textual parser reads it. */
  private static UplcAst.Const parsedConstant(String constant) {
    var term = deBruijn(program(constant)).term();
    return assertInstanceOf(UplcAst.Term.Constant.class, term).value();
  }

  /** The same constant after a round trip through flat, as the ledger decodes it. */
  private static UplcAst.Const decodedConstant(String constant) {
    byte[] flat = UplcFlatEncoder.encode(deBruijn(program(constant)));
    var term = UplcFlatDecoder.decode(flat, PlutusLanguage.PLUTUS_V3, 10).term();
    return assertInstanceOf(UplcAst.Term.Constant.class, term).value();
  }

  @Test
  @DisplayName("a list a builtin or a constant hands a script has the element type of mkNil…")
  void everyListAScriptCanReachCarriesItsElementType() {
    // mkNilData and mkNilPairData are the two lists whose element type bean always knew: the type
    // of every other list of data, or of pairs of data, must be the same type, not an unknown one.
    var unit = new UplcAst.Const.UnitValue();
    var ofData = list(call(UplcAst.BuiltinFunction.MK_NIL_DATA, unit)).elementType();
    var ofPairsOfData = list(call(UplcAst.BuiltinFunction.MK_NIL_PAIR_DATA, unit)).elementType();
    assertNotNull(ofData);
    assertNotNull(ofPairsOfData);
    assertNotEquals(ofData, ofPairsOfData);

    assertEquals(
        ofData, list(call(UplcAst.BuiltinFunction.UN_LIST_DATA, data("80"))).elementType());
    assertEquals(
        ofPairsOfData, list(call(UplcAst.BuiltinFunction.UN_MAP_DATA, data("a0"))).elementType());
    var constr = call(UplcAst.BuiltinFunction.UN_CONSTR_DATA, data("d87980"));
    assertEquals(ofData, list(call(UplcAst.BuiltinFunction.SND_PAIR, constr)).elementType());

    assertEquals(ofData, list(parsedConstant("(con (list data) [])")).elementType());
    assertEquals(ofData, list(decodedConstant("(con (list data) [])")).elementType());
    assertEquals(
        ofPairsOfData, list(parsedConstant("(con (list (pair data data)) [])")).elementType());
    assertEquals(
        ofPairsOfData, list(decodedConstant("(con (list (pair data data)) [])")).elementType());

    // A pair of integers is not a pair of data, and a list of data is not a Data.
    var ofPairsOfIntegers =
        list(decodedConstant("(con (list (pair integer integer)) [])")).elementType();
    assertNotNull(ofPairsOfIntegers);
    assertNotEquals(ofPairsOfData, ofPairsOfIntegers);
    var ofListsOfData = list(decodedConstant("(con (list (list data)) [])")).elementType();
    assertNotNull(ofListsOfData);
    assertNotEquals(ofData, ofListsOfData);
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(
      strings = {
        "(con (list integer) [])",
        "(con (list integer) [1, 2])",
        "(con (list bool) [])",
        "(con (list unit) [(), ()])",
        "(con (list string) [\"a\"])",
        "(con (list (list integer)) [[1], []])",
        "(con (list (pair integer bool)) [])",
        "(con (list (pair integer bool)) [(1, True)])",
        "(con (list (pair (list integer) unit)) [([], ())])",
        "(con (pair integer (list bool)) (1, []))",
        "(con (pair (list unit) (list (list integer))) ([], [[]]))",
        "(con (list (array integer)) [[1], []])",
        "(con (array (list integer)) [[1], []])",
        "(con (array integer) [1, 2])"
      })
  @DisplayName("(+) a constant reads the same from the textual syntax and from flat")
  void aConstantReadsTheSameFromTheTextualSyntaxAndFromFlat(String constant) {
    // None of these holds a byte array, so the records compare by value, element types included.
    assertEquals(parsedConstant(constant), decodedConstant(constant));
  }
}
