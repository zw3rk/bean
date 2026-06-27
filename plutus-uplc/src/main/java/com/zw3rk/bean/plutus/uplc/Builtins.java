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
import java.util.Arrays;
import java.util.List;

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
      case SHA2_256 -> BuiltinCrypto.sha2_256(args);
      case SHA3_256 -> BuiltinCrypto.sha3_256(args);
      case BLAKE2B_256 -> BuiltinCrypto.blake2b_256(args);
      case BLAKE2B_224 -> BuiltinCrypto.blake2b_224(args);
      case RIPEMD_160 -> BuiltinCrypto.ripemd160(args);
      case KECCAK_256 -> BuiltinCrypto.keccak_256(args);
      case VERIFY_ED25519_SIGNATURE -> BuiltinCrypto.verifyEd25519(args);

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
      case VERIFY_ECDSA_SECP256K1_SIGNATURE -> BuiltinCrypto.verifyEcdsaSecp256k1(args);
      case VERIFY_SCHNORR_SECP256K1_SIGNATURE -> BuiltinCrypto.verifySchnorrSecp256k1(args);

      // ---- V3 bitwise builtins (78-89) ----
      case AND_BYTE_STRING -> BuiltinBitwise.andByteString(args);
      case OR_BYTE_STRING -> BuiltinBitwise.orByteString(args);
      case XOR_BYTE_STRING -> BuiltinBitwise.xorByteString(args);
      case COMPLEMENT_BYTE_STRING -> BuiltinBitwise.complementByteString(args);
      case READ_BIT -> BuiltinBitwise.readBit(args);
      case WRITE_BITS -> BuiltinBitwise.writeBits(args);
      case REPLICATE_BYTE -> BuiltinBitwise.replicateByte(args);
      case SHIFT_BYTE_STRING -> BuiltinBitwise.shiftByteString(args);
      case ROTATE_BYTE_STRING -> BuiltinBitwise.rotateByteString(args);
      case COUNT_SET_BITS -> BuiltinBitwise.countSetBits(args);
      case FIND_FIRST_SET_BIT -> BuiltinBitwise.findFirstSetBit(args);
      case EXP_MOD_INTEGER -> BuiltinBitwise.expModInteger(args);

      // ---- BLS12-381 (52-68, 73-77) ----
      case BLS12_381_G1_ADD -> BuiltinBls.blsG1Add(args);
      case BLS12_381_G1_NEG -> BuiltinBls.blsG1Neg(args);
      case BLS12_381_G1_SCALAR_MUL -> BuiltinBls.blsG1ScalarMul(args);
      case BLS12_381_G1_EQUAL -> BuiltinBls.blsG1Equal(args);
      case BLS12_381_G1_HASH_TO_GROUP -> BuiltinBls.blsG1HashToGroup(args);
      case BLS12_381_G1_COMPRESS -> BuiltinBls.blsG1Compress(args);
      case BLS12_381_G1_UNCOMPRESS -> BuiltinBls.blsG1Uncompress(args);
      case BLS12_381_G2_ADD -> BuiltinBls.blsG2Add(args);
      case BLS12_381_G2_NEG -> BuiltinBls.blsG2Neg(args);
      case BLS12_381_G2_SCALAR_MUL -> BuiltinBls.blsG2ScalarMul(args);
      case BLS12_381_G2_EQUAL -> BuiltinBls.blsG2Equal(args);
      case BLS12_381_G2_HASH_TO_GROUP -> BuiltinBls.blsG2HashToGroup(args);
      case BLS12_381_G2_COMPRESS -> BuiltinBls.blsG2Compress(args);
      case BLS12_381_G2_UNCOMPRESS -> BuiltinBls.blsG2Uncompress(args);
      case BLS12_381_MILLER_LOOP -> BuiltinBls.blsMillerLoop(args);
      case BLS12_381_MUL_ML_RESULT -> BuiltinBls.blsMulMlResult(args);
      case BLS12_381_FINAL_VERIFY -> BuiltinBls.blsFinalVerify(args);
      case BLS12_381_G1_ADD_AGGREGATE -> BuiltinBls.blsG1AddAggregate(args);
      case BLS12_381_G2_ADD_AGGREGATE -> BuiltinBls.blsG2AddAggregate(args);
      case BLS12_381_G1_VERIFY_AGGREGATE -> BuiltinBls.blsG1VerifyAggregate(args);
      case BLS12_381_G2_VERIFY_AGGREGATE -> BuiltinBls.blsG2VerifyAggregate(args);
      case BLS12_381_GG_VERIFY_AGGREGATE -> BuiltinBls.blsGgVerifyAggregate(args);

      // ---- ByteString comparisons (91-92) ----
      case LESS_THAN_BYTESTRING -> lessThanByteString(args);
      case LESS_THAN_EQUALS_BYTESTRING -> lessThanEqualsByteString(args);

      // ---- V3 list/array builtins (93-96) ----
      case DROP_LIST -> dropList(args);
      case LENGTH_OF_ARRAY -> lengthOfArray(args);
      case LIST_TO_ARRAY -> listToArray(args);
      case INDEX_ARRAY -> indexArray(args);
      case BLS12_381_G1_MULTI_SCALAR_MUL -> BuiltinBls.blsG1MultiScalarMul(args);
      case BLS12_381_G2_MULTI_SCALAR_MUL -> BuiltinBls.blsG2MultiScalarMul(args);

      // ---- Multi-asset Value / MaryEraValue (CIP-153) ----
      case INSERT_COIN -> BuiltinValue.insertCoin(args);
      case LOOKUP_COIN -> BuiltinValue.lookupCoin(args);
      case UNION_VALUE -> BuiltinValue.unionValue(args);
      case VALUE_CONTAINS -> BuiltinValue.valueContains(args);
      case VALUE_DATA -> BuiltinValue.valueData(args);
      case UN_VALUE_DATA -> BuiltinValue.unValueData(args);
      case SCALE_VALUE -> BuiltinValue.scaleValue(args);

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
    // The canonical re-encoder lives in BuiltinCbor (the Data CBOR codec extracted from this file).
    return new UplcAst.Const.ByteStringValue(BuiltinCbor.canonicalizeData(cbor));
  }

  /**
   * Generous {@code Data} nesting backstop, mirroring {@link BuiltinCbor#MAX_DATA_DEPTH}. The
   * phase-2 eval runs on a large stack (DeepStack), so realistic-deep Data (a ~8 000-deep redeemer)
   * is handled like cardano-node; this cap only fails closed on a truly-pathological depth, keeping
   * the worker stack from overflowing (U-2). Used by {@link #dataStructEquals} (equalsData).
   */
  private static final int MAX_DATA_DEPTH = BuiltinCbor.MAX_DATA_DEPTH;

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
  // CBOR codec forwarders → BuiltinCbor
  //
  // The minimal Plutus-Data CBOR codec (encode/decode/classify/skip/canonicalize)
  // was extracted verbatim into BuiltinCbor to keep this file under the size limit.
  // These thin forwarders preserve the exact public + package-private API the
  // codec had on Builtins, so every external caller (UplcParser, ExMemory,
  // CekMachine, ScriptDataBuilder, ConformanceTest, AdversarialInputTest) and the
  // internal Data builtins above resolve to the identical, byte-for-byte behaviour.
  // ===========================================================================

  /**
   * @see BuiltinCbor#encodeCborInteger(BigInteger)
   */
  public static byte[] encodeCborInteger(BigInteger n) {
    return BuiltinCbor.encodeCborInteger(n);
  }

  /**
   * @see BuiltinCbor#encodeCborByteString(byte[])
   */
  public static byte[] encodeCborByteString(byte[] bs) {
    return BuiltinCbor.encodeCborByteString(bs);
  }

  /**
   * @see BuiltinCbor#encodeCborConstr(BigInteger, UplcAst.Const.ProtoList)
   */
  public static byte[] encodeCborConstr(BigInteger tag, UplcAst.Const.ProtoList args) {
    return BuiltinCbor.encodeCborConstr(tag, args);
  }

  /**
   * @see BuiltinCbor#encodeCborMap(List)
   */
  public static byte[] encodeCborMap(List<UplcAst.Const.ProtoPair> pairs) {
    return BuiltinCbor.encodeCborMap(pairs);
  }

  /**
   * @see BuiltinCbor#encodeCborList(UplcAst.Const.ProtoList)
   */
  public static byte[] encodeCborList(UplcAst.Const.ProtoList list) {
    return BuiltinCbor.encodeCborList(list);
  }

  /**
   * @see BuiltinCbor#decodeCborInteger(byte[])
   */
  static BigInteger decodeCborInteger(byte[] cbor) {
    return BuiltinCbor.decodeCborInteger(cbor);
  }

  /**
   * @see BuiltinCbor#decodeCborByteString(byte[])
   */
  static byte[] decodeCborByteString(byte[] cbor) {
    return BuiltinCbor.decodeCborByteString(cbor);
  }

  /**
   * @see BuiltinCbor#decodeCborConstr(byte[])
   */
  static UplcAst.Const.ProtoPair decodeCborConstr(byte[] cbor) {
    return BuiltinCbor.decodeCborConstr(cbor);
  }

  /**
   * @see BuiltinCbor#decodeCborMap(byte[])
   */
  static UplcAst.Const.ProtoList decodeCborMap(byte[] cbor) {
    return BuiltinCbor.decodeCborMap(cbor);
  }

  /**
   * @see BuiltinCbor#decodeCborList(byte[])
   */
  static UplcAst.Const.ProtoList decodeCborList(byte[] cbor) {
    return BuiltinCbor.decodeCborList(cbor);
  }

  /**
   * @see BuiltinCbor#classifyData(byte[])
   */
  static int classifyData(byte[] cbor) {
    return BuiltinCbor.classifyData(cbor);
  }

  /**
   * @see BuiltinCbor#skipCborValue(byte[], int[])
   */
  static void skipCborValue(byte[] data, int[] posRef) {
    BuiltinCbor.skipCborValue(data, posRef);
  }

  // ===========================================================================
  // Argument extraction helpers
  // ===========================================================================

  // The following arg-extraction helpers are package-private (not private) so the
  // BuiltinBls / BuiltinValue helper classes — extracted to keep this file under the
  // size limit — share the identical validation. Behaviour is unchanged.
  static void checkArgCount(String name, List<UplcAst.Const> args, int expected) {
    if (args.size() != expected) {
      throw new IllegalArgumentException(
          name + ": expected " + expected + " arguments, got " + args.size());
    }
  }

  static BigInteger getInteger(List<UplcAst.Const> args, int idx, String name) {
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

  static byte[] getByteString(List<UplcAst.Const> args, int idx, String name) {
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

  static boolean getBool(List<UplcAst.Const> args, int idx, String name) {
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

  static UplcAst.Const.ProtoList getProtoList(List<UplcAst.Const> args, int idx, String name) {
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

  static byte[] getData(List<UplcAst.Const> args, int idx, String name) {
    var arg = args.get(idx);
    if (!(arg instanceof UplcAst.Const.DataValue dv)) {
      throw new IllegalArgumentException(
          name + ": argument " + idx + " must be DataValue, got " + arg.getClass().getSimpleName());
    }
    return dv.cbor();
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

  private static void checkDivisionByZero(BigInteger divisor, String name) {
    if (divisor.signum() == 0) {
      throw new ArithmeticException(name + ": division by zero");
    }
  }

  static String builtinName(String name) {
    return name;
  }
}
