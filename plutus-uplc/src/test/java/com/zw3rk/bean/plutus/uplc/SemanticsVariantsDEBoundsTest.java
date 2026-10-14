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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.plutus.uplc.CostModelFromFlat.CostModelTemplate;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * X56: the argument bounds plutus applies under the protocol-version-11 semantics variants D
 * (PlutusV1/V2) and E (PlutusV3) — every {@code CByteString} argument at most 65,536 bytes, every
 * {@code CInteger} argument within {@code [-2^262143, 2^262143 - 1]}, and {@code writeBits}' input
 * at most 4,096 bytes.
 *
 * <p><b>The rule.</b> The ledger hands plutus its major protocol version (cardano-ledger {@code
 * a8202cd7f3}, the pin, {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Language.hs:565-577} for V3, {@code :526-537}
 * V1, {@code :546-557} V2; {@code :520-532} in the relays' cardano-ledger-conway-1.22.1.0 tree),
 * and plutus selects D for V1/V2 and E for V3 from {@code vanRossemPV} (11). The pin links {@code
 * plutus-ledger-api >=1.67}; bean follows plutus 1.68.0.0 ({@code 0768946c}):
 *
 * <ul>
 *   <li>selection: {@code plutus-ledger-api/src/PlutusLedgerApi/V1/EvaluationContext.hs:60-62} (V2
 *       the same), {@code V3/EvaluationContext.hs:55-59};
 *   <li>{@code plutus-core/plutus-core/src/PlutusCore/Default/Builtins.hs:2767-2772}: {@code
 *       ensurable} is True for D and E only;
 *   <li>under {@code ensurable}, {@code addInteger} … {@code lessThanEqualsInteger} ({@code
 *       :1096-1227}) unlift both arguments as {@code CInteger}, D's {@code consByteString} its byte
 *       ({@code :1265-1270}); the 26 builtins of {@code :1239-2298} unlift 33 bytestring arguments
 *       as {@code CByteString}; {@code writeBits} ({@code :2196-2215}) fails on an input longer
 *       than {@code Bitwise.maximumInputLength} ({@code Bitwise.hs:81-82}, 4,096);
 *   <li>{@code PlutusCore/Default/Universe.hs:842-853} ({@code readKnown} of a {@code CInteger}
 *       outside the bounds fails, "Integer out of bounds") and {@code :868-879} ({@code
 *       CByteString} longer than the bound, "ByteString overflow"); {@code
 *       Universe/Cardano.hs:9-18} ({@code minBoundInteger = -2^262143}, {@code maxBoundInteger =
 *       2^262143 - 1}, {@code maxBoundByteString = 65536}).
 * </ul>
 *
 * <p>The relays run cardano-node 11.0.1, which links plutus 1.63.0.0 ({@code f92b7d7d}, the CHaP
 * revision its {@code flake.lock} pins; {@code plutus-scripts-bench} requires {@code ^>=1.63}): the
 * same rule, {@code Builtins.hs:2725-2730} and {@code Universe.hs:822-833, 848-859}. Both trees
 * bound D and E; plutus 1.62 and earlier had no bound.
 */
final class SemanticsVariantsDEBoundsTest {

  private static final int BOUND = 65_536;
  private static final int WRITE_BITS_BOUND = 4_096;

  /** {@code maxBoundInteger = 2^262143 - 1}: the largest accepted integer argument. */
  private static final BigInteger MAX_INTEGER =
      BigInteger.ONE.shiftLeft(262_143).subtract(BigInteger.ONE);

  /** {@code minBoundInteger = -2^262143}: the smallest accepted integer argument. */
  private static final BigInteger MIN_INTEGER = BigInteger.ONE.shiftLeft(262_143).negate();

  /** PlutusV1/V2 at protocol version 11. */
  private static final CostModelTemplate D =
      CostModelTemplate.forLanguageAndProtocol(PlutusLanguage.PLUTUS_V2, 11);

  /** PlutusV3 at protocol version 11. */
  private static final CostModelTemplate E =
      CostModelTemplate.forLanguageAndProtocol(PlutusLanguage.PLUTUS_V3, 11);

  /**
   * The variants before protocol version 11: V1/V2 before Chang, V1/V2 from Chang, V3 from Chang.
   */
  private static final List<CostModelTemplate> BEFORE_11 =
      List.of(
          CostModelTemplate.forLanguageAndProtocol(PlutusLanguage.PLUTUS_V2, 8),
          CostModelTemplate.forLanguageAndProtocol(PlutusLanguage.PLUTUS_V2, 10),
          CostModelTemplate.forLanguageAndProtocol(PlutusLanguage.PLUTUS_V3, 10));

  private static final HexFormat HEX = HexFormat.of();

  /** RFC 8032 test 1 key and its signature of the empty message (any other message: False). */
  private static final byte[] ED25519_PK =
      HEX.parseHex("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a");

  private static final byte[] ED25519_SIG =
      HEX.parseHex(
          "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901555fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b");

  /** BIP-340 test vector 0 key and signature (of 32 zero bytes; any other message: False). */
  private static final byte[] SCHNORR_PK =
      HEX.parseHex("f9308a019258c31049344f85f89d5229b531c845836f99b08601f113bce036f9");

  private static final byte[] SCHNORR_SIG =
      HEX.parseHex(
          "e907831f80848d1069a5371b402410364bdf1c5f8307b0084c55f1ce2dca821525f66a4a85ea8b71e482a74f382d2ce5ebeee8fdb2172f477df4900d310536c0");

  private static final byte[] DST = "BEAN-X56".getBytes(StandardCharsets.US_ASCII);

  private static final byte[] SMALL = {0x01};

  /** One bounded argument of one builtin: the arguments with the probe in place. */
  private record Row<T>(
      UplcAst.BuiltinFunction builtin, int position, Function<T, List<UplcAst.Const>> args) {
    @Override
    public String toString() {
      return builtin + "#" + position;
    }
  }

  private static UplcAst.Const bs(byte[] b) {
    return new UplcAst.Const.ByteStringValue(b);
  }

  private static UplcAst.Const i(long n) {
    return new UplcAst.Const.IntegerValue(BigInteger.valueOf(n));
  }

  private static UplcAst.Const i(BigInteger n) {
    return new UplcAst.Const.IntegerValue(n);
  }

  private static byte[] bytesOf(UplcAst.Const c) {
    return ((UplcAst.Const.ByteStringValue) c).bytes();
  }

  private static UplcAst.Const bool(boolean b) {
    return new UplcAst.Const.BoolValue(b);
  }

  /** Every {@code CByteString} argument of plutus 1.68's {@code Builtins.hs}, one row each. */
  private static final List<Row<byte[]>> BYTE_STRING_ROWS =
      List.of(
          new Row<>(UplcAst.BuiltinFunction.APPEND_BYTESTRING, 0, b -> List.of(bs(b), bs(SMALL))),
          new Row<>(UplcAst.BuiltinFunction.APPEND_BYTESTRING, 1, b -> List.of(bs(SMALL), bs(b))),
          new Row<>(UplcAst.BuiltinFunction.CONS_BYTESTRING, 1, b -> List.of(i(9), bs(b))),
          new Row<>(UplcAst.BuiltinFunction.SLICE_BYTESTRING, 2, b -> List.of(i(0), i(4), bs(b))),
          new Row<>(UplcAst.BuiltinFunction.INDEX_BYTESTRING, 0, b -> List.of(bs(b), i(0))),
          new Row<>(UplcAst.BuiltinFunction.EQUALS_BYTESTRING, 0, b -> List.of(bs(b), bs(SMALL))),
          new Row<>(UplcAst.BuiltinFunction.EQUALS_BYTESTRING, 1, b -> List.of(bs(SMALL), bs(b))),
          new Row<>(
              UplcAst.BuiltinFunction.LESS_THAN_BYTESTRING, 0, b -> List.of(bs(b), bs(SMALL))),
          new Row<>(
              UplcAst.BuiltinFunction.LESS_THAN_BYTESTRING, 1, b -> List.of(bs(SMALL), bs(b))),
          new Row<>(
              UplcAst.BuiltinFunction.LESS_THAN_EQUALS_BYTESTRING,
              0,
              b -> List.of(bs(b), bs(SMALL))),
          new Row<>(
              UplcAst.BuiltinFunction.LESS_THAN_EQUALS_BYTESTRING,
              1,
              b -> List.of(bs(SMALL), bs(b))),
          new Row<>(UplcAst.BuiltinFunction.SHA2_256, 0, b -> List.of(bs(b))),
          new Row<>(UplcAst.BuiltinFunction.SHA3_256, 0, b -> List.of(bs(b))),
          new Row<>(UplcAst.BuiltinFunction.BLAKE2B_256, 0, b -> List.of(bs(b))),
          new Row<>(
              UplcAst.BuiltinFunction.VERIFY_ED25519_SIGNATURE,
              1,
              b -> List.of(bs(ED25519_PK), bs(b), bs(ED25519_SIG))),
          new Row<>(
              UplcAst.BuiltinFunction.VERIFY_SCHNORR_SECP256K1_SIGNATURE,
              1,
              b -> List.of(bs(SCHNORR_PK), bs(b), bs(SCHNORR_SIG))),
          new Row<>(UplcAst.BuiltinFunction.DECODE_UTF8, 0, b -> List.of(bs(b))),
          new Row<>(
              UplcAst.BuiltinFunction.BLS12_381_G1_HASH_TO_GROUP, 0, b -> List.of(bs(b), bs(DST))),
          new Row<>(
              UplcAst.BuiltinFunction.BLS12_381_G2_HASH_TO_GROUP, 0, b -> List.of(bs(b), bs(DST))),
          new Row<>(UplcAst.BuiltinFunction.KECCAK_256, 0, b -> List.of(bs(b))),
          new Row<>(UplcAst.BuiltinFunction.BLAKE2B_224, 0, b -> List.of(bs(b))),
          new Row<>(
              UplcAst.BuiltinFunction.BYTE_STRING_TO_INTEGER, 1, b -> List.of(bool(true), bs(b))),
          new Row<>(
              UplcAst.BuiltinFunction.AND_BYTE_STRING,
              1,
              b -> List.of(bool(false), bs(b), bs(SMALL))),
          new Row<>(
              UplcAst.BuiltinFunction.AND_BYTE_STRING,
              2,
              b -> List.of(bool(false), bs(SMALL), bs(b))),
          new Row<>(
              UplcAst.BuiltinFunction.OR_BYTE_STRING,
              1,
              b -> List.of(bool(false), bs(b), bs(SMALL))),
          new Row<>(
              UplcAst.BuiltinFunction.OR_BYTE_STRING,
              2,
              b -> List.of(bool(false), bs(SMALL), bs(b))),
          new Row<>(
              UplcAst.BuiltinFunction.XOR_BYTE_STRING,
              1,
              b -> List.of(bool(false), bs(b), bs(SMALL))),
          new Row<>(
              UplcAst.BuiltinFunction.XOR_BYTE_STRING,
              2,
              b -> List.of(bool(false), bs(SMALL), bs(b))),
          new Row<>(UplcAst.BuiltinFunction.COMPLEMENT_BYTE_STRING, 0, b -> List.of(bs(b))),
          new Row<>(UplcAst.BuiltinFunction.READ_BIT, 0, b -> List.of(bs(b), i(0))),
          new Row<>(UplcAst.BuiltinFunction.COUNT_SET_BITS, 0, b -> List.of(bs(b))),
          new Row<>(UplcAst.BuiltinFunction.FIND_FIRST_SET_BIT, 0, b -> List.of(bs(b))),
          new Row<>(UplcAst.BuiltinFunction.RIPEMD_160, 0, b -> List.of(bs(b))));

  /** Every {@code CInteger} argument of the nine arithmetic and comparison builtins. */
  private static final List<Row<BigInteger>> INTEGER_ROWS = integerRows();

  private static List<Row<BigInteger>> integerRows() {
    List<Row<BigInteger>> rows = new ArrayList<>();
    for (UplcAst.BuiltinFunction builtin :
        List.of(
            UplcAst.BuiltinFunction.ADD_INTEGER,
            UplcAst.BuiltinFunction.SUBTRACT_INTEGER,
            UplcAst.BuiltinFunction.MULTIPLY_INTEGER,
            UplcAst.BuiltinFunction.DIVIDE_INTEGER,
            UplcAst.BuiltinFunction.QUOTIENT_INTEGER,
            UplcAst.BuiltinFunction.REMAINDER_INTEGER,
            UplcAst.BuiltinFunction.MOD_INTEGER,
            UplcAst.BuiltinFunction.LESS_THAN_INTEGER,
            UplcAst.BuiltinFunction.LESS_THAN_EQUALS_INTEGER)) {
      // The other argument is 1, so that every division is defined.
      rows.add(new Row<>(builtin, 0, n -> List.of(i(n), i(1))));
      rows.add(new Row<>(builtin, 1, n -> List.of(i(1), i(n))));
    }
    return List.copyOf(rows);
  }

  /** {@code n} bytes of {@code 'a'}: valid UTF-8, so {@code decodeUtf8} succeeds on it. */
  private static byte[] bytes(int n) {
    byte[] b = new byte[n];
    Arrays.fill(b, (byte) 'a');
    return b;
  }

  private static UplcAst.Const eval(
      UplcAst.BuiltinFunction builtin, List<UplcAst.Const> args, CostModelTemplate variant) {
    return Builtins.evaluateBuiltin(builtin, args, variant);
  }

  /** {@code writeBits} of an input of {@code length} bytes, setting bit 0. */
  private static List<UplcAst.Const> writeBitsArgs(int length) {
    return List.of(
        bs(bytes(length)),
        new UplcAst.Const.ProtoList(UplcAst.Type.INTEGER, List.of(i(0))),
        bool(true));
  }

  /** Accepted at {@code ok}, refused at {@code over} with a message containing {@code reason}. */
  private static <T> void bounded(
      List<String> wrong, CostModelTemplate variant, Row<T> row, T ok, T over, String reason) {
    try {
      eval(row.builtin(), row.args().apply(ok), variant);
    } catch (RuntimeException e) {
      wrong.add(variant + " " + row + " refused the bound: " + e.getMessage());
    }
    try {
      eval(row.builtin(), row.args().apply(over), variant);
      wrong.add(variant + " " + row + " accepted an argument beyond the bound");
    } catch (RuntimeException e) {
      String message = String.valueOf(e.getMessage());
      if (!message.contains(reason)) {
        wrong.add(variant + " " + row + " failed beyond the bound otherwise: " + message);
      }
    }
  }

  // ---- (−) the bounds under D and E -------------------------------------------------------------

  /**
   * (−) Under D and E every {@code CByteString} argument accepts 65,536 bytes and fails the
   * evaluation at 65,537 with "ByteString overflow".
   */
  @Test
  void everyCByteStringArgumentIsBoundedAt65536UnderDAndE() {
    Set<UplcAst.BuiltinFunction> builtins = new LinkedHashSet<>();
    for (Row<byte[]> row : BYTE_STRING_ROWS) {
      builtins.add(row.builtin());
    }
    assertEquals(26, builtins.size(), "plutus 1.68 has 26 builtins with a CByteString argument");
    assertEquals(33, BYTE_STRING_ROWS.size(), "plutus 1.68 has 33 CByteString arguments");
    List<String> wrong = new ArrayList<>();
    for (CostModelTemplate variant : List.of(D, E)) {
      for (Row<byte[]> row : BYTE_STRING_ROWS) {
        bounded(wrong, variant, row, bytes(BOUND), bytes(BOUND + 1), "ByteString overflow");
      }
    }
    assertTrue(wrong.isEmpty(), () -> String.join("\n", wrong));
  }

  /**
   * (−) Under D and E every {@code CInteger} argument of {@code addInteger} … {@code
   * lessThanEqualsInteger} accepts {@code 2^262143 - 1} and {@code -2^262143} and fails the
   * evaluation one beyond either with "Integer out of bounds".
   */
  @Test
  void everyCIntegerArgumentIsBoundedAt2To262143UnderDAndE() {
    List<String> wrong = new ArrayList<>();
    for (CostModelTemplate variant : List.of(D, E)) {
      for (Row<BigInteger> row : INTEGER_ROWS) {
        bounded(
            wrong,
            variant,
            row,
            MAX_INTEGER,
            MAX_INTEGER.add(BigInteger.ONE),
            "Integer out of bounds");
        bounded(
            wrong,
            variant,
            row,
            MIN_INTEGER,
            MIN_INTEGER.subtract(BigInteger.ONE),
            "Integer out of bounds");
      }
    }
    assertTrue(wrong.isEmpty(), () -> String.join("\n", wrong));
  }

  /**
   * (−) Under D {@code consByteString}'s byte is a {@code CInteger} ({@code
   * Builtins.hs:1265-1270}): {@code 2^262143 - 1} wraps to {@code 0xff}, {@code 2^262143} fails the
   * evaluation.
   */
  @Test
  void consByteStringsByteIsBoundedUnderD() {
    Row<BigInteger> row =
        new Row<>(UplcAst.BuiltinFunction.CONS_BYTESTRING, 0, n -> List.of(i(n), bs(SMALL)));
    List<String> wrong = new ArrayList<>();
    bounded(wrong, D, row, MAX_INTEGER, MAX_INTEGER.add(BigInteger.ONE), "Integer out of bounds");
    bounded(
        wrong, D, row, MIN_INTEGER, MIN_INTEGER.subtract(BigInteger.ONE), "Integer out of bounds");
    assertTrue(wrong.isEmpty(), () -> String.join("\n", wrong));
    assertArrayEquals(
        new byte[] {(byte) 0xff, 0x01},
        bytesOf(
            eval(UplcAst.BuiltinFunction.CONS_BYTESTRING, List.of(i(MAX_INTEGER), bs(SMALL)), D)));
  }

  /** (−) Under D and E {@code writeBits} takes an input of 4,096 bytes and fails on 4,097. */
  @Test
  void writeBitsRefusesAnInputAbove4096BytesUnderDAndE() {
    for (CostModelTemplate variant : List.of(D, E)) {
      assertDoesNotThrow(
          () -> eval(UplcAst.BuiltinFunction.WRITE_BITS, writeBitsArgs(WRITE_BITS_BOUND), variant),
          variant + " 4,096 bytes");
      RuntimeException e =
          assertThrows(
              RuntimeException.class,
              () ->
                  eval(
                      UplcAst.BuiltinFunction.WRITE_BITS,
                      writeBitsArgs(WRITE_BITS_BOUND + 1),
                      variant),
              variant + " 4,097 bytes");
      assertTrue(e.getMessage().contains("writeBits: input too long"), e.getMessage());
    }
  }

  /**
   * (−) End to end through the CEK machine and a cost model folded onto the variant a deployed
   * vector gets at protocol version 11: {@code sha2_256} of 65,537 bytes and {@code addInteger} of
   * {@code 2^262143} fail under E (V3) and D (V2); 65,536 bytes and {@code 2^262143 - 1} pass.
   */
  @Test
  void theMachineAppliesTheBoundsAtProtocolVersion11() {
    for (PlutusLanguage language : List.of(PlutusLanguage.PLUTUS_V2, PlutusLanguage.PLUTUS_V3)) {
      CostModelTemplate variant = CostModelTemplate.forLanguageAndProtocol(language, 11);
      assertDoesNotThrow(
          () -> evaluate(sha2Program(BOUND), language, variant), variant + " sha2 65,536");
      assertDoesNotThrow(
          () -> evaluate(addProgram(MAX_INTEGER), language, variant), variant + " add 2^262143-1");
      CekMachine.CekException bytesFail =
          assertThrows(
              CekMachine.CekException.class,
              () -> evaluate(sha2Program(BOUND + 1), language, variant),
              variant + " sha2 65,537");
      assertTrue(bytesFail.getMessage().contains("ByteString overflow"), bytesFail.getMessage());
      CekMachine.CekException integerFail =
          assertThrows(
              CekMachine.CekException.class,
              () -> evaluate(addProgram(MAX_INTEGER.add(BigInteger.ONE)), language, variant),
              variant + " add 2^262143");
      assertTrue(
          integerFail.getMessage().contains("Integer out of bounds"), integerFail.getMessage());
    }
  }

  // ---- (+) the neighbours that keep passing
  // ------------------------------------------------------

  /**
   * (+) Before protocol version 11 (variants A, B, C: {@code ensurable} is False) nothing is
   * bounded: every row accepts 65,537 bytes and {@code 2^262143}, {@code writeBits} 4,097 bytes;
   * through the machine at protocol version 10 the same programs pass.
   */
  @Test
  void beforeProtocolVersion11NothingIsBounded() {
    List<String> wrong = new ArrayList<>();
    for (CostModelTemplate variant : BEFORE_11) {
      for (Row<byte[]> row : BYTE_STRING_ROWS) {
        try {
          eval(row.builtin(), row.args().apply(bytes(BOUND + 1)), variant);
        } catch (RuntimeException e) {
          wrong.add(variant + " " + row + " refused 65,537 bytes: " + e.getMessage());
        }
      }
      for (Row<BigInteger> row : INTEGER_ROWS) {
        for (BigInteger n :
            List.of(MAX_INTEGER.add(BigInteger.ONE), MIN_INTEGER.subtract(BigInteger.ONE))) {
          try {
            eval(row.builtin(), row.args().apply(n), variant);
          } catch (RuntimeException e) {
            wrong.add(
                variant + " " + row + " refused " + n.bitLength() + " bits: " + e.getMessage());
          }
        }
      }
      try {
        eval(UplcAst.BuiltinFunction.WRITE_BITS, writeBitsArgs(WRITE_BITS_BOUND + 1), variant);
      } catch (RuntimeException e) {
        wrong.add(variant + " writeBits refused 4,097 bytes: " + e.getMessage());
      }
    }
    assertTrue(wrong.isEmpty(), () -> String.join("\n", wrong));
    for (PlutusLanguage language : List.of(PlutusLanguage.PLUTUS_V2, PlutusLanguage.PLUTUS_V3)) {
      CostModelTemplate variant = CostModelTemplate.forLanguageAndProtocol(language, 10);
      assertDoesNotThrow(
          () -> evaluate(sha2Program(BOUND + 1), language, variant), variant + " sha2 65,537");
      assertDoesNotThrow(
          () -> evaluate(addProgram(MAX_INTEGER.add(BigInteger.ONE)), language, variant),
          variant + " add 2^262143");
    }
  }

  /**
   * (+) Under D and E the arguments upstream does not unlift as {@code CInteger}/{@code
   * CByteString}, and every result, stay unbounded: {@code equalsInteger} of {@code 2^262143}, a
   * sum of two maximal integers, an append of two 65,536-byte strings, {@code lengthOfByteString},
   * {@code bData}, {@code shiftByteString}, {@code rotateByteString} of 65,537 bytes.
   */
  @Test
  void otherArgumentsAndResultsStayUnboundedUnderDAndE() {
    BigInteger over = MAX_INTEGER.add(BigInteger.ONE);
    byte[] big = bytes(BOUND + 1);
    for (CostModelTemplate variant : List.of(D, E)) {
      assertEquals(
          bool(true),
          eval(UplcAst.BuiltinFunction.EQUALS_INTEGER, List.of(i(over), i(over)), variant),
          variant + " equalsInteger");
      assertEquals(
          i(MAX_INTEGER.shiftLeft(1)),
          eval(
              UplcAst.BuiltinFunction.ADD_INTEGER,
              List.of(i(MAX_INTEGER), i(MAX_INTEGER)),
              variant),
          variant + " sum of two maximal integers");
      UplcAst.Const appended =
          eval(
              UplcAst.BuiltinFunction.APPEND_BYTESTRING,
              List.of(bs(bytes(BOUND)), bs(bytes(BOUND))),
              variant);
      assertEquals(2 * BOUND, ((UplcAst.Const.ByteStringValue) appended).bytes().length);
      assertEquals(
          i(BOUND + 1),
          eval(UplcAst.BuiltinFunction.LENGTH_OF_BYTESTRING, List.of(bs(big)), variant));
      assertDoesNotThrow(() -> eval(UplcAst.BuiltinFunction.B_DATA, List.of(bs(big)), variant));
      assertDoesNotThrow(
          () -> eval(UplcAst.BuiltinFunction.SHIFT_BYTE_STRING, List.of(bs(big), i(1)), variant));
      assertDoesNotThrow(
          () -> eval(UplcAst.BuiltinFunction.ROTATE_BYTE_STRING, List.of(bs(big), i(1)), variant));
    }
  }

  /** (+) Under E {@code consByteString} keeps its strict byte: 255 passes, 256 fails as before. */
  @Test
  void consByteStringUnderEKeepsItsStrictByte() {
    assertArrayEquals(
        new byte[] {(byte) 0xff, 0x01},
        bytesOf(eval(UplcAst.BuiltinFunction.CONS_BYTESTRING, List.of(i(255), bs(SMALL)), E)));
    assertThrows(
        RuntimeException.class,
        () -> eval(UplcAst.BuiltinFunction.CONS_BYTESTRING, List.of(i(256), bs(SMALL)), E));
  }

  // ---- machine helpers --------------------------------------------------------------------------

  private static String sha2Program(int length) {
    return "(program 1.0.0 [(builtin sha2_256) (con bytestring #"
        + HEX.formatHex(bytes(length))
        + ")])";
  }

  private static String addProgram(BigInteger n) {
    return "(program 1.0.0 [[(builtin addInteger) (con integer " + n + ")] (con integer 0)])";
  }

  private static CekMachine.EvalResult evaluate(
      String source, PlutusLanguage language, CostModelTemplate variant) {
    UplcAst.Program program = UplcParser.toDeBruijn(UplcParser.parse(source));
    return CekMachine.evaluateWithinBudget(
        program.term(),
        new CostModel(
            CostModel.fromFlatList(language, CostModelFromFlat.flatten(language, variant), variant),
            null,
            variant));
  }
}
