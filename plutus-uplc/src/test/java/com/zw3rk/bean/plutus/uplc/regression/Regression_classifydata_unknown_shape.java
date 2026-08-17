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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.plutus.uplc.CekMachine;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import java.math.BigInteger;
import org.junit.jupiter.api.Test;

/**
 * BEAN-AR-20260818-06 (half 2) — {@code BuiltinCbor.classifyData}, driven through the live {@code
 * CHOOSE_DATA} CEK path, must fail loudly on a CBOR shape that is not one of the five Plutus {@code
 * Data} constructors, instead of silently defaulting to the integer branch (4).
 *
 * <p>A {@code Data} literal's CBOR shape is not validated when bean parses/flat-decodes it (a
 * {@code con data #<hex>} constant just stores the raw bytes — see {@code
 * UplcFlatDecoder.decodeConstValue}'s {@code DATA} case and {@code UplcParser.parseDataValue}), so
 * a crafted script can drive a genuinely malformed byte sequence — CBOR major type 3 (text string)
 * or major type 7 (bool/float/simple), or an unrecognised major-type-6 tag — into {@code
 * chooseData}'s classifier. None of these shapes is reachable for a well-formed Plutus {@code Data}
 * value: the classifier already correctly handles all five real shapes (Constr via tag
 * 121-127/1280-1400/102, Map via major type 5, List via major type 4, Integer via major type 0/1
 * and bignum tags 2/3, ByteString via major type 2; see {@link Regression_choosedata_bignum}), and
 * bean's own {@code Data} encoders (constrData/mapData/listData/iData/bData, ScriptDataBuilder)
 * never emit major type 3 or 7.
 *
 * <p>Upstream confirms this independently: {@code IntersectMBO/plutus@252301cbb76fab8b764f26338e9c0
 * 682275b05a4} {@code plutus-core/plutus-core/src/PlutusCore/Data.hs} — {@code decodeData}
 * (:194-208, dispatch on {@code CBOR.peekTokenType}) has no branch for a bool/float/text-string
 * token and falls through to {@code t -> fail ("Unrecognized value of type " ++ show t)}; {@code
 * decodeConstr} (:270-286) falls through to {@code t -> fail ("Unrecognized tag " ++ show t)} for
 * any tag other than 102/121-127/1280-1400. And {@code Data}'s {@code Flat} instance is derived
 * {@code via FlatViaSerialise} ({@code PlutusCore/FlatInstances.hs:126}), so upstream runs this
 * exact validating CBOR decode the moment a {@code con data #<hex>} literal is flat-decoded — a
 * malformed literal fails the whole script's decode, well before evaluation. Either way (decode-time
 * upstream, eval-time here) the outcome is the same: an unrecognised Data shape is never silently
 * treated as an integer.
 */
class Regression_classifydata_unknown_shape {

  private static UplcAst.Term apply(UplcAst.Term fn, UplcAst.Const arg) {
    return new UplcAst.Term.Apply(fn, new UplcAst.Term.Constant(arg));
  }

  private static UplcAst.Const intConst(int n) {
    return new UplcAst.Const.IntegerValue(BigInteger.valueOf(n));
  }

  /** {@code (force chooseData) data 1 2 3 4 5} — same branch sentinels as the bignum regression. */
  private static UplcAst.Term chooseDataTerm(byte[] dataCbor) {
    UplcAst.Term term = new UplcAst.Term.Force(new UplcAst.Term.Builtin(36)); // CHOOSE_DATA
    term = apply(term, new UplcAst.Const.DataValue(dataCbor));
    term = apply(term, intConst(1)); // fConstr
    term = apply(term, intConst(2)); // fMap
    term = apply(term, intConst(3)); // fList
    term = apply(term, intConst(4)); // fInteger
    term = apply(term, intConst(5)); // fByteString
    return term;
  }

  // ── The bug: an unrecognised shape must fail loudly, never default to the Integer branch ────

  @Test
  void textStringMajorTypeFailsEvaluation() {
    // major type 3 (text string) — 0x61 0x61 = the 1-char text string "a". Never a valid Data shape.
    UplcAst.Term term = chooseDataTerm(new byte[] {0x61, 0x61});
    assertThrows(
        CekMachine.CekException.class,
        () -> CekMachine.evaluate(term),
        "CBOR major type 3 (text string) is not a Plutus Data shape and must fail evaluation, not"
            + " silently select the Integer branch");
  }

  @Test
  void boolMajorTypeFailsEvaluation() {
    // major type 7, additional 21 = CBOR `true`. Never a valid Data shape.
    UplcAst.Term term = chooseDataTerm(new byte[] {(byte) 0xf5});
    assertThrows(
        CekMachine.CekException.class,
        () -> CekMachine.evaluate(term),
        "CBOR major type 7 (bool/float/simple) is not a Plutus Data shape and must fail"
            + " evaluation");
  }

  @Test
  void unrecognisedTagFailsEvaluation() {
    // major type 6, tag 999 (0xd9 0x03 0xe7) — not a Constr tag range and not the bignum tags 2/3.
    UplcAst.Term term = chooseDataTerm(new byte[] {(byte) 0xd9, 0x03, (byte) 0xe7});
    assertThrows(
        CekMachine.CekException.class,
        () -> CekMachine.evaluate(term),
        "an unrecognised CBOR tag under major type 6 is not a Plutus Data shape and must fail"
            + " evaluation");
  }

  @Test
  void emptyCborFailsEvaluation() {
    UplcAst.Term term = chooseDataTerm(new byte[0]);
    assertThrows(
        CekMachine.CekException.class,
        () -> CekMachine.evaluate(term),
        "empty CBOR is not a valid Data encoding and must fail evaluation");
  }

  // ── The correct case: every real Data shape still routes to its correct branch ──────────────

  @Test
  void allFiveRealShapesStillSelectCorrectBranch() {
    assertBranch(1, new byte[] {(byte) 0xd8, 0x79, (byte) 0x80}, "Constr");
    assertBranch(2, new byte[] {(byte) 0xa0}, "Map");
    assertBranch(3, new byte[] {(byte) 0x80}, "List");
    assertBranch(4, new byte[] {0x01}, "Integer (native width)");
    assertBranch(
        4,
        new byte[] {
          (byte) 0xc2, 0x58, 0x1b, 0x07, 0x78, 0x24, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
          0, 0, 0, 0, 0, 0, 0
        },
        "Integer (bignum tag 2)");
    assertBranch(5, new byte[] {0x41, (byte) 0xff}, "ByteString");
  }

  private static void assertBranch(int expected, byte[] dataCbor, String label) {
    CekMachine.CekValue result = CekMachine.evaluate(chooseDataTerm(dataCbor));
    if (result instanceof CekMachine.CekValue.Con(UplcAst.Const.IntegerValue(BigInteger n))) {
      assertEquals(expected, n.intValueExact(), label + " must select branch " + expected);
    } else {
      throw new AssertionError("chooseData did not return an integer branch: " + result);
    }
  }
}
