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
import java.util.Arrays;
import java.util.List;

/**
 * Encodes UPLC programs to the binary flat format. Used for testing the flat decoder and for
 * serializing programs.
 *
 * <p>This is the inverse of {@link UplcFlatDecoder} over the canonical on-chain UPLC AST subset;
 * its {@code >= 127} builtin-tag escape and BLS literal constant encodings are test/tooling-only
 * shapes that {@link UplcFlatDecoder} intentionally rejects.
 */
public final class UplcFlatEncoder {

  private UplcFlatEncoder() {}

  // ---- Write buffer ---------------------------------------------------------

  private static final class Writer {
    private byte[] buf = new byte[256];
    private int len = 0;
    int bitBuf = 0;
    int bitCount = 0;

    private void appendByte(int b) {
      ensureCapacity(1);
      buf[len++] = (byte) b;
    }

    private void ensureCapacity(int additional) {
      long required = (long) len + additional;
      if (required > Integer.MAX_VALUE - 8) {
        throw new IllegalArgumentException("flat buffer exceeds maximum size: " + required);
      }
      if (required > buf.length) {
        long cap = Math.max(1L, buf.length);
        while (cap < required) {
          cap = Math.min(Integer.MAX_VALUE - 8L, cap * 2);
        }
        buf = Arrays.copyOf(buf, (int) cap);
      }
    }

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

    /**
     * Primitive 7-bit-group encoding for {@code n >= 0}, least-significant group first — the exact
     * bitstream the {@link BigInteger} path produces, without the allocation.
     */
    void writeNatural(long n) {
      if (n < 0) {
        writeNaturalRaw(BigInteger.valueOf(n));
        return;
      }
      while ((n & ~0x7FL) != 0) {
        writeBit(1);
        writeBits((int) (n & 0x7F), 7);
        n >>>= 7;
      }
      writeBit(0);
      writeBits((int) (n & 0x7F), 7);
    }

    private void writeNaturalRaw(BigInteger n) {
      if (n.signum() < 0) {
        throw new IllegalArgumentException("flat: cannot encode a negative natural: " + n);
      }
      if (n.bitLength() <= 62) {
        writeNatural(n.longValue());
        return;
      }
      // Extract the 7-bit little-endian chunks by bit tests instead of repeated shiftRight
      // (which is O(n) per chunk) plus a chunks allocation.
      int count = (n.bitLength() + 6) / 7;
      for (int i = 0; i < count; i++) {
        int chunk = 0;
        int base = i * 7;
        for (int b = 0; b < 7; b++) {
          if (n.testBit(base + b)) {
            chunk |= 1 << b;
          }
        }
        boolean more = i < count - 1;
        writeBit(more ? 1 : 0);
        writeBits(chunk, 7);
      }
    }

    void writeZigzag(BigInteger n) {
      if (n.bitLength() <= 62) {
        // Fits a signed long after encoding: zigzag directly instead of BigInteger arithmetic.
        long v = n.longValue();
        writeNatural((v << 1) ^ (v >> 63));
      } else if (n.signum() >= 0) {
        writeNatural(n.multiply(BigInteger.TWO));
      } else {
        writeNatural(n.abs().multiply(BigInteger.TWO).subtract(BigInteger.ONE));
      }
    }

    void flush() {
      if (bitCount > 0) {
        int padding = 8 - bitCount;
        appendByte((bitBuf << padding) & 0xff);
        bitCount = 0;
        bitBuf = 0;
      }
    }

    /**
     * The flat byte-alignment filler: zeros then a terminating 1 to the next byte boundary — a full
     * {@code 0x01} byte when already aligned. The decoder consumes exactly one byte position to
     * match.
     */
    void writeFiller() {
      while (bitCount != 7) {
        writeBit(0);
      }
      writeBit(1); // completes the byte (flushes)
    }

    /**
     * Write a byte string: the alignment filler, then a sequence of blocks (1-byte length 0–255 ‖
     * that many bytes) terminated by a zero-length block.
     */
    void writeChunkedBytes(byte[] data) {
      writeFiller(); // align to byte boundary (filler)
      int off = 0;
      while (off < data.length) {
        int chunk = Math.min(255, data.length - off);
        ensureCapacity(1 + chunk);
        appendByte(chunk);
        System.arraycopy(data, off, buf, len, chunk);
        len += chunk;
        off += chunk;
      }
      appendByte(0); // terminating zero-length block
    }

    byte[] toByteArray() {
      flush();
      return Arrays.copyOf(buf, len);
    }
  }

  // ---- Encode ---------------------------------------------------------------

  /** Encode a UPLC program to flat bytes. */
  public static byte[] encode(UplcAst.Program program) {
    Writer w = new Writer();
    encodeVersion(w, program.version());
    encodeTerm(w, program.term());
    // The flat serialization byte-aligns the END of the stream with a filler (0*1 to the next byte
    // boundary, a full 0x01 byte when already aligned) — without it the output is short/mis-padded
    // versus the canonical `uplc` flat. The decoder ignores trailing filler.
    w.writeFiller();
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
      case UplcAst.Term.Builtin(int idx) -> {
        w.writeBits(7, 4);
        encodeBuiltinIndex(w, idx);
      }
      case UplcAst.Term.Constr(java.math.BigInteger tag, var fields) -> {
        w.writeBits(8, 4);
        // Word64: longValueExact() threw for a legal tag in [2^63, 2^64).
        w.writeNatural(tag);
        encodeTermList(w, fields);
      }
      case UplcAst.Term.Case(var scrutinee, var branches) -> {
        // Case arg cs = tag9 ‖ encode arg ‖ encode cs, where cs :: [Term] is the cons-bit list
        // (1‖term … 0), same as Constr's fields — NOT a Natural count. Branches are positional, so
        // their list order is the constr-tag order (constrTag = index, as decoded/parsed).
        w.writeBits(9, 4);
        encodeTerm(w, scrutinee);
        for (int i = 0, n = branches.size(); i < n; i++) {
          w.writeBit(1);
          encodeTerm(w, branches.get(i).body());
        }
        w.writeBit(0);
      }
    }
    ;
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

  /**
   * Encode a constant: the type (a 1-prefixed, 0-terminated list of 4-bit tags, pre-order with tag
   * 7 = type application) followed by the value. The inverse of {@link UplcFlatDecoder}'s constant
   * decoding.
   */
  static void encodeConstant(Writer w, UplcAst.Const c) {
    encodeConstType(w, c);
    encodeConstValue(w, c);
  }

  private static void encodeConstType(Writer w, UplcAst.Const c) {
    collectTypeTags(w, c);
    w.writeBit(0); // end of type list
  }

  /** Stream one 4-bit constant-type tag to {@code w}. */
  private static void writeTypeTag(Writer w, int tag) {
    w.writeBit(1);
    w.writeBits(tag, 4);
  }

  private static void collectTypeTags(Writer w, UplcAst.Const c) {
    switch (c) {
      case UplcAst.Const.IntegerValue ignored -> writeTypeTag(w, 0);
      case UplcAst.Const.ByteStringValue ignored -> writeTypeTag(w, 1);
      case UplcAst.Const.StringValue ignored -> writeTypeTag(w, 2);
      case UplcAst.Const.UnitValue ignored -> writeTypeTag(w, 3);
      case UplcAst.Const.BoolValue ignored -> writeTypeTag(w, 4);
      case UplcAst.Const.DataValue ignored -> writeTypeTag(w, 8);
      case UplcAst.Const.Bls12_381_G1_Element ignored -> writeTypeTag(w, 9);
      case UplcAst.Const.Bls12_381_G2_Element ignored -> writeTypeTag(w, 10);
      case UplcAst.Const.Bls12_381_MlResult ignored -> writeTypeTag(w, 11);
      case UplcAst.Const.ValueValue ignored -> writeTypeTag(w, 13);
      case UplcAst.Const.ProtoList(var elementType, var elems) -> {
        writeTypeTag(w, 7);
        writeTypeTag(w, 5);
        // The list's own element type, which an empty list has too: written as a list of
        // integers, `(con (list data) [])` would come back from flat as another type. Only a list
        // built without one falls back to its first element.
        if (elementType != null) {
          typeTags(w, elementType);
        } else {
          collectTypeTags(w, elementOf(elems));
        }
      }
      case UplcAst.Const.ProtoArray(var elementType, var elems) -> {
        writeTypeTag(w, 7);
        writeTypeTag(w, 12);
        // As for a list: the array's own element type, which an empty array has too.
        if (elementType != null) {
          typeTags(w, elementType);
        } else {
          collectTypeTags(w, elementOf(elems));
        }
      }
      case UplcAst.Const.ProtoPair(var fst, var snd) -> {
        writeTypeTag(w, 7);
        writeTypeTag(w, 7);
        writeTypeTag(w, 6);
        collectTypeTags(w, fst);
        collectTypeTags(w, snd);
      }
    }
  }

  /** The tags of a constant type: the inverse of {@link UplcFlatDecoder}'s type decoding. */
  private static void typeTags(Writer w, UplcAst.Type type) {
    switch (type) {
      case UplcAst.Type.Ground ground ->
          writeTypeTag(
              w,
              switch (ground) {
                case INTEGER -> 0;
                case BYTESTRING -> 1;
                case STRING -> 2;
                case UNIT -> 3;
                case BOOL -> 4;
                case DATA -> 8;
                case BLS12_381_G1_ELEMENT -> 9;
                case BLS12_381_G2_ELEMENT -> 10;
                case BLS12_381_ML_RESULT -> 11;
                case VALUE -> 13;
              });
      case UplcAst.Type.ListOf(var element) -> {
        writeTypeTag(w, 7);
        writeTypeTag(w, 5);
        typeTags(w, element);
      }
      case UplcAst.Type.ArrayOf(var element) -> {
        writeTypeTag(w, 7);
        writeTypeTag(w, 12);
        typeTags(w, element);
      }
      case UplcAst.Type.PairOf(var first, var second) -> {
        writeTypeTag(w, 7);
        writeTypeTag(w, 7);
        writeTypeTag(w, 6);
        typeTags(w, first);
        typeTags(w, second);
      }
    }
  }

  /**
   * A representative element to read the (uniform) element type from; INTEGER for an empty array or
   * list that has no element type.
   */
  private static UplcAst.Const elementOf(List<UplcAst.Const> elems) {
    return elems.isEmpty() ? new UplcAst.Const.IntegerValue(BigInteger.ZERO) : elems.get(0);
  }

  private static void encodeConstValue(Writer w, UplcAst.Const c) {
    switch (c) {
      case UplcAst.Const.IntegerValue(var n) -> w.writeZigzag(n);
      case UplcAst.Const.ByteStringValue(var bs) -> w.writeChunkedBytes(bs);
      case UplcAst.Const.StringValue(var s) ->
          w.writeChunkedBytes(s.getBytes(StandardCharsets.UTF_8));
      case UplcAst.Const.UnitValue ignored -> {
        /* no value bits */
      }
      case UplcAst.Const.BoolValue(boolean b) -> w.writeBit(b ? 1 : 0);
      case UplcAst.Const.DataValue(var cbor) -> w.writeChunkedBytes(cbor);
      case UplcAst.Const.Bls12_381_G1_Element(var e) -> w.writeChunkedBytes(e);
      case UplcAst.Const.Bls12_381_G2_Element(var e) -> w.writeChunkedBytes(e);
      case UplcAst.Const.Bls12_381_MlResult(var e) -> w.writeChunkedBytes(e);
      case UplcAst.Const.ProtoList(var _, var elems) -> encodeConstList(w, elems);
      case UplcAst.Const.ProtoArray(var _, var elems) -> encodeConstList(w, elems);
      case UplcAst.Const.ProtoPair(var fst, var snd) -> {
        encodeConstValue(w, fst);
        encodeConstValue(w, snd);
      }
      case UplcAst.Const.ValueValue(var assets) -> encodeValue(w, assets);
    }
  }

  /**
   * Encode list/array elements as values (1-prefixed, 0-terminated); the element type is shared.
   */
  private static void encodeConstList(Writer w, List<UplcAst.Const> elems) {
    for (UplcAst.Const e : elems) {
      w.writeBit(1);
      encodeConstValue(w, e);
    }
    w.writeBit(0);
  }

  /**
   * A Value as plutus's {@code Flat} instance writes it ({@code Flat.encode} of the nested map,
   * plutus 1.68.0.0 {@code plutus-core/plutus-core/src/PlutusCore/Value.hs:217-219}): a flat list
   * of currencies in ascending order, each its symbol (a byte string) and a flat list of (token
   * name, quantity) pairs in ascending order, with no type tags. The inverse of {@link
   * UplcFlatDecoder}'s Value decoding. The hex keys order as the bytes do.
   */
  private static void encodeValue(
      Writer w,
      java.util.SortedMap<String, java.util.SortedMap<String, java.math.BigInteger>> assets) {
    for (var currency : assets.entrySet()) {
      w.writeBit(1);
      w.writeChunkedBytes(java.util.HexFormat.of().parseHex(currency.getKey()));
      for (var token : currency.getValue().entrySet()) {
        w.writeBit(1);
        w.writeChunkedBytes(java.util.HexFormat.of().parseHex(token.getKey()));
        w.writeZigzag(token.getValue());
      }
      w.writeBit(0);
    }
    w.writeBit(0);
  }
}
