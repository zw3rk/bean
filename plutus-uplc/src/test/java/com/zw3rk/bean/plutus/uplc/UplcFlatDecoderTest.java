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

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigInteger;
import java.util.List;
import org.junit.jupiter.api.Test;

class UplcFlatDecoderTest {

  @Test
  void roundtripInteger() {
    // (program 1.0.0 (con integer 42))
    UplcAst.Program orig = new UplcAst.Program(
        new UplcAst.Version(1, 0, 0),
        new UplcAst.Term.Constant(new UplcAst.Const.IntegerValue(BigInteger.valueOf(42))));

    byte[] flat = UplcFlatEncoder.encode(orig);
    UplcAst.Program decoded = UplcFlatDecoder.decode(flat);

    assertEquals(orig.version(), decoded.version());
    assertInstanceOf(UplcAst.Term.Constant.class, decoded.term());
    UplcAst.Const c = ((UplcAst.Term.Constant) decoded.term()).value();
    assertInstanceOf(UplcAst.Const.IntegerValue.class, c);
    assertEquals(BigInteger.valueOf(42), ((UplcAst.Const.IntegerValue) c).value());
  }

  @Test
  void roundtripBool() {
    // (program 1.0.0 (con bool True))
    UplcAst.Program orig = new UplcAst.Program(
        new UplcAst.Version(1, 0, 0),
        new UplcAst.Term.Constant(new UplcAst.Const.BoolValue(true)));

    byte[] flat = UplcFlatEncoder.encode(orig);
    UplcAst.Program decoded = UplcFlatDecoder.decode(flat);

    assertInstanceOf(UplcAst.Term.Constant.class, decoded.term());
    assertTrue(((UplcAst.Const.BoolValue)
        ((UplcAst.Term.Constant) decoded.term()).value()).value());
  }

  @Test
  void roundtripLambda() {
    // (program 1.0.0 (lam x x))
    UplcAst.Program orig = new UplcAst.Program(
        new UplcAst.Version(1, 0, 0),
        new UplcAst.Term.Lambda(
            UplcAst.Name.deBruijn(0),
            new UplcAst.Term.Variable(UplcAst.Name.deBruijn(1))));

    byte[] flat = UplcFlatEncoder.encode(orig);
    UplcAst.Program decoded = UplcFlatDecoder.decode(flat);

    assertInstanceOf(UplcAst.Term.Lambda.class, decoded.term());
  }

  @Test
  void roundtripDelayForce() {
    // (program 1.0.0 (force (delay (con integer 0))))
    UplcAst.Program orig = new UplcAst.Program(
        new UplcAst.Version(1, 0, 0),
        new UplcAst.Term.Force(
            new UplcAst.Term.Delay(
                new UplcAst.Term.Constant(
                    new UplcAst.Const.IntegerValue(BigInteger.ZERO)))));

    byte[] flat = UplcFlatEncoder.encode(orig);
    UplcAst.Program decoded = UplcFlatDecoder.decode(flat);

    assertInstanceOf(UplcAst.Term.Force.class, decoded.term());
    assertInstanceOf(UplcAst.Term.Delay.class,
        ((UplcAst.Term.Force) decoded.term()).term());
  }

  @Test
  void roundtripBuiltin() {
    // (program 1.0.0 (builtin addInteger))
    UplcAst.Program orig = new UplcAst.Program(
        new UplcAst.Version(1, 0, 0),
        new UplcAst.Term.Builtin(0)); // ADD_INTEGER

    byte[] flat = UplcFlatEncoder.encode(orig);
    UplcAst.Program decoded = UplcFlatDecoder.decode(flat);

    assertInstanceOf(UplcAst.Term.Builtin.class, decoded.term());
    assertEquals(0, ((UplcAst.Term.Builtin) decoded.term()).index());
  }

  @Test
  void roundtripApplication() {
    // (program 1.0.0 [(builtin addInteger) (con integer 1) (con integer 2)])
    UplcAst.Program orig = new UplcAst.Program(
        new UplcAst.Version(1, 0, 0),
        new UplcAst.Term.Apply(
            new UplcAst.Term.Apply(
                new UplcAst.Term.Builtin(0),
                new UplcAst.Term.Constant(
                    new UplcAst.Const.IntegerValue(BigInteger.ONE))),
            new UplcAst.Term.Constant(
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(2)))));

    byte[] flat = UplcFlatEncoder.encode(orig);
    UplcAst.Program decoded = UplcFlatDecoder.decode(flat);

    // Evaluate both — should produce same result
    CekMachine.EvalResult origResult = CekMachine.evaluateWithBudget(orig.term());
    CekMachine.EvalResult decResult = CekMachine.evaluateWithBudget(decoded.term());

    assertInstanceOf(CekMachine.CekValue.Con.class, origResult.value());
    assertInstanceOf(CekMachine.CekValue.Con.class, decResult.value());
    UplcAst.Const origVal = ((CekMachine.CekValue.Con) origResult.value()).value();
    UplcAst.Const decVal = ((CekMachine.CekValue.Con) decResult.value()).value();
    assertEquals(BigInteger.valueOf(3),
        ((UplcAst.Const.IntegerValue) origVal).value());
    assertEquals(origVal, decVal);
  }

  @Test
  void roundtripConstr() {
    // (program 1.1.0 (constr 0 (con integer 1) (con integer 2)))
    // Constr is a sums-of-products term, so it requires 1.1.0 — the fixture said 1.0.0, which the
    // node rejects at script deserialization (see Regression_flat_constr_case_version_gate).
    UplcAst.Program orig = new UplcAst.Program(
        new UplcAst.Version(1, 1, 0),
        new UplcAst.Term.Constr(java.math.BigInteger.ZERO, List.of(
            new UplcAst.Term.Constant(
                new UplcAst.Const.IntegerValue(BigInteger.ONE)),
            new UplcAst.Term.Constant(
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(2))))));

    byte[] flat = UplcFlatEncoder.encode(orig);
    UplcAst.Program decoded = UplcFlatDecoder.decode(flat);

    assertInstanceOf(UplcAst.Term.Constr.class, decoded.term());
    UplcAst.Term.Constr c = (UplcAst.Term.Constr) decoded.term();
    assertEquals(java.math.BigInteger.ZERO, c.tag());
    assertEquals(2, c.fields().size());
  }

  @Test
  void roundtripArray() {
    // (program 1.1.0 (con (array integer) [1,2,3])) — Array (CIP-138) round-trips
    // as a distinct constant type, not collapsed to a list.
    UplcAst.Program orig = new UplcAst.Program(
        new UplcAst.Version(1, 1, 0),
        new UplcAst.Term.Constant(new UplcAst.Const.ProtoArray(List.of(
            new UplcAst.Const.IntegerValue(BigInteger.ONE),
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(2)),
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(3))))));

    UplcAst.Program decoded = UplcFlatDecoder.decode(UplcFlatEncoder.encode(orig));

    var con = (UplcAst.Term.Constant) decoded.term();
    assertInstanceOf(UplcAst.Const.ProtoArray.class, con.value());
    assertEquals(3, ((UplcAst.Const.ProtoArray) con.value()).elements().size());
  }

  @Test
  void roundtripValue() {
    // (con value [(#aa, [(#aa, 100)])]) — CIP-153 Value round-trips.
    var inner = new java.util.TreeMap<String, java.util.SortedMap<String, BigInteger>>();
    var tokens = new java.util.TreeMap<String, BigInteger>();
    tokens.put("aa", BigInteger.valueOf(100));
    inner.put("aa", tokens);
    UplcAst.Program orig = new UplcAst.Program(
        new UplcAst.Version(1, 0, 0),
        new UplcAst.Term.Constant(new UplcAst.Const.ValueValue(inner)));

    UplcAst.Program decoded = UplcFlatDecoder.decode(UplcFlatEncoder.encode(orig));

    var con = (UplcAst.Term.Constant) decoded.term();
    assertInstanceOf(UplcAst.Const.ValueValue.class, con.value());
    assertEquals(orig.term(), decoded.term());
  }

  @Test
  void roundtripBytestring() {
    // (program 1.0.0 (con bytestring #deadbeef))
    UplcAst.Program orig = new UplcAst.Program(
        new UplcAst.Version(1, 0, 0),
        new UplcAst.Term.Constant(
            new UplcAst.Const.ByteStringValue(new byte[]{0x01, 0x02, 0x03})));

    byte[] flat = UplcFlatEncoder.encode(orig);
    UplcAst.Program decoded = UplcFlatDecoder.decode(flat);

    assertInstanceOf(UplcAst.Term.Constant.class, decoded.term());
    UplcAst.Const val = ((UplcAst.Term.Constant) decoded.term()).value();
    assertInstanceOf(UplcAst.Const.ByteStringValue.class, val);
    assertArrayEquals(new byte[]{0x01, 0x02, 0x03},
        ((UplcAst.Const.ByteStringValue) val).bytes());
  }

  @Test
  void alwaysTrueValidatorRoundtrip() {
    // The always-true spending validator from Phase2ValidatorTest:
    //   (lam d (lam r (lam ctx (con bool True))))
    // Parse textually, encode to flat, decode from flat, evaluate
    String text = "(program 1.0.0 (lam d (lam r (lam ctx (con bool True)))))";
    UplcAst.Program textProg = UplcParser.parse(text);
    textProg = UplcParser.toDeBruijn(textProg);

    byte[] flat = UplcFlatEncoder.encode(textProg);
    UplcAst.Program flatProg = UplcFlatDecoder.decode(flat);

    // Evaluate both — should produce same result
    CekMachine.EvalResult textResult = CekMachine.evaluateWithBudget(textProg.term());
    CekMachine.EvalResult flatResult = CekMachine.evaluateWithBudget(flatProg.term());

    // Both should be Delayed lambdas
    assertInstanceOf(CekMachine.CekValue.Delayed.class, textResult.value());
    assertInstanceOf(CekMachine.CekValue.Delayed.class, flatResult.value());
  }

  // C-HIGH-02: FlatReader.readNatural() accumulated an UNBOUNDED BigInteger — decodeZigzag (the
  // INTEGER constant path) calls it directly with no cap, so a crafted run of continuation bits
  // forced arbitrarily large allocation + O(n) big-integer work before any bound applied.

  @Test
  void integerConstantWithUnboundedContinuationRunIsRejected() {
    // A "run of more=1 continuation bits" is exactly what a huge integer LITERAL looks like on
    // the wire: each 8-bit chunk is 1 continuation bit + 7 payload bits. 2^5000 needs ~715 such
    // chunks (~5000 continuation bits) — comfortably past the 4096-bit cap (586 chunks) — so with
    // the cap in place this must fail closed deterministically instead of building a
    // multi-hundred-byte (and, unbounded, attacker-scalable) BigInteger.
    UplcAst.Program huge = new UplcAst.Program(
        new UplcAst.Version(1, 0, 0),
        new UplcAst.Term.Constant(
            new UplcAst.Const.IntegerValue(BigInteger.TWO.pow(5000))));
    byte[] flat = UplcFlatEncoder.encode(huge);

    IllegalArgumentException ex =
        assertThrows(IllegalArgumentException.class, () -> UplcFlatDecoder.decode(flat));
    assertTrue(ex.getMessage().contains("exceeds"), ex.getMessage());
  }

  @Test
  void largeButLegalIntegersStillDecode() {
    // Real Plutus programs do carry large integer literals (hashes-as-integers, packed values,
    // BLS scalars). The cap must not reject anything a real script could legally contain.
    for (BigInteger n : List.of(
        BigInteger.TWO.pow(80),
        BigInteger.TWO.pow(80).negate(),
        BigInteger.TWO.pow(256),
        BigInteger.TWO.pow(256).negate())) {
      UplcAst.Program orig = new UplcAst.Program(
          new UplcAst.Version(1, 0, 0),
          new UplcAst.Term.Constant(new UplcAst.Const.IntegerValue(n)));
      UplcAst.Program decoded = UplcFlatDecoder.decode(UplcFlatEncoder.encode(orig));
      UplcAst.Const c = ((UplcAst.Term.Constant) decoded.term()).value();
      assertEquals(n, ((UplcAst.Const.IntegerValue) c).value());
    }
  }

  @Test
  void integerAtTheCip133MsmScalarBoundaryStillDecodes() {
    // The 4096-bit cap is sized to exactly admit BuiltinBls's CIP-133 multi-scalar-mul scalar
    // range [-2^4095, 2^4095-1] — the widest signed integer literal any real on-chain builtin
    // needs. Both extremes zigzag-encode to a 4096-bit natural, i.e. the largest legal value —
    // this must NOT be rejected by the C-HIGH-02 fix.
    BigInteger max = BigInteger.ONE.shiftLeft(4095).subtract(BigInteger.ONE);
    BigInteger min = BigInteger.ONE.shiftLeft(4095).negate();
    for (BigInteger n : List.of(max, min)) {
      UplcAst.Program orig = new UplcAst.Program(
          new UplcAst.Version(1, 0, 0),
          new UplcAst.Term.Constant(new UplcAst.Const.IntegerValue(n)));
      UplcAst.Program decoded = UplcFlatDecoder.decode(UplcFlatEncoder.encode(orig));
      UplcAst.Const c = ((UplcAst.Term.Constant) decoded.term()).value();
      assertEquals(n, ((UplcAst.Const.IntegerValue) c).value());
    }
  }
}
