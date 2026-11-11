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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Lane {@code turbo100/flat-and-ast}: the flat-decoder fast paths and the iterative term/type/value
 * decoders.
 *
 * <ul>
 *   <li>Cached AST nodes ({@code Name}, {@code Variable}, {@code Builtin}, {@code Error}) are
 *       shared instances that stay {@code equals} to freshly built ones.
 *   <li>{@code readTag4}/{@code readByte8} are bit-exact with the {@code readBit} loop over every
 *       alignment, including truncation behaviour.
 *   <li>A program exercising every term and constant form round-trips byte-identically through the
 *       iterative decoder.
 *   <li>Deep-but-capped nesting decodes on an ordinary small-stack caller thread (no {@code
 *       DeepStack} hop, no {@code StackOverflowError}); past-cap nesting still fails closed with
 *       the exact depth message.
 * </ul>
 */
final class UplcFlatDecoderFastPathTest {

  // ---- Cached AST nodes -----------------------------------------------------

  @Test
  void deBruijnNamesAreSharedUpTo1023() {
    for (int i = 0; i < 1024; i++) {
      assertSame(
          UplcAst.Name.deBruijn(i),
          UplcAst.Name.deBruijn(i),
          "Name.deBruijn(" + i + ") not shared");
    }
    assertNotSame(UplcAst.Name.deBruijn(1024), UplcAst.Name.deBruijn(1024));
    assertNotSame(UplcAst.Name.deBruijn(-1), UplcAst.Name.deBruijn(-1));
    // The cache preserves the historical shape: null text, so isDeBruijn() still holds.
    assertTrue(UplcAst.Name.deBruijn(7).isDeBruijn());
    assertEquals(new UplcAst.Name(null, 7), UplcAst.Name.deBruijn(7));
    assertEquals(new UplcAst.Name(null, 5000), UplcAst.Name.deBruijn(5000));
  }

  @Test
  void commonVariablesAreShared() {
    for (int i = 1; i < 1024; i++) {
      assertSame(
          UplcAst.Term.Variable.ofDeBruijn(i),
          UplcAst.Term.Variable.ofDeBruijn(i),
          "Variable.ofDeBruijn(" + i + ") not shared");
    }
    assertEquals(
        new UplcAst.Term.Variable(UplcAst.Name.deBruijn(0)), UplcAst.Term.Variable.ofDeBruijn(0));
    assertEquals(
        new UplcAst.Term.Variable(UplcAst.Name.deBruijn(5000)),
        UplcAst.Term.Variable.ofDeBruijn(5000));
    assertNotSame(UplcAst.Term.Variable.ofDeBruijn(5000), UplcAst.Term.Variable.ofDeBruijn(5000));
  }

  @Test
  void builtinsAreSharedPerFunction() {
    for (UplcAst.BuiltinFunction fn : UplcAst.BuiltinFunction.values()) {
      assertSame(UplcAst.Term.Builtin.of(fn), UplcAst.Term.Builtin.of(fn));
      assertEquals(new UplcAst.Term.Builtin(fn.index()), UplcAst.Term.Builtin.of(fn));
    }
    assertThrows(NullPointerException.class, () -> UplcAst.Term.Builtin.of(null));
  }

  @Test
  void errorIsSingleton() {
    assertEquals(new UplcAst.Term.Error(), UplcAst.Term.Error.INSTANCE);
  }

  // ---- Bit-exact fast reads -------------------------------------------------

  /** Reflection into the private FlatReader, mirroring UplcFlatDecoderTest.Bits. */
  private static final class Reader {
    final Object r;
    final java.lang.reflect.Method readTag4;
    final java.lang.reflect.Method readByte8;
    final java.lang.reflect.Method readBit;
    final java.lang.reflect.Method readBits;

    Reader(byte[] buf) throws Exception {
      Class<?> c = Class.forName("com.zw3rk.bean.plutus.uplc.UplcFlatDecoder$FlatReader");
      java.lang.reflect.Constructor<?> ctor = c.getDeclaredConstructor(byte[].class);
      ctor.setAccessible(true);
      r = ctor.newInstance((Object) buf);
      readTag4 = m(c, "readTag4");
      readByte8 = m(c, "readByte8");
      readBit = m(c, "readBit");
      readBits = m(c, "readBits", int.class);
    }

    private static java.lang.reflect.Method m(Class<?> c, String name, Class<?>... args)
        throws Exception {
      java.lang.reflect.Method mm = c.getDeclaredMethod(name, args);
      mm.setAccessible(true);
      return mm;
    }

    int tag4() throws Exception {
      return (int) readTag4.invoke(r);
    }

    int byte8() throws Exception {
      return (int) readByte8.invoke(r);
    }

    int bit() throws Exception {
      return (int) readBit.invoke(r);
    }

    int bits(int n) throws Exception {
      return (int) readBits.invoke(r, n);
    }
  }

  private static int refTag4(Reader r) throws Exception {
    int v = 0;
    for (int i = 0; i < 4; i++) {
      v = (v << 1) | r.bit();
    }
    return v;
  }

  private static int refByte8(Reader r) throws Exception {
    return (r.bit() << 7) | r.bits(7);
  }

  @Test
  void fastReadsMatchBitByBitAcrossAlignments() throws Exception {
    byte[] tail = new byte[] {(byte) 0xA5, 0x5A, (byte) 0x3C, (byte) 0xC3, 0x77, 0x1E};
    for (int pattern = 0; pattern < 256; pattern += 17) {
      for (int used = 0; used < 8; used++) {
        byte[] buf = new byte[2 + tail.length];
        buf[0] = (byte) pattern;
        buf[1] = (byte) (pattern ^ 0xFF);
        System.arraycopy(tail, 0, buf, 2, tail.length);
        // readTag4 vs four readBit calls.
        Reader fast = new Reader(buf.clone());
        Reader ref = new Reader(buf.clone());
        for (int i = 0; i < used; i++) {
          assertEquals(ref.bit(), fast.bit(), "setup bit differs");
        }
        assertEquals(refTag4(ref), fast.tag4(), "tag4 pattern=" + pattern + " used=" + used);
        // readByte8 vs readBit + readBits(7).
        fast = new Reader(buf.clone());
        ref = new Reader(buf.clone());
        for (int i = 0; i < used; i++) {
          assertEquals(ref.bit(), fast.bit(), "setup bit differs");
        }
        assertEquals(refByte8(ref), fast.byte8(), "byte8 pattern=" + pattern + " used=" + used);
      }
    }
  }

  @Test
  void fastReadsTruncateExactlyLikeBitByBit() throws Exception {
    for (int bytes = 0; bytes <= 2; bytes++) {
      for (int used = 0; used < 8; used++) {
        if (used > bytes * 8) {
          continue;
        }
        for (int width : new int[] {4, 8}) {
          byte[] buf = new byte[bytes];
          java.util.Arrays.fill(buf, (byte) 0xA5);
          int available = bytes * 8 - used;
          Reader fast = new Reader(buf.clone());
          Reader ref = new Reader(buf.clone());
          for (int i = 0; i < used; i++) {
            fast.bit();
            ref.bit();
          }
          Throwable tFast = null;
          Throwable tRef = null;
          int vFast = -1;
          int vRef = -2;
          try {
            vFast = width == 4 ? fast.tag4() : fast.byte8();
          } catch (java.lang.reflect.InvocationTargetException e) {
            tFast = e.getCause();
          }
          try {
            vRef = width == 4 ? refTag4(ref) : refByte8(ref);
          } catch (java.lang.reflect.InvocationTargetException e) {
            tRef = e.getCause();
          }
          if (available >= width) {
            assertEquals(vRef, vFast, "value differs: bytes=" + bytes + " used=" + used);
          } else {
            assertNotNull(tFast, "fast read must fail past the end");
            assertNotNull(tRef, "reference read must fail past the end");
            assertEquals(tRef.getClass(), tFast.getClass(), "same failure stage");
            assertEquals(tRef.getMessage(), tFast.getMessage(), "same failure message");
          }
        }
      }
    }
  }

  // ---- Iterative decode round-trips -----------------------------------------

  /** A program exercising every term form and the common constant shapes. */
  private static UplcAst.Program everyForm() {
    // A typed data list must hold data: one member per integer below, all valid Data CBOR.
    UplcAst.Const.DataValue data42 =
        UplcAst.Const.DataValue.fromOwnedBytes(
            BuiltinCbor.encodeCborInteger(BigInteger.valueOf(42)));
    UplcAst.Const.DataValue dataNeg =
        UplcAst.Const.DataValue.fromOwnedBytes(
            BuiltinCbor.encodeCborInteger(BigInteger.valueOf(-7)));
    UplcAst.Term constant =
        new UplcAst.Term.Constant(
            new UplcAst.Const.ProtoPair(
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(-7)),
                new UplcAst.Const.ProtoList(UplcAst.Type.DATA, List.of(data42, dataNeg))));
    UplcAst.Term body =
        new UplcAst.Term.Apply(
            new UplcAst.Term.Builtin(7),
            new UplcAst.Term.Case(
                new UplcAst.Term.Constr(
                    BigInteger.ONE,
                    List.of(
                        constant,
                        new UplcAst.Term.Constant(
                            new UplcAst.Const.ByteStringValue(new byte[] {1, 2, 3})),
                        new UplcAst.Term.Constant(new UplcAst.Const.StringValue("hi")),
                        new UplcAst.Term.Constant(new UplcAst.Const.BoolValue(true)),
                        new UplcAst.Term.Constant(new UplcAst.Const.UnitValue()),
                        new UplcAst.Term.Error())),
                List.of(
                    new UplcAst.Term.Branch(
                        0, List.of(), new UplcAst.Term.Variable(UplcAst.Name.deBruijn(5))))));
    UplcAst.Term term =
        new UplcAst.Term.Force(
            new UplcAst.Term.Delay(
                new UplcAst.Term.Lambda(
                    UplcAst.Name.deBruijn(0),
                    new UplcAst.Term.Apply(
                        new UplcAst.Term.Force(new UplcAst.Term.Delay(body)), constant))));
    return new UplcAst.Program(UplcAst.Version.V1_1_0, term);
  }

  @Test
  void everyTermAndConstFormRoundTripsByteIdentically() {
    UplcAst.Program orig = everyForm();
    byte[] flat = UplcFlatEncoder.encode(orig);
    UplcAst.Program decoded = UplcFlatDecoder.decode(flat);
    assertArrayEquals(
        flat, UplcFlatEncoder.encode(decoded), "iterative decode must preserve every byte");
  }

  @Test
  void decodedLeavesAreTheSharedInstances() {
    byte[] flat =
        UplcFlatEncoder.encode(
            new UplcAst.Program(
                UplcAst.Version.V1_1_0,
                new UplcAst.Term.Apply(
                    new UplcAst.Term.Builtin(7),
                    new UplcAst.Term.Apply(
                        new UplcAst.Term.Variable(UplcAst.Name.deBruijn(5)),
                        new UplcAst.Term.Error()))));
    UplcAst.Term.Apply apply = (UplcAst.Term.Apply) UplcFlatDecoder.decode(flat).term();
    UplcAst.Term.Apply inner = (UplcAst.Term.Apply) apply.argument();
    assertSame(UplcAst.Term.Builtin.of(UplcAst.BuiltinFunction.EQUALS_INTEGER), apply.function());
    assertSame(UplcAst.Term.Variable.ofDeBruijn(5), inner.function());
    assertSame(UplcAst.Term.Error.INSTANCE, inner.argument());
  }

  // ---- Depth without recursion ----------------------------------------------

  /** Minimal MSB-first flat bit writer. */
  private static final class W {
    final List<Byte> out = new ArrayList<>();
    int cur;
    int n;

    void bit(int b) {
      cur = (cur << 1) | (b & 1);
      if (++n == 8) {
        out.add((byte) cur);
        cur = 0;
        n = 0;
      }
    }

    void bits(int v, int k) {
      for (int i = k - 1; i >= 0; i--) {
        bit((v >> i) & 1);
      }
    }

    void natural(long v) {
      do {
        long chunk = v & 0x7f;
        v >>>= 7;
        bit(v != 0 ? 1 : 0);
        bits((int) chunk, 7);
      } while (v != 0);
    }

    void filler() {
      while (n != 7) {
        bit(0);
      }
      bit(1);
    }

    byte[] done() {
      if (n > 0) {
        cur <<= (8 - n);
        out.add((byte) cur);
      }
      byte[] a = new byte[out.size()];
      for (int i = 0; i < a.length; i++) {
        a[i] = out.get(i);
      }
      return a;
    }
  }

  /** Version 1.0.0, then {@code depth} nested FORCE tags, then ERROR, then the filler. */
  private static byte[] nestedForce(int depth) {
    W w = new W();
    w.natural(1);
    w.natural(0);
    w.natural(0);
    for (int i = 0; i < depth; i++) {
      w.bits(5, 4);
    }
    w.bits(6, 4);
    w.filler();
    return w.done();
  }

  @Test
  @Timeout(60)
  void deepTermDecodesOnACallerThread() {
    // 60k nesting is far past any native-stack recursive descent on a default JUnit thread, but
    // under the explicit cap: the iterative decoder handles it with no worker hop.
    UplcAst.Program p = UplcFlatDecoder.decode(nestedForce(60_000));
    int depth = 0;
    UplcAst.Term t = p.term();
    while (t instanceof UplcAst.Term.Force f) {
      depth++;
      t = f.term();
    }
    assertEquals(60_000, depth);
    assertEquals(new UplcAst.Term.Error(), t);
  }

  @Test
  @Timeout(60)
  void pastCapTermDepthFailsClosed() {
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class, () -> UplcFlatDecoder.decode(nestedForce(150_000)));
    assertTrue(
        e.getMessage().startsWith("flat: term nesting depth exceeds"),
        "exact depth message, got: " + e.getMessage());
  }

  /**
   * A {@code list^depth(integer)} constant holding {@code [[...[0]...]]}: the type tags nest {@code
   * depth} deep and the value nests with them.
   */
  private static byte[] nestedListConst(int depth) {
    W w = new W();
    w.natural(1);
    w.natural(0);
    w.natural(0);
    w.bits(4, 4); // CONST
    for (int i = 0; i < depth; i++) {
      w.bit(1);
      w.bits(7, 4);
      w.bit(1);
      w.bits(5, 4);
    }
    w.bit(1);
    w.bits(0, 4);
    w.bit(0);
    for (int i = 0; i < depth; i++) {
      w.bit(1);
    }
    w.natural(0); // integer 0: zigzag 0
    for (int i = 0; i < depth; i++) {
      w.bit(0);
    }
    w.filler();
    return w.done();
  }

  @Test
  @Timeout(60)
  void deepConstTypeAndValueDecodeWithoutRecursion() {
    UplcAst.Program p = UplcFlatDecoder.decode(nestedListConst(10_000));
    UplcAst.Const c = ((UplcAst.Term.Constant) p.term()).value();
    int depth = 0;
    while (c instanceof UplcAst.Const.ProtoList l) {
      depth++;
      assertEquals(1, l.elements().size());
      c = l.elements().get(0);
    }
    assertEquals(10_000, depth);
    assertEquals(BigInteger.ZERO, ((UplcAst.Const.IntegerValue) c).value());
    // No re-encode here: the encoder itself still recurses over types (out of lane scope), so
    // re-encoding 10k nesting overflows the encoder — the decode side is what this lane unbinds.
    // Shallow nested types re-encode byte-identically (covered by the every-form round-trip).
  }

  // ---- Truncation -------------------------------------------------------------

  @Test
  void truncatedTagReportsTermList() {
    // The version header alone: zero tag bits remain, so the head read fails in list context.
    byte[] headerOnly = new byte[] {0x01, 0x00, 0x00};
    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> UplcFlatDecoder.decode(headerOnly));
    assertEquals("flat: unexpected end of stream in term list", e.getMessage());
    assertNotNull(e.getCause(), "the end-of-stream cause is preserved");
    assertEquals("flat: unexpected end", e.getCause().getMessage());
  }
}
