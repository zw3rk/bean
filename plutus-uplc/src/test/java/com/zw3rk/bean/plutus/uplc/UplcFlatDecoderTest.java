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
    UplcAst.Program orig =
        new UplcAst.Program(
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
    UplcAst.Program orig =
        new UplcAst.Program(
            new UplcAst.Version(1, 0, 0),
            new UplcAst.Term.Constant(new UplcAst.Const.BoolValue(true)));

    byte[] flat = UplcFlatEncoder.encode(orig);
    UplcAst.Program decoded = UplcFlatDecoder.decode(flat);

    assertInstanceOf(UplcAst.Term.Constant.class, decoded.term());
    assertTrue(
        ((UplcAst.Const.BoolValue) ((UplcAst.Term.Constant) decoded.term()).value()).value());
  }

  @Test
  void roundtripLambda() {
    // (program 1.0.0 (lam x x))
    UplcAst.Program orig =
        new UplcAst.Program(
            new UplcAst.Version(1, 0, 0),
            new UplcAst.Term.Lambda(
                UplcAst.Name.deBruijn(0), new UplcAst.Term.Variable(UplcAst.Name.deBruijn(1))));

    byte[] flat = UplcFlatEncoder.encode(orig);
    UplcAst.Program decoded = UplcFlatDecoder.decode(flat);

    assertInstanceOf(UplcAst.Term.Lambda.class, decoded.term());
  }

  @Test
  void roundtripDelayForce() {
    // (program 1.0.0 (force (delay (con integer 0))))
    UplcAst.Program orig =
        new UplcAst.Program(
            new UplcAst.Version(1, 0, 0),
            new UplcAst.Term.Force(
                new UplcAst.Term.Delay(
                    new UplcAst.Term.Constant(new UplcAst.Const.IntegerValue(BigInteger.ZERO)))));

    byte[] flat = UplcFlatEncoder.encode(orig);
    UplcAst.Program decoded = UplcFlatDecoder.decode(flat);

    assertInstanceOf(UplcAst.Term.Force.class, decoded.term());
    assertInstanceOf(UplcAst.Term.Delay.class, ((UplcAst.Term.Force) decoded.term()).term());
  }

  @Test
  void roundtripBuiltin() {
    // (program 1.0.0 (builtin addInteger))
    UplcAst.Program orig =
        new UplcAst.Program(
            new UplcAst.Version(1, 0, 0), new UplcAst.Term.Builtin(0)); // ADD_INTEGER

    byte[] flat = UplcFlatEncoder.encode(orig);
    UplcAst.Program decoded = UplcFlatDecoder.decode(flat);

    assertInstanceOf(UplcAst.Term.Builtin.class, decoded.term());
    assertEquals(0, ((UplcAst.Term.Builtin) decoded.term()).index());
  }

  @Test
  void roundtripApplication() {
    // (program 1.0.0 [(builtin addInteger) (con integer 1) (con integer 2)])
    UplcAst.Program orig =
        new UplcAst.Program(
            new UplcAst.Version(1, 0, 0),
            new UplcAst.Term.Apply(
                new UplcAst.Term.Apply(
                    new UplcAst.Term.Builtin(0),
                    new UplcAst.Term.Constant(new UplcAst.Const.IntegerValue(BigInteger.ONE))),
                new UplcAst.Term.Constant(new UplcAst.Const.IntegerValue(BigInteger.valueOf(2)))));

    byte[] flat = UplcFlatEncoder.encode(orig);
    UplcAst.Program decoded = UplcFlatDecoder.decode(flat);

    // Evaluate both — should produce same result
    CekMachine.EvalResult origResult = CekMachine.evaluateWithBudget(orig.term());
    CekMachine.EvalResult decResult = CekMachine.evaluateWithBudget(decoded.term());

    assertInstanceOf(CekMachine.CekValue.Con.class, origResult.value());
    assertInstanceOf(CekMachine.CekValue.Con.class, decResult.value());
    UplcAst.Const origVal = ((CekMachine.CekValue.Con) origResult.value()).value();
    UplcAst.Const decVal = ((CekMachine.CekValue.Con) decResult.value()).value();
    assertEquals(BigInteger.valueOf(3), ((UplcAst.Const.IntegerValue) origVal).value());
    assertEquals(origVal, decVal);
  }

  @Test
  void roundtripConstr() {
    // (program 1.1.0 (constr 0 (con integer 1) (con integer 2)))
    // Constr is a sums-of-products term, so it requires 1.1.0 — the fixture said 1.0.0, which the
    // node rejects at script deserialization (see Regression_flat_constr_case_version_gate).
    UplcAst.Program orig =
        new UplcAst.Program(
            new UplcAst.Version(1, 1, 0),
            new UplcAst.Term.Constr(
                java.math.BigInteger.ZERO,
                List.of(
                    new UplcAst.Term.Constant(new UplcAst.Const.IntegerValue(BigInteger.ONE)),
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
    UplcAst.Program orig =
        new UplcAst.Program(
            new UplcAst.Version(1, 1, 0),
            new UplcAst.Term.Constant(
                new UplcAst.Const.ProtoArray(
                    List.of(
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
    UplcAst.Program orig =
        new UplcAst.Program(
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
    UplcAst.Program orig =
        new UplcAst.Program(
            new UplcAst.Version(1, 0, 0),
            new UplcAst.Term.Constant(
                new UplcAst.Const.ByteStringValue(new byte[] {0x01, 0x02, 0x03})));

    byte[] flat = UplcFlatEncoder.encode(orig);
    UplcAst.Program decoded = UplcFlatDecoder.decode(flat);

    assertInstanceOf(UplcAst.Term.Constant.class, decoded.term());
    UplcAst.Const val = ((UplcAst.Term.Constant) decoded.term()).value();
    assertInstanceOf(UplcAst.Const.ByteStringValue.class, val);
    assertArrayEquals(new byte[] {0x01, 0x02, 0x03}, ((UplcAst.Const.ByteStringValue) val).bytes());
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

  // C-HIGH-02 / P-FLAT: FlatReader.readNatural() once accumulated with a multiply per chunk, O(n^2)
  // in the literal's length, and a 4096-bit cap bounded that. Upstream has no cap (dUnsigned on
  // Integer), so the cap false-rejected legal literals. Inverted by owner decision (2026-09-26):
  // the natural is now built in linear time and bounded only by the script's own bytes.

  @Test
  void integerConstantWithALongContinuationRunDecodesAsUpstreamDoes() {
    // A "run of more=1 continuation bits" is exactly what a huge integer LITERAL looks like on
    // the wire: each 8-bit chunk is 1 continuation bit + 7 payload bits. 2^5000 needs ~715 such
    // chunks. Upstream decodes it; so must bean.
    UplcAst.Program huge =
        new UplcAst.Program(
            new UplcAst.Version(1, 0, 0),
            new UplcAst.Term.Constant(new UplcAst.Const.IntegerValue(BigInteger.TWO.pow(5000))));
    byte[] flat = UplcFlatEncoder.encode(huge);

    UplcAst.Program decoded = UplcFlatDecoder.decode(flat);
    UplcAst.Const c = ((UplcAst.Term.Constant) decoded.term()).value();
    assertEquals(BigInteger.TWO.pow(5000), ((UplcAst.Const.IntegerValue) c).value());
  }

  @Test
  void largeButLegalIntegersStillDecode() {
    // Real Plutus programs do carry large integer literals (hashes-as-integers, packed values,
    // BLS scalars). The cap must not reject anything a real script could legally contain.
    for (BigInteger n :
        List.of(
            BigInteger.TWO.pow(80),
            BigInteger.TWO.pow(80).negate(),
            BigInteger.TWO.pow(256),
            BigInteger.TWO.pow(256).negate())) {
      UplcAst.Program orig =
          new UplcAst.Program(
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
      UplcAst.Program orig =
          new UplcAst.Program(
              new UplcAst.Version(1, 0, 0),
              new UplcAst.Term.Constant(new UplcAst.Const.IntegerValue(n)));
      UplcAst.Program decoded = UplcFlatDecoder.decode(UplcFlatEncoder.encode(orig));
      UplcAst.Const c = ((UplcAst.Term.Constant) decoded.term()).value();
      assertEquals(n, ((UplcAst.Const.IntegerValue) c).value());
    }
  }

  // ---- readBits multi-bit equivalence (NDC lane 1, step 4) ----

  private static final class Bits {
    final java.lang.reflect.Constructor<?> ctor;
    final java.lang.reflect.Method readBits;
    final java.lang.reflect.Method readBit;
    final java.lang.reflect.Method readFiller;
    final java.lang.reflect.Field next;
    final java.lang.reflect.Field accBits;

    Bits() throws Exception {
      Class<?> flatReader =
          Class.forName("com.zw3rk.bean.plutus.uplc.UplcFlatDecoder$FlatReader");
      ctor = flatReader.getDeclaredConstructor(byte[].class);
      ctor.setAccessible(true);
      readBits = flatReader.getDeclaredMethod("readBits", int.class);
      readBit = flatReader.getDeclaredMethod("readBit");
      readFiller = flatReader.getDeclaredMethod("readFiller");
      next = flatReader.getDeclaredField("next");
      accBits = flatReader.getDeclaredField("accBits");
      readBits.setAccessible(true);
      readBit.setAccessible(true);
      readFiller.setAccessible(true);
      next.setAccessible(true);
      accBits.setAccessible(true);
    }

    Object reader(byte[] buf) throws Exception {
      return ctor.newInstance((Object) buf);
    }

    /** Logical cursor in bits: bytes loaded into the accumulator minus bits still buffered. */
    int pos(Object r) throws Exception {
      return next.getInt(r) * 8 - accBits.getInt(r);
    }
  }

  @Test
  void readBitsMatchesBitByBitAcrossAllPatternsAndOffsets() throws Exception {
    Bits b = new Bits();
    byte[] tail = new byte[] {(byte) 0xA5, 0x5A, (byte) 0x3C, (byte) 0xC3, 0x77, 0x1E};
    for (int pattern = 0; pattern < 256; pattern++) {
      for (int used = 0; used < 8; used++) {
        for (int n = 1; n <= 8; n++) {
          byte[] buf = new byte[2 + tail.length];
          buf[0] = (byte) pattern;
          buf[1] = (byte) pattern;
          System.arraycopy(tail, 0, buf, 2, tail.length);
          Object multi = b.reader(buf.clone());
          Object single = b.reader(buf.clone());
          for (int i = 0; i < used; i++) {
            assertEquals(b.readBit.invoke(single), b.readBit.invoke(multi));
          }
          int vMulti = (int) b.readBits.invoke(multi, n);
          int vSingle = 0;
          for (int i = 0; i < n; i++) {
            vSingle = (vSingle << 1) | (int) b.readBit.invoke(single);
          }
          assertEquals(
              vSingle, vMulti, String.format("pattern %02x used %d n %d", pattern, used, n));
          assertEquals(b.pos(single), b.pos(multi), "cursor must agree afterwards");
        }
      }
    }
  }

  @Test
  void readBitsTruncationMatchesBitByBit() throws Exception {
    Bits b = new Bits();
    // The reader consumes whole bytes: a buffer of `bytes` bytes offers `bytes * 8` bits. A read
    // of n bits after `used` setup bits succeeds exactly when used + n <= bytes * 8, and both
    // implementations must fail identically past that boundary.
    for (int bytes = 0; bytes <= 2; bytes++) {
      for (int used = 0; used < 8; used++) {
        for (int n = 1; n <= 8; n++) {
          int available = bytes * 8;
          if (used > available) {
            continue; // the setup itself would truncate; readBit's own (unchanged) path
          }
          byte[] buf = new byte[bytes];
          java.util.Arrays.fill(buf, (byte) 0xA5);
          Object multi = b.reader(buf.clone());
          Object single = b.reader(buf.clone());
          for (int i = 0; i < used; i++) {
            b.readBit.invoke(multi);
            b.readBit.invoke(single);
          }
          boolean fits = used + n <= available;
          if (fits) {
            int vMulti = (int) b.readBits.invoke(multi, n);
            int vSingle = 0;
            for (int i = 0; i < n; i++) {
              vSingle = (vSingle << 1) | (int) b.readBit.invoke(single);
            }
            assertEquals(vSingle, vMulti, "bytes " + bytes + " used " + used + " n " + n);
          } else {
            final Object m = multi;
            final int bits = n;
            Throwable tMulti = catchInvoke(() -> b.readBits.invoke(m, bits));
            Throwable tSingle = null;
            try {
              for (int i = 0; i < n; i++) {
                b.readBit.invoke(single);
              }
            } catch (java.lang.reflect.InvocationTargetException e) {
              tSingle = e.getCause();
            }
            assertTrue(
                tMulti != null,
                "multi-bit read must fail past the end: bytes "
                    + bytes
                    + " used "
                    + used
                    + " n "
                    + n);
            assertTrue(tSingle != null, "bit-by-bit read must fail past the end");
            assertEquals(tSingle.getClass(), tMulti.getClass(), "same failure stage");
            assertEquals(tSingle.getMessage(), tMulti.getMessage(), "same failure message");
            assertFalse(
                tMulti instanceof UplcFlatDecoder.Phase2DecodeFailure,
                "truncation is not a phase-2 decode failure");
          }
        }
      }
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static Throwable catchInvoke(ThrowingRunnable r) {
    try {
      r.run();
    } catch (java.lang.reflect.InvocationTargetException e) {
      return e.getCause();
    } catch (Exception e) {
      return e;
    }
    return null;
  }

  @Test
  void readFillerStillConsumesZeroStarOne() throws Exception {
    Bits b = new Bits();
    // 11 zero bits then a one bit: filler consumes 12 bits, landing mid-byte.
    Object r = b.reader(new byte[] {0x00, 0x10});
    b.readFiller.invoke(r);
    assertEquals(12, b.pos(r), "filler must consume 0*1");
  }
}
