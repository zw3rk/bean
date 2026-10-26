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
import java.util.List;

/**
 * V3 bitwise / logical bytestring builtins (CIP-121/122/123 — and/or/xor/complement, readBit,
 * writeBits, replicateByte, shift/rotateByteString, countSetBits, findFirstSetBit) plus
 * expModInteger (CIP-109) — a behaviour-preserving split out of {@link Builtins} to keep that file
 * under the size limit.
 *
 * <p>Methods are package-private and dispatched from {@link Builtins#evaluateBuiltin}. Argument
 * validation reuses the shared {@code Builtins.*} helpers, so behaviour is byte-for-byte identical
 * to the prior in-line implementation.
 */
final class BuiltinBitwise {

  private BuiltinBitwise() {}

  static UplcAst.Const andByteString(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("andByteString"), args, 3);
    boolean pad = Builtins.getBool(args, 0, "andByteString");
    byte[] a = Builtins.getByteString(args, 1, "andByteString");
    byte[] b = Builtins.getByteString(args, 2, "andByteString");
    int resultLen = pad ? Math.max(a.length, b.length) : Math.min(a.length, b.length);
    byte[] result = new byte[resultLen];
    for (int i = 0; i < resultLen; i++) {
      int ba = (i < a.length) ? (a[i] & 0xFF) : (pad ? 0xFF : 0);
      int bb = (i < b.length) ? (b[i] & 0xFF) : (pad ? 0xFF : 0);
      result[i] = (byte) (ba & bb);
    }
    return new UplcAst.Const.ByteStringValue(result);
  }

  static UplcAst.Const orByteString(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("orByteString"), args, 3);
    boolean pad = Builtins.getBool(args, 0, "orByteString");
    byte[] a = Builtins.getByteString(args, 1, "orByteString");
    byte[] b = Builtins.getByteString(args, 2, "orByteString");
    int resultLen = pad ? Math.max(a.length, b.length) : Math.min(a.length, b.length);
    byte[] result = new byte[resultLen];
    for (int i = 0; i < resultLen; i++) {
      byte ba = (i < a.length) ? a[i] : 0;
      byte bb = (i < b.length) ? b[i] : 0;
      result[i] = (byte) (ba | bb);
    }
    return new UplcAst.Const.ByteStringValue(result);
  }

  static UplcAst.Const xorByteString(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("xorByteString"), args, 3);
    boolean pad = Builtins.getBool(args, 0, "xorByteString");
    byte[] a = Builtins.getByteString(args, 1, "xorByteString");
    byte[] b = Builtins.getByteString(args, 2, "xorByteString");
    int resultLen = pad ? Math.max(a.length, b.length) : Math.min(a.length, b.length);
    byte[] result = new byte[resultLen];
    for (int i = 0; i < resultLen; i++) {
      byte ba = (i < a.length) ? a[i] : 0;
      byte bb = (i < b.length) ? b[i] : 0;
      result[i] = (byte) (ba ^ bb);
    }
    return new UplcAst.Const.ByteStringValue(result);
  }

  static UplcAst.Const complementByteString(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("complementByteString"), args, 1);
    byte[] a = Builtins.getByteString(args, 0, "complementByteString");
    byte[] result = new byte[a.length];
    for (int i = 0; i < a.length; i++) result[i] = (byte) ~a[i];
    return new UplcAst.Const.ByteStringValue(result);
  }

  static UplcAst.Const readBit(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("readBit"), args, 2);
    byte[] s = Builtins.getByteString(args, 0, "readBit");
    BigInteger idx = Builtins.getInteger(args, 1, "readBit");
    // CIP-122: the bit index is counted from the end of the string; valid indices are exactly
    // [0, 8·len). Compare the FULL BigInteger against that range BEFORE narrowing — a prior
    // idx.longValue() kept only the low 64 bits, so an index >=2^64 wrapped into range and read a
    // bit where the reference/node errors (a constant-cost builtin, so the budget never intervenes:
    // a silent accept<->reject flip on a live V3 chain). Mirrors shift/rotateByteString's
    // longValueExact() discipline. See lode PLUTUS-2 / review C3.
    long totalBits = (long) s.length * 8;
    if (idx.signum() < 0 || s.length == 0 || idx.bitLength() > 62 || idx.longValue() >= totalBits)
      throw new CekMachine.CekException("readBit: position " + idx + " out of bounds");
    long bitIndex = idx.longValue(); // now provably in [0, 8·len), fits a long
    int byteIndex = s.length - 1 - (int) (bitIndex / 8);
    int bitPos = (int) (bitIndex % 8);
    boolean bit = ((s[byteIndex] >> bitPos) & 1) == 1;
    return UplcAst.Const.BoolValue.of(bit);
  }

  static UplcAst.Const writeBits(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("writeBits"), args, 3);
    byte[] s = Builtins.getByteString(args, 0, "writeBits");
    // The positions are unlifted as [Integer]: the list's type is checked before its elements.
    var positions = Builtins.getProtoListOf(args, 1, UplcAst.Type.INTEGER, "writeBits");
    boolean bitValue = Builtins.getBool(args, 2, "writeBits");
    byte[] result = new byte[s.length];
    System.arraycopy(s, 0, result, 0, s.length);
    BigInteger totalBits = BigInteger.valueOf((long) s.length * 8);
    for (var elem : positions.elements()) {
      if (!(elem instanceof UplcAst.Const.IntegerValue iv))
        throw new IllegalArgumentException("writeBits: position list must contain integers");
      // CIP-122: valid bit positions are exactly [0, 8·len). Bounds-check the FULL BigInteger
      // before narrowing — a prior iv.value().longValue() truncated to the low 64 bits, so a
      // position >=2^64 wrapped into range and wrote a bit where the reference/node errors (see
      // readBit above and PLUTUS-2 / review C3).
      BigInteger posBig = iv.value();
      if (posBig.signum() < 0 || s.length == 0 || posBig.compareTo(totalBits) >= 0)
        throw new CekMachine.CekException("writeBits: bit position " + posBig + " out of bounds");
      long pos = posBig.longValueExact(); // now provably in [0, 8·len), fits a long
      int byteIdx = result.length - 1 - (int) (pos / 8);
      int bitPos = (int) (pos % 8);
      if (bitValue) {
        result[byteIdx] |= (byte) (1 << bitPos);
      } else {
        result[byteIdx] &= (byte) ~(1 << bitPos);
      }
    }
    return new UplcAst.Const.ByteStringValue(result);
  }

  private static final BigInteger MAX_REPLICATE_COUNT = BigInteger.valueOf(8192);
  private static final BigInteger MAX_BYTE_VALUE = BigInteger.valueOf(255);

  static UplcAst.Const replicateByte(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("replicateByte"), args, 2);
    BigInteger n = Builtins.getInteger(args, 0, "replicateByte");
    BigInteger b = Builtins.getInteger(args, 1, "replicateByte");
    if (n.signum() < 0 || n.compareTo(MAX_REPLICATE_COUNT) > 0)
      throw new CekMachine.CekException("replicateByte: count out of range 0..8192");
    if (b.signum() < 0 || b.compareTo(MAX_BYTE_VALUE) > 0)
      throw new CekMachine.CekException("replicateByte: byte value out of range 0..255");
    int count = n.intValueExact();
    int byteVal = b.intValueExact();
    byte[] result = new byte[count];
    java.util.Arrays.fill(result, (byte) byteVal);
    return new UplcAst.Const.ByteStringValue(result);
  }

  /**
   * {@code shiftByteString}: under the variants that unlift the amount as an {@code Int} (D to G,
   * {@link CostModelFromFlat.CostModelTemplate#shiftAndRotateAmountIsInt()}) an amount outside a
   * signed 64-bit integer fails the evaluation; under A to C any amount is taken, and one whose
   * magnitude is at least the bit length gives all zeros (plutus {@code
   * PlutusCore/Bitwise.hs:596-608}).
   */
  static UplcAst.Const shiftByteString(
      List<UplcAst.Const> args, CostModelFromFlat.CostModelTemplate variant) {
    Builtins.checkArgCount(Builtins.builtinName("shiftByteString"), args, 2);
    byte[] s = Builtins.getByteString(args, 0, "shiftByteString");
    BigInteger n = Builtins.getInteger(args, 1, "shiftByteString");
    long totalBits = (long) s.length * 8;
    // Under an Int amount it must fit a signed 64-bit integer; otherwise evaluation
    // fails (it cannot be represented). Within range, large shifts clamp to
    // total_bits (the result is all zeros either way). An unbounded amount clamps the same way.
    long shift;
    if (variant.shiftAndRotateAmountIsInt()) {
      try {
        shift = n.longValueExact();
      } catch (ArithmeticException e) {
        throw new CekMachine.CekException(
            "shiftByteString: shift amount does not fit in a 64-bit integer");
      }
    } else {
      // A 63-bit-or-less magnitude fits in a long directly (exact, no allocation); anything
      // larger saturates the clamp the same way max/min would.
      shift = n.bitLength() <= 63 ? n.longValue() : (n.signum() < 0 ? -totalBits : totalBits);
    }
    // X58: the amount is unlifted before the denotation runs, so the empty bytestring comes back
    // unchanged only once the amount passed (Bitwise.hs:596-608 runs after the Int unlifting).
    if (s.length == 0) return new UplcAst.Const.ByteStringValue(s);
    if (shift > totalBits) shift = totalBits;
    if (shift < -totalBits) shift = -totalBits;
    byte[] result = new byte[s.length];
    if (shift > 0) {
      long byteShift = shift / 8;
      long bitShift = shift % 8;
      for (int i = (int) byteShift; i < s.length; i++) {
        result[i - (int) byteShift] |= (byte) ((s[i] & 0xFF) << bitShift);
        if (bitShift > 0 && i > byteShift) {
          result[i - (int) byteShift - 1] |= (byte) ((s[i] & 0xFF) >> (8 - bitShift));
        }
      }
    } else if (shift < 0) {
      shift = -shift;
      long byteShift = shift / 8;
      long bitShift = shift % 8;
      for (int i = 0; i < s.length; i++) {
        if (i + byteShift < s.length) {
          result[i + (int) byteShift] |= (byte) ((s[i] & 0xFF) >> bitShift);
          if (bitShift > 0 && i + byteShift + 1 < s.length) {
            result[i + (int) byteShift + 1] |= (byte) ((s[i] & 0xFF) << (8 - bitShift));
          }
        }
      }
    } else {
      return new UplcAst.Const.ByteStringValue(s);
    }
    return new UplcAst.Const.ByteStringValue(result);
  }

  /**
   * {@code rotateByteString}: under the variants that unlift the amount as an {@code Int} (D to G,
   * {@link CostModelFromFlat.CostModelTemplate#shiftAndRotateAmountIsInt()}) an amount outside a
   * signed 64-bit integer fails the evaluation; under A to C any amount is taken. Either way the
   * rotation is by the amount modulo the bit length (plutus {@code PlutusCore/Bitwise.hs:619-631}).
   */
  static UplcAst.Const rotateByteString(
      List<UplcAst.Const> args, CostModelFromFlat.CostModelTemplate variant) {
    Builtins.checkArgCount(Builtins.builtinName("rotateByteString"), args, 2);
    byte[] s = Builtins.getByteString(args, 0, "rotateByteString");
    BigInteger n = Builtins.getInteger(args, 1, "rotateByteString");
    // Under an Int amount it must fit a signed 64-bit integer; otherwise eval fails.
    if (variant.shiftAndRotateAmountIsInt()) {
      try {
        n.longValueExact();
      } catch (ArithmeticException e) {
        throw new CekMachine.CekException(
            "rotateByteString: rotation amount does not fit in a 64-bit integer");
      }
    }
    // X58: as for shiftByteString, the empty bytestring comes back only after the amount passed.
    if (s.length == 0) return new UplcAst.Const.ByteStringValue(s);
    int totalBits = s.length * 8;
    long shift =
        n.bitLength() <= 63
            ? Math.floorMod(n.longValue(), (long) totalBits)
            : n.mod(BigInteger.valueOf(totalBits)).longValue();
    if (shift == 0) return new UplcAst.Const.ByteStringValue(s);
    byte[] result = new byte[s.length];
    long byteShift = shift / 8;
    long bitShift = shift % 8;
    for (int i = 0; i < s.length; i++) {
      int si = (int) ((i + byteShift) % s.length);
      result[i] |= (byte) ((s[si] & 0xFF) << bitShift);
      if (bitShift > 0) {
        int nextSi = (int) ((si + 1) % s.length);
        result[i] |= (byte) ((s[nextSi] & 0xFF) >> (8 - bitShift));
      }
    }
    return new UplcAst.Const.ByteStringValue(result);
  }

  static UplcAst.Const countSetBits(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("countSetBits"), args, 1);
    byte[] s = Builtins.getByteString(args, 0, "countSetBits");
    int count = 0;
    for (byte b : s) count += Integer.bitCount(b & 0xff);
    return new UplcAst.Const.IntegerValue(BigInteger.valueOf(count));
  }

  static UplcAst.Const findFirstSetBit(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("findFirstSetBit"), args, 1);
    byte[] s = Builtins.getByteString(args, 0, "findFirstSetBit");
    for (int i = s.length - 1; i >= 0; i--) {
      if (s[i] == 0) continue;
      for (int bit = 0; bit < 8; bit++)
        if ((s[i] & (1 << bit)) != 0)
          return new UplcAst.Const.IntegerValue(
              BigInteger.valueOf((long) (s.length - 1 - i) * 8 + bit));
    }
    return new UplcAst.Const.IntegerValue(BigInteger.valueOf(-1));
  }

  /**
   * Upstream {@code PlutusCore/Crypto/ExpMod.hs:17-50} {@code sizeLimit = 2 ^ (8191 :: Int) - 1}
   * (1024 bytes minus 1 bit): the base, exponent and modulus must each lie in {@code [-2^8191,
   * 2^8191 - 1]}, enforced in upstream order.
   */
  private static final BigInteger EXP_MOD_MAX =
      BigInteger.ONE.shiftLeft(8191).subtract(BigInteger.ONE);

  private static final BigInteger EXP_MOD_MIN = BigInteger.ONE.shiftLeft(8191).negate();

  static UplcAst.Const expModInteger(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("expModInteger"), args, 3);
    BigInteger base = Builtins.getInteger(args, 0, "expModInteger");
    BigInteger exp = Builtins.getInteger(args, 1, "expModInteger");
    BigInteger mod = Builtins.getInteger(args, 2, "expModInteger");
    if (mod.signum() <= 0 || mod.compareTo(EXP_MOD_MAX) > 0)
      throw new CekMachine.CekException("expModInteger: modulus out of bounds");
    if (mod.equals(BigInteger.ONE)) return new UplcAst.Const.IntegerValue(BigInteger.ZERO);
    if (base.signum() == 0 && exp.signum() < 0)
      throw new CekMachine.CekException("expModInteger: negative exponent with zero base");
    if (base.compareTo(EXP_MOD_MIN) < 0 || base.compareTo(EXP_MOD_MAX) > 0)
      throw new CekMachine.CekException("expModInteger: base out of bounds");
    if (exp.compareTo(EXP_MOD_MIN) < 0 || exp.compareTo(EXP_MOD_MAX) > 0)
      throw new CekMachine.CekException("expModInteger: exponent out of bounds");
    if (exp.signum() < 0) {
      // Negative exponent: compute modular inverse
      BigInteger invBase = base.modInverse(mod);
      exp = exp.negate();
      base = invBase;
    }
    return new UplcAst.Const.IntegerValue(base.modPow(exp, mod));
  }
}
