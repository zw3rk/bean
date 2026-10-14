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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.plutus.uplc.CostModelFromFlat.CostModelTemplate;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * X57: {@code shiftByteString}/{@code rotateByteString} take their amount as an unbounded integer
 * under the semantics variants A, B and C, and as a 64-bit {@code Int} only under D to G.
 *
 * <p><b>The rule.</b> plutus 1.68.0.0 ({@code 0768946c}, the pin's {@code >=1.67}) {@code
 * plutus-core/plutus-core/src/PlutusCore/Default/Builtins.hs:2234-2263}: under {@code ensurable}
 * (D, E; {@code :2767-2772}) the amount is an {@code Int} (an integer outside it fails unlifting,
 * {@code Universe.hs:553-574}), otherwise an {@code IntegerCostedLiterally}, unbounded. {@code
 * PlutusCore/Bitwise.hs:596-631}: a shift whose magnitude is at least the bit length gives all
 * zeros, a rotation is by the amount modulo the bit length. plutus 1.63.0.0 ({@code f92b7d7d}, the
 * relays' cardano-node 11.0.1) has the same ({@code Builtins.hs:2229-2258}, {@code Bitwise.hs}
 * unchanged); plutus 1.62 and earlier took the unbounded amount under every variant; 1.71.0.0
 * ({@code 261766ad}) keys the {@code Int} arm on {@code ensurableByteString} (D to G, {@code
 * :2255-2284}). PlutusV3 has the two builtins from protocol version 10 ({@code
 * plutus-ledger-api/src/PlutusLedgerApi/Common/Versions.hs:340}, {@code batch5} at {@code
 * plominPV}), where it evaluates under C ({@code V3/EvaluationContext.hs:55-59}); the ledger hands
 * plutus its major protocol version (cardano-ledger {@code a8202cd7f3} {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Language.hs:565-577}; {@code :520-532} in the
 * relays' cardano-ledger-conway-1.22.1.0 tree).
 */
final class ShiftRotateAmountVariantTest {

  private static final HexFormat HEX = HexFormat.of();

  /** The bytestring of the conformance cases {@code shiftByteString/case-12..15}: 352 bits. */
  private static final byte[] INPUT =
      HEX.parseHex(
          "33c2f0d68584803b9dc05b3b0b9cbd6683edc0ce742bb09957613e44150205679d3f61a467b25cc758a3b0");

  private static final BigInteger TWO_63 = BigInteger.ONE.shiftLeft(63);

  /** Amounts just outside a 64-bit {@code Int}, and far outside it. */
  private static final List<BigInteger> BEYOND_64_BITS =
      List.of(
          TWO_63,
          TWO_63.negate().subtract(BigInteger.ONE),
          BigInteger.ONE.shiftLeft(200).add(BigInteger.valueOf(5)),
          BigInteger.ONE.shiftLeft(200).add(BigInteger.valueOf(5)).negate());

  /** PlutusV3 at protocol version 10. */
  private static final CostModelTemplate C =
      CostModelTemplate.forLanguageAndProtocol(PlutusLanguage.PLUTUS_V3, 10);

  /** The variants that unlift the amount as an {@code Int}. */
  private static final List<CostModelTemplate> INT_AMOUNT =
      List.of(
          CostModelTemplate.forLanguageAndProtocol(PlutusLanguage.PLUTUS_V2, 11),
          CostModelTemplate.forLanguageAndProtocol(PlutusLanguage.PLUTUS_V3, 11),
          CostModelTemplate.forLanguageAndProtocol(
              PlutusLanguage.PLUTUS_V2, PlutusRules.DIJKSTRA_1_71.protocolVersion(12)),
          CostModelTemplate.forLanguageAndProtocol(
              PlutusLanguage.PLUTUS_V3, PlutusRules.DIJKSTRA_1_71.protocolVersion(12)));

  private static UplcAst.Const bs(byte[] b) {
    return new UplcAst.Const.ByteStringValue(b);
  }

  private static UplcAst.Const i(BigInteger n) {
    return new UplcAst.Const.IntegerValue(n);
  }

  private static byte[] eval(
      UplcAst.BuiltinFunction builtin, BigInteger amount, CostModelTemplate variant) {
    UplcAst.Const result =
        Builtins.evaluateBuiltin(builtin, List.of(bs(INPUT), i(amount)), variant);
    return ((UplcAst.Const.ByteStringValue) result).bytes();
  }

  /**
   * The CIP-123 rotation of {@code INPUT} by {@code amount}, computed on the unsigned big-endian
   * integer it denotes: a positive amount moves bits towards the most significant end.
   */
  private static byte[] rotated(BigInteger amount) {
    int bits = INPUT.length * 8;
    int r = amount.mod(BigInteger.valueOf(bits)).intValueExact();
    BigInteger x = new BigInteger(1, INPUT);
    BigInteger mask = BigInteger.ONE.shiftLeft(bits).subtract(BigInteger.ONE);
    BigInteger y = x.shiftLeft(r).or(x.shiftRight(bits - r)).and(mask);
    byte[] raw = y.toByteArray();
    byte[] out = new byte[INPUT.length];
    int copy = Math.min(raw.length, out.length);
    System.arraycopy(raw, raw.length - copy, out, out.length - copy, copy);
    return out;
  }

  /**
   * (−) Under C an amount beyond 64 bits is an ordinary amount: a shift by it gives all zeros (its
   * magnitude exceeds the 352 bits) and a rotation is by it modulo 352.
   */
  @Test
  void underCAnAmountBeyond64BitsShiftsToZerosAndRotatesModuloTheBitLength() {
    for (BigInteger amount : BEYOND_64_BITS) {
      assertArrayEquals(
          new byte[INPUT.length],
          eval(UplcAst.BuiltinFunction.SHIFT_BYTE_STRING, amount, C),
          "C shift by " + amount);
      assertArrayEquals(
          rotated(amount),
          eval(UplcAst.BuiltinFunction.ROTATE_BYTE_STRING, amount, C),
          "C rotate by " + amount);
    }
  }

  /**
   * (−) End to end through the CEK machine with a cost model folded onto C (PlutusV3 at protocol
   * version 10): {@code shiftByteString} by {@code 2^63} evaluates to zeros.
   */
  @Test
  void theMachineShiftsBy2To63UnderC() {
    String program =
        "(program 1.0.0 [[(builtin shiftByteString) (con bytestring #"
            + HEX.formatHex(INPUT)
            + ")] (con integer "
            + TWO_63
            + ")])";
    UplcAst.Program parsed = UplcParser.toDeBruijn(UplcParser.parse(program));
    CekMachine.EvalResult r =
        CekMachine.evaluateWithinBudget(
            parsed.term(),
            new CostModel(
                CostModel.fromFlatList(
                    PlutusLanguage.PLUTUS_V3,
                    CostModelFromFlat.flatten(PlutusLanguage.PLUTUS_V3, C),
                    C),
                null,
                C));
    assertTrue(
        r.value() instanceof CekMachine.CekValue.Con(UplcAst.Const.ByteStringValue(var bytes))
            && java.util.Arrays.equals(bytes, new byte[INPUT.length]),
        () -> "C shift by 2^63 evaluated to " + r.value());
  }

  /**
   * (+) Under D, E, F and G an amount beyond 64 bits still fails the evaluation, for both builtins,
   * as the conformance cases {@code shiftByteString/case-13, case-15} and {@code
   * rotateByteString/case-16, case-18} expect.
   */
  @Test
  void underDToGAnAmountBeyond64BitsStillFails() {
    for (CostModelTemplate variant : INT_AMOUNT) {
      for (BigInteger amount : BEYOND_64_BITS) {
        for (UplcAst.BuiltinFunction builtin :
            List.of(
                UplcAst.BuiltinFunction.SHIFT_BYTE_STRING,
                UplcAst.BuiltinFunction.ROTATE_BYTE_STRING)) {
          RuntimeException e =
              assertThrows(
                  RuntimeException.class,
                  () -> eval(builtin, amount, variant),
                  variant + " " + builtin + " by " + amount);
          assertTrue(e.getMessage().contains("64-bit"), e.getMessage());
        }
      }
    }
  }

  /**
   * (+) Within 64 bits C and E agree with each other and with the conformance cases: a shift by
   * {@code 2^63 - 1} or {@code -2^63} gives zeros, a rotation by {@code 2^63 - 1} gives {@code
   * rotateByteString/case-15}'s result, by {@code -2^63} {@code case-17}'s.
   */
  @Test
  void within64BitsCAndEAgreeWithTheConformanceCases() {
    BigInteger max = TWO_63.subtract(BigInteger.ONE);
    BigInteger min = TWO_63.negate();
    CostModelTemplate e = CostModelTemplate.forLanguageAndProtocol(PlutusLanguage.PLUTUS_V3, 11);
    for (CostModelTemplate variant : List.of(C, e)) {
      assertArrayEquals(
          new byte[INPUT.length], eval(UplcAst.BuiltinFunction.SHIFT_BYTE_STRING, max, variant));
      assertArrayEquals(
          new byte[INPUT.length], eval(UplcAst.BuiltinFunction.SHIFT_BYTE_STRING, min, variant));
      assertArrayEquals(
          HEX.parseHex(
              "41f6e0673a15d84cabb09f220a8102b3ce9fb0d233d92e63ac51d819e1786b42c2401dcee02d9d85ce5eb3"),
          eval(UplcAst.BuiltinFunction.ROTATE_BYTE_STRING, max, variant));
      assertArrayEquals(
          HEX.parseHex(
              "44150205679d3f61a467b25cc758a3b033c2f0d68584803b9dc05b3b0b9cbd6683edc0ce742bb09957613e"),
          eval(UplcAst.BuiltinFunction.ROTATE_BYTE_STRING, min, variant));
      assertArrayEquals(
          rotated(max), eval(UplcAst.BuiltinFunction.ROTATE_BYTE_STRING, max, variant));
    }
  }
}
