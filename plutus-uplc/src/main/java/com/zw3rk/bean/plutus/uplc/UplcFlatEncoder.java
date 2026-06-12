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

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Encodes UPLC programs to the binary flat format.
 * Used for testing the flat decoder and for serializing programs.
 *
 * <p>This is the inverse of {@link UplcFlatDecoder}.
 */
public final class UplcFlatEncoder {

  private UplcFlatEncoder() {}

  // ---- Write buffer ---------------------------------------------------------

  private static final class Writer {
    final List<Byte> bytes = new ArrayList<>();
    int bitBuf = 0;
    int bitCount = 0;

    void writeBit(int b) {
      bitBuf = (bitBuf << 1) | (b & 1);
      bitCount++;
      if (bitCount == 8) flush();
    }

    void writeBits(int value, int n) {
      for (int i = n - 1; i >= 0; i--) writeBit((value >> i) & 1);
    }

    void writeNatural(BigInteger n) {
      writeNaturalRaw(n);
    }

    void writeNatural(long n) {
      writeNaturalRaw(BigInteger.valueOf(n));
    }

    private void writeNaturalRaw(BigInteger n) {
      if (n.signum() == 0) {
        writeBit(0); // cont=0
        writeBits(0, 7);
        return;
      }
      List<Byte> chunks = new ArrayList<>();
      BigInteger mask = BigInteger.valueOf(127);
      while (n.signum() > 0) {
        chunks.add((byte) n.and(mask).intValue());
        n = n.shiftRight(7);
      }
      for (int i = 0; i < chunks.size(); i++) {
        boolean more = i < chunks.size() - 1;
        writeBit(more ? 1 : 0);
        writeBits(chunks.get(i) & 0x7f, 7);
      }
    }

    void writeZigzag(BigInteger n) {
      if (n.signum() >= 0) {
        writeNatural(n.multiply(BigInteger.TWO));
      } else {
        writeNatural(n.abs().multiply(BigInteger.TWO).subtract(BigInteger.ONE));
      }
    }

    void flush() {
      if (bitCount > 0) {
        int padding = 8 - bitCount;
        bytes.add((byte) ((bitBuf << padding) & 0xff));
        bitCount = 0;
        bitBuf = 0;
      }
    }

    /** Write raw bytes (byte-aligned — flush first). */
    void writeBytes(byte[] data) {
      flush();
      for (byte b : data) bytes.add(b);
    }

    byte[] toByteArray() {
      flush();
      byte[] result = new byte[bytes.size()];
      for (int i = 0; i < bytes.size(); i++) result[i] = bytes.get(i);
      return result;
    }
  }

  // ---- Encode ---------------------------------------------------------------

  /** Encode a UPLC program to flat bytes. */
  public static byte[] encode(UplcAst.Program program) {
    Writer w = new Writer();
    encodeVersion(w, program.version());
    encodeTerm(w, program.term());
    return w.toByteArray();
  }

  static void encodeVersion(Writer w, UplcAst.Version v) {
    w.writeNatural(v.major());
    w.writeNatural(v.minor());
    w.writeNatural(v.patch());
  }

  static void encodeTerm(Writer w, UplcAst.Term t) {
    switch (t) {
      case UplcAst.Term.Variable(var n) -> {
        w.writeBits(0, 4); // VAR
        w.writeNatural(n.deBruijnIndex());
      }
      case UplcAst.Term.Delay(var body) -> {
        w.writeBits(1, 4);
        encodeTerm(w, body);
      }
      case UplcAst.Term.Lambda(var n, var body) -> {
        w.writeBits(2, 4);
        encodeTerm(w, body);
      }
      case UplcAst.Term.Apply(var fn, var arg) -> {
        w.writeBits(3, 4);
        encodeTerm(w, fn);
        encodeTerm(w, arg);
      }
      case UplcAst.Term.Constant(var c) -> {
        w.writeBits(4, 4);
        encodeConstant(w, c);
      }
      case UplcAst.Term.Force(var body) -> {
        w.writeBits(5, 4);
        encodeTerm(w, body);
      }
      case UplcAst.Term.Error() -> w.writeBits(6, 4);
      case UplcAst.Term.Builtin(int idx, var _) -> {
        w.writeBits(7, 4);
        encodeBuiltinIndex(w, idx);
      }
      case UplcAst.Term.Constr(java.math.BigInteger tag, var fields) -> {
        w.writeBits(8, 4);
        w.writeNatural(tag.longValueExact());
        encodeTermList(w, fields);
      }
      case UplcAst.Term.Case(var scrutinee, var branches) -> {
        w.writeBits(9, 4);
        encodeTerm(w, scrutinee);
        w.writeNatural(branches.size());
        for (var branch : branches) {
          encodeTerm(w, branch.body());
        }
      }
    };
  }

  static void encodeBuiltinIndex(Writer w, int idx) {
    if (idx < 127) {
      w.writeBits(idx, 7);
    } else {
      w.writeBits(127, 7);
      w.writeNatural(idx - 127);
    }
  }

  static void encodeTermList(Writer w, List<UplcAst.Term> terms) {
    for (UplcAst.Term t : terms) {
      w.writeBit(1); // more
      encodeTerm(w, t);
    }
    w.writeBit(0); // end
  }

  static void encodeConstant(Writer w, UplcAst.Const c) {
    switch (c) {
      case UplcAst.Const.IntegerValue(var n) -> {
        w.writeNatural(0);
        w.writeZigzag(n);
      }
      case UplcAst.Const.ByteStringValue(var bs) -> {
        w.writeNatural(1);
        w.writeNatural(bs.length);
        w.writeBytes(bs);
      }
      case UplcAst.Const.StringValue(var s) -> {
        w.writeNatural(2);
        byte[] bs = s.getBytes(StandardCharsets.UTF_8);
        w.writeNatural(bs.length);
        w.writeBytes(bs);
      }
      case UplcAst.Const.UnitValue() -> w.writeNatural(3);
      case UplcAst.Const.BoolValue(boolean b) -> {
        w.writeNatural(4);
        w.writeBit(b ? 1 : 0);
      }
      case UplcAst.Const.DataValue(var cbor) -> {
        w.writeNatural(5);
        w.writeNatural(cbor.length);
        w.writeBytes(cbor);
      }
      case UplcAst.Const.Bls12_381_G1_Element(var e) -> {
        w.writeNatural(8);
        w.writeNatural(e.length);
        w.writeBytes(e);
      }
      case UplcAst.Const.Bls12_381_G2_Element(var e) -> {
        w.writeNatural(9);
        w.writeNatural(e.length);
        w.writeBytes(e);
      }
      case UplcAst.Const.Bls12_381_MlResult(var e) -> {
        w.writeNatural(10);
        w.writeNatural(e.length);
        w.writeBytes(e);
      }
      case UplcAst.Const.ProtoList(var elems) -> {
        w.writeNatural(12);
        w.writeNatural(elems.size());
        for (UplcAst.Const e : elems) encodeConstant(w, e);
      }
      case UplcAst.Const.ProtoArray(var elems) -> {
        // NB: this is our internal type-tag scheme, not the upstream universe
        // encoding — see UplcFlatDecoder (the codec is internally consistent but
        // not yet wire-faithful for any constant type).
        w.writeNatural(14);
        w.writeNatural(elems.size());
        for (UplcAst.Const e : elems) encodeConstant(w, e);
      }
      case UplcAst.Const.ProtoPair(var fst, var snd) -> {
        w.writeNatural(13);
        encodeConstant(w, fst);
        encodeConstant(w, snd);
      }
      case UplcAst.Const.ValueValue(var assets) -> {
        // Internal scheme: tag 15, then the value as a nested list-of-pairs
        // constant (reuses the alignment-correct encodeConstant recursion).
        w.writeNatural(15);
        encodeConstant(w, valueToProtoList(assets));
      }
      default -> throw new IllegalArgumentException(
          "flat: unsupported constant type: " + c.getClass().getSimpleName());
    };
  }

  /** Represent a Value as ProtoList[(ByteString policy, ProtoList[(ByteString token, Integer qty)])]. */
  private static UplcAst.Const valueToProtoList(
      java.util.SortedMap<String, java.util.SortedMap<String, java.math.BigInteger>> assets) {
    java.util.List<UplcAst.Const> outer = new java.util.ArrayList<>();
    for (var pe : assets.entrySet()) {
      java.util.List<UplcAst.Const> inner = new java.util.ArrayList<>();
      for (var te : pe.getValue().entrySet()) {
        inner.add(new UplcAst.Const.ProtoPair(
            new UplcAst.Const.ByteStringValue(java.util.HexFormat.of().parseHex(te.getKey())),
            new UplcAst.Const.IntegerValue(te.getValue())));
      }
      outer.add(new UplcAst.Const.ProtoPair(
          new UplcAst.Const.ByteStringValue(java.util.HexFormat.of().parseHex(pe.getKey())),
          new UplcAst.Const.ProtoList(inner)));
    }
    return new UplcAst.Const.ProtoList(outer);
  }
}
