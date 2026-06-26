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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.SortedMap;
import java.util.TreeMap;
import org.bouncycastle.crypto.digests.KeccakDigest;

/**
 * Evaluation of UPLC builtin functions on constant arguments.
 *
 * <p>Each builtin receives a list of already-evaluated constant arguments. Type arguments (handled
 * by the Force mechanism) are not present here — these are the value-level operands only.
 *
 * <p>Implemented builtins: integer arithmetic, bytestring operations, boolean/unit control flow,
 * pair/list operations, Data operations, cryptographic verification, hashing, and BLS12-381
 * operations.
 */
public final class Builtins {

  private Builtins() {}

  /**
   * Evaluates a saturated builtin call.
   *
   * @param builtin the builtin function to evaluate
   * @param args the value arguments (already evaluated constants)
   * @return the result constant
   * @throws IllegalArgumentException if argument types are wrong
   * @throws ArithmeticException on division by zero
   * @throws IndexOutOfBoundsException on out-of-bounds byte access
   * @throws UnsupportedOperationException for unimplemented builtins
   */
  public static UplcAst.Const evaluateBuiltin(
      UplcAst.BuiltinFunction builtin, List<UplcAst.Const> args) {
    // Variant-less entry: the conformance / default path. The current upstream corpus is the strict
    // (variant E / PlutusV3) shape, so default to it — keeping UPLC conformance 999/999 unchanged.
    return evaluateBuiltin(builtin, args, CostModelFromFlat.CostModelTemplate.VARIANT_E);
  }

  /**
   * As {@link #evaluateBuiltin(UplcAst.BuiltinFunction, List)}, but with the builtin-semantics
   * {@code variant} a script is evaluated under. All builtins but {@code consByteString} are
   * variant-invariant; {@code consByteString}'s integer-argument handling is PV/variant-keyed (wrap
   * mod 256 under the PlutusV1/V2 "V1-meaning" variants A/B/D, strict {@code [0,255]} under the
   * PlutusV3 "V2-meaning" variants C/E — see {@link
   * CostModelFromFlat.CostModelTemplate#consByteStringWrapsByte()}). The {@link CekMachine} threads
   * this from the active {@link CostModel}'s variant so a pre-Conway V1/V2 script is evaluated with
   * the wrapping denotation the chain accepted.
   *
   * @param builtin the builtin function to evaluate
   * @param args the value arguments (already evaluated constants)
   * @param variant the builtin-semantics variant the script is evaluated under
   */
  public static UplcAst.Const evaluateBuiltin(
      UplcAst.BuiltinFunction builtin,
      List<UplcAst.Const> args,
      CostModelFromFlat.CostModelTemplate variant) {

    return switch (builtin) {
      // ---- Integer arithmetic (0-9) ----
      case ADD_INTEGER -> addInteger(args);
      case SUBTRACT_INTEGER -> subtractInteger(args);
      case MULTIPLY_INTEGER -> multiplyInteger(args);
      case DIVIDE_INTEGER -> divideInteger(args);
      case QUOTIENT_INTEGER -> quotientInteger(args);
      case REMAINDER_INTEGER -> remainderInteger(args);
      case MOD_INTEGER -> modInteger(args);
      case EQUALS_INTEGER -> equalsInteger(args);
      case LESS_THAN_INTEGER -> lessThanInteger(args);
      case LESS_THAN_EQUALS_INTEGER -> lessThanEqualsInteger(args);

      // ---- Bytestrings (10-15) ----
      case APPEND_BYTESTRING -> appendByteString(args);
      case CONS_BYTESTRING -> consByteString(args, variant);
      case SLICE_BYTESTRING -> sliceByteString(args);
      case LENGTH_OF_BYTESTRING -> lengthOfByteString(args);
      case INDEX_BYTESTRING -> indexByteString(args);
      case EQUALS_BYTESTRING -> equalsByteString(args);

      // ---- Bool (26) ----
      case IF_THEN_ELSE -> ifThenElse(args);

      // ---- Unit (27) ----
      case CHOOSE_UNIT -> chooseUnit(args);

      // ---- Pairs/Lists (29-35) ----
      case FST_PAIR -> fstPair(args);
      case SND_PAIR -> sndPair(args);
      case CHOOSE_LIST -> chooseList(args);
      case MK_CONS -> mkCons(args);
      case HEAD_LIST -> headList(args);
      case TAIL_LIST -> tailList(args);
      case NULL_LIST -> nullList(args);

      // ---- Data (36-51) ----
      case CHOOSE_DATA -> chooseData(args);
      case CONSTR_DATA -> constrData(args);
      case MAP_DATA -> mapData(args);
      case LIST_DATA -> listData(args);
      case I_DATA -> iData(args);
      case B_DATA -> bData(args);
      case UN_CONSTR_DATA -> unConstrData(args);
      case UN_MAP_DATA -> unMapData(args);
      case UN_LIST_DATA -> unListData(args);
      case UN_I_DATA -> unIData(args);
      case UN_B_DATA -> unBData(args);
      case EQUALS_DATA -> equalsData(args);
      case SERIALISE_DATA -> serialiseData(args);
      case MK_PAIR_DATA -> mkPairData(args);
      case MK_NIL_DATA -> mkNilData(args);
      case MK_NIL_PAIR_DATA -> mkNilPairData(args);

      // ---- Cryptography / hashing (16-19, 71-72) ----
      case SHA2_256 -> sha2_256(args);
      case SHA3_256 -> sha3_256(args);
      case BLAKE2B_256 -> blake2b_256(args);
      case BLAKE2B_224 -> blake2b_224(args);
      case RIPEMD_160 -> ripemd160(args);
      case KECCAK_256 -> keccak_256(args);
      case VERIFY_ED25519_SIGNATURE -> verifyEd25519(args);

      // ---- String operations (22-23) ----
      case APPEND_STRING -> appendString(args);
      case EQUALS_STRING -> equalsString(args);

      // ---- String encoding (24-25) ----
      case ENCODE_UTF8 -> encodeUtf8(args);
      case DECODE_UTF8 -> decodeUtf8(args);

      // ---- Integer-byte conversions (69-70) ----
      case BYTE_STRING_TO_INTEGER -> byteStringToInteger(args);
      case INTEGER_TO_BYTE_STRING -> integerToByteString(args);

      // ---- secp256k1 signatures (20-21) ----
      case VERIFY_ECDSA_SECP256K1_SIGNATURE -> verifyEcdsaSecp256k1(args);
      case VERIFY_SCHNORR_SECP256K1_SIGNATURE -> verifySchnorrSecp256k1(args);

      // ---- V3 bitwise builtins (78-89) ----
      case AND_BYTE_STRING -> andByteString(args);
      case OR_BYTE_STRING -> orByteString(args);
      case XOR_BYTE_STRING -> xorByteString(args);
      case COMPLEMENT_BYTE_STRING -> complementByteString(args);
      case READ_BIT -> readBit(args);
      case WRITE_BITS -> writeBits(args);
      case REPLICATE_BYTE -> replicateByte(args);
      case SHIFT_BYTE_STRING -> shiftByteString(args);
      case ROTATE_BYTE_STRING -> rotateByteString(args);
      case COUNT_SET_BITS -> countSetBits(args);
      case FIND_FIRST_SET_BIT -> findFirstSetBit(args);
      case EXP_MOD_INTEGER -> expModInteger(args);

      // ---- BLS12-381 (52-68, 73-77) ----
      case BLS12_381_G1_ADD -> blsG1Add(args);
      case BLS12_381_G1_NEG -> blsG1Neg(args);
      case BLS12_381_G1_SCALAR_MUL -> blsG1ScalarMul(args);
      case BLS12_381_G1_EQUAL -> blsG1Equal(args);
      case BLS12_381_G1_HASH_TO_GROUP -> blsG1HashToGroup(args);
      case BLS12_381_G1_COMPRESS -> blsG1Compress(args);
      case BLS12_381_G1_UNCOMPRESS -> blsG1Uncompress(args);
      case BLS12_381_G2_ADD -> blsG2Add(args);
      case BLS12_381_G2_NEG -> blsG2Neg(args);
      case BLS12_381_G2_SCALAR_MUL -> blsG2ScalarMul(args);
      case BLS12_381_G2_EQUAL -> blsG2Equal(args);
      case BLS12_381_G2_HASH_TO_GROUP -> blsG2HashToGroup(args);
      case BLS12_381_G2_COMPRESS -> blsG2Compress(args);
      case BLS12_381_G2_UNCOMPRESS -> blsG2Uncompress(args);
      case BLS12_381_MILLER_LOOP -> blsMillerLoop(args);
      case BLS12_381_MUL_ML_RESULT -> blsMulMlResult(args);
      case BLS12_381_FINAL_VERIFY -> blsFinalVerify(args);
      case BLS12_381_G1_ADD_AGGREGATE -> blsG1AddAggregate(args);
      case BLS12_381_G2_ADD_AGGREGATE -> blsG2AddAggregate(args);
      case BLS12_381_G1_VERIFY_AGGREGATE -> blsG1VerifyAggregate(args);
      case BLS12_381_G2_VERIFY_AGGREGATE -> blsG2VerifyAggregate(args);
      case BLS12_381_GG_VERIFY_AGGREGATE -> blsGgVerifyAggregate(args);

      // ---- ByteString comparisons (91-92) ----
      case LESS_THAN_BYTESTRING -> lessThanByteString(args);
      case LESS_THAN_EQUALS_BYTESTRING -> lessThanEqualsByteString(args);

      // ---- V3 list/array builtins (93-96) ----
      case DROP_LIST -> dropList(args);
      case LENGTH_OF_ARRAY -> lengthOfArray(args);
      case LIST_TO_ARRAY -> listToArray(args);
      case INDEX_ARRAY -> indexArray(args);
      case BLS12_381_G1_MULTI_SCALAR_MUL -> blsG1MultiScalarMul(args);
      case BLS12_381_G2_MULTI_SCALAR_MUL -> blsG2MultiScalarMul(args);

      // ---- Multi-asset Value / MaryEraValue (CIP-153) ----
      case INSERT_COIN -> insertCoin(args);
      case LOOKUP_COIN -> lookupCoin(args);
      case UNION_VALUE -> unionValue(args);
      case VALUE_CONTAINS -> valueContains(args);
      case VALUE_DATA -> valueData(args);
      case UN_VALUE_DATA -> unValueData(args);
      case SCALE_VALUE -> scaleValue(args);

      // ---- Unimplemented builtins (throw UnsupportedOperationException) ----
      default ->
          throw new UnsupportedOperationException("builtin " + builtin + " not yet implemented");
    };
  }

  // ===========================================================================
  // Integer arithmetic
  // ===========================================================================

  private static UplcAst.Const addInteger(List<UplcAst.Const> args) {
    checkArgCount(builtinName("addInteger"), args, 2);
    var a = getInteger(args, 0, "addInteger");
    var b = getInteger(args, 1, "addInteger");
    return new UplcAst.Const.IntegerValue(a.add(b));
  }

  private static UplcAst.Const subtractInteger(List<UplcAst.Const> args) {
    checkArgCount(builtinName("subtractInteger"), args, 2);
    var a = getInteger(args, 0, "subtractInteger");
    var b = getInteger(args, 1, "subtractInteger");
    return new UplcAst.Const.IntegerValue(a.subtract(b));
  }

  private static UplcAst.Const multiplyInteger(List<UplcAst.Const> args) {
    checkArgCount(builtinName("multiplyInteger"), args, 2);
    var a = getInteger(args, 0, "multiplyInteger");
    var b = getInteger(args, 1, "multiplyInteger");
    return new UplcAst.Const.IntegerValue(a.multiply(b));
  }

  /**
   * Floor division: rounds the quotient toward negative infinity. {@code divideInteger(a, b) =
   * floor(a / b)}.
   *
   * <p>Matches GMP's {@code mpz_fdiv_q} (floor division). Examples:
   *
   * <ul>
   *   <li>{@code 10 / 3 = 3} (3.33... → floor → 3)
   *   <li>{@code -10 / 3 = -4} (-3.33... → floor → -4)
   *   <li>{@code 10 / -3 = -4} (-3.33... → floor → -4)
   *   <li>{@code -10 / -3 = 3} (3.33... → floor → 3)
   * </ul>
   */
  private static UplcAst.Const divideInteger(List<UplcAst.Const> args) {
    checkArgCount(builtinName("divideInteger"), args, 2);
    var a = getInteger(args, 0, "divideInteger");
    var b = getInteger(args, 1, "divideInteger");
    checkDivisionByZero(b, "divideInteger");

    // Floor division: truncate toward zero, then adjust if signs differ
    BigInteger[] divAndRem = a.divideAndRemainder(b);
    BigInteger q = divAndRem[0];
    BigInteger r = divAndRem[1];

    if (r.signum() != 0 && r.signum() != b.signum()) {
      q = q.subtract(BigInteger.ONE);
    }
    return new UplcAst.Const.IntegerValue(q);
  }

  /**
   * Truncating division: rounds toward zero. {@code quotientInteger(a, b)} matches Java's standard
   * integer division.
   */
  private static UplcAst.Const quotientInteger(List<UplcAst.Const> args) {
    checkArgCount(builtinName("quotientInteger"), args, 2);
    var a = getInteger(args, 0, "quotientInteger");
    var b = getInteger(args, 1, "quotientInteger");
    checkDivisionByZero(b, "quotientInteger");

    // Java's BigInteger.divide does truncating division (toward zero)
    return new UplcAst.Const.IntegerValue(a.divide(b));
  }

  /**
   * Remainder of truncating division. {@code remainderInteger(a, b) = a - trunc(a / b) * b}. Sign
   * follows the dividend.
   */
  private static UplcAst.Const remainderInteger(List<UplcAst.Const> args) {
    checkArgCount(builtinName("remainderInteger"), args, 2);
    var a = getInteger(args, 0, "remainderInteger");
    var b = getInteger(args, 1, "remainderInteger");
    checkDivisionByZero(b, "remainderInteger");

    return new UplcAst.Const.IntegerValue(a.remainder(b));
  }

  /**
   * Modulo: remainder where result has the same sign as the divisor (floor division remainder,
   * matching GMP's mpz_mod). {@code modInteger(a, b) = a - floor(a/b) * b}.
   */
  private static UplcAst.Const modInteger(List<UplcAst.Const> args) {
    checkArgCount(builtinName("modInteger"), args, 2);
    var a = getInteger(args, 0, "modInteger");
    var b = getInteger(args, 1, "modInteger");
    checkDivisionByZero(b, "modInteger");

    // Floor-compatible mod: result has same sign as divisor
    BigInteger r = a.mod(b.abs());
    if (b.signum() < 0 && r.signum() != 0) {
      r = r.subtract(b.abs());
    }
    return new UplcAst.Const.IntegerValue(r);
  }

  private static UplcAst.Const equalsInteger(List<UplcAst.Const> args) {
    checkArgCount(builtinName("equalsInteger"), args, 2);
    var a = getInteger(args, 0, "equalsInteger");
    var b = getInteger(args, 1, "equalsInteger");
    return new UplcAst.Const.BoolValue(a.equals(b));
  }

  private static UplcAst.Const lessThanInteger(List<UplcAst.Const> args) {
    checkArgCount(builtinName("lessThanInteger"), args, 2);
    var a = getInteger(args, 0, "lessThanInteger");
    var b = getInteger(args, 1, "lessThanInteger");
    return new UplcAst.Const.BoolValue(a.compareTo(b) < 0);
  }

  private static UplcAst.Const lessThanEqualsInteger(List<UplcAst.Const> args) {
    checkArgCount(builtinName("lessThanEqualsInteger"), args, 2);
    var a = getInteger(args, 0, "lessThanEqualsInteger");
    var b = getInteger(args, 1, "lessThanEqualsInteger");
    return new UplcAst.Const.BoolValue(a.compareTo(b) <= 0);
  }

  // ===========================================================================
  // Bytestrings
  // ===========================================================================

  private static UplcAst.Const appendByteString(List<UplcAst.Const> args) {
    checkArgCount(builtinName("appendByteString"), args, 2);
    byte[] a = getByteString(args, 0, "appendByteString");
    byte[] b = getByteString(args, 1, "appendByteString");
    byte[] result = new byte[a.length + b.length];
    System.arraycopy(a, 0, result, 0, a.length);
    System.arraycopy(b, 0, result, a.length, b.length);
    return new UplcAst.Const.ByteStringValue(result);
  }

  /**
   * {@code consByteString(i, bs)} prepends a single byte derived from integer {@code i} to {@code
   * bs}. The byte derivation is <b>semantics-variant-keyed</b>, matching upstream {@code
   * PlutusCore.Default.Builtins} {@code toBuiltinMeaning … ConsByteString}:
   *
   * <ul>
   *   <li><b>Wrapping</b> ({@code consByteStringMeaning_V1}, variants A/B/D = PlutusV1/V2 at every
   *       protocol version): {@code i} is reduced <b>modulo 256</b> ({@code BS.cons . fromIntegral}
   *       — Haskell {@code fromIntegral :: Integer -&gt; Word8} keeps the low 8 bits, two's
   *       complement for negatives). Total: any {@code Integer} is accepted, never throws.
   *   <li><b>Strict</b> ({@code consByteStringMeaning_V2}, variants C/E = PlutusV3): {@code i} must
   *       be in {@code [0,255]} or evaluation fails.
   * </ul>
   *
   * @see CostModelFromFlat.CostModelTemplate#consByteStringWrapsByte()
   */
  private static UplcAst.Const consByteString(
      List<UplcAst.Const> args, CostModelFromFlat.CostModelTemplate variant) {
    checkArgCount(builtinName("consByteString"), args, 2);
    var byteVal = getInteger(args, 0, "consByteString");
    byte[] bs = getByteString(args, 1, "consByteString");

    int b;
    if (variant.consByteStringWrapsByte()) {
      // V1-meaning (PlutusV1/V2): reduce modulo 256, never fail. BigInteger.mod takes a positive
      // modulus and returns a non-negative result in [0,255] for any sign of i — exactly the
      // Word8-truncation Haskell's `fromIntegral` performs (low 8 bits, two's complement).
      b = byteVal.mod(BigInteger.valueOf(256)).intValueExact();
    } else {
      // V2-meaning (PlutusV3): strict [0,255]. .intValueExact() throws "BigInteger out of int
      // range" for |i| ≥ 2^31 — a stricter rejection of the same out-of-range argument.
      b = byteVal.intValueExact();
      if (b < 0 || b > 255) {
        throw new IllegalArgumentException("consByteString: byte value must be 0-255, got " + b);
      }
    }

    byte[] result = new byte[bs.length + 1];
    result[0] = (byte) b;
    System.arraycopy(bs, 0, result, 1, bs.length);
    return new UplcAst.Const.ByteStringValue(result);
  }

  private static UplcAst.Const sliceByteString(List<UplcAst.Const> args) {
    checkArgCount(builtinName("sliceByteString"), args, 3);
    var startBI = getInteger(args, 0, "sliceByteString");
    var countBI = getInteger(args, 1, "sliceByteString");
    byte[] bs = getByteString(args, 2, "sliceByteString");

    long start = startBI.longValue();
    long count = countBI.longValue();

    // Clamp negative start to 0
    if (start < 0) {
      start = 0;
    }
    // Clamp negative count to 0
    if (count < 0) {
      count = 0;
    }

    // If start is beyond the bytestring, result is empty
    if (start >= bs.length) {
      return new UplcAst.Const.ByteStringValue(new byte[0]);
    }

    // Clamp length to available bytes
    if (start + count > bs.length) {
      count = bs.length - start;
    }

    byte[] result = new byte[(int) count];
    System.arraycopy(bs, (int) start, result, 0, (int) count);
    return new UplcAst.Const.ByteStringValue(result);
  }

  private static UplcAst.Const lengthOfByteString(List<UplcAst.Const> args) {
    checkArgCount(builtinName("lengthOfByteString"), args, 1);
    byte[] bs = getByteString(args, 0, "lengthOfByteString");
    return new UplcAst.Const.IntegerValue(BigInteger.valueOf(bs.length));
  }

  private static UplcAst.Const indexByteString(List<UplcAst.Const> args) {
    checkArgCount(builtinName("indexByteString"), args, 2);
    byte[] bs = getByteString(args, 0, "indexByteString");
    var idx = getInteger(args, 1, "indexByteString");

    int i = idx.intValueExact();
    if (i < 0 || i >= bs.length) {
      throw new IndexOutOfBoundsException(
          "indexByteString: index " + i + " out of bounds for bytestring of length " + bs.length);
    }
    return new UplcAst.Const.IntegerValue(BigInteger.valueOf(bs[i] & 0xFF));
  }

  private static UplcAst.Const equalsByteString(List<UplcAst.Const> args) {
    checkArgCount(builtinName("equalsByteString"), args, 2);
    byte[] a = getByteString(args, 0, "equalsByteString");
    byte[] b = getByteString(args, 1, "equalsByteString");
    return new UplcAst.Const.BoolValue(Arrays.equals(a, b));
  }

  // ===========================================================================
  // Bool / Unit
  // ===========================================================================

  private static UplcAst.Const ifThenElse(List<UplcAst.Const> args) {
    checkArgCount(builtinName("ifThenElse"), args, 3);
    boolean cond = getBool(args, 0, "ifThenElse");
    // Return second arg if true, third arg if false
    return cond ? args.get(1) : args.get(2);
  }

  private static UplcAst.Const chooseUnit(List<UplcAst.Const> args) {
    checkArgCount(builtinName("chooseUnit"), args, 2);
    // First arg is unit (ignored, just checked), second arg is returned
    getUnit(args, 0, "chooseUnit");
    return args.get(1);
  }

  // ===========================================================================
  // Pairs / Lists
  // ===========================================================================

  private static UplcAst.Const fstPair(List<UplcAst.Const> args) {
    checkArgCount(builtinName("fstPair"), args, 1);
    var pair = getProtoPair(args, 0, "fstPair");
    return pair.fst();
  }

  private static UplcAst.Const sndPair(List<UplcAst.Const> args) {
    checkArgCount(builtinName("sndPair"), args, 1);
    var pair = getProtoPair(args, 0, "sndPair");
    return pair.snd();
  }

  private static UplcAst.Const chooseList(List<UplcAst.Const> args) {
    checkArgCount(builtinName("chooseList"), args, 3);
    var list = getProtoList(args, 0, "chooseList");
    // If list is empty, return first arg; else return second arg
    return list.elements().isEmpty() ? args.get(1) : args.get(2);
  }

  private static UplcAst.Const mkCons(List<UplcAst.Const> args) {
    checkArgCount(builtinName("mkCons"), args, 2);
    var head = args.get(0);
    var tail = getProtoList(args, 1, "mkCons");
    // mkCons unlifts its head AS the list's element type. We enforce this only
    // when the list's element type is *explicitly* known — i.e. an empty typed
    // list from mkNilData/mkNilPairData (DATA / PAIR), where there is no head to
    // infer from. We deliberately do NOT infer the type from existing elements:
    // bean parses some literals inconsistently (e.g. `(con (list
    // bls12_381_G2_element) [0x..])` elements decode as bytestrings while a
    // standalone G2 literal is a typed element), so inference would raise false
    // mismatches. A head whose coarse type is unknown (null) is also left
    // permissive.
    UplcAst.Type listType = tail.elementType();
    UplcAst.Type headType = typeOf(head);
    if (listType != null && headType != null && headType != listType) {
      throw new IllegalArgumentException(
          "mkCons: element type mismatch — cannot cons "
              + headType
              + " onto a list of "
              + listType);
    }
    var elements = new ArrayList<UplcAst.Const>(tail.elements().size() + 1);
    elements.add(head);
    elements.addAll(tail.elements());
    return new UplcAst.Const.ProtoList(listType, elements);
  }

  /**
   * The coarse {@link UplcAst.Type} of a constant, for {@code mkCons} element-type checking.
   * Returns {@code null} for types not represented in {@link UplcAst.Type} (Array, BLS elements,
   * Value) so the check stays permissive rather than wrong.
   */
  private static UplcAst.Type typeOf(UplcAst.Const c) {
    return switch (c) {
      case UplcAst.Const.IntegerValue _ -> UplcAst.Type.INTEGER;
      case UplcAst.Const.ByteStringValue _ -> UplcAst.Type.BYTESTRING;
      case UplcAst.Const.StringValue _ -> UplcAst.Type.STRING;
      case UplcAst.Const.UnitValue _ -> UplcAst.Type.UNIT;
      case UplcAst.Const.BoolValue _ -> UplcAst.Type.BOOL;
      case UplcAst.Const.DataValue _ -> UplcAst.Type.DATA;
      case UplcAst.Const.ProtoPair _ -> UplcAst.Type.PAIR;
      case UplcAst.Const.ProtoList _ -> UplcAst.Type.LIST;
      default -> null;
    };
  }

  private static UplcAst.Const headList(List<UplcAst.Const> args) {
    checkArgCount(builtinName("headList"), args, 1);
    var list = getNonEmptyProtoList(args, 0, "headList");
    return list.elements().get(0);
  }

  private static UplcAst.Const tailList(List<UplcAst.Const> args) {
    checkArgCount(builtinName("tailList"), args, 1);
    var list = getNonEmptyProtoList(args, 0, "tailList");
    // Preserve the element type so a later mkCons onto an emptied list still
    // unlifts its head as the right type.
    return new UplcAst.Const.ProtoList(
        list.elementType(), list.elements().subList(1, list.elements().size()));
  }

  private static UplcAst.Const nullList(List<UplcAst.Const> args) {
    checkArgCount(builtinName("nullList"), args, 1);
    var list = getProtoList(args, 0, "nullList");
    return new UplcAst.Const.BoolValue(list.elements().isEmpty());
  }

  // ===========================================================================
  // Data: Basic CBOR encoding / decoding helpers
  // ===========================================================================

  // Data constants:
  // I  → integer (CBOR major type 0/1, or tagged 2/3 for bignum)
  // B  → bytestring (CBOR major type 2)
  // Constr → tagged array: tag 121+n (compact 0-6), tag 1280+(n-7) (7-127), or tag 102 (general)
  // Map → map (CBOR major type 5)
  // List → indefinite array (0x9f ... 0xff)

  private static UplcAst.Const iData(List<UplcAst.Const> args) {
    checkArgCount(builtinName("iData"), args, 1);
    var n = getInteger(args, 0, "iData");
    byte[] cbor = encodeCborInteger(n);
    return new UplcAst.Const.DataValue(cbor);
  }

  private static UplcAst.Const bData(List<UplcAst.Const> args) {
    checkArgCount(builtinName("bData"), args, 1);
    byte[] bs = getByteString(args, 0, "bData");
    byte[] cbor = encodeCborByteString(bs);
    return new UplcAst.Const.DataValue(cbor);
  }

  private static UplcAst.Const unIData(List<UplcAst.Const> args) {
    checkArgCount(builtinName("unIData"), args, 1);
    byte[] cbor = getData(args, 0, "unIData");
    BigInteger n = decodeCborInteger(cbor);
    return new UplcAst.Const.IntegerValue(n);
  }

  private static UplcAst.Const unBData(List<UplcAst.Const> args) {
    checkArgCount(builtinName("unBData"), args, 1);
    byte[] cbor = getData(args, 0, "unBData");
    byte[] bs = decodeCborByteString(cbor);
    return new UplcAst.Const.ByteStringValue(bs);
  }

  private static UplcAst.Const constrData(List<UplcAst.Const> args) {
    checkArgCount(builtinName("constrData"), args, 2);
    var tag = getInteger(args, 0, "constrData");
    var list = getProtoList(args, 1, "constrData");

    // Validate that list elements are Data values
    for (int i = 0; i < list.elements().size(); i++) {
      if (!(list.elements().get(i) instanceof UplcAst.Const.DataValue)) {
        throw new IllegalArgumentException("constrData: argument " + i + " is not a Data value");
      }
    }

    byte[] cbor = encodeCborConstr(tag, list);
    return new UplcAst.Const.DataValue(cbor);
  }

  private static UplcAst.Const mapData(List<UplcAst.Const> args) {
    checkArgCount(builtinName("mapData"), args, 1);
    var list = getProtoList(args, 0, "mapData");

    // The list must contain ProtoPairs of DataValues
    List<UplcAst.Const.ProtoPair> pairs = new ArrayList<>();
    for (int i = 0; i < list.elements().size(); i++) {
      var elem = list.elements().get(i);
      if (!(elem instanceof UplcAst.Const.ProtoPair pair)) {
        throw new IllegalArgumentException("mapData: element " + i + " is not a pair");
      }
      if (!(pair.fst() instanceof UplcAst.Const.DataValue)) {
        throw new IllegalArgumentException("mapData: element " + i + " key is not a Data value");
      }
      if (!(pair.snd() instanceof UplcAst.Const.DataValue)) {
        throw new IllegalArgumentException("mapData: element " + i + " value is not a Data value");
      }
      pairs.add(pair);
    }

    byte[] cbor = encodeCborMap(pairs);
    return new UplcAst.Const.DataValue(cbor);
  }

  private static UplcAst.Const listData(List<UplcAst.Const> args) {
    checkArgCount(builtinName("listData"), args, 1);
    var list = getProtoList(args, 0, "listData");

    // Validate that list elements are Data values
    for (int i = 0; i < list.elements().size(); i++) {
      if (!(list.elements().get(i) instanceof UplcAst.Const.DataValue)) {
        throw new IllegalArgumentException("listData: element " + i + " is not a Data value");
      }
    }

    byte[] cbor = encodeCborList(list);
    return new UplcAst.Const.DataValue(cbor);
  }

  private static UplcAst.Const unConstrData(List<UplcAst.Const> args) {
    checkArgCount(builtinName("unConstrData"), args, 1);
    byte[] cbor = getData(args, 0, "unConstrData");
    var pair = decodeCborConstr(cbor);
    return pair;
  }

  private static UplcAst.Const unMapData(List<UplcAst.Const> args) {
    checkArgCount(builtinName("unMapData"), args, 1);
    byte[] cbor = getData(args, 0, "unMapData");
    return decodeCborMap(cbor);
  }

  private static UplcAst.Const unListData(List<UplcAst.Const> args) {
    checkArgCount(builtinName("unListData"), args, 1);
    byte[] cbor = getData(args, 0, "unListData");
    return decodeCborList(cbor);
  }

  private static UplcAst.Const equalsData(List<UplcAst.Const> args) {
    checkArgCount(builtinName("equalsData"), args, 2);
    byte[] a = getData(args, 0, "equalsData");
    byte[] b = getData(args, 1, "equalsData");
    // Plutus `equalsData` is STRUCTURAL (derived Eq Data), not byte equality:
    // two Data values can be semantically equal yet differ in CBOR (definite vs
    // indefinite lengths, bignum vs not, chunked vs not). A bean-constructed Data
    // compared against an on-chain one byte-wise would wrongly differ — so compare
    // the decoded trees.
    return new UplcAst.Const.BoolValue(dataStructEquals(a, b));
  }

  /** Structural equality of two CBOR-encoded Plutus {@code Data} values. */
  private static boolean dataStructEquals(byte[] a, byte[] b) {
    return dataStructEquals(a, b, 0);
  }

  private static boolean dataStructEquals(byte[] a, byte[] b, int depth) {
    if (depth > MAX_DATA_DEPTH) {
      throw new CekMachine.CekException("equalsData: Data nesting exceeds " + MAX_DATA_DEPTH);
    }
    int ca = classifyData(a);
    int cb = classifyData(b);
    if (ca != cb) {
      return false;
    }
    return switch (ca) {
      case 4 -> decodeCborInteger(a).equals(decodeCborInteger(b)); // I
      case 5 -> Arrays.equals(decodeCborByteString(a), decodeCborByteString(b)); // B
      case 3 -> dataListEquals(decodeCborList(a), decodeCborList(b), depth); // List
      case 1 -> { // Constr: tag + fields
        var pa = decodeCborConstr(a);
        var pb = decodeCborConstr(b);
        yield ((UplcAst.Const.IntegerValue) pa.fst())
                .value()
                .equals(((UplcAst.Const.IntegerValue) pb.fst()).value())
            && dataListEquals(
                (UplcAst.Const.ProtoList) pa.snd(), (UplcAst.Const.ProtoList) pb.snd(), depth);
      }
      case 2 -> { // Map: positional list of (Data, Data) pairs
        var ma = decodeCborMap(a).elements();
        var mb = decodeCborMap(b).elements();
        if (ma.size() != mb.size()) {
          yield false;
        }
        for (int i = 0; i < ma.size(); i++) {
          var pa = (UplcAst.Const.ProtoPair) ma.get(i);
          var pb = (UplcAst.Const.ProtoPair) mb.get(i);
          if (!dataStructEquals(dataBytes(pa.fst()), dataBytes(pb.fst()), depth + 1)
              || !dataStructEquals(dataBytes(pa.snd()), dataBytes(pb.snd()), depth + 1)) {
            yield false;
          }
        }
        yield true;
      }
      default -> Arrays.equals(a, b); // unreachable; defensive
    };
  }

  private static boolean dataListEquals(
      UplcAst.Const.ProtoList la, UplcAst.Const.ProtoList lb, int depth) {
    if (la.elements().size() != lb.elements().size()) {
      return false;
    }
    for (int i = 0; i < la.elements().size(); i++) {
      if (!dataStructEquals(
          dataBytes(la.elements().get(i)), dataBytes(lb.elements().get(i)), depth + 1)) {
        return false;
      }
    }
    return true;
  }

  private static byte[] dataBytes(UplcAst.Const c) {
    return ((UplcAst.Const.DataValue) c).cbor();
  }

  private static UplcAst.Const serialiseData(List<UplcAst.Const> args) {
    checkArgCount(builtinName("serialiseData"), args, 1);
    byte[] cbor = getData(args, 0, "serialiseData");
    // serialiseData yields the CANONICAL Plutus Data encoding (PlutusCore.Data.encodeData), NOT
    // bean's stored CBOR — which may be non-canonical: constrData builds Constr field arrays with a
    // DEFINITE length (e.g. 0x82), but Plutus encodes a non-empty Constr/List array as INDEFINITE
    // (0x9f … 0xff), and an empty one as 0x80. Returning the stored bytes made
    // blake2b(serialiseData d) diverge from the node, so a hash-checking validator hit `error`
    // where the chain succeeded (e.g. mint tx 26fe5318… — a self-inflicted phase-2 divergence).
    // Re-encode canonically here. See phase2-cost-application-drift + Cardano PlutusCore.Data.
    return new UplcAst.Const.ByteStringValue(canonicalizeData(cbor));
  }

  /**
   * Re-encode a Plutus {@code Data} CBOR value into its canonical form, matching {@code
   * PlutusCore.Data.encodeData}: {@code Constr 0..6} → CBOR tag {@code 121+i}; {@code 7..127} → tag
   * {@code 1280+(i-7)}; otherwise → tag {@code 102}, {@code [i, fields]}. A Constr field list and a
   * {@code List} are encoded INDEFINITE ({@code 0x9f … 0xff}) when non-empty, DEFINITE {@code 0x80}
   * when empty. A {@code Map} is a definite-length map. An integer is minimal, or a tag-2/3 bignum
   * when it exceeds 64 bits. A byte string ≤64 bytes is single, else 64-byte indefinite chunks.
   * Idempotent on already-canonical input.
   */
  static byte[] canonicalizeData(byte[] cbor) {
    return canonicalizeData(cbor, 0);
  }

  /**
   * Generous {@code Data} nesting backstop. The phase-2 eval runs on a large stack (DeepStack), so
   * realistic-deep Data (a ~8 000-deep redeemer) is handled like cardano-node; this cap only fails
   * closed on a truly-pathological depth, keeping the worker stack from overflowing (U-2).
   */
  private static final int MAX_DATA_DEPTH = 100_000;

  private static byte[] canonicalizeData(byte[] cbor, int depth) {
    if (depth > MAX_DATA_DEPTH) {
      throw new CekMachine.CekException("serialiseData: Data nesting exceeds " + MAX_DATA_DEPTH);
    }
    return switch (classifyData(cbor)) {
      case 1 -> { // Constr
        UplcAst.Const.ProtoPair p = decodeCborConstr(cbor);
        BigInteger tag = ((UplcAst.Const.IntegerValue) p.fst()).value();
        List<byte[]> fields = new ArrayList<>();
        for (UplcAst.Const e : ((UplcAst.Const.ProtoList) p.snd()).elements()) {
          fields.add(canonicalizeData(((UplcAst.Const.DataValue) e).cbor(), depth + 1));
        }
        yield canonicalConstr(tag, fields);
      }
      case 2 -> { // Map (definite-length)
        List<UplcAst.Const> entries = decodeCborMap(cbor).elements();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] header = new byte[headerSize(entries.size())];
        encodeCborHeader(header, 0, 5, entries.size());
        out.writeBytes(header);
        for (UplcAst.Const e : entries) {
          UplcAst.Const.ProtoPair kv = (UplcAst.Const.ProtoPair) e;
          out.writeBytes(canonicalizeData(((UplcAst.Const.DataValue) kv.fst()).cbor(), depth + 1));
          out.writeBytes(canonicalizeData(((UplcAst.Const.DataValue) kv.snd()).cbor(), depth + 1));
        }
        yield out.toByteArray();
      }
      case 3 -> { // List
        List<byte[]> elems = new ArrayList<>();
        for (UplcAst.Const e : decodeCborList(cbor).elements()) {
          elems.add(canonicalizeData(((UplcAst.Const.DataValue) e).cbor(), depth + 1));
        }
        yield canonicalArray(elems);
      }
      case 4 -> encodeCborInteger(decodeCborInteger(cbor)); // minimal / tag-2|3 bignum
      case 5 -> canonicalBytes(decodeCborByteString(cbor));
      default -> cbor;
    };
  }

  private static final BigInteger SEVEN = BigInteger.valueOf(7);
  private static final BigInteger ONE_TWENTY_EIGHT = BigInteger.valueOf(128);

  /** Canonical {@code Constr} head + its (already-canonical) field encodings. */
  private static byte[] canonicalConstr(BigInteger tag, List<byte[]> fields) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    if (tag.signum() >= 0 && tag.compareTo(SEVEN) < 0) {
      out.write(0xD8);
      out.write(121 + tag.intValueExact());
    } else if (tag.compareTo(SEVEN) >= 0 && tag.compareTo(ONE_TWENTY_EIGHT) < 0) {
      int ct = 1280 + (tag.intValueExact() - 7);
      out.write(0xD9);
      out.write((ct >> 8) & 0xff);
      out.write(ct & 0xff);
    } else {
      out.write(0xD8);
      out.write(102);
      out.write(0x82); // [tag, fields]
      out.writeBytes(encodeCborInteger(tag));
    }
    out.writeBytes(canonicalArray(fields));
    return out.toByteArray();
  }

  /**
   * A Plutus {@code Data} array: indefinite ({@code 0x9f … 0xff}) if non-empty, else {@code 0x80}.
   */
  private static byte[] canonicalArray(List<byte[]> items) {
    if (items.isEmpty()) {
      return new byte[] {(byte) 0x80};
    }
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(0x9f);
    for (byte[] it : items) {
      out.writeBytes(it);
    }
    out.write(0xff);
    return out.toByteArray();
  }

  /** A byte string: single CBOR bytes ≤64, else 64-byte indefinite chunks ({@code 0x5f … 0xff}). */
  private static byte[] canonicalBytes(byte[] b) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    if (b.length <= 64) {
      byte[] header = new byte[headerSize(b.length)];
      encodeCborHeader(header, 0, 2, b.length);
      out.writeBytes(header);
      out.writeBytes(b);
      return out.toByteArray();
    }
    out.write(0x5f); // indefinite-length byte string
    for (int off = 0; off < b.length; off += 64) {
      int len = Math.min(64, b.length - off);
      byte[] header = new byte[headerSize(len)];
      encodeCborHeader(header, 0, 2, len);
      out.writeBytes(header);
      out.write(b, off, len);
    }
    out.write(0xff);
    return out.toByteArray();
  }

  private static UplcAst.Const chooseData(List<UplcAst.Const> args) {
    checkArgCount(builtinName("chooseData"), args, 6);
    byte[] cbor = getData(args, 0, "chooseData");

    // Determine which branch to take based on CBOR major type
    // args[0] = data, args[1] = constr_case, args[2] = map_case,
    // args[3] = list_case, args[4] = int_case, args[5] = byte_case
    int branchIdx = classifyData(cbor); // 1=constr, 2=map, 3=list, 4=integer, 5=bytestring
    return args.get(branchIdx);
  }

  private static UplcAst.Const mkPairData(List<UplcAst.Const> args) {
    checkArgCount(builtinName("mkPairData"), args, 2);
    var fst = getDataValue(args, 0, "mkPairData");
    var snd = getDataValue(args, 1, "mkPairData");
    return new UplcAst.Const.ProtoPair(fst, snd);
  }

  // mkNilData : () -> list data   and   mkNilPairData : () -> list (pair data data)
  // both yield an EMPTY LIST (not a Data value). The list is tagged with its
  // element type so that a later `mkCons` unlifts its head as that type — consing
  // a Data onto it succeeds, consing a mismatched value fails (conformance
  // mkCons-fail; real validators build the ScriptContext list this way).
  private static UplcAst.Const mkNilData(List<UplcAst.Const> args) {
    checkArgCount(builtinName("mkNilData"), args, 1);
    getUnit(args, 0, "mkNilData");
    return new UplcAst.Const.ProtoList(UplcAst.Type.DATA, List.of());
  }

  private static UplcAst.Const mkNilPairData(List<UplcAst.Const> args) {
    checkArgCount(builtinName("mkNilPairData"), args, 1);
    getUnit(args, 0, "mkNilPairData");
    return new UplcAst.Const.ProtoList(UplcAst.Type.PAIR, List.of());
  }

  // ===========================================================================
  // Cryptography / hashing builtins
  // ===========================================================================

  private static UplcAst.Const sha2_256(List<UplcAst.Const> args) {
    checkArgCount(builtinName("sha2_256"), args, 1);
    byte[] data = getByteString(args, 0, "sha2_256");
    byte[] hash = messageDigest("SHA-256", data);
    return new UplcAst.Const.ByteStringValue(hash);
  }

  private static UplcAst.Const sha3_256(List<UplcAst.Const> args) {
    checkArgCount(builtinName("sha3_256"), args, 1);
    byte[] data = getByteString(args, 0, "sha3_256");
    byte[] hash = messageDigest("SHA3-256", data);
    return new UplcAst.Const.ByteStringValue(hash);
  }

  private static UplcAst.Const blake2b_256(List<UplcAst.Const> args) {
    checkArgCount(builtinName("blake2b_256"), args, 1);
    byte[] data = getByteString(args, 0, "blake2b_256");
    byte[] hash = Blake2b.hash256(data);
    return new UplcAst.Const.ByteStringValue(hash);
  }

  private static UplcAst.Const blake2b_224(List<UplcAst.Const> args) {
    checkArgCount(builtinName("blake2b_224"), args, 1);
    byte[] data = getByteString(args, 0, "blake2b_224");
    byte[] hash = Blake2b.hash224(data);
    return new UplcAst.Const.ByteStringValue(hash);
  }

  private static UplcAst.Const ripemd160(List<UplcAst.Const> args) {
    checkArgCount(builtinName("ripemd160"), args, 1);
    byte[] data = getByteString(args, 0, "ripemd160");
    var digest = new org.bouncycastle.crypto.digests.RIPEMD160Digest();
    byte[] hash = new byte[digest.getDigestSize()];
    digest.update(data, 0, data.length);
    digest.doFinal(hash, 0);
    return new UplcAst.Const.ByteStringValue(hash);
  }

  private static UplcAst.Const keccak_256(List<UplcAst.Const> args) {
    checkArgCount(builtinName("keccak_256"), args, 1);
    byte[] data = getByteString(args, 0, "keccak_256");
    KeccakDigest digest = new KeccakDigest(256);
    digest.update(data, 0, data.length);
    byte[] hash = new byte[32];
    digest.doFinal(hash, 0);
    return new UplcAst.Const.ByteStringValue(hash);
  }

  /** Helper: compute a MessageDigest hash. */
  private static byte[] messageDigest(String algorithm, byte[] data) {
    try {
      return MessageDigest.getInstance(algorithm).digest(data);
    } catch (NoSuchAlgorithmException e) {
      throw new UnsupportedOperationException("hash algorithm " + algorithm + " not available", e);
    }
  }

  // ===========================================================================
  // Ed25519 signature verification
  // ===========================================================================

  private static UplcAst.Const verifyEd25519(List<UplcAst.Const> args) {
    checkArgCount(builtinName("verifyEd25519"), args, 3);
    byte[] publicKey = getByteString(args, 0, "verifyEd25519");
    byte[] message = getByteString(args, 1, "verifyEd25519");
    byte[] signature = getByteString(args, 2, "verifyEd25519");
    boolean valid = Ed25519.verifyOrThrow(publicKey, message, signature);
    return new UplcAst.Const.BoolValue(valid);
  }

  // ===========================================================================
  // secp256k1 ECDSA
  // ===========================================================================

  private static final java.math.BigInteger SECP256K1_N =
      new java.math.BigInteger(
          "FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEBAAEDCE6AF48A03BBFD25E8CD0364141", 16);
  private static final java.math.BigInteger SECP256K1_N_HALF = SECP256K1_N.shiftRight(1);

  private static UplcAst.Const verifyEcdsaSecp256k1(List<UplcAst.Const> args) {
    checkArgCount(builtinName("verifyEcdsaSecp256k1Signature"), args, 3);
    byte[] publicKey = getByteString(args, 0, "verifyEcdsaSecp256k1Signature");
    byte[] message = getByteString(args, 1, "verifyEcdsaSecp256k1Signature");
    byte[] signature = getByteString(args, 2, "verifyEcdsaSecp256k1Signature");
    // Failure semantics must match the canonical Plutus denotation
    // (PlutusCore/Crypto/Secp256k1.hs) + libsecp256k1: a script ERROR arises ONLY from a
    // malformed input — a non-32-byte message, a bad public-key encoding, or a compact-signature
    // PARSE OVERFLOW (r >= N or s >= N, which secp256k1_ecdsa_signature_parse_compact rejects). A
    // well-formed-but-non-verifying signature — INCLUDING r==0 / s==0 (which parse fine; an
    // all-zero signature is a common on-chain optional/threshold-sig slot) — must evaluate to the
    // boolean FALSE, NOT abort the script (verifyDSIGN = Left _ ⇒ False). See
    // lode/research/crypto/ecdsa-verify-zero-sig-rca.md.
    if (message.length != 32)
      throw new CekMachine.CekException("verifyEcdsaSecp256k1Signature: message must be 32 bytes");
    if (signature.length != 64)
      throw new CekMachine.CekException(
          "verifyEcdsaSecp256k1Signature: signature must be 64 bytes");
    java.math.BigInteger r =
        new java.math.BigInteger(1, java.util.Arrays.copyOfRange(signature, 0, 32));
    java.math.BigInteger s =
        new java.math.BigInteger(1, java.util.Arrays.copyOfRange(signature, 32, 64));
    // Compact-parse overflow is the ONLY range condition that is a script error (r,s in [0, N)).
    if (r.compareTo(SECP256K1_N) >= 0)
      throw new CekMachine.CekException("verifyEcdsaSecp256k1Signature: r out of range");
    if (s.compareTo(SECP256K1_N) >= 0)
      throw new CekMachine.CekException("verifyEcdsaSecp256k1Signature: s out of range");
    // Reject high-S signatures (BIP62 low-S rule): a parseable but non-canonical sig ⇒ False.
    if (s.compareTo(SECP256K1_N_HALF) > 0) return new UplcAst.Const.BoolValue(false);
    try {
      // BouncyCastle's ECDSASigner.verifySignature returns false (does not throw) for any in-range
      // non-verifying signature, including r==0 / s==0 — so a well-formed sig that simply fails to
      // verify yields the boolean False, matching libsecp256k1.
      boolean valid =
          com.zw3rk.bean.crypto.Secp256k1.verifyOrThrow(publicKey, message, signature);
      return new UplcAst.Const.BoolValue(valid);
    } catch (java.io.IOException e) {
      throw new RuntimeException("secp256k1 signature decoding failed", e);
    }
  }

  private static UplcAst.Const verifySchnorrSecp256k1(List<UplcAst.Const> args) {
    checkArgCount(builtinName("verifySchnorrSecp256k1Signature"), args, 3);
    byte[] publicKey = getByteString(args, 0, "verifySchnorrSecp256k1Signature");
    byte[] message = getByteString(args, 1, "verifySchnorrSecp256k1Signature");
    byte[] signature = getByteString(args, 2, "verifySchnorrSecp256k1Signature");
    boolean valid =
        com.zw3rk.bean.crypto.SchnorrBip340.verifyOrThrow(publicKey, message, signature);
    return new UplcAst.Const.BoolValue(valid);
  }

  // ===========================================================================
  // String encoding builtins
  // ===========================================================================

  private static UplcAst.Const encodeUtf8(List<UplcAst.Const> args) {
    checkArgCount(builtinName("encodeUtf8"), args, 1);
    if (!(args.getFirst() instanceof UplcAst.Const.StringValue sv)) {
      throw new IllegalArgumentException("encodeUtf8: expected StringValue argument");
    }
    // encodeUtf8: BuiltinString -> BuiltinByteString
    byte[] utf8 = sv.value().getBytes(StandardCharsets.UTF_8);
    return new UplcAst.Const.ByteStringValue(utf8);
  }

  private static UplcAst.Const decodeUtf8(List<UplcAst.Const> args) {
    checkArgCount(builtinName("decodeUtf8"), args, 1);
    byte[] data = getByteString(args, 0, "decodeUtf8");
    // decodeUtf8: BuiltinByteString -> BuiltinString
    // Must reject invalid UTF-8 sequences with evaluation failure
    java.nio.charset.CharsetDecoder decoder = java.nio.charset.StandardCharsets.UTF_8.newDecoder();
    decoder.onMalformedInput(java.nio.charset.CodingErrorAction.REPORT);
    decoder.onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT);
    try {
      String result = decoder.decode(java.nio.ByteBuffer.wrap(data)).toString();
      return new UplcAst.Const.StringValue(result);
    } catch (java.nio.charset.CharacterCodingException e) {
      throw new CekMachine.CekException("decodeUtf8: invalid UTF-8 sequence");
    }
  }

  // ===========================================================================
  // String operations builtins
  // ===========================================================================

  private static UplcAst.Const appendString(List<UplcAst.Const> args) {
    checkArgCount(builtinName("appendString"), args, 2);
    String a = getString(args, 0, "appendString");
    String b = getString(args, 1, "appendString");
    return new UplcAst.Const.StringValue(a + b);
  }

  private static UplcAst.Const equalsString(List<UplcAst.Const> args) {
    checkArgCount(builtinName("equalsString"), args, 2);
    String a = getString(args, 0, "equalsString");
    String b = getString(args, 1, "equalsString");
    return new UplcAst.Const.BoolValue(a.equals(b));
  }

  // ===========================================================================
  // Integer-byte string conversions
  // ===========================================================================

  /**
   * BYTE_STRING_TO_INTEGER: converts a ByteString to an Integer. The second argument is an
   * endianness Bool: true = big-endian, false = little-endian.
   */
  private static UplcAst.Const byteStringToInteger(List<UplcAst.Const> args) {
    checkArgCount(builtinName("byteStringToInteger"), args, 2);
    boolean bigEndian = getBool(args, 0, "byteStringToInteger");
    byte[] bytes = getByteString(args, 1, "byteStringToInteger");

    BigInteger result;
    if (bytes.length == 0) {
      result = BigInteger.ZERO;
    } else if (bigEndian) {
      result = new BigInteger(1, bytes); // unsigned big-endian
    } else {
      // Little-endian: reverse bytes, then parse as unsigned big-endian
      byte[] reversed = new byte[bytes.length];
      for (int i = 0; i < bytes.length; i++) {
        reversed[i] = bytes[bytes.length - 1 - i];
      }
      result = new BigInteger(1, reversed);
    }
    return new UplcAst.Const.IntegerValue(result);
  }

  /**
   * INTEGER_TO_BYTE_STRING: converts an Integer to a ByteString. First arg: Integer value. Second
   * arg: Integer minimum width (bytes). Output is always unsigned big-endian, padded with leading
   * zeros as needed; if negative, outputs twos-complement representation.
   */
  private static UplcAst.Const integerToByteString(List<UplcAst.Const> args) {
    checkArgCount(builtinName("integerToByteString"), args, 3);
    boolean bigEndian = getBool(args, 0, "integerToByteString");
    BigInteger widthBI = getInteger(args, 1, "integerToByteString");
    if (widthBI.signum() < 0)
      throw new CekMachine.CekException("integerToByteString: negative width");
    if (widthBI.compareTo(BigInteger.valueOf(8192)) > 0)
      throw new CekMachine.CekException("integerToByteString: width too large");
    BigInteger value = getInteger(args, 2, "integerToByteString");
    if (value.signum() < 0)
      throw new CekMachine.CekException("integerToByteString: negative input not allowed");

    if (value.signum() == 0) {
      // Zero: output all-zero bytes of the requested width (empty if unbounded)
      if (widthBI.signum() == 0) return new UplcAst.Const.ByteStringValue(new byte[0]);
      byte[] result = new byte[widthBI.intValueExact()];
      return new UplcAst.Const.ByteStringValue(result);
    }

    byte[] raw = value.toByteArray();
    int offset = (raw.length > 1 && raw[0] == 0) ? 1 : 0;
    int rawLen = raw.length - offset;
    if (widthBI.signum() > 0 && rawLen > widthBI.intValueExact())
      throw new CekMachine.CekException("integerToByteString: value too large for width");
    int outLen = widthBI.signum() > 0 ? widthBI.intValueExact() : rawLen;
    if (outLen > 8192) throw new CekMachine.CekException("integerToByteString: value too large");
    byte[] result = new byte[outLen];
    System.arraycopy(raw, offset, result, outLen - rawLen, rawLen);
    if (!bigEndian) {
      for (int i = 0; i < result.length / 2; i++) {
        byte tmp = result[i];
        result[i] = result[result.length - 1 - i];
        result[result.length - 1 - i] = tmp;
      }
    }
    return new UplcAst.Const.ByteStringValue(result);
  }

  // ===========================================================================
  // CBOR encoding helpers (minimal, sufficient for Plutus Core Data)
  // ===========================================================================

  /**
   * Encodes a BigInteger as a CBOR integer. Uses the smallest representation: 0-23 as single byte,
   * otherwise bignum tag 2/3 for large values.
   */
  public static byte[] encodeCborInteger(BigInteger n) {
    // Plutus Core iData encodes integers as raw CBOR integers
    // For values 0-23: single byte
    // For values -1 to -24: single byte
    // For larger values: use tag 2 (positive bignum) or tag 3 (negative bignum - 1)
    if (n.signum() >= 0) {
      if (n.compareTo(BigInteger.valueOf(24)) < 0) {
        // 0..23
        return new byte[] {(byte) n.intValue()};
      }
    } else {
      if (n.compareTo(BigInteger.valueOf(-24)) >= 0) {
        // -1..-24 → CBOR negative integer encoding: 0x20 to 0x37
        // -1 → 0x20, -2 → 0x21, ..., -24 → 0x37
        return new byte[] {(byte) (0x20 + (-n.intValue() - 1))};
      }
    }

    // For bignums: use tag 2/3 with bytestring
    // But for values up to 23 bits, use 1/2/4/8-byte CBOR integers
    if (n.signum() >= 0) {
      // Positive: try to fit in CBOR uint
      return encodeCborUint(n);
    } else {
      // Negative: try to fit in CBOR nint (-1-n)
      return encodeCborNint(n);
    }
  }

  private static byte[] encodeCborUint(BigInteger n) {
    if (n.compareTo(BigInteger.valueOf(24)) < 0) {
      return new byte[] {(byte) n.intValue()};
    }
    if (n.compareTo(BigInteger.valueOf(256)) < 0) {
      return new byte[] {0x18, (byte) n.intValue()};
    }
    if (n.compareTo(BigInteger.valueOf(65536)) < 0) {
      int v = n.intValue();
      return new byte[] {0x19, (byte) (v >> 8), (byte) v};
    }
    if (n.compareTo(BigInteger.valueOf(1L << 32)) < 0) {
      long v = n.longValue();
      return new byte[] {0x1a, (byte) (v >> 24), (byte) (v >> 16), (byte) (v >> 8), (byte) v};
    }
    if (n.compareTo(BigInteger.ONE.shiftLeft(64)) < 0) {
      long v = n.longValue();
      return new byte[] {
        0x1b,
        (byte) (v >> 56),
        (byte) (v >> 48),
        (byte) (v >> 40),
        (byte) (v >> 32),
        (byte) (v >> 24),
        (byte) (v >> 16),
        (byte) (v >> 8),
        (byte) v
      };
    }
    // Bignum: tag 2
    return encodeCborBignum(n, 2);
  }

  private static byte[] encodeCborNint(BigInteger n) {
    // CBOR negative integer: encode -(n+1) as uint
    BigInteger v = n.negate().subtract(BigInteger.ONE);
    if (v.compareTo(BigInteger.valueOf(24)) < 0) {
      return new byte[] {(byte) (0x20 + v.intValue())};
    }
    if (v.compareTo(BigInteger.valueOf(256)) < 0) {
      return new byte[] {0x38, (byte) v.intValue()};
    }
    if (v.compareTo(BigInteger.valueOf(65536)) < 0) {
      int iv = v.intValue();
      return new byte[] {0x39, (byte) (iv >> 8), (byte) iv};
    }
    if (v.compareTo(BigInteger.valueOf(1L << 32)) < 0) {
      long lv = v.longValue();
      return new byte[] {0x3a, (byte) (lv >> 24), (byte) (lv >> 16), (byte) (lv >> 8), (byte) lv};
    }
    if (v.compareTo(BigInteger.ONE.shiftLeft(64)) < 0) {
      long lv = v.longValue();
      return new byte[] {
        0x3b,
        (byte) (lv >> 56),
        (byte) (lv >> 48),
        (byte) (lv >> 40),
        (byte) (lv >> 32),
        (byte) (lv >> 24),
        (byte) (lv >> 16),
        (byte) (lv >> 8),
        (byte) lv
      };
    }
    // Bignum: tag 3
    return encodeCborBignum(n, 3);
  }

  private static byte[] encodeCborBignum(BigInteger n, int tag) {
    byte[] bytes;
    if (n.signum() < 0) {
      // For tag 3: encode -(n+1) as unsigned bignum
      bytes = n.negate().subtract(BigInteger.ONE).toByteArray();
    } else {
      bytes = n.toByteArray();
    }
    // Remove leading zero if present (BigInteger.toByteArray adds sign byte)
    int offset = 0;
    if (bytes.length > 1 && bytes[0] == 0) {
      offset = 1;
    }
    int dataLen = bytes.length - offset;

    byte[] cbor = new byte[1 + headerSize(dataLen) + dataLen];
    int pos = 0;
    cbor[pos++] = (byte) ((byte) 0xC0 | tag); // 0xC2 or 0xC3
    // encodeCborByteStringHeader returns the NEW absolute position, not a size.
    pos = encodeCborByteStringHeader(cbor, pos, dataLen);
    System.arraycopy(bytes, offset, cbor, pos, dataLen);
    return cbor;
  }

  public static byte[] encodeCborByteString(byte[] bs) {
    byte[] cbor = new byte[headerSize(bs.length) + bs.length];
    int pos = encodeCborByteStringHeader(cbor, 0, bs.length);
    System.arraycopy(bs, 0, cbor, pos, bs.length);
    return cbor;
  }

  private static int encodeCborByteStringHeader(byte[] buf, int pos, int len) {
    return encodeCborHeader(buf, pos, 2, len);
  }

  private static int encodeCborHeader(byte[] buf, int pos, int majorType, long value) {
    if (value < 24) {
      buf[pos] = (byte) ((majorType << 5) | (int) value);
      return pos + 1;
    } else if (value < 256) {
      buf[pos] = (byte) ((majorType << 5) | 24);
      buf[pos + 1] = (byte) value;
      return pos + 2;
    } else if (value < 65536) {
      buf[pos] = (byte) ((majorType << 5) | 25);
      buf[pos + 1] = (byte) (value >> 8);
      buf[pos + 2] = (byte) value;
      return pos + 3;
    } else if (value <= 0xFFFFFFFFL) {
      buf[pos] = (byte) ((majorType << 5) | 26);
      buf[pos + 1] = (byte) (value >> 24);
      buf[pos + 2] = (byte) (value >> 16);
      buf[pos + 3] = (byte) (value >> 8);
      buf[pos + 4] = (byte) value;
      return pos + 5;
    } else {
      buf[pos] = (byte) ((majorType << 5) | 27);
      buf[pos + 1] = (byte) (value >> 56);
      buf[pos + 2] = (byte) (value >> 48);
      buf[pos + 3] = (byte) (value >> 40);
      buf[pos + 4] = (byte) (value >> 32);
      buf[pos + 5] = (byte) (value >> 24);
      buf[pos + 6] = (byte) (value >> 16);
      buf[pos + 7] = (byte) (value >> 8);
      buf[pos + 8] = (byte) value;
      return pos + 9;
    }
  }

  private static int headerSize(long len) {
    if (len < 24) return 1;
    if (len < 256) return 2;
    if (len < 65536) return 3;
    if (len <= 0xFFFFFFFFL) return 5;
    return 9;
  }

  public static byte[] encodeCborConstr(BigInteger tag, UplcAst.Const.ProtoList args) {
    // The Constr index is an arbitrary-precision Integer; dispatch on the BigInteger directly so a
    // large index (e.g. 2^64-1) reaches the general (tag-102) branch instead of overflowing a
    // signed Java long (2^64-1 -> -1, which wrongly tripped the "negative tag" guard and broke the
    // round trip of node-produced data). See Regression_unconstrdata_word64_tag.
    if (tag.signum() < 0) {
      throw new IllegalArgumentException("constrData: negative tag not allowed");
    }

    // Calculate total size
    int argsCborLen = 0;
    for (var arg : args.elements()) {
      argsCborLen += ((UplcAst.Const.DataValue) arg).cbor().length;
    }

    if (tag.compareTo(SEVEN) < 0) {
      // Compact: tag 121+t, then array of args. t < 7, so the int cast is safe.
      int t = tag.intValueExact();
      int arrayHeaderSize = headerSize(args.elements().size());
      byte[] cbor = new byte[2 + arrayHeaderSize + argsCborLen];
      int pos = 0;
      cbor[pos++] = (byte) 0xD8; // CBOR tag (1-byte argument)
      cbor[pos++] = (byte) (121 + t); // tag 121+n
      pos = encodeCborHeader(cbor, pos, 4, args.elements().size()); // array
      copyDataCbor(cbor, pos, args);
      return cbor;
    } else if (tag.compareTo(ONE_TWENTY_EIGHT) < 0) {
      // Alternative: tag 1280+(t-7) as 2-byte tag (0xD9). 7 <= t < 128, so the int cast is safe.
      int t = tag.intValueExact();
      int cborTag = 1280 + (t - 7);
      int arrayHeaderSize = headerSize(args.elements().size());
      byte[] cbor = new byte[3 + arrayHeaderSize + argsCborLen];
      int pos = 0;
      cbor[pos++] = (byte) 0xD9; // CBOR tag (2-byte argument)
      cbor[pos++] = (byte) (cborTag >> 8);
      cbor[pos++] = (byte) cborTag;
      pos = encodeCborHeader(cbor, pos, 4, args.elements().size());
      copyDataCbor(cbor, pos, args);
      return cbor;
    } else {
      // General: tag 102, then array of [tag, args]
      byte[] tagCbor = encodeCborInteger(tag);
      int arrayOf2HeaderSize = 1; // 0x82
      int argsArrayHeaderSize = headerSize(args.elements().size());
      byte[] cbor =
          new byte[2 + arrayOf2HeaderSize + tagCbor.length + argsArrayHeaderSize + argsCborLen];
      int pos = 0;
      cbor[pos++] = (byte) 0xD8; // CBOR tag
      cbor[pos++] = (byte) 102; // tag 102
      cbor[pos++] = (byte) 0x82; // array of 2
      System.arraycopy(tagCbor, 0, cbor, pos, tagCbor.length);
      pos += tagCbor.length;
      pos = encodeCborHeader(cbor, pos, 4, args.elements().size());
      copyDataCbor(cbor, pos, args);
      return cbor;
    }
  }

  private static void copyDataCbor(byte[] buf, int pos, UplcAst.Const.ProtoList args) {
    for (var arg : args.elements()) {
      var dv = (UplcAst.Const.DataValue) arg;
      System.arraycopy(dv.cbor(), 0, buf, pos, dv.cbor().length);
      pos += dv.cbor().length;
    }
  }

  public static byte[] encodeCborMap(List<UplcAst.Const.ProtoPair> pairs) {
    // Map is CBOR major type 5
    int totalLen = 0;
    for (var pair : pairs) {
      totalLen += ((UplcAst.Const.DataValue) pair.fst()).cbor().length;
      totalLen += ((UplcAst.Const.DataValue) pair.snd()).cbor().length;
    }
    int headerSz = headerSize(pairs.size());
    byte[] cbor = new byte[headerSz + totalLen];
    int pos = encodeCborHeader(cbor, 0, 5, pairs.size());
    for (var pair : pairs) {
      byte[] keyCbor = ((UplcAst.Const.DataValue) pair.fst()).cbor();
      byte[] valCbor = ((UplcAst.Const.DataValue) pair.snd()).cbor();
      System.arraycopy(keyCbor, 0, cbor, pos, keyCbor.length);
      pos += keyCbor.length;
      System.arraycopy(valCbor, 0, cbor, pos, valCbor.length);
      pos += valCbor.length;
    }
    return cbor;
  }

  public static byte[] encodeCborList(UplcAst.Const.ProtoList list) {
    // List data uses indefinite-length array: 0x9f ... 0xff
    int totalLen = 0;
    for (var elem : list.elements()) {
      totalLen += ((UplcAst.Const.DataValue) elem).cbor().length;
    }
    byte[] cbor = new byte[1 + totalLen + 1]; // 0x9f + items + 0xff
    int pos = 0;
    cbor[pos++] = (byte) 0x9f; // indefinite array
    for (var elem : list.elements()) {
      byte[] elemCbor = ((UplcAst.Const.DataValue) elem).cbor();
      System.arraycopy(elemCbor, 0, cbor, pos, elemCbor.length);
      pos += elemCbor.length;
    }
    cbor[pos] = (byte) 0xff; // break
    return cbor;
  }

  // ===========================================================================
  // CBOR decoding helpers
  // ===========================================================================

  static BigInteger decodeCborInteger(byte[] cbor) {
    if (cbor.length == 0) {
      throw new IllegalArgumentException("empty CBOR data for integer");
    }
    int pos = 0;
    return decodeCborInteger(cbor, new int[] {pos});
  }

  private static BigInteger decodeCborInteger(byte[] cbor, int[] posRef) {
    int pos = posRef[0];
    int initial = cbor[pos] & 0xFF;
    int majorType = initial >> 5;
    int additional = initial & 0x1F;
    posRef[0] = pos + 1;

    if (majorType == 0) {
      // Positive integer
      return decodeCborUintValue(cbor, posRef, additional);
    } else if (majorType == 1) {
      // Negative integer: -1 - n
      // decodeCborUintValue already advances posRef past the uint value
      BigInteger n = decodeCborUintValue(cbor, posRef, additional);
      return n.negate().subtract(BigInteger.ONE);
    } else if (majorType == 6 && (additional == 2 || additional == 3)) {
      // Tagged bignum: tag 2 = positive, tag 3 = negative. The 1-byte tag
      // (0xC2/0xC3) is followed by the magnitude byte string — skip the tag.
      posRef[0] = pos + 1;
      byte[] bytes = decodeCborByteString(cbor, posRef);
      BigInteger n = new BigInteger(1, bytes); // unsigned
      if (additional == 3) {
        // Negative bignum: tag 3 means -(n+1)
        n = n.negate().subtract(BigInteger.ONE);
      }
      return n;
    } else {
      throw new IllegalArgumentException("expected CBOR integer, got major type " + majorType);
    }
  }

  /**
   * Read a <em>definite</em> CBOR length/value at {@code posRef[0]} (positioned just past the
   * initial byte) given that byte's {@code additional} bits, advancing posRef past the length
   * bytes. Returns the raw value as a {@code long} — the 8-byte ({@code additional == 27}) form may
   * be a negative long for an unsigned value ≥ 2^63, which callers needing the magnitude correct.
   * Throws on a truncated encoding or any non-definite {@code additional} (only 0-27 are definite;
   * 31/indefinite must be handled by the caller <em>before</em> calling).
   *
   * <p>The single definite-length unroll the Data codec shares, so the 24/25/26/27 cursor advance
   * and the bounds guard live in exactly one place (the prior per-method copies had subtly
   * divergent guards — an off-by-one hazard in a consensus-critical decoder). The deliberately
   * narrower unrolls — {@code decodeCborConstr}'s tag and {@code decodeCborArrayElements}' count
   * cap at 26 bytes, and {@code readCborLength} is lenient on truncation — keep their own form:
   * routing them here would widen what they accept.
   */
  private static long decodeCborLength(byte[] data, int[] posRef, int additional) {
    int pos = posRef[0];
    if (additional < 24) {
      return additional;
    } else if (additional == 24 && pos < data.length) {
      posRef[0] = pos + 1;
      return data[pos] & 0xFF;
    } else if (additional == 25 && pos + 1 < data.length) {
      posRef[0] = pos + 2;
      return ((data[pos] & 0xFF) << 8) | (data[pos + 1] & 0xFF);
    } else if (additional == 26 && pos + 3 < data.length) {
      posRef[0] = pos + 4;
      return ((long) (data[pos] & 0xFF) << 24)
          | ((long) (data[pos + 1] & 0xFF) << 16)
          | ((long) (data[pos + 2] & 0xFF) << 8)
          | (data[pos + 3] & 0xFF);
    } else if (additional == 27 && pos + 7 < data.length) {
      posRef[0] = pos + 8;
      return ((long) (data[pos] & 0xFF) << 56)
          | ((long) (data[pos + 1] & 0xFF) << 48)
          | ((long) (data[pos + 2] & 0xFF) << 40)
          | ((long) (data[pos + 3] & 0xFF) << 32)
          | ((long) (data[pos + 4] & 0xFF) << 24)
          | ((long) (data[pos + 5] & 0xFF) << 16)
          | ((long) (data[pos + 6] & 0xFF) << 8)
          | (data[pos + 7] & 0xFF);
    }
    throw new IllegalArgumentException("invalid CBOR length encoding");
  }

  private static BigInteger decodeCborUintValue(byte[] cbor, int[] posRef, int additional) {
    long v = decodeCborLength(cbor, posRef, additional);
    // additional==27 may carry an unsigned 64-bit value that overflowed signed long: correct it.
    if (additional == 27 && v < 0) {
      return BigInteger.valueOf(v).add(BigInteger.ONE.shiftLeft(64));
    }
    return BigInteger.valueOf(v);
  }

  static byte[] decodeCborByteString(byte[] cbor) {
    if (cbor.length == 0) {
      throw new IllegalArgumentException("empty CBOR data for bytestring");
    }
    int[] posRef = new int[] {0};
    return decodeCborByteString(cbor, posRef);
  }

  private static byte[] decodeCborByteString(byte[] cbor, int[] posRef) {
    int pos = posRef[0];
    int initial = cbor[pos] & 0xFF;
    int majorType = initial >> 5;
    int additional = initial & 0x1F;
    pos++;

    if (majorType != 2) {
      throw new IllegalArgumentException(
          "expected CBOR bytestring (major type 2), got " + majorType);
    }

    if (additional == 31) {
      // Indefinite-length byte string: a run of definite-length chunks terminated
      // by a break (0xFF). Plutus serialises Data bytestrings > 64 bytes this way.
      java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
      while (pos < cbor.length && (cbor[pos] & 0xFF) != 0xFF) {
        int[] chunkRef = {pos};
        out.writeBytes(decodeCborByteString(cbor, chunkRef)); // each chunk is definite
        pos = chunkRef[0];
      }
      if (pos < cbor.length && (cbor[pos] & 0xFF) == 0xFF) {
        pos++; // consume the break
      }
      posRef[0] = pos;
      return out.toByteArray();
    }

    int[] lenRef = {pos};
    long len = decodeCborLength(cbor, lenRef, additional);
    pos = lenRef[0];

    if (pos + len > cbor.length) {
      throw new IllegalArgumentException("CBOR bytestring truncated");
    }

    byte[] result = new byte[(int) len];
    if (len > 0) {
      System.arraycopy(cbor, pos, result, 0, (int) len);
    }
    posRef[0] = pos + (int) len;
    return result;
  }

  static UplcAst.Const.ProtoPair decodeCborConstr(byte[] cbor) {
    if (cbor.length == 0) {
      throw new IllegalArgumentException("unConstrData: empty data");
    }

    int pos = 0;
    int initial = cbor[pos++] & 0xFF;
    int majorType = initial >> 5;
    int additional = initial & 0x1F;

    if (majorType != 6) {
      throw new IllegalArgumentException(
          "unConstrData: expected tagged CBOR, got major type " + majorType);
    }

    // Read tag value
    long tag;
    if (additional < 24) {
      tag = additional;
    } else if (additional == 24 && pos < cbor.length) {
      tag = cbor[pos++] & 0xFF;
    } else if (additional == 25 && pos + 1 < cbor.length) {
      tag = ((cbor[pos] & 0xFF) << 8) | (cbor[pos + 1] & 0xFF);
      pos += 2;
    } else if (additional == 26 && pos + 3 < cbor.length) {
      tag =
          ((long) (cbor[pos] & 0xFF) << 24)
              | ((long) (cbor[pos + 1] & 0xFF) << 16)
              | ((long) (cbor[pos + 2] & 0xFF) << 8)
              | (cbor[pos + 3] & 0xFF);
      pos += 4;
    } else {
      throw new IllegalArgumentException("unConstrData: invalid tag encoding");
    }

    // The Plutus Data Constr index is an arbitrary-precision Integer (the node keeps it unbounded),
    // so it must stay a BigInteger end-to-end. The general (tag-102) form can carry an index up to
    // (and past) maxBound Word64 = 2^64-1; routing it through a signed Java long truncated 2^64-1
    // to -1, so a validator that re-serialised such a Constr (then hashed/equalsData'd it) diverged
    // from the node and hit `error`. See Regression_unconstrdata_word64_tag.
    BigInteger constructorTag;
    int argsStart;

    if (tag >= 121 && tag <= 127) {
      // Compact constructor 0-6
      constructorTag = BigInteger.valueOf(tag - 121);
      argsStart = pos;
    } else if (tag >= 1280 && tag <= 1400) {
      // Alternative constructor 7-127
      constructorTag = BigInteger.valueOf(tag - 1280 + 7);
      argsStart = pos;
    } else if (tag == 102) {
      // General constructor: array of [tag, args]
      if (pos >= cbor.length) {
        throw new IllegalArgumentException(
            "unConstrData: unexpected end of data for general constructor");
      }
      int arrHeader = cbor[pos++] & 0xFF;
      if ((arrHeader >> 5) != 4 || (arrHeader & 0x1F) != 2) {
        throw new IllegalArgumentException(
            "unConstrData: general constructor must have array of 2");
      }

      // Decode constructor tag — keep the full BigInteger (no long truncation).
      int[] posRef = new int[] {pos};
      constructorTag = decodeCborInteger(cbor, posRef);
      argsStart = posRef[0];
    } else {
      throw new IllegalArgumentException("unConstrData: not a constructor (tag " + tag + ")");
    }

    // Decode the list of arguments
    List<UplcAst.Const> args = decodeCborArrayElements(cbor, argsStart);

    return new UplcAst.Const.ProtoPair(
        new UplcAst.Const.IntegerValue(constructorTag), new UplcAst.Const.ProtoList(args));
  }

  static UplcAst.Const.ProtoList decodeCborMap(byte[] cbor) {
    if (cbor.length == 0) {
      throw new IllegalArgumentException("unMapData: empty data");
    }
    int pos = 0;
    int initial = cbor[pos++] & 0xFF;
    int majorType = initial >> 5;
    int additional = initial & 0x1F;

    if (majorType != 5) {
      throw new IllegalArgumentException(
          "unMapData: expected map (major type 5), got " + majorType);
    }

    long numPairs;
    if (additional == 31) {
      numPairs = Long.MAX_VALUE; // indefinite map — sentinel, terminated by a break below
    } else {
      int[] lenRef = {pos};
      numPairs = decodeCborLength(cbor, lenRef, additional);
      pos = lenRef[0];
    }

    List<UplcAst.Const> pairList = new ArrayList<>();
    for (long i = 0; i < numPairs && pos < cbor.length; i++) {
      // Check for break in indefinite-length map
      if (additional == 31 && (cbor[pos] & 0xFF) == 0xFF) {
        pos++;
        break;
      }

      // Read key
      int keyStart = pos;
      int[] posRef = new int[] {pos};
      skipCborValue(cbor, posRef);
      pos = posRef[0];
      int keyEnd = pos;
      byte[] keyCbor = java.util.Arrays.copyOfRange(cbor, keyStart, keyEnd);

      // Read value
      int valStart = pos;
      posRef[0] = pos;
      skipCborValue(cbor, posRef);
      pos = posRef[0];
      int valEnd = pos;
      byte[] valCbor = java.util.Arrays.copyOfRange(cbor, valStart, valEnd);

      pairList.add(
          new UplcAst.Const.ProtoPair(
              new UplcAst.Const.DataValue(keyCbor), new UplcAst.Const.DataValue(valCbor)));
    }

    return new UplcAst.Const.ProtoList(pairList);
  }

  static UplcAst.Const.ProtoList decodeCborList(byte[] cbor) {
    if (cbor.length == 0) {
      throw new IllegalArgumentException("unListData: empty data");
    }
    int pos = 0;
    int initial = cbor[pos++] & 0xFF;
    int majorType = initial >> 5;
    int additional = initial & 0x1F;

    if (majorType != 4) {
      throw new IllegalArgumentException(
          "unListData: expected array (major type 4), got " + majorType);
    }

    List<UplcAst.Const> elements;
    if (additional == 31) {
      // Indefinite array
      elements = new ArrayList<>();
      while (pos < cbor.length && (cbor[pos] & 0xFF) != 0xFF) {
        int itemStart = pos;
        int[] posRef = new int[] {pos};
        skipCborValue(cbor, posRef);
        pos = posRef[0];
        byte[] itemCbor = java.util.Arrays.copyOfRange(cbor, itemStart, pos);
        elements.add(new UplcAst.Const.DataValue(itemCbor));
      }
      if (pos < cbor.length && (cbor[pos] & 0xFF) == 0xFF) {
        pos++; // skip break
      }
    } else {
      // decodeCborArrayElements re-reads the array header itself, so pass its
      // position (0), not the position past it.
      elements = decodeCborArrayElements(cbor, 0);
    }

    return new UplcAst.Const.ProtoList(elements);
  }

  private static List<UplcAst.Const> decodeCborArrayElements(byte[] cbor, int pos) {
    if (pos >= cbor.length) {
      return List.of();
    }
    int initial = cbor[pos++] & 0xFF;
    int majorType = initial >> 5;
    int additional = initial & 0x1F;

    if (majorType != 4) {
      throw new IllegalArgumentException("expected CBOR array, got major type " + majorType);
    }

    long numElements;
    if (additional < 24) {
      numElements = additional;
    } else if (additional == 31) {
      // Indefinite array
      List<UplcAst.Const> elems = new ArrayList<>();
      while (pos < cbor.length && (cbor[pos] & 0xFF) != 0xFF) {
        int itemStart = pos;
        int[] posRef = new int[] {pos};
        skipCborValue(cbor, posRef);
        pos = posRef[0];
        byte[] itemCbor = java.util.Arrays.copyOfRange(cbor, itemStart, pos);
        elems.add(new UplcAst.Const.DataValue(itemCbor));
      }
      if (pos < cbor.length && (cbor[pos] & 0xFF) == 0xFF) {
        // skip break
      }
      return elems;
    } else if (additional == 24 && pos < cbor.length) {
      numElements = cbor[pos++] & 0xFF;
    } else if (additional == 25 && pos + 1 < cbor.length) {
      numElements = ((cbor[pos] & 0xFF) << 8) | (cbor[pos + 1] & 0xFF);
      pos += 2;
    } else if (additional == 26 && pos + 3 < cbor.length) {
      numElements =
          ((long) (cbor[pos] & 0xFF) << 24)
              | ((long) (cbor[pos + 1] & 0xFF) << 16)
              | ((long) (cbor[pos + 2] & 0xFF) << 8)
              | (cbor[pos + 3] & 0xFF);
      pos += 4;
    } else {
      throw new IllegalArgumentException("unConstrData: invalid array length encoding");
    }

    List<UplcAst.Const> elems = new ArrayList<>();
    int[] posRef = new int[] {pos};
    for (long i = 0; i < numElements && posRef[0] < cbor.length; i++) {
      int itemStart = posRef[0];
      skipCborValue(cbor, posRef);
      byte[] itemCbor = java.util.Arrays.copyOfRange(cbor, itemStart, posRef[0]);
      elems.add(new UplcAst.Const.DataValue(itemCbor));
    }
    return elems;
  }

  // ===========================================================================
  // Data classification (for chooseData)
  // ===========================================================================

  /**
   * Classifies a CBOR-encoded Data value.
   *
   * @return index into the branch array: 1 = constr, 2 = map, 3 = list, 4 = integer, 5 = bytestring
   */
  static int classifyData(byte[] cbor) {
    if (cbor.length == 0) {
      return 4; // default to integer
    }
    int initial = cbor[0] & 0xFF;
    int majorType = initial >> 5;
    int additional = initial & 0x1F;

    return switch (majorType) {
      case 0, 1 -> 4; // integer
      case 2 -> 5; // bytestring
      case 4 -> 3; // list (array)
      case 5 -> 2; // map
      case 6 -> {
        // Read the CBOR tag value (inline for ai<24, 1-byte for 24, 2-byte for 25).
        // Plutus Data uses: tag 2/3 = bignum integer; tags 121-127 / 1280-1400 /
        // 102 = Constr. (There are NO "iData/bData/list/mapData wrapper" tags.)
        long tag;
        if (additional < 24) {
          tag = additional;
        } else if (additional == 24 && cbor.length > 1) {
          tag = cbor[1] & 0xFF;
        } else if (additional == 25 && cbor.length > 2) {
          tag = ((long) (cbor[1] & 0xFF) << 8) | (cbor[2] & 0xFF);
        } else {
          yield 4; // unrecognised tag encoding
        }
        if (tag == 2 || tag == 3) {
          yield 4; // bignum → integer
        }
        if ((tag >= 121 && tag <= 127) || (tag >= 1280 && tag <= 1400) || tag == 102) {
          yield 1; // Constr
        }
        yield 4; // unknown tag — default
      }
      default -> 4;
    };
  }

  // ===========================================================================
  // skipCborValue: advances position past one CBOR value
  // ===========================================================================

  static void skipCborValue(byte[] data, int[] posRef) {
    skipCborValue(data, posRef, 0);
  }

  private static void skipCborValue(byte[] data, int[] posRef, int depth) {
    // F6: explicit nesting cap, for parity with equalsData/serialiseData (both MAX_DATA_DEPTH).
    // Not wire-reachable today (this runs only inside budget-gated CEK eval on the DeepStack
    // thread,
    // over a Data buffer bounded by maxTxSize), but a counter is cheaper than relying on the stack.
    if (depth > MAX_DATA_DEPTH) {
      throw new CekMachine.CekException("skipCborValue: CBOR nesting exceeds " + MAX_DATA_DEPTH);
    }
    int pos = posRef[0];
    if (pos >= data.length) return;

    int initial = data[pos++] & 0xFF;
    int majorType = initial >> 5;
    int additional = initial & 0x1F;

    long len = readCborLength(data, pos, additional);
    // The readCborLength implicitly advances pos internally;
    // we need to know where the value body starts.
    // Let's compute: the header is 1 byte + extra bytes for length encoding.

    switch (majorType) {
      case 0, 1 -> {
        // unsigned/negative int: pos was already advanced by readCborLength
        posRef[0] = pos + sizeOfAdditional(additional);
      }
      case 2, 3 -> {
        // byte / text string
        if (additional == 31) {
          // indefinite-length: skip definite chunks until the break
          pos = posHeaderEnd(pos, additional);
          while (pos < data.length && (data[pos] & 0xFF) != 0xFF) {
            posRef[0] = pos;
            skipCborValue(data, posRef, depth + 1);
            pos = posRef[0];
          }
          if (pos < data.length && (data[pos] & 0xFF) == 0xFF) {
            pos++; // skip break
          }
          posRef[0] = pos;
        } else {
          posRef[0] = posHeaderEnd(pos, additional) + (int) len;
        }
      }
      case 4 -> {
        // array: skip each element
        pos = posHeaderEnd(pos, additional);
        if (additional == 31) {
          // indefinite: skip until break
          while (pos < data.length && (data[pos] & 0xFF) != 0xFF) {
            posRef[0] = pos;
            skipCborValue(data, posRef, depth + 1);
            pos = posRef[0];
          }
          if (pos < data.length && (data[pos] & 0xFF) == 0xFF) {
            pos++; // skip break
          }
          posRef[0] = pos;
        } else {
          posRef[0] = pos;
          for (long i = 0; i < len && posRef[0] < data.length; i++) {
            skipCborValue(data, posRef, depth + 1);
          }
        }
      }
      case 5 -> {
        // map: skip each key-value pair
        pos = posHeaderEnd(pos, additional);
        if (additional == 31) {
          while (pos < data.length && (data[pos] & 0xFF) != 0xFF) {
            posRef[0] = pos;
            skipCborValue(data, posRef, depth + 1); // key
            skipCborValue(data, posRef, depth + 1); // value
            pos = posRef[0];
          }
          if (pos < data.length && (data[pos] & 0xFF) == 0xFF) {
            pos++;
          }
          posRef[0] = pos;
        } else {
          posRef[0] = pos;
          for (long i = 0; i < len * 2 && posRef[0] < data.length; i++) {
            skipCborValue(data, posRef, depth + 1);
          }
        }
      }
      case 6 -> {
        // tag: skip the tagged value
        posRef[0] = posHeaderEnd(pos, additional);
        skipCborValue(data, posRef, depth + 1);
      }
      case 7 -> {
        // simple/float/break
        if (additional < 20 || additional == 20) {
          // simple value or false
          posRef[0] = posHeaderEnd(pos, additional);
        } else if (additional == 21) {
          // true
          posRef[0] = posHeaderEnd(pos, additional);
        } else if (additional == 22) {
          // null
          posRef[0] = posHeaderEnd(pos, additional);
        } else if (additional == 23) {
          // undefined
          posRef[0] = posHeaderEnd(pos, additional);
        } else if (additional == 25) {
          // half-precision float (2 bytes)
          posRef[0] = posHeaderEnd(pos, additional) + 2;
        } else if (additional == 26) {
          // single-precision float (4 bytes)
          posRef[0] = posHeaderEnd(pos, additional) + 4;
        } else if (additional == 27) {
          // double-precision float (8 bytes)
          posRef[0] = posHeaderEnd(pos, additional) + 8;
        } else if (additional == 31) {
          // break
          posRef[0] = posHeaderEnd(pos, additional);
        } else {
          // other (unassigned)
          posRef[0] = posHeaderEnd(pos, additional);
        }
      }
    }
  }

  private static long readCborLength(byte[] data, int pos, int additional) {
    if (additional < 24) return additional;
    if (additional == 24 && pos < data.length) return data[pos] & 0xFF;
    if (additional == 25 && pos + 1 < data.length)
      return ((data[pos] & 0xFF) << 8) | (data[pos + 1] & 0xFF);
    if (additional == 26 && pos + 3 < data.length)
      return ((long) (data[pos] & 0xFF) << 24)
          | ((long) (data[pos + 1] & 0xFF) << 16)
          | ((long) (data[pos + 2] & 0xFF) << 8)
          | (data[pos + 3] & 0xFF);
    if (additional == 27 && pos + 7 < data.length)
      return ((long) (data[pos] & 0xFF) << 56)
          | ((long) (data[pos + 1] & 0xFF) << 48)
          | ((long) (data[pos + 2] & 0xFF) << 40)
          | ((long) (data[pos + 3] & 0xFF) << 32)
          | ((long) (data[pos + 4] & 0xFF) << 24)
          | ((long) (data[pos + 5] & 0xFF) << 16)
          | ((long) (data[pos + 6] & 0xFF) << 8)
          | (data[pos + 7] & 0xFF);
    return additional; // 31 (indefinite) or other
  }

  private static int posHeaderEnd(int pos, int additional) {
    if (additional < 24) return pos;
    if (additional == 24) return pos + 1;
    if (additional == 25) return pos + 2;
    if (additional == 26) return pos + 4;
    if (additional == 27) return pos + 8;
    return pos;
  }

  private static int sizeOfAdditional(int additional) {
    if (additional < 24) return 0;
    if (additional == 24) return 1;
    if (additional == 25) return 2;
    if (additional == 26) return 4;
    if (additional == 27) return 8;
    return 0;
  }

  // ===========================================================================
  // Argument extraction helpers
  // ===========================================================================

  private static void checkArgCount(String name, List<UplcAst.Const> args, int expected) {
    if (args.size() != expected) {
      throw new IllegalArgumentException(
          name + ": expected " + expected + " arguments, got " + args.size());
    }
  }

  private static BigInteger getInteger(List<UplcAst.Const> args, int idx, String name) {
    var arg = args.get(idx);
    if (!(arg instanceof UplcAst.Const.IntegerValue iv)) {
      throw new IllegalArgumentException(
          name
              + ": argument "
              + idx
              + " must be IntegerValue, got "
              + arg.getClass().getSimpleName());
    }
    return iv.value();
  }

  private static byte[] getByteString(List<UplcAst.Const> args, int idx, String name) {
    var arg = args.get(idx);
    if (!(arg instanceof UplcAst.Const.ByteStringValue bsv)) {
      throw new IllegalArgumentException(
          name
              + ": argument "
              + idx
              + " must be ByteStringValue, got "
              + arg.getClass().getSimpleName());
    }
    return bsv.bytes();
  }

  private static boolean getBool(List<UplcAst.Const> args, int idx, String name) {
    var arg = args.get(idx);
    if (!(arg instanceof UplcAst.Const.BoolValue bv)) {
      throw new IllegalArgumentException(
          name + ": argument " + idx + " must be BoolValue, got " + arg.getClass().getSimpleName());
    }
    return bv.value();
  }

  private static String getString(List<UplcAst.Const> args, int idx, String name) {
    var arg = args.get(idx);
    if (!(arg instanceof UplcAst.Const.StringValue sv)) {
      throw new IllegalArgumentException(
          name
              + ": argument "
              + idx
              + " must be StringValue, got "
              + arg.getClass().getSimpleName());
    }
    return sv.value();
  }

  private static void getUnit(List<UplcAst.Const> args, int idx, String name) {
    var arg = args.get(idx);
    if (!(arg instanceof UplcAst.Const.UnitValue)) {
      throw new IllegalArgumentException(
          name + ": argument " + idx + " must be UnitValue, got " + arg.getClass().getSimpleName());
    }
  }

  private static UplcAst.Const.ProtoList getProtoList(
      List<UplcAst.Const> args, int idx, String name) {
    var arg = args.get(idx);
    if (!(arg instanceof UplcAst.Const.ProtoList pl)) {
      throw new IllegalArgumentException(
          name + ": argument " + idx + " must be ProtoList, got " + arg.getClass().getSimpleName());
    }
    return pl;
  }

  private static UplcAst.Const.ProtoList getNonEmptyProtoList(
      List<UplcAst.Const> args, int idx, String name) {
    var list = getProtoList(args, idx, name);
    if (list.elements().isEmpty()) {
      throw new IllegalArgumentException(name + ": empty list");
    }
    return list;
  }

  private static UplcAst.Const.ProtoPair getProtoPair(
      List<UplcAst.Const> args, int idx, String name) {
    var arg = args.get(idx);
    if (!(arg instanceof UplcAst.Const.ProtoPair pp)) {
      throw new IllegalArgumentException(
          name + ": argument " + idx + " must be ProtoPair, got " + arg.getClass().getSimpleName());
    }
    return pp;
  }

  private static byte[] getData(List<UplcAst.Const> args, int idx, String name) {
    var arg = args.get(idx);
    if (!(arg instanceof UplcAst.Const.DataValue dv)) {
      throw new IllegalArgumentException(
          name + ": argument " + idx + " must be DataValue, got " + arg.getClass().getSimpleName());
    }
    return dv.cbor();
  }

  private static byte[] getBlsG1Element(List<UplcAst.Const> args, int idx, String name) {
    var arg = args.get(idx);
    if (arg instanceof UplcAst.Const.Bls12_381_G1_Element g1) return g1.compressed();
    if (arg instanceof UplcAst.Const.ByteStringValue bs) return bs.bytes();
    throw new IllegalArgumentException(
        name
            + ": argument "
            + idx
            + " must be Bls12_381_G1_Element or ByteStringValue, got "
            + arg.getClass().getSimpleName());
  }

  private static UplcAst.Const.DataValue getDataValue(
      List<UplcAst.Const> args, int idx, String name) {
    var arg = args.get(idx);
    if (!(arg instanceof UplcAst.Const.DataValue dv)) {
      throw new IllegalArgumentException(
          name + ": argument " + idx + " must be DataValue, got " + arg.getClass().getSimpleName());
    }
    return dv;
  }

  // ===========================================================================
  // V3 bitwise builtins (78-88) + expModInteger (89)
  // ===========================================================================

  private static UplcAst.Const andByteString(List<UplcAst.Const> args) {
    checkArgCount(builtinName("andByteString"), args, 3);
    boolean pad = getBool(args, 0, "andByteString");
    byte[] a = getByteString(args, 1, "andByteString");
    byte[] b = getByteString(args, 2, "andByteString");
    int resultLen = pad ? Math.max(a.length, b.length) : Math.min(a.length, b.length);
    byte[] result = new byte[resultLen];
    for (int i = 0; i < resultLen; i++) {
      int ba = (i < a.length) ? (a[i] & 0xFF) : (pad ? 0xFF : 0);
      int bb = (i < b.length) ? (b[i] & 0xFF) : (pad ? 0xFF : 0);
      result[i] = (byte) (ba & bb);
    }
    return new UplcAst.Const.ByteStringValue(result);
  }

  private static UplcAst.Const orByteString(List<UplcAst.Const> args) {
    checkArgCount(builtinName("orByteString"), args, 3);
    boolean pad = getBool(args, 0, "orByteString");
    byte[] a = getByteString(args, 1, "orByteString");
    byte[] b = getByteString(args, 2, "orByteString");
    int resultLen = pad ? Math.max(a.length, b.length) : Math.min(a.length, b.length);
    byte[] result = new byte[resultLen];
    for (int i = 0; i < resultLen; i++) {
      byte ba = (i < a.length) ? a[i] : 0;
      byte bb = (i < b.length) ? b[i] : 0;
      result[i] = (byte) (ba | bb);
    }
    return new UplcAst.Const.ByteStringValue(result);
  }

  private static UplcAst.Const xorByteString(List<UplcAst.Const> args) {
    checkArgCount(builtinName("xorByteString"), args, 3);
    boolean pad = getBool(args, 0, "xorByteString");
    byte[] a = getByteString(args, 1, "xorByteString");
    byte[] b = getByteString(args, 2, "xorByteString");
    int resultLen = pad ? Math.max(a.length, b.length) : Math.min(a.length, b.length);
    byte[] result = new byte[resultLen];
    for (int i = 0; i < resultLen; i++) {
      byte ba = (i < a.length) ? a[i] : 0;
      byte bb = (i < b.length) ? b[i] : 0;
      result[i] = (byte) (ba ^ bb);
    }
    return new UplcAst.Const.ByteStringValue(result);
  }

  private static UplcAst.Const complementByteString(List<UplcAst.Const> args) {
    checkArgCount(builtinName("complementByteString"), args, 1);
    byte[] a = getByteString(args, 0, "complementByteString");
    byte[] result = new byte[a.length];
    for (int i = 0; i < a.length; i++) result[i] = (byte) ~a[i];
    return new UplcAst.Const.ByteStringValue(result);
  }

  private static UplcAst.Const readBit(List<UplcAst.Const> args) {
    checkArgCount(builtinName("readBit"), args, 2);
    byte[] s = getByteString(args, 0, "readBit");
    BigInteger idx = getInteger(args, 1, "readBit");
    long bitIndex = idx.longValue();
    if (bitIndex < 0 || s.length == 0 || bitIndex / 8 >= s.length)
      throw new CekMachine.CekException("readBit: position " + bitIndex + " out of bounds");
    int byteIndex = s.length - 1 - (int) (bitIndex / 8);
    int bitPos = (int) (bitIndex % 8);
    boolean bit = ((s[byteIndex] >> bitPos) & 1) == 1;
    return new UplcAst.Const.BoolValue(bit);
  }

  private static UplcAst.Const writeBits(List<UplcAst.Const> args) {
    checkArgCount(builtinName("writeBits"), args, 3);
    byte[] s = getByteString(args, 0, "writeBits");
    var positions = getProtoList(args, 1, "writeBits");
    boolean bitValue = getBool(args, 2, "writeBits");
    byte[] result = new byte[s.length];
    System.arraycopy(s, 0, result, 0, s.length);
    for (var elem : positions.elements()) {
      if (!(elem instanceof UplcAst.Const.IntegerValue iv))
        throw new IllegalArgumentException("writeBits: position list must contain integers");
      long pos = iv.value().longValue();
      if (pos < 0 || s.length == 0 || pos / 8 >= s.length)
        throw new CekMachine.CekException("writeBits: bit position out of bounds");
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

  private static UplcAst.Const replicateByte(List<UplcAst.Const> args) {
    checkArgCount(builtinName("replicateByte"), args, 2);
    BigInteger n = getInteger(args, 0, "replicateByte");
    BigInteger b = getInteger(args, 1, "replicateByte");
    if (n.signum() < 0 || n.compareTo(BigInteger.valueOf(8192)) > 0)
      throw new CekMachine.CekException("replicateByte: count out of range 0..8192");
    if (b.signum() < 0 || b.compareTo(BigInteger.valueOf(255)) > 0)
      throw new CekMachine.CekException("replicateByte: byte value out of range 0..255");
    int count = n.intValueExact();
    int byteVal = b.intValueExact();
    byte[] result = new byte[count];
    java.util.Arrays.fill(result, (byte) byteVal);
    return new UplcAst.Const.ByteStringValue(result);
  }

  private static UplcAst.Const shiftByteString(List<UplcAst.Const> args) {
    checkArgCount(builtinName("shiftByteString"), args, 2);
    byte[] s = getByteString(args, 0, "shiftByteString");
    BigInteger n = getInteger(args, 1, "shiftByteString");
    long totalBits = (long) s.length * 8;
    if (s.length == 0) return new UplcAst.Const.ByteStringValue(s.clone());
    // The shift amount must fit a signed 64-bit integer; otherwise evaluation
    // fails (it cannot be represented). Within range, large shifts clamp to
    // total_bits (the result is all zeros either way).
    long shift;
    try {
      shift = n.longValueExact();
    } catch (ArithmeticException e) {
      throw new CekMachine.CekException(
          "shiftByteString: shift amount does not fit in a 64-bit integer");
    }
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
      return new UplcAst.Const.ByteStringValue(s.clone());
    }
    return new UplcAst.Const.ByteStringValue(result);
  }

  private static UplcAst.Const rotateByteString(List<UplcAst.Const> args) {
    checkArgCount(builtinName("rotateByteString"), args, 2);
    byte[] s = getByteString(args, 0, "rotateByteString");
    BigInteger n = getInteger(args, 1, "rotateByteString");
    if (s.length == 0) return new UplcAst.Const.ByteStringValue(s.clone());
    // The rotation amount must fit a signed 64-bit integer; otherwise eval fails.
    try {
      n.longValueExact();
    } catch (ArithmeticException e) {
      throw new CekMachine.CekException(
          "rotateByteString: rotation amount does not fit in a 64-bit integer");
    }
    int totalBits = s.length * 8;
    long shift = n.mod(BigInteger.valueOf(totalBits)).longValue();
    if (shift == 0) return new UplcAst.Const.ByteStringValue(s.clone());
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

  private static UplcAst.Const countSetBits(List<UplcAst.Const> args) {
    checkArgCount(builtinName("countSetBits"), args, 1);
    byte[] s = getByteString(args, 0, "countSetBits");
    int count = 0;
    for (byte b : s) count += Integer.bitCount(b & 0xff);
    return new UplcAst.Const.IntegerValue(BigInteger.valueOf(count));
  }

  private static UplcAst.Const findFirstSetBit(List<UplcAst.Const> args) {
    checkArgCount(builtinName("findFirstSetBit"), args, 1);
    byte[] s = getByteString(args, 0, "findFirstSetBit");
    for (int i = s.length - 1; i >= 0; i--) {
      if (s[i] == 0) continue;
      for (int bit = 0; bit < 8; bit++)
        if ((s[i] & (1 << bit)) != 0)
          return new UplcAst.Const.IntegerValue(
              BigInteger.valueOf((long) (s.length - 1 - i) * 8 + bit));
    }
    return new UplcAst.Const.IntegerValue(BigInteger.valueOf(-1));
  }

  private static UplcAst.Const expModInteger(List<UplcAst.Const> args) {
    checkArgCount(builtinName("expModInteger"), args, 3);
    BigInteger base = getInteger(args, 0, "expModInteger");
    BigInteger exp = getInteger(args, 1, "expModInteger");
    BigInteger mod = getInteger(args, 2, "expModInteger");
    if (mod.signum() <= 0)
      throw new CekMachine.CekException("expModInteger: modulus must be positive");
    if (exp.signum() < 0) {
      // Negative exponent: compute modular inverse
      BigInteger invBase = base.modInverse(mod);
      exp = exp.negate();
      base = invBase;
    }
    return new UplcAst.Const.IntegerValue(base.modPow(exp, mod));
  }

  // ===========================================================================
  // BLS12-381 G1 operations (via Bls12381 custom curve)
  // ===========================================================================

  private static UplcAst.Const blsG1Add(List<UplcAst.Const> args) {
    checkArgCount(builtinName("bls12_381_G1_add"), args, 2);
    return new UplcAst.Const.Bls12_381_G1_Element(
        com.zw3rk.bean.crypto.sodium.Bls12381.g1Add(g1Elem(args, 0), g1Elem(args, 1)));
  }

  private static UplcAst.Const blsG1Neg(List<UplcAst.Const> args) {
    checkArgCount(builtinName("bls12_381_G1_neg"), args, 1);
    return new UplcAst.Const.Bls12_381_G1_Element(
        com.zw3rk.bean.crypto.sodium.Bls12381.g1Neg(g1Elem(args, 0)));
  }

  private static UplcAst.Const blsG1ScalarMul(List<UplcAst.Const> args) {
    checkArgCount(builtinName("bls12_381_G1_scalarMul"), args, 2);
    BigInteger s = getInteger(args, 0, "bls12_381_G1_scalarMul");
    return new UplcAst.Const.Bls12_381_G1_Element(
        com.zw3rk.bean.crypto.sodium.Bls12381.g1ScalarMul(g1Elem(args, 1), s));
  }

  private static UplcAst.Const blsG1Equal(List<UplcAst.Const> args) {
    checkArgCount(builtinName("bls12_381_G1_equal"), args, 2);
    byte[] a = getBlsG1Element(args, 0, "bls12_381_G1_equal");
    byte[] b = getBlsG1Element(args, 1, "bls12_381_G1_equal");
    return new UplcAst.Const.BoolValue(com.zw3rk.bean.crypto.sodium.Bls12381.g1Equal(a, b));
  }

  private static UplcAst.Const blsG1HashToGroup(List<UplcAst.Const> args) {
    checkArgCount(builtinName("bls12_381_G1_hashToGroup"), args, 2);
    byte[] msg = getByteString(args, 0, "bls12_381_G1_hashToGroup");
    byte[] dst = getByteString(args, 1, "bls12_381_G1_hashToGroup");
    if (dst.length > 255)
      throw new CekMachine.CekException("bls12_381_G1_hashToGroup: DST must be <= 255 bytes");
    return new UplcAst.Const.Bls12_381_G1_Element(
        com.zw3rk.bean.crypto.sodium.Bls12381.g1HashToGroup(msg, dst));
  }

  private static UplcAst.Const blsG1Compress(List<UplcAst.Const> args) {
    checkArgCount(builtinName("bls12_381_G1_compress"), args, 1);
    byte[] p = getBlsG1Element(args, 0, "bls12_381_G1_compress");
    return new UplcAst.Const.ByteStringValue(
        com.zw3rk.bean.crypto.sodium.Bls12381.g1Compress(p));
  }

  private static UplcAst.Const blsG1Uncompress(List<UplcAst.Const> args) {
    checkArgCount(builtinName("bls12_381_G1_uncompress"), args, 1);
    byte[] c = getByteString(args, 0, "bls12_381_G1_uncompress");
    return new UplcAst.Const.Bls12_381_G1_Element(
        com.zw3rk.bean.crypto.sodium.Bls12381.g1Uncompress(c));
  }

  private static UplcAst.Const blsG2Add(List<UplcAst.Const> args) {
    checkArgCount(builtinName("bls12_381_G2_add"), args, 2);
    return new UplcAst.Const.Bls12_381_G2_Element(
        com.zw3rk.bean.crypto.sodium.Bls12381.g2Add(g2Elem(args, 0), g2Elem(args, 1)));
  }

  private static UplcAst.Const blsG2Neg(List<UplcAst.Const> args) {
    checkArgCount(builtinName("bls12_381_G2_neg"), args, 1);
    return new UplcAst.Const.Bls12_381_G2_Element(
        com.zw3rk.bean.crypto.sodium.Bls12381.g2Neg(g2Elem(args, 0)));
  }

  private static UplcAst.Const blsG2ScalarMul(List<UplcAst.Const> args) {
    checkArgCount(builtinName("bls12_381_G2_scalarMul"), args, 2);
    BigInteger s = getInteger(args, 0, "bls12_381_G2_scalarMul");
    return new UplcAst.Const.Bls12_381_G2_Element(
        com.zw3rk.bean.crypto.sodium.Bls12381.g2ScalarMul(g2Elem(args, 1), s));
  }

  private static UplcAst.Const blsG2Equal(List<UplcAst.Const> args) {
    checkArgCount(builtinName("bls12_381_G2_equal"), args, 2);
    return new UplcAst.Const.BoolValue(
        com.zw3rk.bean.crypto.sodium.Bls12381.g2Equal(g2Elem(args, 0), g2Elem(args, 1)));
  }

  private static UplcAst.Const blsG2HashToGroup(List<UplcAst.Const> args) {
    checkArgCount(builtinName("bls12_381_G2_hashToGroup"), args, 2);
    byte[] msg = getByteString(args, 0, "bls12_381_G2_hashToGroup");
    byte[] dst = getByteString(args, 1, "bls12_381_G2_hashToGroup");
    if (dst.length > 255)
      throw new CekMachine.CekException("bls12_381_G2_hashToGroup: DST must be <= 255 bytes");
    return new UplcAst.Const.Bls12_381_G2_Element(
        com.zw3rk.bean.crypto.sodium.Bls12381.g2HashToGroup(msg, dst));
  }

  private static UplcAst.Const blsG2Compress(List<UplcAst.Const> args) {
    checkArgCount(builtinName("bls12_381_G2_compress"), args, 1);
    return new UplcAst.Const.ByteStringValue(
        com.zw3rk.bean.crypto.sodium.Bls12381.g2Compress(g2Elem(args, 0)));
  }

  private static UplcAst.Const blsG2Uncompress(List<UplcAst.Const> args) {
    checkArgCount(builtinName("bls12_381_G2_uncompress"), args, 1);
    return new UplcAst.Const.Bls12_381_G2_Element(
        com.zw3rk.bean.crypto.sodium.Bls12381.g2Uncompress(
            getByteString(args, 0, "bls12_381_G2_uncompress")));
  }

  private static byte[] g1Elem(List<UplcAst.Const> args, int idx) {
    var a = args.get(idx);
    if (a instanceof UplcAst.Const.Bls12_381_G1_Element g1) return g1.compressed();
    if (a instanceof UplcAst.Const.ByteStringValue bs) return bs.bytes();
    throw new IllegalArgumentException("arg " + idx + " must be G1 element or bytestring");
  }

  private static byte[] g2Elem(List<UplcAst.Const> args, int idx) {
    var a = args.get(idx);
    if (a instanceof UplcAst.Const.Bls12_381_G2_Element g2) return g2.compressed();
    if (a instanceof UplcAst.Const.ByteStringValue bs) return bs.bytes();
    throw new IllegalArgumentException(
        "arg " + idx + " must be G2 element or bytestring, got " + a.getClass().getSimpleName());
  }

  private static UplcAst.Const blsMillerLoop(List<UplcAst.Const> args) {
    checkArgCount("bls12_381_millerLoop", args, 2);
    return new UplcAst.Const.Bls12_381_MlResult(
        com.zw3rk.bean.crypto.sodium.Bls12381.millerLoop(g1Elem(args, 0), g2Elem(args, 1)));
  }

  private static UplcAst.Const blsMulMlResult(List<UplcAst.Const> args) {
    checkArgCount("bls12_381_mulMlResult", args, 2);
    return new UplcAst.Const.Bls12_381_MlResult(
        com.zw3rk.bean.crypto.sodium.Bls12381.mulMlResult(
            mlResultBytes(args, 0), mlResultBytes(args, 1)));
  }

  private static UplcAst.Const blsFinalVerify(List<UplcAst.Const> args) {
    checkArgCount("bls12_381_finalVerify", args, 2);
    return new UplcAst.Const.BoolValue(
        com.zw3rk.bean.crypto.sodium.Bls12381.finalVerify(
            mlResultBytes(args, 0), mlResultBytes(args, 1)));
  }

  private static UplcAst.Const blsG1AddAggregate(List<UplcAst.Const> args) {
    checkArgCount("bls12_381_G1_addAggregate", args, 1);
    return new UplcAst.Const.Bls12_381_G1_Element(
        com.zw3rk.bean.crypto.sodium.Bls12381.g1AddAggregate(g1Elem(args, 0), new byte[48]));
  }

  private static UplcAst.Const blsG2AddAggregate(List<UplcAst.Const> args) {
    checkArgCount("bls12_381_G2_addAggregate", args, 1);
    return new UplcAst.Const.Bls12_381_G2_Element(
        com.zw3rk.bean.crypto.sodium.Bls12381.g2AddAggregate(g2Elem(args, 0), new byte[96]));
  }

  private static UplcAst.Const blsG1VerifyAggregate(List<UplcAst.Const> args) {
    checkArgCount("bls12_381_G1_verifyAggregate", args, 2);
    return new UplcAst.Const.BoolValue(
        com.zw3rk.bean.crypto.sodium.Bls12381.g1VerifyAggregate(
            getByteString(args, 0, "bls12_381_G1_verifyAggregate"),
            getByteString(args, 1, "bls12_381_G1_verifyAggregate")));
  }

  private static UplcAst.Const blsG2VerifyAggregate(List<UplcAst.Const> args) {
    checkArgCount("bls12_381_G2_verifyAggregate", args, 2);
    return new UplcAst.Const.BoolValue(
        com.zw3rk.bean.crypto.sodium.Bls12381.g2VerifyAggregate(
            getByteString(args, 0, "bls12_381_G2_verifyAggregate"),
            getByteString(args, 1, "bls12_381_G2_verifyAggregate")));
  }

  private static UplcAst.Const blsGgVerifyAggregate(List<UplcAst.Const> args) {
    checkArgCount("bls12_381_GG_verifyAggregate", args, 3);
    return new UplcAst.Const.BoolValue(
        com.zw3rk.bean.crypto.sodium.Bls12381.ggVerifyAggregate(
            getByteString(args, 0, "bls12_381_GG_verifyAggregate"),
            getByteString(args, 1, "bls12_381_GG_verifyAggregate")));
  }

  // BLS12-381 multi-scalar multiplication (CIP-133, VanRossum/PV11):
  // [Integer] -> [G_element] -> G_element, computing Σ scalars[i]·points[i].
  // The two lists must be non-empty and of equal length, else evaluation fails.
  private static UplcAst.Const blsG1MultiScalarMul(List<UplcAst.Const> args) {
    checkArgCount(builtinName("bls12_381_G1_multiScalarMul"), args, 2);
    var scalars = getProtoList(args, 0, "bls12_381_G1_multiScalarMul");
    var points = getProtoList(args, 1, "bls12_381_G1_multiScalarMul");
    // CIP-133: iterate over min(len) pairs (extra entries in the longer list are
    // ignored); empty input yields the identity (handled downstream).
    int n = Math.min(scalars.elements().size(), points.elements().size());
    BigInteger[] s = new BigInteger[n];
    byte[][] p = new byte[n][];
    for (int i = 0; i < n; i++) {
      s[i] = constInteger(scalars.elements().get(i), "bls12_381_G1_multiScalarMul");
      checkMsmScalarBound(s[i], "bls12_381_G1_multiScalarMul");
      p[i] = constG1(points.elements().get(i), "bls12_381_G1_multiScalarMul");
    }
    return new UplcAst.Const.Bls12_381_G1_Element(
        com.zw3rk.bean.crypto.sodium.Bls12381.g1MultiScalarMul(s, p));
  }

  private static UplcAst.Const blsG2MultiScalarMul(List<UplcAst.Const> args) {
    checkArgCount(builtinName("bls12_381_G2_multiScalarMul"), args, 2);
    var scalars = getProtoList(args, 0, "bls12_381_G2_multiScalarMul");
    var points = getProtoList(args, 1, "bls12_381_G2_multiScalarMul");
    int n = Math.min(scalars.elements().size(), points.elements().size());
    BigInteger[] s = new BigInteger[n];
    byte[][] p = new byte[n][];
    for (int i = 0; i < n; i++) {
      s[i] = constInteger(scalars.elements().get(i), "bls12_381_G2_multiScalarMul");
      checkMsmScalarBound(s[i], "bls12_381_G2_multiScalarMul");
      p[i] = constG2(points.elements().get(i), "bls12_381_G2_multiScalarMul");
    }
    return new UplcAst.Const.Bls12_381_G2_Element(
        com.zw3rk.bean.crypto.sodium.Bls12381.g2MultiScalarMul(s, p));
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

  private static byte[] constG1(UplcAst.Const c, String name) {
    if (c instanceof UplcAst.Const.Bls12_381_G1_Element g) return g.compressed();
    if (c instanceof UplcAst.Const.ByteStringValue bs) return bs.bytes();
    throw new CekMachine.CekException(
        name + ": expected G1 element, got " + c.getClass().getSimpleName());
  }

  private static byte[] constG2(UplcAst.Const c, String name) {
    if (c instanceof UplcAst.Const.Bls12_381_G2_Element g) return g.compressed();
    if (c instanceof UplcAst.Const.ByteStringValue bs) return bs.bytes();
    throw new CekMachine.CekException(
        name + ": expected G2 element, got " + c.getClass().getSimpleName());
  }

  private static byte[] mlResultBytes(List<UplcAst.Const> args, int idx) {
    var arg = args.get(idx);
    if (arg instanceof UplcAst.Const.Bls12_381_MlResult mr) return mr.bytes();
    if (arg instanceof UplcAst.Const.ByteStringValue bs) return bs.bytes();
    throw new IllegalArgumentException(
        "arg " + idx + " must be MlResult or bytestring, got " + arg.getClass().getSimpleName());
  }

  // ===========================================================================
  // ByteString comparisons (91-92)
  // ===========================================================================

  private static UplcAst.Const lessThanByteString(List<UplcAst.Const> args) {
    checkArgCount(builtinName("lessThanByteString"), args, 2);
    byte[] a = getByteString(args, 0, "lessThanByteString");
    byte[] b = getByteString(args, 1, "lessThanByteString");
    int minLen = Math.min(a.length, b.length);
    for (int i = 0; i < minLen; i++) {
      int ba = a[i] & 0xFF, bb = b[i] & 0xFF;
      if (ba != bb) return new UplcAst.Const.BoolValue(ba < bb);
    }
    return new UplcAst.Const.BoolValue(a.length < b.length);
  }

  private static UplcAst.Const lessThanEqualsByteString(List<UplcAst.Const> args) {
    checkArgCount(builtinName("lessThanEqualsByteString"), args, 2);
    byte[] a = getByteString(args, 0, "lessThanEqualsByteString");
    byte[] b = getByteString(args, 1, "lessThanEqualsByteString");
    int minLen = Math.min(a.length, b.length);
    for (int i = 0; i < minLen; i++) {
      int ba = a[i] & 0xFF, bb = b[i] & 0xFF;
      if (ba != bb) return new UplcAst.Const.BoolValue(ba < bb);
    }
    return new UplcAst.Const.BoolValue(a.length <= b.length);
  }

  // ===========================================================================
  // V3 list/array builtins (93-96)
  // ===========================================================================

  private static UplcAst.Const dropList(List<UplcAst.Const> args) {
    checkArgCount(builtinName("dropList"), args, 2);
    BigInteger n = getInteger(args, 0, "dropList");
    var list = getProtoList(args, 1, "dropList");
    if (n.signum() < 0) return list;
    if (n.compareTo(BigInteger.valueOf(list.elements().size())) >= 0)
      return new UplcAst.Const.ProtoList(List.of());
    int dropCount = n.intValueExact();
    return new UplcAst.Const.ProtoList(list.elements().subList(dropCount, list.elements().size()));
  }

  private static UplcAst.Const lengthOfArray(List<UplcAst.Const> args) {
    checkArgCount(builtinName("lengthOfArray"), args, 1);
    return new UplcAst.Const.IntegerValue(
        BigInteger.valueOf(getArrayElements(args, 0, "lengthOfArray").size()));
  }

  private static UplcAst.Const listToArray(List<UplcAst.Const> args) {
    checkArgCount(builtinName("listToArray"), args, 1);
    // CIP-138: convert a list to a distinct Array constant (constant-time index).
    return new UplcAst.Const.ProtoArray(getProtoList(args, 0, "listToArray").elements());
  }

  private static UplcAst.Const indexArray(List<UplcAst.Const> args) {
    checkArgCount(builtinName("indexArray"), args, 2);
    var elems = getArrayElements(args, 0, "indexArray");
    BigInteger idx = getInteger(args, 1, "indexArray");
    int i = idx.intValue();
    if (idx.signum() < 0 || idx.compareTo(BigInteger.valueOf(elems.size())) >= 0)
      throw new CekMachine.CekException("indexArray: index out of bounds");
    return elems.get(i);
  }

  /**
   * Elements of an Array argument (tolerating a list, since arrays are produced from lists via
   * listToArray and the two share an element representation).
   */
  private static List<UplcAst.Const> getArrayElements(
      List<UplcAst.Const> args, int idx, String name) {
    var a = args.get(idx);
    if (a instanceof UplcAst.Const.ProtoArray arr) return arr.elements();
    if (a instanceof UplcAst.Const.ProtoList list) return list.elements();
    throw new CekMachine.CekException(
        name + ": expected array, got " + a.getClass().getSimpleName());
  }

  // ===========================================================================
  // Multi-asset Value / MaryEraValue (CIP-153, VanRossum/PV11)
  //
  // A Value is a canonical nested map policyId -> tokenName -> quantity, keyed by
  // lowercase hex (hex order == byte order). Invariants kept on every result:
  // sorted unique keys, no empty inner maps, no zero quantities, quantity within
  // [-2^127, 2^127-1]. valueData/unValueData convert to/from the existing on-chain
  // Value Data encoding (Map cs (Map tn qty)).
  // ===========================================================================

  private static final BigInteger COIN_MAX = BigInteger.ONE.shiftLeft(127).subtract(BigInteger.ONE);
  private static final BigInteger COIN_MIN = BigInteger.ONE.shiftLeft(127).negate();
  private static final int ASSET_KEY_MAX = 32;
  private static final HexFormat HEX = HexFormat.of();

  private static UplcAst.Const.ValueValue getValue(List<UplcAst.Const> args, int idx, String name) {
    var a = args.get(idx);
    if (a instanceof UplcAst.Const.ValueValue v) return v;
    throw new CekMachine.CekException(
        name + ": expected value, got " + a.getClass().getSimpleName());
  }

  private static void checkCoinBounds(BigInteger q, String name) {
    if (q.compareTo(COIN_MIN) < 0 || q.compareTo(COIN_MAX) > 0)
      throw new CekMachine.CekException(name + ": quantity out of range [-2^127, 2^127-1]");
  }

  private static void requireAllPositive(UplcAst.Const.ValueValue v, String name) {
    for (var inner : v.assets().values())
      for (var q : inner.values())
        if (q.signum() < 0)
          throw new CekMachine.CekException(name + ": negative quantity not allowed");
  }

  private static TreeMap<String, SortedMap<String, BigInteger>> deepCopy(
      SortedMap<String, SortedMap<String, BigInteger>> src) {
    var copy = new TreeMap<String, SortedMap<String, BigInteger>>();
    for (var e : src.entrySet()) copy.put(e.getKey(), new TreeMap<>(e.getValue()));
    return copy;
  }

  private static UplcAst.Const lookupCoin(List<UplcAst.Const> args) {
    checkArgCount(builtinName("lookupCoin"), args, 3);
    byte[] cs = getByteString(args, 0, "lookupCoin");
    byte[] tn = getByteString(args, 1, "lookupCoin");
    var v = getValue(args, 2, "lookupCoin");
    var inner = v.assets().get(HEX.formatHex(cs));
    BigInteger q =
        inner == null ? BigInteger.ZERO : inner.getOrDefault(HEX.formatHex(tn), BigInteger.ZERO);
    return new UplcAst.Const.IntegerValue(q);
  }

  private static UplcAst.Const insertCoin(List<UplcAst.Const> args) {
    checkArgCount(builtinName("insertCoin"), args, 4);
    byte[] cs = getByteString(args, 0, "insertCoin");
    byte[] tn = getByteString(args, 1, "insertCoin");
    BigInteger q = getInteger(args, 2, "insertCoin");
    var v = getValue(args, 3, "insertCoin");
    String csHex = HEX.formatHex(cs), tnHex = HEX.formatHex(tn);
    var assets = deepCopy(v.assets());
    if (q.signum() == 0) {
      var inner = assets.get(csHex);
      if (inner != null) {
        inner.remove(tnHex);
        if (inner.isEmpty()) assets.remove(csHex);
      }
    } else {
      if (cs.length > ASSET_KEY_MAX || tn.length > ASSET_KEY_MAX)
        throw new CekMachine.CekException(
            "insertCoin: currency symbol / token name exceeds 32 bytes");
      checkCoinBounds(q, "insertCoin");
      assets.computeIfAbsent(csHex, k -> new TreeMap<>()).put(tnHex, q);
    }
    return new UplcAst.Const.ValueValue(assets);
  }

  private static UplcAst.Const unionValue(List<UplcAst.Const> args) {
    checkArgCount(builtinName("unionValue"), args, 2);
    var a = getValue(args, 0, "unionValue");
    var b = getValue(args, 1, "unionValue");
    var assets = deepCopy(a.assets());
    for (var pe : b.assets().entrySet()) {
      var inner = assets.computeIfAbsent(pe.getKey(), k -> new TreeMap<>());
      for (var te : pe.getValue().entrySet()) {
        BigInteger sum = inner.getOrDefault(te.getKey(), BigInteger.ZERO).add(te.getValue());
        if (sum.signum() == 0) {
          inner.remove(te.getKey());
        } else {
          checkCoinBounds(sum, "unionValue"); // a summed quantity must stay in range
          inner.put(te.getKey(), sum);
        }
      }
      if (inner.isEmpty()) assets.remove(pe.getKey());
    }
    return new UplcAst.Const.ValueValue(assets);
  }

  private static UplcAst.Const valueContains(List<UplcAst.Const> args) {
    checkArgCount(builtinName("valueContains"), args, 2);
    var a = getValue(args, 0, "valueContains");
    var b = getValue(args, 1, "valueContains");
    // CIP-153: containment requires positive amounts in both values; a negative
    // quantity in either operand is an evaluation failure (not a false result).
    requireAllPositive(a, "valueContains");
    requireAllPositive(b, "valueContains");
    for (var pe : b.assets().entrySet()) {
      var ai = a.assets().get(pe.getKey());
      for (var te : pe.getValue().entrySet()) {
        BigInteger qa =
            ai == null ? BigInteger.ZERO : ai.getOrDefault(te.getKey(), BigInteger.ZERO);
        if (qa.compareTo(te.getValue()) < 0) return new UplcAst.Const.BoolValue(false);
      }
    }
    return new UplcAst.Const.BoolValue(true);
  }

  private static UplcAst.Const scaleValue(List<UplcAst.Const> args) {
    checkArgCount(builtinName("scaleValue"), args, 2);
    BigInteger n = getInteger(args, 0, "scaleValue");
    var v = getValue(args, 1, "scaleValue");
    var assets = new TreeMap<String, SortedMap<String, BigInteger>>();
    if (n.signum() != 0) {
      for (var pe : v.assets().entrySet()) {
        var inner = new TreeMap<String, BigInteger>();
        for (var te : pe.getValue().entrySet()) {
          BigInteger scaled = te.getValue().multiply(n);
          checkCoinBounds(scaled, "scaleValue");
          inner.put(te.getKey(), scaled);
        }
        if (!inner.isEmpty()) assets.put(pe.getKey(), inner);
      }
    }
    return new UplcAst.Const.ValueValue(assets);
  }

  private static UplcAst.Const valueData(List<UplcAst.Const> args) {
    checkArgCount(builtinName("valueData"), args, 1);
    var v = getValue(args, 0, "valueData");
    List<UplcAst.Const.ProtoPair> outer = new ArrayList<>();
    for (var pe : v.assets().entrySet()) {
      List<UplcAst.Const.ProtoPair> inner = new ArrayList<>();
      for (var te : pe.getValue().entrySet()) {
        inner.add(
            new UplcAst.Const.ProtoPair(
                new UplcAst.Const.DataValue(encodeCborByteString(HEX.parseHex(te.getKey()))),
                new UplcAst.Const.DataValue(encodeCborInteger(te.getValue()))));
      }
      outer.add(
          new UplcAst.Const.ProtoPair(
              new UplcAst.Const.DataValue(encodeCborByteString(HEX.parseHex(pe.getKey()))),
              new UplcAst.Const.DataValue(encodeCborMap(inner))));
    }
    return new UplcAst.Const.DataValue(encodeCborMap(outer));
  }

  private static UplcAst.Const unValueData(List<UplcAst.Const> args) {
    checkArgCount(builtinName("unValueData"), args, 1);
    byte[] cbor = getData(args, 0, "unValueData");
    var outer = decodeCborMap(cbor);
    var assets = new TreeMap<String, SortedMap<String, BigInteger>>();
    String prevCs = null;
    for (var e : outer.elements()) {
      var pair = (UplcAst.Const.ProtoPair) e;
      byte[] cs = decodeCborByteString(((UplcAst.Const.DataValue) pair.fst()).cbor());
      if (cs.length > ASSET_KEY_MAX)
        throw new CekMachine.CekException("unValueData: currency symbol exceeds 32 bytes");
      String csHex = HEX.formatHex(cs);
      if (prevCs != null && csHex.compareTo(prevCs) <= 0)
        throw new CekMachine.CekException(
            "unValueData: non-canonical (currency keys not strictly ascending)");
      prevCs = csHex;
      var innerMap = decodeCborMap(((UplcAst.Const.DataValue) pair.snd()).cbor());
      var inner = new TreeMap<String, BigInteger>();
      String prevTn = null;
      for (var ie : innerMap.elements()) {
        var ip = (UplcAst.Const.ProtoPair) ie;
        byte[] tn = decodeCborByteString(((UplcAst.Const.DataValue) ip.fst()).cbor());
        if (tn.length > ASSET_KEY_MAX)
          throw new CekMachine.CekException("unValueData: token name exceeds 32 bytes");
        String tnHex = HEX.formatHex(tn);
        if (prevTn != null && tnHex.compareTo(prevTn) <= 0)
          throw new CekMachine.CekException(
              "unValueData: non-canonical (token keys not strictly ascending)");
        prevTn = tnHex;
        BigInteger q = decodeCborInteger(((UplcAst.Const.DataValue) ip.snd()).cbor());
        if (q.signum() == 0)
          throw new CekMachine.CekException("unValueData: non-canonical (zero quantity)");
        checkCoinBounds(q, "unValueData");
        inner.put(tnHex, q);
      }
      if (inner.isEmpty())
        throw new CekMachine.CekException("unValueData: non-canonical (empty inner map)");
      assets.put(csHex, inner);
    }
    return new UplcAst.Const.ValueValue(assets);
  }

  private static void checkDivisionByZero(BigInteger divisor, String name) {
    if (divisor.signum() == 0) {
      throw new ArithmeticException(name + ": division by zero");
    }
  }

  private static String builtinName(String name) {
    return name;
  }
}
