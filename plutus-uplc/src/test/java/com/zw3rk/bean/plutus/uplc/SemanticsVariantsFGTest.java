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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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
 * Plutus V4 step E3 (J4): the post-Dijkstra semantics variants F (PlutusV1/V2) and G (PlutusV3, and
 * PlutusV4, which the ledger runs as V3) that plutus 1.71.0.0 selects from protocol version 12.
 *
 * <p><b>The rule.</b> The ledger hands plutus its own major protocol version and plutus picks the
 * variant from it: cardano-ledger {@code a8202cd7f3} (the pin) {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Language.hs:565-577} ({@code
 * PV3.evaluateScriptRestricting (toMajorProtocolVersion pv)}; V1 {@code :526-537}, V2 {@code
 * :546-557}), the same at {@code :520-532} in the relays' cardano-ledger-conway-1.22.1.0 tree.
 * Neither tree links a plutus with F or G (pin {@code plutus-ledger-api >=1.67}, relays {@code
 * >=1.56}; plutus 1.68 has no row above protocol version 11), so they agree at every protocol
 * version they reach. plutus 1.71.0.0 ({@code 261766ad}), linked by rc-2026w41:
 *
 * <ul>
 *   <li>selection: {@code PlutusLedgerApi/V1/EvaluationContext.hs:58-63} (V1, V2: {@code pv <
 *       dijkstraPV -> D}, {@code otherwise -> F}), {@code V3/EvaluationContext.hs:51-57} ({@code pv
 *       < dijkstraPV -> E}, else {@code G}), {@code Common/ProtocolVersions.hs:89-91} ({@code
 *       dijkstraPV = 12});
 *   <li>costs: {@code PlutusCore/Evaluation/Machine/ExBudgetingDefaults.hs:158-159} (F costs as D,
 *       G as E);
 *   <li>semantics: {@code PlutusCore/Default/Builtins.hs:2806-2820} ({@code ensurableInteger} = D,
 *       E; {@code ensurableByteString} = D, E, F, G), the {@code CByteString} arguments of {@code
 *       :1245-2318}, {@code ConsByteString} {@code :1312-1320} (F wraps, G strict), {@code
 *       ConstrData} {@code :1763-1769} ({@code Word64}), {@code scalarMul} {@code :1919-1925,
 *       1992-1998} ({@code scalarMulE}), {@code WriteBits} {@code :2217-2232} (4,096-byte input);
 *       {@code Universe.hs:931-941} ({@code readKnown} of a {@code CByteString} longer than {@code
 *       maxBoundByteString} fails) and {@code Universe/Cardano.hs:17-18} ({@code maxBoundByteString
 *       = 65536}).
 * </ul>
 *
 * <p>The variant is reached through {@link CostModelTemplate#forLanguageAndProtocol} at the
 * protocol version each release reads its tables at ({@link PlutusRules#protocolVersion}), exactly
 * as the phase-2 path selects it; {@code F} and {@code G} below are what plutus 1.71 selects at 12,
 * {@code D} and {@code E} what every live network selects (protocol version 11, or 1.68 at 12).
 */
final class SemanticsVariantsFGTest {

  private static final int BOUND = 65_536;
  private static final int WRITE_BITS_BOUND = 4_096;

  private static final int PLUTUS_171_AT_12 = PlutusRules.DIJKSTRA_1_71.protocolVersion(12);

  /** What plutus 1.71 selects for PlutusV1/V2 at protocol version 12. */
  private static final CostModelTemplate F =
      CostModelTemplate.forLanguageAndProtocol(PlutusLanguage.PLUTUS_V2, PLUTUS_171_AT_12);

  /** What plutus 1.71 selects for PlutusV3 at protocol version 12. */
  private static final CostModelTemplate G =
      CostModelTemplate.forLanguageAndProtocol(PlutusLanguage.PLUTUS_V3, PLUTUS_171_AT_12);

  /** PlutusV1/V2 at protocol version 11 (and under plutus 1.68 at 12). */
  private static final CostModelTemplate D =
      CostModelTemplate.forLanguageAndProtocol(PlutusLanguage.PLUTUS_V2, 11);

  /** PlutusV3 at protocol version 11 (and under plutus 1.68 at 12). */
  private static final CostModelTemplate E =
      CostModelTemplate.forLanguageAndProtocol(PlutusLanguage.PLUTUS_V3, 11);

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

  private static final byte[] DST = "BEAN-E3".getBytes(StandardCharsets.US_ASCII);

  /** One {@code CByteString} argument of one builtin: the arguments with {@code bs} in place. */
  private record Row(
      UplcAst.BuiltinFunction builtin, int position, Function<byte[], List<UplcAst.Const>> args) {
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

  private static UplcAst.Const bool(boolean b) {
    return new UplcAst.Const.BoolValue(b);
  }

  private static final byte[] SMALL = {0x01};

  /** Every {@code CByteString} argument of plutus 1.71's {@code Builtins.hs}, one row each. */
  private static final List<Row> BOUNDED =
      List.of(
          new Row(UplcAst.BuiltinFunction.APPEND_BYTESTRING, 0, b -> List.of(bs(b), bs(SMALL))),
          new Row(UplcAst.BuiltinFunction.APPEND_BYTESTRING, 1, b -> List.of(bs(SMALL), bs(b))),
          new Row(UplcAst.BuiltinFunction.CONS_BYTESTRING, 1, b -> List.of(i(9), bs(b))),
          new Row(UplcAst.BuiltinFunction.SLICE_BYTESTRING, 2, b -> List.of(i(0), i(4), bs(b))),
          new Row(UplcAst.BuiltinFunction.INDEX_BYTESTRING, 0, b -> List.of(bs(b), i(0))),
          new Row(UplcAst.BuiltinFunction.EQUALS_BYTESTRING, 0, b -> List.of(bs(b), bs(SMALL))),
          new Row(UplcAst.BuiltinFunction.EQUALS_BYTESTRING, 1, b -> List.of(bs(SMALL), bs(b))),
          new Row(UplcAst.BuiltinFunction.LESS_THAN_BYTESTRING, 0, b -> List.of(bs(b), bs(SMALL))),
          new Row(UplcAst.BuiltinFunction.LESS_THAN_BYTESTRING, 1, b -> List.of(bs(SMALL), bs(b))),
          new Row(
              UplcAst.BuiltinFunction.LESS_THAN_EQUALS_BYTESTRING,
              0,
              b -> List.of(bs(b), bs(SMALL))),
          new Row(
              UplcAst.BuiltinFunction.LESS_THAN_EQUALS_BYTESTRING,
              1,
              b -> List.of(bs(SMALL), bs(b))),
          new Row(UplcAst.BuiltinFunction.SHA2_256, 0, b -> List.of(bs(b))),
          new Row(UplcAst.BuiltinFunction.SHA3_256, 0, b -> List.of(bs(b))),
          new Row(UplcAst.BuiltinFunction.BLAKE2B_256, 0, b -> List.of(bs(b))),
          new Row(
              UplcAst.BuiltinFunction.VERIFY_ED25519_SIGNATURE,
              1,
              b -> List.of(bs(ED25519_PK), bs(b), bs(ED25519_SIG))),
          new Row(
              UplcAst.BuiltinFunction.VERIFY_SCHNORR_SECP256K1_SIGNATURE,
              1,
              b -> List.of(bs(SCHNORR_PK), bs(b), bs(SCHNORR_SIG))),
          new Row(UplcAst.BuiltinFunction.DECODE_UTF8, 0, b -> List.of(bs(b))),
          new Row(
              UplcAst.BuiltinFunction.BLS12_381_G1_HASH_TO_GROUP, 0, b -> List.of(bs(b), bs(DST))),
          new Row(
              UplcAst.BuiltinFunction.BLS12_381_G2_HASH_TO_GROUP, 0, b -> List.of(bs(b), bs(DST))),
          new Row(UplcAst.BuiltinFunction.KECCAK_256, 0, b -> List.of(bs(b))),
          new Row(UplcAst.BuiltinFunction.BLAKE2B_224, 0, b -> List.of(bs(b))),
          new Row(
              UplcAst.BuiltinFunction.BYTE_STRING_TO_INTEGER, 1, b -> List.of(bool(true), bs(b))),
          new Row(
              UplcAst.BuiltinFunction.AND_BYTE_STRING,
              1,
              b -> List.of(bool(false), bs(b), bs(SMALL))),
          new Row(
              UplcAst.BuiltinFunction.AND_BYTE_STRING,
              2,
              b -> List.of(bool(false), bs(SMALL), bs(b))),
          new Row(
              UplcAst.BuiltinFunction.OR_BYTE_STRING,
              1,
              b -> List.of(bool(false), bs(b), bs(SMALL))),
          new Row(
              UplcAst.BuiltinFunction.OR_BYTE_STRING,
              2,
              b -> List.of(bool(false), bs(SMALL), bs(b))),
          new Row(
              UplcAst.BuiltinFunction.XOR_BYTE_STRING,
              1,
              b -> List.of(bool(false), bs(b), bs(SMALL))),
          new Row(
              UplcAst.BuiltinFunction.XOR_BYTE_STRING,
              2,
              b -> List.of(bool(false), bs(SMALL), bs(b))),
          new Row(UplcAst.BuiltinFunction.COMPLEMENT_BYTE_STRING, 0, b -> List.of(bs(b))),
          new Row(UplcAst.BuiltinFunction.READ_BIT, 0, b -> List.of(bs(b), i(0))),
          new Row(UplcAst.BuiltinFunction.COUNT_SET_BITS, 0, b -> List.of(bs(b))),
          new Row(UplcAst.BuiltinFunction.FIND_FIRST_SET_BIT, 0, b -> List.of(bs(b))),
          new Row(UplcAst.BuiltinFunction.RIPEMD_160, 0, b -> List.of(bs(b))));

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

  // ---- selection ------------------------------------------------------------------------------

  /**
   * (−) plutus 1.71 selects F for PlutusV1/V2 and G for PlutusV3 from protocol version 12; at 11
   * (and under plutus 1.68, which reads 12 as 11) the selection is unchanged.
   */
  @Test
  void plutus171SelectsFAndGFromProtocolVersion12() {
    for (int pv : new int[] {12, 13}) {
      int at = PlutusRules.DIJKSTRA_1_71.protocolVersion(pv);
      assertEquals(
          "VARIANT_F",
          CostModelTemplate.forLanguageAndProtocol(PlutusLanguage.PLUTUS_V1, at).name(),
          "V1 at " + pv);
      assertEquals(
          "VARIANT_F",
          CostModelTemplate.forLanguageAndProtocol(PlutusLanguage.PLUTUS_V2, at).name(),
          "V2 at " + pv);
      assertEquals(
          "VARIANT_G",
          CostModelTemplate.forLanguageAndProtocol(PlutusLanguage.PLUTUS_V3, at).name(),
          "V3 at " + pv);
    }
  }

  /**
   * (+) Every live network keeps its variant: protocol version 11 under both releases, 1.68 at 12.
   */
  @Test
  void theLiveNetworksKeepDAndE() {
    for (PlutusRules rules : PlutusRules.values()) {
      for (int pv = 5; pv <= 11; pv++) {
        int at = rules.protocolVersion(pv);
        String expectedV12 = pv < 9 ? "VARIANT_A" : pv < 11 ? "VARIANT_B" : "VARIANT_D";
        String expectedV3 = pv < 11 ? "VARIANT_C" : "VARIANT_E";
        assertEquals(
            expectedV12,
            CostModelTemplate.forLanguageAndProtocol(PlutusLanguage.PLUTUS_V2, at).name(),
            rules + " V2 at " + pv);
        assertEquals(
            expectedV3,
            CostModelTemplate.forLanguageAndProtocol(PlutusLanguage.PLUTUS_V3, at).name(),
            rules + " V3 at " + pv);
      }
    }
    int legacyAt12 = PlutusRules.LEGACY_1_68.protocolVersion(12);
    assertEquals(
        "VARIANT_D",
        CostModelTemplate.forLanguageAndProtocol(PlutusLanguage.PLUTUS_V1, legacyAt12).name());
    assertEquals(
        "VARIANT_E",
        CostModelTemplate.forLanguageAndProtocol(PlutusLanguage.PLUTUS_V3, legacyAt12).name());
  }

  // ---- the 65,536-byte bound ------------------------------------------------------------------

  /**
   * (−) Under F and G every {@code CByteString} argument of plutus 1.71 fails the evaluation at
   * 65,537 bytes and is accepted at 65,536.
   */
  @Test
  void everyCByteStringArgumentIsBoundedAt65536UnderFAndG() {
    Set<UplcAst.BuiltinFunction> builtins = new LinkedHashSet<>();
    for (Row row : BOUNDED) {
      builtins.add(row.builtin());
    }
    assertEquals(26, builtins.size(), "plutus 1.71 has 26 builtins with a CByteString argument");
    List<String> wrong = new ArrayList<>();
    for (CostModelTemplate variant : List.of(F, G)) {
      for (Row row : BOUNDED) {
        try {
          eval(row.builtin(), row.args().apply(bytes(BOUND)), variant);
        } catch (RuntimeException e) {
          wrong.add(variant + " " + row + " refused 65,536 bytes: " + e.getMessage());
        }
        try {
          eval(row.builtin(), row.args().apply(bytes(BOUND + 1)), variant);
          wrong.add(variant + " " + row + " accepted 65,537 bytes");
        } catch (RuntimeException e) {
          if (!e.getMessage().contains("ByteString overflow")) {
            wrong.add(variant + " " + row + " failed 65,537 bytes otherwise: " + e.getMessage());
          }
        }
      }
    }
    assertTrue(wrong.isEmpty(), () -> String.join("\n", wrong));
  }

  /** (−) Under F and G {@code writeBits} fails on an input of 4,097 bytes and takes 4,096. */
  @Test
  void writeBitsRefusesAnInputAbove4096BytesUnderFAndG() {
    for (CostModelTemplate variant : List.of(F, G)) {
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
   * (−) At protocol version 11 (variants D and E; the live Leios testnet reads 12 as 11) the same
   * bounds apply (X56: plutus 1.68 {@code 0768946c} and 1.63 {@code f92b7d7d} key them on {@code
   * ensurable} = D, E): every row refuses 65,537 bytes and {@code writeBits} 4,097.
   */
  @Test
  void theLiveNetworksBoundTheSameArguments() {
    List<String> wrong = new ArrayList<>();
    for (CostModelTemplate variant : List.of(D, E)) {
      for (Row row : BOUNDED) {
        try {
          eval(row.builtin(), row.args().apply(bytes(BOUND + 1)), variant);
          wrong.add(variant + " " + row + " accepted 65,537 bytes");
        } catch (RuntimeException e) {
          if (!e.getMessage().contains("ByteString overflow")) {
            wrong.add(variant + " " + row + " failed 65,537 bytes otherwise: " + e.getMessage());
          }
        }
      }
      assertThrows(
          RuntimeException.class,
          () ->
              eval(
                  UplcAst.BuiltinFunction.WRITE_BITS, writeBitsArgs(WRITE_BITS_BOUND + 1), variant),
          variant + " writeBits 4,097 bytes");
    }
    assertTrue(wrong.isEmpty(), () -> String.join("\n", wrong));
  }

  /**
   * (+) Results and the other bytestring arguments are unbounded under G: no builtin result is a
   * {@code CByteString}, and {@code lengthOfByteString}, {@code bData}, {@code shiftByteString},
   * {@code rotateByteString} take a plain {@code ByteString}.
   */
  @Test
  void resultsAndPlainByteStringArgumentsAreUnboundedUnderG() {
    UplcAst.Const appended =
        eval(
            UplcAst.BuiltinFunction.APPEND_BYTESTRING,
            List.of(bs(bytes(BOUND)), bs(bytes(BOUND))),
            G);
    assertEquals(2 * BOUND, ((UplcAst.Const.ByteStringValue) appended).bytes().length);
    UplcAst.Const consed =
        eval(UplcAst.BuiltinFunction.CONS_BYTESTRING, List.of(i(9), bs(bytes(BOUND))), G);
    assertEquals(BOUND + 1, ((UplcAst.Const.ByteStringValue) consed).bytes().length);
    byte[] big = bytes(BOUND + 1);
    assertEquals(
        i(BOUND + 1), eval(UplcAst.BuiltinFunction.LENGTH_OF_BYTESTRING, List.of(bs(big)), G));
    assertDoesNotThrow(() -> eval(UplcAst.BuiltinFunction.B_DATA, List.of(bs(big)), G));
    assertDoesNotThrow(
        () -> eval(UplcAst.BuiltinFunction.SHIFT_BYTE_STRING, List.of(bs(big), i(1)), G));
    assertDoesNotThrow(
        () -> eval(UplcAst.BuiltinFunction.ROTATE_BYTE_STRING, List.of(bs(big), i(1)), G));
  }

  /**
   * (−) End to end through the CEK machine and a cost model folded onto the variant: {@code
   * sha2_256} of 65,537 bytes fails under G and succeeds under C (PlutusV3 at protocol version 10;
   * E bounds it as G does, X56); 65,536 bytes succeed under G.
   */
  @Test
  void theMachineAppliesTheBoundOfTheCostModelsVariant() {
    String atBound = sha2Program(BOUND);
    String aboveBound = sha2Program(BOUND + 1);
    CostModelTemplate c = CostModelTemplate.forLanguageAndProtocol(PlutusLanguage.PLUTUS_V3, 10);
    assertDoesNotThrow(() -> evaluate(atBound, PlutusLanguage.PLUTUS_V3, G), "G at 65,536");
    assertDoesNotThrow(() -> evaluate(aboveBound, PlutusLanguage.PLUTUS_V3, c), "C at 65,537");
    CekMachine.CekException e =
        assertThrows(
            CekMachine.CekException.class,
            () -> evaluate(aboveBound, PlutusLanguage.PLUTUS_V3, G),
            "G at 65,537");
    assertTrue(e.getMessage().contains("ByteString overflow"), e.getMessage());
    assertThrows(
        CekMachine.CekException.class,
        () -> evaluate(aboveBound, PlutusLanguage.PLUTUS_V2, F),
        "F at 65,537");
  }

  private static String sha2Program(int length) {
    return "(program 1.0.0 [(builtin sha2_256) (con bytestring #"
        + HEX.formatHex(bytes(length))
        + ")])";
  }

  private static CekMachine.EvalResult evaluate(
      String source, PlutusLanguage language, CostModelTemplate variant) {
    UplcAst.Program program = UplcParser.toDeBruijn(UplcParser.parse(source));
    return CekMachine.evaluateWithinBudget(program.term(), deployed(language, variant, null));
  }

  private static CostModel deployed(
      PlutusLanguage language, CostModelTemplate variant, ExBudget ceiling) {
    return new CostModel(
        CostModel.fromFlatList(language, CostModelFromFlat.flatten(language, variant), variant),
        ceiling,
        variant);
  }

  // ---- the other ensurableByteString arms -----------------------------------------------------

  /** (±) {@code consByteString 256}: F wraps it to byte 0 (as D does), G refuses it (as E does). */
  @Test
  void consByteString256WrapsUnderFAndFailsUnderG() {
    List<UplcAst.Const> args = List.of(i(256), bs(new byte[] {0x09}));
    assertArrayEquals(
        new byte[] {0x00, 0x09},
        ((UplcAst.Const.ByteStringValue) eval(UplcAst.BuiltinFunction.CONS_BYTESTRING, args, F))
            .bytes());
    assertThrows(
        RuntimeException.class, () -> eval(UplcAst.BuiltinFunction.CONS_BYTESTRING, args, G));
  }

  /** (±) {@code constrData} unlifts its index as a {@code Word64} under F and G. */
  @Test
  void constrDataIndexIsAWord64UnderFAndG() {
    UplcAst.Const nil = new UplcAst.Const.ProtoList(UplcAst.Type.DATA, List.of());
    BigInteger maxWord64 = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);
    for (CostModelTemplate variant : List.of(F, G)) {
      assertThrows(
          RuntimeException.class,
          () -> eval(UplcAst.BuiltinFunction.CONSTR_DATA, List.of(i(-1), nil), variant));
      assertThrows(
          RuntimeException.class,
          () ->
              eval(
                  UplcAst.BuiltinFunction.CONSTR_DATA,
                  List.of(i(maxWord64.add(BigInteger.ONE)), nil),
                  variant));
      assertDoesNotThrow(
          () -> eval(UplcAst.BuiltinFunction.CONSTR_DATA, List.of(i(maxWord64), nil), variant));
    }
  }

  /** (±) {@code bls12_381_G{1,2}_scalarMul} keep the 512-byte scalar bound under F and G. */
  @Test
  void scalarMulKeepsTheScalarBoundUnderFAndG() {
    UplcAst.Const g1 =
        eval(
            UplcAst.BuiltinFunction.BLS12_381_G1_HASH_TO_GROUP,
            List.of(bs(new byte[] {0x00}), bs(DST)),
            E);
    UplcAst.Const g2 =
        eval(
            UplcAst.BuiltinFunction.BLS12_381_G2_HASH_TO_GROUP,
            List.of(bs(new byte[] {0x00}), bs(DST)),
            E);
    BigInteger outOfBound = BigInteger.ONE.shiftLeft(4095);
    for (CostModelTemplate variant : List.of(F, G)) {
      assertThrows(
          RuntimeException.class,
          () ->
              eval(
                  UplcAst.BuiltinFunction.BLS12_381_G1_SCALAR_MUL,
                  List.of(i(outOfBound), g1),
                  variant));
      assertThrows(
          RuntimeException.class,
          () ->
              eval(
                  UplcAst.BuiltinFunction.BLS12_381_G2_SCALAR_MUL,
                  List.of(i(outOfBound), g2),
                  variant));
      assertDoesNotThrow(
          () ->
              eval(
                  UplcAst.BuiltinFunction.BLS12_381_G1_SCALAR_MUL,
                  List.of(i(outOfBound.subtract(BigInteger.ONE)), g1),
                  variant));
    }
  }

  /**
   * (+) No integer bound under F and G ({@code ensurableInteger} is D/E only): an addition of two
   * integers at {@code 2^262143} and a wrapping {@code consByteString} of one succeed.
   */
  @Test
  void integersAreUnboundedUnderFAndG() {
    BigInteger huge = BigInteger.ONE.shiftLeft(262_143);
    for (CostModelTemplate variant : List.of(F, G)) {
      assertEquals(
          i(huge.shiftLeft(1)),
          eval(UplcAst.BuiltinFunction.ADD_INTEGER, List.of(i(huge), i(huge)), variant));
    }
    assertArrayEquals(
        new byte[] {0x09},
        ((UplcAst.Const.ByteStringValue)
                eval(
                    UplcAst.BuiltinFunction.CONS_BYTESTRING,
                    List.of(i(huge.add(BigInteger.valueOf(9))), bs(new byte[0])),
                    F))
            .bytes());
  }

  /** (+) {@code case} on a builtin constant stays available under F and G. */
  @Test
  void caseOnBuiltinConstantsStaysAvailableUnderFAndG() {
    String source = "(program 1.1.0 (case (con bool True) (con integer 0) (con integer 1)))";
    for (CostModelTemplate variant : List.of(F, G)) {
      PlutusLanguage language = variant == G ? PlutusLanguage.PLUTUS_V3 : PlutusLanguage.PLUTUS_V2;
      CekMachine.EvalResult r = evaluate(source, language, variant);
      assertEquals(i(1), ((CekMachine.CekValue.Con) r.value()).value(), variant.name());
    }
  }

  // ---- costs ----------------------------------------------------------------------------------

  /** (+) F folds a vector exactly as D does and G as E does: same shapes, same coefficients. */
  @Test
  void fCostsAsDAndGAsE() {
    assertEquals(D.builtinsResource(), F.builtinsResource());
    assertEquals(E.builtinsResource(), G.builtinsResource());
    for (PlutusLanguage language : List.of(PlutusLanguage.PLUTUS_V1, PlutusLanguage.PLUTUS_V2)) {
      long[] vector = CostModelFromFlat.flatten(language, D);
      assertEquals(
          CostModelFromFlat.reconstructNested(language, vector, D),
          CostModelFromFlat.reconstructNested(language, vector, F),
          language.toString());
    }
    long[] v3 = CostModelFromFlat.flattenVariantE(PlutusLanguage.PLUTUS_V3);
    assertEquals(
        CostModelFromFlat.reconstructNested(PlutusLanguage.PLUTUS_V3, v3, E),
        CostModelFromFlat.reconstructNested(PlutusLanguage.PLUTUS_V3, v3, G));
  }

  /**
   * (±) Under G the cpu cost of {@code divideInteger} and {@code modInteger} has E's {@code
   * above_and_below_diagonal} shape ({@code
   * PlutusCore/Evaluation/Machine/CostingFun/Core.hs:716-722}, {@code run (max size1 size2) (min
   * size1 size2)}): the two argument sizes swapped give the same cpu cost, the cost E gives. Under
   * C (V3 before van Rossem, {@code const_above_diagonal}) they do not, so the comparison
   * discriminates. (Their memory cost is not symmetric in any variant.)
   */
  @Test
  void divideAndModIntegerUnderGCostTheSameWithTheSizesSwapped() {
    CostModelTemplate c = CostModelTemplate.forLanguageAndProtocol(PlutusLanguage.PLUTUS_V3, 10);
    long[] v3 = CostModelFromFlat.flattenVariantE(PlutusLanguage.PLUTUS_V3);
    UplcAst.Const big = i(BigInteger.ONE.shiftLeft(64 * 20));
    UplcAst.Const small = i(7);
    for (UplcAst.BuiltinFunction fn :
        List.of(UplcAst.BuiltinFunction.DIVIDE_INTEGER, UplcAst.BuiltinFunction.MOD_INTEGER)) {
      long gBigSmall = cost(G, v3, fn, big, small).cpu();
      assertEquals(gBigSmall, cost(G, v3, fn, small, big).cpu(), fn + " under G");
      assertEquals(cost(E, v3, fn, small, big), cost(G, v3, fn, small, big), fn + " G costs as E");
      assertNotEquals(
          cost(c, v3, fn, big, small).cpu(), cost(c, v3, fn, small, big).cpu(), fn + " under C");
    }
  }

  private static ExBudget cost(
      CostModelTemplate variant,
      long[] vector,
      UplcAst.BuiltinFunction fn,
      UplcAst.Const x,
      UplcAst.Const y) {
    CostModel model =
        new CostModel(
            CostModel.fromFlatList(PlutusLanguage.PLUTUS_V3, vector, variant), null, variant);
    model.addBuiltinCost(fn, List.of(x, y));
    return model.total();
  }
}
