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

import com.zw3rk.bean.crypto.sodium.Bls12381;
import java.math.BigInteger;
import java.util.List;

/**
 * BLS12-381 builtin implementations (Plutus {@code bls12_381_*}) — a behaviour-preserving split out
 * of {@link Builtins} to keep that file under the size limit. Covers G1/G2 add/neg/scalarMul/equal/
 * hashToGroup/compress/uncompress, the pairing path (millerLoop / mulMlResult / finalVerify), the
 * aggregate verifies, and the CIP-133 multi-scalar-mul. All arithmetic runs through {@link
 * Bls12381} (blst via FFM), unchanged.
 *
 * <p>Methods are package-private and dispatched from {@link Builtins#evaluateBuiltin}. Argument
 * validation reuses the shared {@code Builtins.checkArgCount/getInteger/getByteString/getProtoList}
 * helpers, so behaviour is byte-for-byte identical to the prior in-line implementation.
 */
final class BuiltinBls {

  private BuiltinBls() {}

  // ===========================================================================
  // BLS12-381 G1 operations (via Bls12381 custom curve)
  // ===========================================================================

  static UplcAst.Const blsG1Add(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("bls12_381_G1_add"), args, 2);
    return new UplcAst.Const.Bls12_381_G1_Element(Bls12381.g1Add(g1Elem(args, 0), g1Elem(args, 1)));
  }

  static UplcAst.Const blsG1Neg(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("bls12_381_G1_neg"), args, 1);
    return new UplcAst.Const.Bls12_381_G1_Element(Bls12381.g1Neg(g1Elem(args, 0)));
  }

  static UplcAst.Const blsG1ScalarMul(
      List<UplcAst.Const> args, CostModelFromFlat.CostModelTemplate variant) {
    Builtins.checkArgCount(Builtins.builtinName("bls12_381_G1_scalarMul"), args, 2);
    BigInteger s = Builtins.getInteger(args, 0, "bls12_381_G1_scalarMul");
    // AR2-07: the 512-byte scalar bound is variant-keyed upstream (scalarMulE for the "ensurable"
    // variants D-G = PV>=11, the unbounded scalarMul before that) — see
    // CostModelTemplate.scalarMulEnforcesScalarBound() for the pinned source. blst reduces the
    // scalar modulo the group order, so without the check an out-of-bound scalar SUCCEEDS where
    // van Rossem fails it.
    if (variant.scalarMulEnforcesScalarBound()) {
      checkMsmScalarBound(s, "bls12_381_G1_scalarMul");
    }
    return new UplcAst.Const.Bls12_381_G1_Element(Bls12381.g1ScalarMul(g1Elem(args, 1), s));
  }

  static UplcAst.Const blsG1Equal(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("bls12_381_G1_equal"), args, 2);
    byte[] a = getBlsG1Element(args, 0, "bls12_381_G1_equal");
    byte[] b = getBlsG1Element(args, 1, "bls12_381_G1_equal");
    return UplcAst.Const.BoolValue.of(java.util.Arrays.equals(a, b) || Bls12381.g1Equal(a, b));
  }

  static UplcAst.Const blsG1HashToGroup(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("bls12_381_G1_hashToGroup"), args, 2);
    byte[] msg = Builtins.getByteString(args, 0, "bls12_381_G1_hashToGroup");
    byte[] dst = Builtins.getByteString(args, 1, "bls12_381_G1_hashToGroup");
    if (dst.length > 255)
      throw new CekMachine.CekException("bls12_381_G1_hashToGroup: DST must be <= 255 bytes");
    return new UplcAst.Const.Bls12_381_G1_Element(Bls12381.g1HashToGroup(msg, dst));
  }

  static UplcAst.Const blsG1Compress(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("bls12_381_G1_compress"), args, 1);
    byte[] p = getBlsG1Element(args, 0, "bls12_381_G1_compress");
    return new UplcAst.Const.ByteStringValue(Bls12381.g1Compress(p));
  }

  static UplcAst.Const blsG1Uncompress(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("bls12_381_G1_uncompress"), args, 1);
    byte[] c = Builtins.getByteString(args, 0, "bls12_381_G1_uncompress");
    return new UplcAst.Const.Bls12_381_G1_Element(Bls12381.g1Uncompress(c));
  }

  static UplcAst.Const blsG2Add(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("bls12_381_G2_add"), args, 2);
    return new UplcAst.Const.Bls12_381_G2_Element(Bls12381.g2Add(g2Elem(args, 0), g2Elem(args, 1)));
  }

  static UplcAst.Const blsG2Neg(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("bls12_381_G2_neg"), args, 1);
    return new UplcAst.Const.Bls12_381_G2_Element(Bls12381.g2Neg(g2Elem(args, 0)));
  }

  static UplcAst.Const blsG2ScalarMul(
      List<UplcAst.Const> args, CostModelFromFlat.CostModelTemplate variant) {
    Builtins.checkArgCount(Builtins.builtinName("bls12_381_G2_scalarMul"), args, 2);
    BigInteger s = Builtins.getInteger(args, 0, "bls12_381_G2_scalarMul");
    // AR2-07 — see blsG1ScalarMul; upstream G2.scalarMulE carries the identical bound
    // (PlutusCore/Crypto/BLS12_381/G2.hs:95-99).
    if (variant.scalarMulEnforcesScalarBound()) {
      checkMsmScalarBound(s, "bls12_381_G2_scalarMul");
    }
    return new UplcAst.Const.Bls12_381_G2_Element(Bls12381.g2ScalarMul(g2Elem(args, 1), s));
  }

  static UplcAst.Const blsG2Equal(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("bls12_381_G2_equal"), args, 2);
    byte[] a = g2Elem(args, 0);
    byte[] b = g2Elem(args, 1);
    return UplcAst.Const.BoolValue.of(java.util.Arrays.equals(a, b) || Bls12381.g2Equal(a, b));
  }

  static UplcAst.Const blsG2HashToGroup(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("bls12_381_G2_hashToGroup"), args, 2);
    byte[] msg = Builtins.getByteString(args, 0, "bls12_381_G2_hashToGroup");
    byte[] dst = Builtins.getByteString(args, 1, "bls12_381_G2_hashToGroup");
    if (dst.length > 255)
      throw new CekMachine.CekException("bls12_381_G2_hashToGroup: DST must be <= 255 bytes");
    return new UplcAst.Const.Bls12_381_G2_Element(Bls12381.g2HashToGroup(msg, dst));
  }

  static UplcAst.Const blsG2Compress(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("bls12_381_G2_compress"), args, 1);
    return new UplcAst.Const.ByteStringValue(Bls12381.g2Compress(g2Elem(args, 0)));
  }

  static UplcAst.Const blsG2Uncompress(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("bls12_381_G2_uncompress"), args, 1);
    return new UplcAst.Const.Bls12_381_G2_Element(
        Bls12381.g2Uncompress(Builtins.getByteString(args, 0, "bls12_381_G2_uncompress")));
  }

  /**
   * Unlift argument {@code idx} as a <b>tagged</b> {@code bls12_381_G1_element}.
   *
   * <p>AR2-07: a raw {@code bytestring} is NOT accepted. Upstream unlifts every BLS argument
   * through the tagged {@code DefaultUni} type, and {@code readKnownConstant} ({@code
   * IntersectMBO/plutus@252301cbb76fab8b764f26338e9c0682275b05a4}, {@code
   * plutus-core/plutus-core/src/PlutusCore/Builtin/KnownType.hs:310-323}) compares the expected tag
   * with the actual one and fails the evaluation when they differ:
   *
   * <pre>
   *   case uniExp `geqL` uniAct of
   *     EvaluationSuccess Refl -&gt; pure x
   *     EvaluationFailure -&gt;
   *       throwError . BuiltinUnliftingEvaluationError $ typeMismatchError uniExp uniAct
   * </pre>
   *
   * The only way to obtain a G1/G2 element on-chain is {@code bls12_381_G*_uncompress}, which
   * validates the encoding, curve membership AND subgroup membership; upstream additionally refuses
   * to flat-decode a G1/G2 constant at all ({@code PlutusCore/Crypto/BLS12_381/G1.hs:75-79} —
   * {@code decode = fail "Flat decoding is not supported for objects of type
   * bls12_381_G1_element…"}). Accepting a bytestring here let a crafted script hand 48/96 raw bytes
   * straight to blst and skip that gate — accept-invalid at every protocol version from PV9 on
   * (bean's own {@code builtins-introduced-in.txt} puts the BLS family in PlutusV3 from Chang).
   */
  private static byte[] g1Elem(List<UplcAst.Const> args, int idx) {
    var a = args.get(idx);
    if (a instanceof UplcAst.Const.Bls12_381_G1_Element g1) return g1.compressed();
    throw new IllegalArgumentException(
        "arg " + idx + " must be a bls12_381_G1_element, got " + a.getClass().getSimpleName());
  }

  /** Unlift argument {@code idx} as a tagged {@code bls12_381_G2_element} — see {@link #g1Elem}. */
  private static byte[] g2Elem(List<UplcAst.Const> args, int idx) {
    var a = args.get(idx);
    if (a instanceof UplcAst.Const.Bls12_381_G2_Element g2) return g2.compressed();
    throw new IllegalArgumentException(
        "arg " + idx + " must be a bls12_381_G2_element, got " + a.getClass().getSimpleName());
  }

  private static byte[] getBlsG1Element(List<UplcAst.Const> args, int idx, String name) {
    var arg = args.get(idx);
    if (arg instanceof UplcAst.Const.Bls12_381_G1_Element g1) return g1.compressed();
    throw new IllegalArgumentException(
        name
            + ": argument "
            + idx
            + " must be Bls12_381_G1_Element, got "
            + arg.getClass().getSimpleName());
  }

  static UplcAst.Const blsMillerLoop(List<UplcAst.Const> args) {
    Builtins.checkArgCount("bls12_381_millerLoop", args, 2);
    return new UplcAst.Const.Bls12_381_MlResult(
        Bls12381.millerLoop(g1Elem(args, 0), g2Elem(args, 1)));
  }

  static UplcAst.Const blsMulMlResult(List<UplcAst.Const> args) {
    Builtins.checkArgCount("bls12_381_mulMlResult", args, 2);
    return new UplcAst.Const.Bls12_381_MlResult(
        Bls12381.mulMlResult(mlResultBytes(args, 0), mlResultBytes(args, 1)));
  }

  static UplcAst.Const blsFinalVerify(List<UplcAst.Const> args) {
    Builtins.checkArgCount("bls12_381_finalVerify", args, 2);
    return UplcAst.Const.BoolValue.of(
        Bls12381.finalVerify(mlResultBytes(args, 0), mlResultBytes(args, 1)));
  }

  // The blst-compressed point at infinity carries the 0xC0 compression+infinity flags; an
  // all-zero array is not a valid encoding and fails uncompress.
  private static final byte[] G1_IDENTITY = identity(48);
  private static final byte[] G2_IDENTITY = identity(96);

  private static byte[] identity(int size) {
    byte[] infinity = new byte[size];
    infinity[0] = (byte) 0xC0;
    return infinity;
  }

  static UplcAst.Const blsG1AddAggregate(List<UplcAst.Const> args) {
    Builtins.checkArgCount("bls12_381_G1_addAggregate", args, 1);
    return new UplcAst.Const.Bls12_381_G1_Element(
        Bls12381.g1AddAggregate(g1Elem(args, 0), G1_IDENTITY.clone()));
  }

  static UplcAst.Const blsG2AddAggregate(List<UplcAst.Const> args) {
    Builtins.checkArgCount("bls12_381_G2_addAggregate", args, 1);
    return new UplcAst.Const.Bls12_381_G2_Element(
        Bls12381.g2AddAggregate(g2Elem(args, 0), G2_IDENTITY.clone()));
  }

  static UplcAst.Const blsG1VerifyAggregate(List<UplcAst.Const> args) {
    Builtins.checkArgCount("bls12_381_G1_verifyAggregate", args, 2);
    return UplcAst.Const.BoolValue.of(
        Bls12381.g1VerifyAggregate(
            Builtins.getByteString(args, 0, "bls12_381_G1_verifyAggregate"),
            Builtins.getByteString(args, 1, "bls12_381_G1_verifyAggregate")));
  }

  static UplcAst.Const blsG2VerifyAggregate(List<UplcAst.Const> args) {
    Builtins.checkArgCount("bls12_381_G2_verifyAggregate", args, 2);
    return UplcAst.Const.BoolValue.of(
        Bls12381.g2VerifyAggregate(
            Builtins.getByteString(args, 0, "bls12_381_G2_verifyAggregate"),
            Builtins.getByteString(args, 1, "bls12_381_G2_verifyAggregate")));
  }

  static UplcAst.Const blsGgVerifyAggregate(List<UplcAst.Const> args) {
    Builtins.checkArgCount("bls12_381_GG_verifyAggregate", args, 3);
    return UplcAst.Const.BoolValue.of(
        Bls12381.ggVerifyAggregate(
            Builtins.getByteString(args, 0, "bls12_381_GG_verifyAggregate"),
            Builtins.getByteString(args, 1, "bls12_381_GG_verifyAggregate")));
  }

  // BLS12-381 multi-scalar multiplication (CIP-133, VanRossum/PV11):
  // [Integer] -> [G_element] -> G_element, computing Σ scalars[i]·points[i].
  // Both lists are fully type-checked up front; MSM zip-truncates to min(scalars.size(),
  // points.size()), and an empty pair returns the group identity element.
  static UplcAst.Const blsG1MultiScalarMul(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("bls12_381_G1_multiScalarMul"), args, 2);
    // Both lists are unlifted by type ([Integer], [G1.Element]) before any element is looked at,
    // so a list of another type fails even when the other list is shorter (see getProtoListOf).
    var scalars =
        Builtins.getProtoListOf(args, 0, UplcAst.Type.INTEGER, "bls12_381_G1_multiScalarMul");
    var points =
        Builtins.getProtoListOf(
            args, 1, UplcAst.Type.BLS12_381_G1_ELEMENT, "bls12_381_G1_multiScalarMul");
    // Upstream plutus-core (PlutusCore/Crypto/BLS12_381/G1.hs) evaluates `any
    // msmScalarOutOfBounds ss` over the WHOLE scalar list before zipping: an out-of-range scalar
    // fails even when it has no point to pair with. So every scalar is bounds-checked and every
    // point is untagged up front; only then is the input truncated to min(len) pairs (extra
    // entries of the longer list are ignored) — empty input yields the identity downstream.
    // The zipped pair count is known up front: populate the native input arrays during the
    // validation loops (validating every element past n all the same), so no third pass walks
    // the lists again.
    int n = Math.min(scalars.elements().size(), points.elements().size());
    BigInteger[] s = new BigInteger[n];
    byte[][] p = new byte[n][];
    int si = 0;
    for (UplcAst.Const c : scalars.elements()) {
      BigInteger sc = constInteger(c, "bls12_381_G1_multiScalarMul");
      checkMsmScalarBound(sc, "bls12_381_G1_multiScalarMul");
      if (si < n) {
        s[si++] = sc;
      }
    }
    int pi = 0;
    for (UplcAst.Const c : points.elements()) {
      byte[] pt = constG1(c, "bls12_381_G1_multiScalarMul");
      if (pi < n) {
        p[pi++] = pt;
      }
    }
    return new UplcAst.Const.Bls12_381_G1_Element(Bls12381.g1MultiScalarMul(s, p));
  }

  static UplcAst.Const blsG2MultiScalarMul(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("bls12_381_G2_multiScalarMul"), args, 2);
    // As for G1: [Integer] and [G2.Element], each checked by type first.
    var scalars =
        Builtins.getProtoListOf(args, 0, UplcAst.Type.INTEGER, "bls12_381_G2_multiScalarMul");
    var points =
        Builtins.getProtoListOf(
            args, 1, UplcAst.Type.BLS12_381_G2_ELEMENT, "bls12_381_G2_multiScalarMul");
    // As for G1: the scalar bound is checked over the whole scalar list before zipping
    // (PlutusCore/Crypto/BLS12_381/G2.hs), and every point is untagged up front.
    // As for G1: populate the native input arrays during validation, validating every element
    // past n all the same, so no third pass walks the lists again.
    int n = Math.min(scalars.elements().size(), points.elements().size());
    BigInteger[] s = new BigInteger[n];
    byte[][] p = new byte[n][];
    int si = 0;
    for (UplcAst.Const c : scalars.elements()) {
      BigInteger sc = constInteger(c, "bls12_381_G2_multiScalarMul");
      checkMsmScalarBound(sc, "bls12_381_G2_multiScalarMul");
      if (si < n) {
        s[si++] = sc;
      }
    }
    int pi = 0;
    for (UplcAst.Const c : points.elements()) {
      byte[] pt = constG2(c, "bls12_381_G2_multiScalarMul");
      if (pi < n) {
        p[pi++] = pt;
      }
    }
    return new UplcAst.Const.Bls12_381_G2_Element(Bls12381.g2MultiScalarMul(s, p));
  }

  // CIP-133: a multi-scalar-mul scalar must fit a signed 4096-bit range,
  // i.e. -2^4095 <= scalar <= 2^4095 - 1; out of range is an evaluation failure.
  private static final BigInteger MSM_SCALAR_MAX =
      BigInteger.ONE.shiftLeft(4095).subtract(BigInteger.ONE);
  private static final BigInteger MSM_SCALAR_MIN = BigInteger.ONE.shiftLeft(4095).negate();

  private static void checkMsmScalarBound(BigInteger s, String name) {
    if (s.compareTo(MSM_SCALAR_MAX) > 0 || s.compareTo(MSM_SCALAR_MIN) < 0)
      throw new CekMachine.CekException(name + ": scalar out of range [-2^4095, 2^4095-1]");
  }

  private static BigInteger constInteger(UplcAst.Const c, String name) {
    if (c instanceof UplcAst.Const.IntegerValue iv) return iv.value();
    throw new CekMachine.CekException(
        name + ": expected integer scalar, got " + c.getClass().getSimpleName());
  }

  // The multi-scalar-mul element accessors: tagged constants only, exactly as g1Elem/g2Elem
  // (AR2-07). The list literal `(con (list bls12_381_G1_element) [0x…])` now yields TAGGED elements
  // straight from UplcParser, so the textual corpus reaches these unchanged.

  private static byte[] constG1(UplcAst.Const c, String name) {
    if (c instanceof UplcAst.Const.Bls12_381_G1_Element g) return g.compressed();
    throw new CekMachine.CekException(
        name + ": expected a bls12_381_G1_element, got " + c.getClass().getSimpleName());
  }

  private static byte[] constG2(UplcAst.Const c, String name) {
    if (c instanceof UplcAst.Const.Bls12_381_G2_Element g) return g.compressed();
    throw new CekMachine.CekException(
        name + ": expected a bls12_381_G2_element, got " + c.getClass().getSimpleName());
  }

  private static byte[] mlResultBytes(List<UplcAst.Const> args, int idx) {
    var arg = args.get(idx);
    if (arg instanceof UplcAst.Const.Bls12_381_MlResult mr) return mr.bytes();
    throw new IllegalArgumentException(
        "arg " + idx + " must be a bls12_381_MlResult, got " + arg.getClass().getSimpleName());
  }
}
