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

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import java.math.BigInteger;
import java.util.List;

/**
 * Data builtin tests (I, B, Constr, Map, List, Choose, Equals, Serialise).
 */
class BuiltinsDataTest {

  @Test void iDataEncodeDecode() {
    var r = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.I_DATA,
        List.of(new UplcAst.Const.IntegerValue(BigInteger.valueOf(42))));
    assertTrue(r instanceof UplcAst.Const.DataValue);
    var back = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.UN_I_DATA, List.of(r));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(42)), back);
  }

  @Test void iDataEncodeDecodeNegative() {
    var r = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.I_DATA,
        List.of(new UplcAst.Const.IntegerValue(BigInteger.valueOf(-5))));
    var back = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.UN_I_DATA, List.of(r));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(-5)), back);
  }

  @Test void iDataEncodeDecodeLarge() {
    var big = new BigInteger("12345678901234567890");
    var r = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.I_DATA,
        List.of(new UplcAst.Const.IntegerValue(big)));
    var back = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.UN_I_DATA, List.of(r));
    assertEquals(new UplcAst.Const.IntegerValue(big), back);
  }

  @Test void bDataEncodeDecode() {
    var r = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.B_DATA,
        List.of(new UplcAst.Const.ByteStringValue(new byte[]{0x01, 0x02, 0x03})));
    assertTrue(r instanceof UplcAst.Const.DataValue);
    var back = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.UN_B_DATA, List.of(r));
    assertArrayEquals(new byte[]{0x01, 0x02, 0x03},
        ((UplcAst.Const.ByteStringValue) back).bytes());
  }

  @Test void constrDataRoundtrip() {
    var i = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.I_DATA,
        List.of(new UplcAst.Const.IntegerValue(BigInteger.valueOf(1))));
    var r = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.CONSTR_DATA,
        List.of(new UplcAst.Const.IntegerValue(BigInteger.ZERO),
            new UplcAst.Const.ProtoList(List.of(i))));
    assertTrue(r instanceof UplcAst.Const.DataValue);
  }

  // ── mkNilData / mkCons typed-list behaviour ───────────────────────────────
  // `mkNilData ()` is `() -> list data` — it must produce an EMPTY LIST (of
  // element type Data), NOT a Data value. Real on-chain validators build the
  // ScriptContext field list with `mkCons (iData ..) (mkNilData ..)`; that must
  // succeed, while `mkCons (con integer ..) (mkNilData ..)` is a type mismatch
  // and must fail (conformance mkCons-fail). Regression: on-chain script 428
  // (`BB8B4EF3E81C…`) wedged on "mkCons: argument 1 must be ProtoList".

  @Test void mkNilDataIsEmptyList() {
    var nil = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.MK_NIL_DATA,
        List.of(new UplcAst.Const.UnitValue()));
    assertTrue(nil instanceof UplcAst.Const.ProtoList, "mkNilData must return a list, got " + nil);
    assertTrue(((UplcAst.Const.ProtoList) nil).elements().isEmpty());
  }

  @Test void mkConsDataOntoMkNilDataSucceeds() {
    var nil = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.MK_NIL_DATA,
        List.of(new UplcAst.Const.UnitValue()));
    var d = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.I_DATA,
        List.of(new UplcAst.Const.IntegerValue(BigInteger.valueOf(7))));
    var r = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.MK_CONS, List.of(d, nil));
    assertTrue(r instanceof UplcAst.Const.ProtoList);
    var elems = ((UplcAst.Const.ProtoList) r).elements();
    assertEquals(1, elems.size());
    assertEquals(d, elems.get(0));
  }

  @Test void mkConsIntegerOntoMkNilDataFails() {
    var nil = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.MK_NIL_DATA,
        List.of(new UplcAst.Const.UnitValue()));
    assertThrows(RuntimeException.class, () ->
        Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.MK_CONS,
            List.of(new UplcAst.Const.IntegerValue(BigInteger.valueOf(3)), nil)));
  }

  @Test void mkConsIntegerOntoIntegerListSucceeds() {
    // mkCons-01 analogue: integer onto a non-empty integer list → ok.
    var list = new UplcAst.Const.ProtoList(
        List.of(new UplcAst.Const.IntegerValue(BigInteger.ONE)));
    var r = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.MK_CONS,
        List.of(new UplcAst.Const.IntegerValue(BigInteger.ZERO), list));
    assertEquals(2, ((UplcAst.Const.ProtoList) r).elements().size());
  }

  @Test void unConstrDataWorks() {
    var d = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.CONSTR_DATA,
        List.of(new UplcAst.Const.IntegerValue(BigInteger.ZERO),
            new UplcAst.Const.ProtoList(List.of())));
    assertTrue(d instanceof UplcAst.Const.DataValue);
    // unConstrData returns ProtoPair with tag and fields
    var back = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.UN_CONSTR_DATA, List.of(d));
    assertTrue(back instanceof UplcAst.Const.ProtoPair);
    var pair = (UplcAst.Const.ProtoPair) back;
    assertEquals(BigInteger.ZERO, ((UplcAst.Const.IntegerValue) pair.fst()).value());
  }

  @Test void chooseDataOnInteger() {
    var d = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.I_DATA,
        List.of(new UplcAst.Const.IntegerValue(BigInteger.valueOf(42))));
    // chooseData with 6 branches: Constr, Map, List, I, B, default
    // I data picks the 5th branch (index 4)
    var r = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.CHOOSE_DATA,
        List.of(d,
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(1)),  // Constr
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(2)),  // Map
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(3)),  // List
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(4)),  // I
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(5)))); // B
    // Integer data picks the I branch
    assertTrue(r instanceof UplcAst.Const.IntegerValue);
  }

  @Test void equalsDataTrue() {
    var a = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.I_DATA,
        List.of(new UplcAst.Const.IntegerValue(BigInteger.valueOf(42))));
    var b = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.I_DATA,
        List.of(new UplcAst.Const.IntegerValue(BigInteger.valueOf(42))));
    var r = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.EQUALS_DATA, List.of(a, b));
    assertEquals(new UplcAst.Const.BoolValue(true), r);
  }

  @Test void serialiseData() {
    var d = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.I_DATA,
        List.of(new UplcAst.Const.IntegerValue(BigInteger.valueOf(42))));
    var r = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.SERIALISE_DATA, List.of(d));
    assertTrue(r instanceof UplcAst.Const.ByteStringValue);
  }

  // ── indefinite-length (chunked) Data byte strings ─────────────────────────
  // Plutus serialises a Data bytestring > 64 bytes as an INDEFINITE-length CBOR
  // byte string (0x5F <64-byte chunks…> 0xFF). Real on-chain scripts carry these
  // (addresses, hashes, datums in the ScriptContext); the conformance corpus
  // only uses small definite-length Data, so it never exercised them.

  /** Indefinite-length CBOR byte string: {@code 0x5F} ‖ 64-byte definite chunks ‖ {@code 0xFF}. */
  private static byte[] chunkedBsCbor(byte[] data) {
    var out = new java.io.ByteArrayOutputStream();
    out.write(0x5F); // indefinite-length byte string
    int off = 0;
    while (off < data.length) {
      int n = Math.min(64, data.length - off);
      if (n < 24) {
        out.write(0x40 | n);
      } else {
        out.write(0x58);
        out.write(n);
      }
      out.write(data, off, n);
      off += n;
    }
    out.write(0xFF); // break
    return out.toByteArray();
  }

  private static byte[] repeat(int b, int n) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  @Test void unBDataChunkedByteString() {
    byte[] big = repeat(0xAB, 70); // > 64 → chunked
    var d = new UplcAst.Const.DataValue(chunkedBsCbor(big));
    var back = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.UN_B_DATA, List.of(d));
    assertArrayEquals(big, ((UplcAst.Const.ByteStringValue) back).bytes());
  }

  @Test void unListDataWithChunkedByteStringField() {
    byte[] big = repeat(0xCD, 100);
    // List [B big] as an indefinite array: 0x9F <chunked B> 0xFF
    var arr = new java.io.ByteArrayOutputStream();
    arr.write(0x9F);
    arr.writeBytes(chunkedBsCbor(big));
    arr.write(0xFF);
    var list = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.UN_LIST_DATA,
        List.of(new UplcAst.Const.DataValue(arr.toByteArray())));
    var elems = ((UplcAst.Const.ProtoList) list).elements();
    assertEquals(1, elems.size());
    var back = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.UN_B_DATA, List.of(elems.get(0)));
    assertArrayEquals(big, ((UplcAst.Const.ByteStringValue) back).bytes());
  }

  @Test void equalsDataStructuralAcrossEncodings() {
    // List [I 1] two ways: definite array (0x81 0x01) vs indefinite (0x9F 0x01 0xFF).
    // Byte-equal would say false; structural equalsData must say true.
    var definite = new UplcAst.Const.DataValue(new byte[] {(byte) 0x81, 0x01});
    var indefinite = new UplcAst.Const.DataValue(new byte[] {(byte) 0x9F, 0x01, (byte) 0xFF});
    var r = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.EQUALS_DATA, List.of(definite, indefinite));
    assertEquals(new UplcAst.Const.BoolValue(true), r);
  }

  @Test void iDataBignumRoundtrip() {
    // 2^80 needs a CBOR bignum (tag 2) — exercises the bignum encode + decode path.
    var big = BigInteger.TWO.pow(80).add(BigInteger.valueOf(123));
    var d = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.I_DATA,
        List.of(new UplcAst.Const.IntegerValue(big)));
    var back = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.UN_I_DATA, List.of(d));
    assertEquals(big, ((UplcAst.Const.IntegerValue) back).value());
    var dn = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.I_DATA,
        List.of(new UplcAst.Const.IntegerValue(big.negate())));
    var backn = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.UN_I_DATA, List.of(dn));
    assertEquals(big.negate(), ((UplcAst.Const.IntegerValue) backn).value());
  }

  @Test void unConstrDataWithChunkedByteStringField() {
    byte[] big = repeat(0xEF, 200);
    // Constr 0 [B big]: tag 121 (0xD8 0x79) wrapping an indefinite array of the chunked B
    var c = new java.io.ByteArrayOutputStream();
    c.write(0xD8);
    c.write(0x79); // tag 121 = Constr 0
    c.write(0x9F); // indefinite fields array
    c.writeBytes(chunkedBsCbor(big));
    c.write(0xFF); // end fields array
    var pair = (UplcAst.Const.ProtoPair) Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.UN_CONSTR_DATA, List.of(new UplcAst.Const.DataValue(c.toByteArray())));
    assertEquals(BigInteger.ZERO, ((UplcAst.Const.IntegerValue) pair.fst()).value());
    var fields = ((UplcAst.Const.ProtoList) pair.snd()).elements();
    assertEquals(1, fields.size());
    var back = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.UN_B_DATA, List.of(fields.get(0)));
    assertArrayEquals(big, ((UplcAst.Const.ByteStringValue) back).bytes());
  }
}
