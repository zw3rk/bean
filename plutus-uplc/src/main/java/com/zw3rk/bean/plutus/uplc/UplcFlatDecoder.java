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
import java.util.ArrayList;
import java.util.List;

/**
 * Decodes UPLC programs from the binary "flat" format used on-chain.
 *
 * <p>The flat format encodes terms as a bitstream with 4-bit tags:
 * <pre>
 *   VAR(0)     = tag 4b ‖ deBruijnIndex (natural)
 *   DELAY(1)   = tag 4b ‖ term
 *   LAMBDA(2)  = tag 4b ‖ term
 *   APPLY(3)   = tag 4b ‖ term ‖ term
 *   CONST(4)   = tag 4b ‖ constant
 *   FORCE(5)   = tag 4b ‖ term
 *   ERROR(6)   = tag 4b
 *   BUILTIN(7) = tag 4b ‖ builtinIndex (7+ bits)
 *   CONSTR(8)  = tag 4b ‖ tag (natural) ‖ [* term]
 * </pre>
 *
 * <p>Natural numbers are encoded as a sequence of 7-bit chunks:
 * each chunk = 1 continuation bit + 7 data bits, LSB first.
 *
 * <p>De Bruijn indices are 1-based (0 is invalid).
 */
public final class UplcFlatDecoder {

  private UplcFlatDecoder() {}

  /**
   * Decode a flat-encoded UPLC program.
   *
   * @param bytes the flat-encoded program bytes
   * @return the decoded AST program (names are de Bruijn indices)
   */
  public static UplcAst.Program decode(byte[] bytes) {
    FlatReader r = new FlatReader(bytes);
    UplcAst.Version version = decodeVersion(r);
    UplcAst.Term term = decodeTerm(r, false);
    return new UplcAst.Program(version, term);
  }

  // ---- FlatReader -----------------------------------------------------------

  private static final class FlatReader {
    final byte[] buf;
    int bytePos;
    int bitPos; // 0-7

    FlatReader(byte[] buf) { this.buf = buf; }

    boolean hasMore() { return bytePos < buf.length || (bytePos == buf.length && bitPos > 0); }

    int readBit() {
      if (bytePos >= buf.length) throw new IllegalArgumentException("flat: unexpected end");
      int bit = (buf[bytePos] >> (7 - bitPos)) & 1;
      bitPos++;
      if (bitPos >= 8) { bitPos = 0; bytePos++; }
      return bit;
    }

    int readBits(int n) {
      int v = 0;
      for (int i = 0; i < n; i++) v = (v << 1) | readBit();
      return v;
    }

    /** Decode a variable-length natural number. */
    BigInteger readNatural() {
      BigInteger result = BigInteger.ZERO;
      BigInteger power = BigInteger.ONE;
      BigInteger base = BigInteger.valueOf(128);
      while (true) {
        boolean more = readBit() == 1;
        long chunk = readBits(7);
        result = result.add(BigInteger.valueOf(chunk).multiply(power));
        if (!more) break;
        power = power.multiply(base);
      }
      return result;
    }

    long readNaturalLong() {
      return readNatural().longValue();
    }
  }

  // ---- Version --------------------------------------------------------------

  private static UplcAst.Version decodeVersion(FlatReader r) {
    int major = (int) r.readNaturalLong();
    int minor = (int) r.readNaturalLong();
    int patch = (int) r.readNaturalLong();
    return new UplcAst.Version(major, minor, patch);
  }

  // ---- Term -----------------------------------------------------------------

  /**
   * Decode a term. If {@code listElement} is true, we're decoding inside a
   * list (constr fields or case branches) and term tags are NOT present —
   * terms are encoded directly by type.
   *
   * <p>Actually, in the flat format, list elements DO have the 4-bit tag.
   * The {@code listElement} flag handles the case where a list is encoded
   * differently (with a nil/cons encoding).
   */
  static UplcAst.Term decodeTerm(FlatReader r, boolean listElement) {
    // Read the 4-bit term tag
    int tag;
    try {
      tag = r.readBits(4);
    } catch (IllegalArgumentException e) {
      // End of stream in list context — malformed input
      throw new IllegalArgumentException("flat: unexpected end of stream in term list", e);
    }

    return switch (tag) {
      case 0 -> { // VAR
        long idx = r.readNaturalLong();
        // De Bruijn index: 1-based in flat format, convert to 1-based for our AST
        yield new UplcAst.Term.Variable(UplcAst.Name.deBruijn((int) idx));
      }
      case 1 -> // DELAY
          new UplcAst.Term.Delay(decodeTerm(r, false));
      case 2 -> // LAMBDA
          new UplcAst.Term.Lambda(UplcAst.Name.deBruijn(0), decodeTerm(r, false));
      case 3 -> { // APPLY
        UplcAst.Term fn = decodeTerm(r, false);
        UplcAst.Term arg = decodeTerm(r, false);
        yield new UplcAst.Term.Apply(fn, arg);
      }
      case 4 -> { // CONST
        yield new UplcAst.Term.Constant(decodeConstant(r));
      }
      case 5 -> // FORCE
          new UplcAst.Term.Force(decodeTerm(r, false));
      case 6 -> // ERROR
          new UplcAst.Term.Error();
      case 7 -> { // BUILTIN
        int builtinIdx = decodeBuiltinIndex(r);
        yield new UplcAst.Term.Builtin(builtinIdx);
      }
      case 8 -> { // CONSTR
        long constrTag = r.readNaturalLong();
        List<UplcAst.Term> fields = decodeTermList(r);
        yield new UplcAst.Term.Constr(java.math.BigInteger.valueOf(constrTag), fields);
      }
      case 9 -> { // CASE
        UplcAst.Term scrutinee = decodeTerm(r, false);
        long branchCount = r.readNaturalLong();
        List<UplcAst.Term.Branch> branches = new ArrayList<>();
        for (long i = 0; i < branchCount; i++) {
          long branchTag = r.readNaturalLong();
          List<UplcAst.Name> bindings = List.of(); // flat format: bindings decoded separately
          UplcAst.Term body = decodeTerm(r, false);
          branches.add(new UplcAst.Term.Branch(branchTag, bindings, body));
        }
        yield new UplcAst.Term.Case(scrutinee, branches);
      }
      default ->
          throw new IllegalArgumentException("flat: unknown term tag " + tag);
    };
  }

  // ---- Constant -------------------------------------------------------------

  private static UplcAst.Const decodeConstant(FlatReader r) {
    // Constant type is encoded as a natural number (the type tag)
    int typeTag = (int) r.readNaturalLong();

    return switch (typeTag) {
      case 0 -> { // integer
        // Integers are zigzag-encoded
        BigInteger n = decodeZigzag(r);
        yield new UplcAst.Const.IntegerValue(n);
      }
      case 1 -> { // bytestring
        long len = r.readNaturalLong();
        byte[] bs = new byte[(int) len];
        // Bytestrings are byte-aligned: skip to next byte boundary
        if (r.bitPos != 0) { r.bitPos = 0; r.bytePos++; }
        System.arraycopy(r.buf, r.bytePos, bs, 0, (int) len);
        r.bytePos += (int) len;
        yield new UplcAst.Const.ByteStringValue(bs);
      }
      case 2 -> { // string
        long len = r.readNaturalLong();
        byte[] bs = new byte[(int) len];
        if (r.bitPos != 0) { r.bitPos = 0; r.bytePos++; }
        System.arraycopy(r.buf, r.bytePos, bs, 0, (int) len);
        r.bytePos += (int) len;
        yield new UplcAst.Const.StringValue(new String(bs, java.nio.charset.StandardCharsets.UTF_8));
      }
      case 3 -> // unit
          new UplcAst.Const.UnitValue();
      case 4 -> { // bool
        int b = r.readBit();
        yield new UplcAst.Const.BoolValue(b == 1);
      }
      case 5, 6, 7 -> { // data (Constr/Map/List/I/B)
        // Data is encoded as CBOR, byte-aligned
        if (r.bitPos != 0) { r.bitPos = 0; r.bytePos++; }
        long len = r.readNaturalLong();
        byte[] cbor = new byte[(int) len];
        System.arraycopy(r.buf, r.bytePos, cbor, 0, (int) len);
        r.bytePos += (int) len;
        yield new UplcAst.Const.DataValue(cbor);
      }
      // BLS12-381 types (8-11)
      case 8, 9, 10, 11 -> {
        if (r.bitPos != 0) { r.bitPos = 0; r.bytePos++; }
        long len = r.readNaturalLong();
        byte[] elem = new byte[(int) len];
        System.arraycopy(r.buf, r.bytePos, elem, 0, (int) len);
        r.bytePos += (int) len;
        yield switch (typeTag) {
          case 8 -> new UplcAst.Const.Bls12_381_G1_Element(elem);
          case 9 -> new UplcAst.Const.Bls12_381_G2_Element(elem);
          case 10 -> new UplcAst.Const.Bls12_381_MlResult(elem);
          default -> throw new IllegalArgumentException("flat: unknown BLS type " + typeTag);
        };
      }
      // ProtoList/Pair (12, 13)
      case 12 -> { // proto-list: count ‖ [* constant]
        long count = r.readNaturalLong();
        List<UplcAst.Const> elems = new ArrayList<>();
        for (long i = 0; i < count; i++) elems.add(decodeConstant(r));
        yield new UplcAst.Const.ProtoList(elems);
      }
      case 13 -> { // proto-pair
        UplcAst.Const fst = decodeConstant(r);
        UplcAst.Const snd = decodeConstant(r);
        yield new UplcAst.Const.ProtoPair(fst, snd);
      }
      case 14 -> { // proto-array (CIP-138): count ‖ [* constant]
        long count = r.readNaturalLong();
        List<UplcAst.Const> elems = new ArrayList<>();
        for (long i = 0; i < count; i++) elems.add(decodeConstant(r));
        yield new UplcAst.Const.ProtoArray(elems);
      }
      case 15 -> { // value (CIP-153): a nested list-of-pairs constant
        var list = (UplcAst.Const.ProtoList) decodeConstant(r);
        var assets =
            new java.util.TreeMap<String, java.util.SortedMap<String, BigInteger>>();
        for (var oe : list.elements()) {
          var op = (UplcAst.Const.ProtoPair) oe;
          String policyHex = java.util.HexFormat.of().formatHex(
              ((UplcAst.Const.ByteStringValue) op.fst()).bytes());
          var inner = new java.util.TreeMap<String, BigInteger>();
          for (var ie : ((UplcAst.Const.ProtoList) op.snd()).elements()) {
            var ip = (UplcAst.Const.ProtoPair) ie;
            inner.put(
                java.util.HexFormat.of().formatHex(((UplcAst.Const.ByteStringValue) ip.fst()).bytes()),
                ((UplcAst.Const.IntegerValue) ip.snd()).value());
          }
          assets.put(policyHex, inner);
        }
        yield new UplcAst.Const.ValueValue(assets);
      }
      default ->
          throw new IllegalArgumentException("flat: unknown constant type tag " + typeTag);
    };
  }

  /** Decode a zigzag-encoded integer: positive n → 2n, negative n → -2n-1. */
  private static BigInteger decodeZigzag(FlatReader r) {
    BigInteger encoded = r.readNatural();
    // zigzag: if even → n/2, if odd → -(n+1)/2
    if (encoded.testBit(0)) {
      // odd → negative
      return encoded.add(BigInteger.ONE).negate().shiftRight(1);
    } else {
      return encoded.shiftRight(1);
    }
  }

  // ---- Builtin --------------------------------------------------------------

  private static int decodeBuiltinIndex(FlatReader r) {
    // Builtins: first 7 bits. If all 1s (127), followed by more data.
    int tag = r.readBits(7);
    if (tag < 127) return tag;
    // Extended builtin: read natural number and add 127
    return (int) (127 + r.readNaturalLong());
  }

  // ---- Term list ------------------------------------------------------------

  private static List<UplcAst.Term> decodeTermList(FlatReader r) {
    // Lists in flat format use nil/cons encoding:
    //   nil  = 1 bit (0 followed by nothing → actually just tag 6? No.)
    // Actually: lists are encoded as a sequence with a "more" bit:
    //   hasMore (1 bit) ‖ if hasMore: term ‖ rest
    List<UplcAst.Term> terms = new ArrayList<>();
    while (true) {
      int more = r.readBit();
      if (more == 0) break;
      terms.add(decodeTerm(r, false));
    }
    return terms;
  }
}
