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
import java.util.Objects;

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
   * Wave 9 Phase 1 instrumentation gate: when {@code -Dcardano.bean.uplc.profile=true}, the
   * list-structure hooks below record into the thread-confined {@link UplcProfile} window
   * collector. Absent, the JIT eliminates every hook.
   */
  private static final boolean PROFILE = UplcProfile.ENABLED;

  /** Shared strict UTF-8 decoder (REPORT on malformed/unmappable), also used by flat decoding. */
  static final ThreadLocal<java.nio.charset.CharsetDecoder> STRICT_UTF8_DECODER =
      ThreadLocal.withInitial(
          () ->
              java.nio.charset.StandardCharsets.UTF_8
                  .newDecoder()
                  .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                  .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT));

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
   * {@code variant} a script is evaluated under. The variant is the shared semantics selector
   * governing every variant-dependent builtin behaviour: {@code consByteString}'s integer-argument
   * handling (wrap mod 256 under the PlutusV1/V2 "V1-meaning" variants A/B/D, strict {@code
   * [0,255]} under the PlutusV3 "V2-meaning" variants C/E — see {@link
   * CostModelFromFlat.CostModelTemplate#consByteStringWrapsByte()}), {@code constrData}'s index
   * type (see {@link CostModelFromFlat.CostModelTemplate#constrDataIndexMustFitWord64()}), {@code
   * shiftByteString}/{@code rotateByteString}'s amount type (see {@link
   * CostModelFromFlat.CostModelTemplate#shiftAndRotateAmountIsInt()}), {@code
   * bls12_381_G{1,2}_scalarMul}'s 512-byte scalar bound, which upstream enables only for the
   * "ensurable" variants D/E (see {@link
   * CostModelFromFlat.CostModelTemplate#scalarMulEnforcesScalarBound()}), the integer and
   * byte-string argument bounds (see {@link
   * CostModelFromFlat.CostModelTemplate#boundsIntegerArguments()} and {@link
   * CostModelFromFlat.CostModelTemplate#boundsByteStringArguments()}), and text
   * cost-measurement/shadowing under the pre-van Rossem variants A-C (see {@link
   * CostModelFromFlat.CostModelTemplate#textCostedByByteLength()}). The {@link CekMachine} threads
   * this from the active {@link CostModel}'s variant so a pre-Conway V1/V2 script is evaluated with
   * the wrapping denotation the chain accepted. Under the variants D to G the bytestring bounds of
   * {@link #checkByteStringBounds} apply as well (see {@link
   * CostModelFromFlat.CostModelTemplate#boundsByteStringArguments()}), and under D and E the
   * integer bound of {@link #checkIntegerBounds} (see {@link
   * CostModelFromFlat.CostModelTemplate#boundsIntegerArguments()}).
   *
   * @param builtin the builtin function to evaluate
   * @param args the value arguments (already evaluated constants)
   * @param variant the builtin-semantics variant the script is evaluated under
   */
  public static UplcAst.Const evaluateBuiltin(
      UplcAst.BuiltinFunction builtin,
      List<UplcAst.Const> args,
      CostModelFromFlat.CostModelTemplate variant) {

    int ord = builtin.ordinal();
    if (HAS_INT_BOUNDS[ord] && variant.boundsIntegerArguments()) {
      checkIntegerBounds(builtin, args);
    }
    if (HAS_BS_BOUNDS[ord] && variant.boundsByteStringArguments()) {
      checkByteStringBounds(builtin, args);
    }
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
      case CHOOSE_DATA -> BuiltinData.chooseData(args);
      case CONSTR_DATA -> BuiltinData.constrData(args, variant);
      case MAP_DATA -> BuiltinData.mapData(args);
      case LIST_DATA -> BuiltinData.listData(args);
      case I_DATA -> BuiltinData.iData(args);
      case B_DATA -> BuiltinData.bData(args);
      case UN_CONSTR_DATA -> BuiltinData.unConstrData(args);
      case UN_MAP_DATA -> BuiltinData.unMapData(args);
      case UN_LIST_DATA -> BuiltinData.unListData(args);
      case UN_I_DATA -> BuiltinData.unIData(args);
      case UN_B_DATA -> BuiltinData.unBData(args);
      case EQUALS_DATA -> BuiltinData.equalsData(args);
      case SERIALISE_DATA -> BuiltinData.serialiseData(args);
      case MK_PAIR_DATA -> BuiltinData.mkPairData(args);
      case MK_NIL_DATA -> BuiltinData.mkNilData(args);
      case MK_NIL_PAIR_DATA -> BuiltinData.mkNilPairData(args);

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
      case SHIFT_BYTE_STRING -> BuiltinBitwise.shiftByteString(args, variant);
      case ROTATE_BYTE_STRING -> BuiltinBitwise.rotateByteString(args, variant);
      case COUNT_SET_BITS -> BuiltinBitwise.countSetBits(args);
      case FIND_FIRST_SET_BIT -> BuiltinBitwise.findFirstSetBit(args);
      case EXP_MOD_INTEGER -> BuiltinBitwise.expModInteger(args);

      // ---- BLS12-381 (52-68, 73-77) ----
      case BLS12_381_G1_ADD -> BuiltinBls.blsG1Add(args);
      case BLS12_381_G1_NEG -> BuiltinBls.blsG1Neg(args);
      case BLS12_381_G1_SCALAR_MUL -> BuiltinBls.blsG1ScalarMul(args, variant);
      case BLS12_381_G1_EQUAL -> BuiltinBls.blsG1Equal(args);
      case BLS12_381_G1_HASH_TO_GROUP -> BuiltinBls.blsG1HashToGroup(args);
      case BLS12_381_G1_COMPRESS -> BuiltinBls.blsG1Compress(args);
      case BLS12_381_G1_UNCOMPRESS -> BuiltinBls.blsG1Uncompress(args);
      case BLS12_381_G2_ADD -> BuiltinBls.blsG2Add(args);
      case BLS12_381_G2_NEG -> BuiltinBls.blsG2Neg(args);
      case BLS12_381_G2_SCALAR_MUL -> BuiltinBls.blsG2ScalarMul(args, variant);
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

      // ---- Batch 7 (Dijkstra/PV12, plutus 1.73) ----
      case MULTI_INDEX_ARRAY -> BuiltinValue.multiIndexArray(args);
      case POLICIES -> BuiltinValue.policies(args);
      case ASSET_COUNT -> BuiltinValue.assetCount(args);
      case KEEP_POLICIES -> BuiltinValue.keepPolicies(args);
      case DROP_POLICIES -> BuiltinValue.dropPolicies(args);

      // ---- Unimplemented builtins (throw UnsupportedOperationException) ----
      default ->
          throw new UnsupportedOperationException("builtin " + builtin + " not yet implemented");
    };
  }

  // ===========================================================================
  // ensurableInteger / ensurableByteString bounds (semantics variants D to G)
  // ===========================================================================

  /**
   * O(1) filter over {@link #checkIntegerBounds} / {@link #checkByteStringBounds}: indexed by
   * {@link UplcAst.BuiltinFunction#ordinal()}, so builtins with no bounded argument skip both
   * switches in two array loads.
   */
  private static final boolean[] HAS_INT_BOUNDS =
      new boolean[UplcAst.BuiltinFunction.values().length];

  private static final boolean[] HAS_BS_BOUNDS =
      new boolean[UplcAst.BuiltinFunction.values().length];

  static {
    for (UplcAst.BuiltinFunction b :
        new UplcAst.BuiltinFunction[] {
          UplcAst.BuiltinFunction.ADD_INTEGER,
          UplcAst.BuiltinFunction.SUBTRACT_INTEGER,
          UplcAst.BuiltinFunction.MULTIPLY_INTEGER,
          UplcAst.BuiltinFunction.DIVIDE_INTEGER,
          UplcAst.BuiltinFunction.QUOTIENT_INTEGER,
          UplcAst.BuiltinFunction.REMAINDER_INTEGER,
          UplcAst.BuiltinFunction.MOD_INTEGER,
          UplcAst.BuiltinFunction.LESS_THAN_INTEGER,
          UplcAst.BuiltinFunction.LESS_THAN_EQUALS_INTEGER,
          UplcAst.BuiltinFunction.CONS_BYTESTRING
        }) {
      HAS_INT_BOUNDS[b.ordinal()] = true;
    }
    for (UplcAst.BuiltinFunction b :
        new UplcAst.BuiltinFunction[] {
          UplcAst.BuiltinFunction.APPEND_BYTESTRING,
          UplcAst.BuiltinFunction.EQUALS_BYTESTRING,
          UplcAst.BuiltinFunction.LESS_THAN_BYTESTRING,
          UplcAst.BuiltinFunction.LESS_THAN_EQUALS_BYTESTRING,
          UplcAst.BuiltinFunction.CONS_BYTESTRING,
          UplcAst.BuiltinFunction.VERIFY_ED25519_SIGNATURE,
          UplcAst.BuiltinFunction.VERIFY_SCHNORR_SECP256K1_SIGNATURE,
          UplcAst.BuiltinFunction.BYTE_STRING_TO_INTEGER,
          UplcAst.BuiltinFunction.SLICE_BYTESTRING,
          UplcAst.BuiltinFunction.INDEX_BYTESTRING,
          UplcAst.BuiltinFunction.SHA2_256,
          UplcAst.BuiltinFunction.SHA3_256,
          UplcAst.BuiltinFunction.BLAKE2B_256,
          UplcAst.BuiltinFunction.KECCAK_256,
          UplcAst.BuiltinFunction.BLAKE2B_224,
          UplcAst.BuiltinFunction.RIPEMD_160,
          UplcAst.BuiltinFunction.DECODE_UTF8,
          UplcAst.BuiltinFunction.BLS12_381_G1_HASH_TO_GROUP,
          UplcAst.BuiltinFunction.BLS12_381_G2_HASH_TO_GROUP,
          UplcAst.BuiltinFunction.COMPLEMENT_BYTE_STRING,
          UplcAst.BuiltinFunction.READ_BIT,
          UplcAst.BuiltinFunction.COUNT_SET_BITS,
          UplcAst.BuiltinFunction.FIND_FIRST_SET_BIT,
          UplcAst.BuiltinFunction.AND_BYTE_STRING,
          UplcAst.BuiltinFunction.OR_BYTE_STRING,
          UplcAst.BuiltinFunction.XOR_BYTE_STRING,
          UplcAst.BuiltinFunction.WRITE_BITS
        }) {
      HAS_BS_BOUNDS[b.ordinal()] = true;
    }
  }

  /** plutus {@code maxBoundByteString} ({@code PlutusCore/Default/Universe/Cardano.hs:17-18}). */
  static final int MAX_BOUND_BYTE_STRING = 65_536;

  /** plutus {@code Bitwise.maximumInputLength} ({@code PlutusCore/Bitwise.hs:81-82}). */
  static final int WRITE_BITS_MAX_INPUT_LENGTH = 4_096;

  /** plutus {@code maxBoundInteger = 2^262143 - 1} ({@code Universe/Cardano.hs:13-15}). */
  static final BigInteger MAX_BOUND_INTEGER =
      BigInteger.ONE.shiftLeft(262_143).subtract(BigInteger.ONE);

  /** plutus {@code minBoundInteger = -2^262143} ({@code Universe/Cardano.hs:9-11}). */
  static final BigInteger MIN_BOUND_INTEGER = BigInteger.ONE.shiftLeft(262_143).negate();

  /**
   * The integer bound plutus applies under the semantics variants D and E (plutus 1.68.0.0 {@code
   * 0768946c} {@code ensurable}, 1.71.0.0 {@code ensurableInteger}), in {@code
   * plutus-core/plutus-core/src/PlutusCore/Default/Builtins.hs} at 1.68: each builtin below unlifts
   * the listed arguments as {@code CInteger}, whose {@code readKnown} fails the evaluation
   * ("Integer out of bounds") outside {@code [-2^262143, 2^262143 - 1]} ({@code
   * Universe.hs:842-853}):
   *
   * <ul>
   *   <li>both arguments of {@code addInteger} {@code :1096-1099}, {@code subtractInteger} {@code
   *       :1111-1114}, {@code multiplyInteger} {@code :1126-1129}, {@code divideInteger} {@code
   *       :1141-1144}, {@code quotientInteger} {@code :1156-1159}, {@code remainderInteger} {@code
   *       :1171-1174}, {@code modInteger} {@code :1186-1189}, {@code lessThanInteger} {@code
   *       :1208-1211}, {@code lessThanEqualsInteger} {@code :1223-1226};
   *   <li>the byte of {@code consByteString} under D ({@code consByteStringMeaning_V1}, {@code
   *       :1265-1270}). Under E the byte is a {@code Word8} ({@code :1286-1291}), which refuses
   *       every integer outside {@code [0, 255]} anyway.
   * </ul>
   *
   * <p>The relays' plutus 1.63.0.0 ({@code f92b7d7d}) has the same arguments ({@code
   * Builtins.hs:1092-1221, 1260-1262}, {@code Universe.hs:822-833}). Every other integer argument
   * ({@code equalsInteger}, {@code integerToByteString}, {@code expModInteger}, {@code iData}, …)
   * and every result is unbounded.
   */
  private static void checkIntegerBounds(
      UplcAst.BuiltinFunction builtin, List<UplcAst.Const> args) {
    switch (builtin) {
      case ADD_INTEGER,
          SUBTRACT_INTEGER,
          MULTIPLY_INTEGER,
          DIVIDE_INTEGER,
          QUOTIENT_INTEGER,
          REMAINDER_INTEGER,
          MOD_INTEGER,
          LESS_THAN_INTEGER,
          LESS_THAN_EQUALS_INTEGER -> {
        boundedInteger(builtin, args, 0);
        boundedInteger(builtin, args, 1);
      }
      case CONS_BYTESTRING -> boundedInteger(builtin, args, 0);
      default -> {
        // no CInteger argument
      }
    }
  }

  /** Fail when argument {@code idx}, if it is an integer, is outside {@code ±2^262143}. */
  private static void boundedInteger(
      UplcAst.BuiltinFunction builtin, List<UplcAst.Const> args, int idx) {
    if (idx < args.size()
        && args.get(idx) instanceof UplcAst.Const.IntegerValue iv
        && DeferredBigInteger.bitLength(iv.rawValue()) > 262_143) {
      throw new CekMachine.CekException(
          builtin
              + ": Integer out of bounds, argument "
              + idx
              + " has "
              + DeferredBigInteger.bitLength(iv.rawValue())
              + " bits (bounds -2^262143 .. 2^262143-1)");
    }
  }

  /**
   * The bytestring bounds plutus 1.71.0.0 ({@code 261766ad}) applies under an {@code
   * ensurableByteString} semantics variant (D to G), in {@code
   * plutus-core/plutus-core/src/PlutusCore/Default/Builtins.hs}. Each builtin below unlifts the
   * listed arguments as {@code CByteString}, whose {@code readKnown} fails the evaluation
   * ("ByteString overflow") when the bytestring is longer than 65,536 bytes ({@code
   * Universe.hs:931-941}):
   *
   * <ul>
   *   <li>both arguments: {@code appendByteString} {@code :1245-1248}, {@code equalsByteString}
   *       {@code :1363-1366}, {@code lessThanByteString} {@code :1378-1381}, {@code
   *       lessThanEqualsByteString} {@code :1393-1396};
   *   <li>the bytestring of {@code consByteString} {@code :1278-1280, 1299-1301} (its byte is an
   *       unbounded {@code Integer} under F and a {@code Word8} under G), of {@code
   *       sliceByteString} {@code :1322-1324}, {@code indexByteString} {@code :1344-1346}, {@code
   *       byteStringToInteger} {@code :2122-2124};
   *   <li>the message (only) of {@code verifyEd25519Signature} {@code :1455-1458} and {@code
   *       verifySchnorrSecp256k1Signature} {@code :1500-1503}, and of {@code
   *       bls12_381_G{1,2}_hashToGroup} {@code :1952-1955, 2026-2029} (not the DST);
   *   <li>the input of {@code sha2_256} {@code :1410}, {@code sha3_256} {@code :1425}, {@code
   *       blake2b_256} {@code :1440}, {@code keccak_256} {@code :2078}, {@code blake2b_224} {@code
   *       :2093}, {@code ripemd_160} {@code :2316}, {@code decodeUtf8} {@code :1607}, {@code
   *       complementByteString} {@code :2186}, {@code readBit} {@code :2203}, {@code countSetBits}
   *       {@code :2286}, {@code findFirstSetBit} {@code :2301};
   *   <li>both bytestrings of {@code andByteString}, {@code orByteString}, {@code xorByteString}
   *       {@code :2138-2172}.
   * </ul>
   *
   * <p>{@code writeBits} ({@code :2217-2232}) instead fails when its input is longer than {@code
   * Bitwise.maximumInputLength} (4,096 bytes). No result is a {@code CByteString}, and every other
   * bytestring argument ({@code lengthOfByteString}, {@code bData}, {@code shiftByteString}, the
   * keys and signatures, …) is unbounded. The other {@code ensurableByteString} arms ({@code
   * constrData}, {@code bls12_381_G{1,2}_scalarMul}) are their builtins' own variant checks, and
   * {@code shift/rotateByteString}'s {@code Int} amount is enforced in {@link BuiltinBitwise} under
   * D to G ({@link CostModelFromFlat.CostModelTemplate#shiftAndRotateAmountIsInt()}).
   *
   * <p>D and E (protocol version 11) bound the same 33 arguments and the {@code writeBits} input
   * under {@code ensurable} in the plutus both ledger trees link: 1.68.0.0 ({@code 0768946c})
   * {@code Builtins.hs:1239-2298}, {@code :2196-2215}, {@code Universe.hs:868-879}; the relays'
   * 1.63.0.0 ({@code f92b7d7d}) {@code Builtins.hs:1234-2292}, {@code :2191-2210}, {@code
   * Universe.hs:848-859}.
   *
   * <p>Upstream unlifts the arguments when the builtin is saturated, before its denotation runs, so
   * the bounds are checked here before the dispatch; an argument of the wrong type is left to the
   * builtin, which fails it as it always has.
   */
  private static void checkByteStringBounds(
      UplcAst.BuiltinFunction builtin, List<UplcAst.Const> args) {
    switch (builtin) {
      case APPEND_BYTESTRING,
          EQUALS_BYTESTRING,
          LESS_THAN_BYTESTRING,
          LESS_THAN_EQUALS_BYTESTRING -> {
        boundedByteString(builtin, args, 0);
        boundedByteString(builtin, args, 1);
      }
      case CONS_BYTESTRING,
          VERIFY_ED25519_SIGNATURE,
          VERIFY_SCHNORR_SECP256K1_SIGNATURE,
          BYTE_STRING_TO_INTEGER ->
          boundedByteString(builtin, args, 1);
      case SLICE_BYTESTRING -> boundedByteString(builtin, args, 2);
      case INDEX_BYTESTRING,
          SHA2_256,
          SHA3_256,
          BLAKE2B_256,
          KECCAK_256,
          BLAKE2B_224,
          RIPEMD_160,
          DECODE_UTF8,
          BLS12_381_G1_HASH_TO_GROUP,
          BLS12_381_G2_HASH_TO_GROUP,
          COMPLEMENT_BYTE_STRING,
          READ_BIT,
          COUNT_SET_BITS,
          FIND_FIRST_SET_BIT ->
          boundedByteString(builtin, args, 0);
      case AND_BYTE_STRING, OR_BYTE_STRING, XOR_BYTE_STRING -> {
        boundedByteString(builtin, args, 1);
        boundedByteString(builtin, args, 2);
      }
      case WRITE_BITS -> {
        if (!args.isEmpty()
            && args.get(0) instanceof UplcAst.Const.ByteStringValue(var bytes)
            && bytes.length > WRITE_BITS_MAX_INPUT_LENGTH) {
          throw new CekMachine.CekException(
              "writeBits: input too long (maximum is "
                  + WRITE_BITS_MAX_INPUT_LENGTH
                  + " bytes), length "
                  + bytes.length);
        }
      }
      default -> {
        // no CByteString argument
      }
    }
  }

  /** Fail when argument {@code idx}, if it is a bytestring, is longer than 65,536 bytes. */
  private static void boundedByteString(
      UplcAst.BuiltinFunction builtin, List<UplcAst.Const> args, int idx) {
    if (idx < args.size()
        && args.get(idx) instanceof UplcAst.Const.ByteStringValue(var bytes)
        && bytes.length > MAX_BOUND_BYTE_STRING) {
      throw new CekMachine.CekException(
          builtin
              + ": ByteString overflow, argument "
              + idx
              + " has "
              + bytes.length
              + " bytes (maximum "
              + MAX_BOUND_BYTE_STRING
              + ")");
    }
  }

  // ===========================================================================
  // Integer arithmetic
  // ===========================================================================

  private static UplcAst.Const addInteger(List<UplcAst.Const> args) {
    checkArgCount(builtinName("addInteger"), args, 2);
    var a = getInteger(args, 0, "addInteger");
    var b = getInteger(args, 1, "addInteger");
    if (a.bitLength() <= 62 && b.bitLength() <= 62) {
      return UplcAst.Const.IntegerValue.of(a.longValue() + b.longValue());
    }
    return UplcAst.Const.IntegerValue.of(a.add(b));
  }

  private static UplcAst.Const subtractInteger(List<UplcAst.Const> args) {
    checkArgCount(builtinName("subtractInteger"), args, 2);
    var a = getInteger(args, 0, "subtractInteger");
    var b = getInteger(args, 1, "subtractInteger");
    if (a.bitLength() <= 62 && b.bitLength() <= 62) {
      return UplcAst.Const.IntegerValue.of(a.longValue() - b.longValue());
    }
    return UplcAst.Const.IntegerValue.of(a.subtract(b));
  }

  private static UplcAst.Const multiplyInteger(List<UplcAst.Const> args) {
    checkArgCount(builtinName("multiplyInteger"), args, 2);
    var a = getRawInteger(args, 0, "multiplyInteger");
    var b = getRawInteger(args, 1, "multiplyInteger");
    return UplcAst.Const.IntegerValue.of(DeferredBigInteger.multiply(a, b));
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
    if (a.bitLength() <= 62 && b.bitLength() <= 62) {
      return UplcAst.Const.IntegerValue.of(Math.floorDiv(a.longValue(), b.longValue()));
    }

    // Floor division: truncate toward zero, then adjust if signs differ
    BigInteger[] divAndRem = a.divideAndRemainder(b);
    BigInteger q = divAndRem[0];
    BigInteger r = divAndRem[1];

    if (r.signum() != 0 && r.signum() != b.signum()) {
      q = q.subtract(BigInteger.ONE);
    }
    return UplcAst.Const.IntegerValue.of(q);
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
    if (a.bitLength() <= 62 && b.bitLength() <= 62) {
      return UplcAst.Const.IntegerValue.of(a.longValue() / b.longValue());
    }

    // Java's BigInteger.divide does truncating division (toward zero)
    return UplcAst.Const.IntegerValue.of(a.divide(b));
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
    if (a.bitLength() <= 62 && b.bitLength() <= 62) {
      return UplcAst.Const.IntegerValue.of(a.longValue() % b.longValue());
    }

    return UplcAst.Const.IntegerValue.of(a.remainder(b));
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
    if (a.bitLength() <= 62 && b.bitLength() <= 62) {
      return UplcAst.Const.IntegerValue.of(Math.floorMod(a.longValue(), b.longValue()));
    }

    // Floor-compatible mod: result has same sign as divisor
    BigInteger modulus = b.abs();
    BigInteger r = a.mod(modulus);
    if (b.signum() < 0 && r.signum() != 0) {
      r = r.subtract(modulus);
    }
    return UplcAst.Const.IntegerValue.of(r);
  }

  private static UplcAst.Const equalsInteger(List<UplcAst.Const> args) {
    checkArgCount(builtinName("equalsInteger"), args, 2);
    var a = getRawInteger(args, 0, "equalsInteger");
    var b = getRawInteger(args, 1, "equalsInteger");
    return UplcAst.Const.BoolValue.of(DeferredBigInteger.equals(a, b));
  }

  private static UplcAst.Const lessThanInteger(List<UplcAst.Const> args) {
    checkArgCount(builtinName("lessThanInteger"), args, 2);
    var a = getRawInteger(args, 0, "lessThanInteger");
    var b = getRawInteger(args, 1, "lessThanInteger");
    return UplcAst.Const.BoolValue.of(DeferredBigInteger.compare(a, b) < 0);
  }

  private static UplcAst.Const lessThanEqualsInteger(List<UplcAst.Const> args) {
    checkArgCount(builtinName("lessThanEqualsInteger"), args, 2);
    var a = getRawInteger(args, 0, "lessThanEqualsInteger");
    var b = getRawInteger(args, 1, "lessThanEqualsInteger");
    return UplcAst.Const.BoolValue.of(DeferredBigInteger.compare(a, b) <= 0);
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
    return UplcAst.Const.ByteStringValue.fromOwnedBytes(result);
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
      // V1-meaning (PlutusV1/V2): reduce modulo 256, never fail. The low 8 bits of the
      // two's-complement truncation are exactly BigInteger.mod(256)'s non-negative result in
      // [0,255] — what Haskell's `fromIntegral` Word8-truncation performs — without the temporary.
      b = byteVal.intValue() & 0xFF;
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
    return UplcAst.Const.ByteStringValue.fromOwnedBytes(result);
  }

  private static UplcAst.Const sliceByteString(List<UplcAst.Const> args) {
    checkArgCount(builtinName("sliceByteString"), args, 3);
    var startBI = getInteger(args, 0, "sliceByteString");
    var countBI = getInteger(args, 1, "sliceByteString");
    byte[] bs = getByteString(args, 2, "sliceByteString");

    // X59: plutus takes the start and the count as Int under every semantics variant (plutus
    // 1.68.0.0 PlutusCore/Default/Builtins.hs:1306-1320, 1.63.0.0 :1301-1315), and unlifting an Int
    // fails outside a signed 64-bit integer (PlutusCore/Default/Universe.hs:553-574).
    requireInt(startBI, "sliceByteString: start");
    requireInt(countBI, "sliceByteString: count");
    // Within that range the slice is BS.take count (BS.drop start bs). Both bounds already fit
    // a signed 64-bit integer (requireInt above), so clamp in primitive long: narrowing first,
    // the "start + count > length" guard overflowed (1 + (2^63-1) wraps to Long.MIN_VALUE) and
    // the result array got a negative size.
    long start = Math.max(0L, startBI.longValue());
    if (start >= bs.length) {
      return UplcAst.Const.ByteStringValue.EMPTY;
    }
    int from = (int) start;
    int len = (int) Math.min(Math.max(0L, countBI.longValue()), (long) (bs.length - from));
    byte[] result = new byte[len];
    System.arraycopy(bs, from, result, 0, len);
    return UplcAst.Const.ByteStringValue.fromOwnedBytes(result);
  }

  /**
   * Unlift an {@code Int} argument: fail the evaluation when the integer does not fit a signed
   * 64-bit integer, as plutus's {@code readKnownAsInteger} does ({@code
   * PlutusCore/Default/Universe.hs:553-574} at 1.68.0.0 and 1.63.0.0).
   */
  private static void requireInt(BigInteger n, String what) {
    if (n.bitLength() > 63) {
      // The value is left out of the message: printing an integer of up to 2^262143 costs time.
      throw new CekMachine.CekException(what + " does not fit in a 64-bit integer");
    }
  }

  private static UplcAst.Const lengthOfByteString(List<UplcAst.Const> args) {
    checkArgCount(builtinName("lengthOfByteString"), args, 1);
    byte[] bs = getByteString(args, 0, "lengthOfByteString");
    return UplcAst.Const.IntegerValue.of(bs.length);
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
    return UplcAst.Const.IntegerValue.of(bs[i] & 0xFF);
  }

  private static UplcAst.Const equalsByteString(List<UplcAst.Const> args) {
    checkArgCount(builtinName("equalsByteString"), args, 2);
    byte[] a = getByteString(args, 0, "equalsByteString");
    byte[] b = getByteString(args, 1, "equalsByteString");
    return UplcAst.Const.BoolValue.of(Arrays.equals(a, b));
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
    return fstPairOf(args.get(0));
  }

  /**
   * Single-constant entry for the CEK direct unary path: the same type check as {@link
   * #getProtoPair} at index 0, without the argument-list plumbing.
   */
  static UplcAst.Const fstPairOf(UplcAst.Const arg) {
    if (!(arg instanceof UplcAst.Const.ProtoPair pp)) {
      throw new IllegalArgumentException(
          "fstPair: argument 0 must be ProtoPair, got " + arg.getClass().getSimpleName());
    }
    return pp.fst();
  }

  private static UplcAst.Const sndPair(List<UplcAst.Const> args) {
    checkArgCount(builtinName("sndPair"), args, 1);
    return sndPairOf(args.get(0));
  }

  /**
   * Single-constant entry for the CEK direct unary path: the same type check as {@link
   * #getProtoPair} at index 0, without the argument-list plumbing.
   */
  static UplcAst.Const sndPairOf(UplcAst.Const arg) {
    if (!(arg instanceof UplcAst.Const.ProtoPair pp)) {
      throw new IllegalArgumentException(
          "sndPair: argument 0 must be ProtoPair, got " + arg.getClass().getSimpleName());
    }
    return pp.snd();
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
    // The head must be of the list's element type. Upstream compares the head's type tag with the
    // list's using the structural `geq` and fails the builtin when they differ (`MkCons`,
    // plutus-core PlutusCore/Default/Builtins.hs:1672-1690 and Universe.hs:207-273 at 1.67.0.0),
    // whatever made the list: a constant of the script, a builtin, a `case`. Every such list
    // carries its element type (see UplcAst.Const.ProtoList), so all of them are checked. Only a
    // list built in Java without one (null) is not: no script reaches it.
    UplcAst.Type listType = tail.elementType();
    if (listType != null && !isOfType(head, listType)) {
      throw new IllegalArgumentException(
          "mkCons: element type mismatch — cannot cons "
              + describeType(head, UplcAst.Type.PRINTED_DEPTH)
              + " onto a list of "
              + listType);
    }
    // O(1) persistent cons: the head plus a shared view of the tail's elements, materialised
    // only if indexed access (or an array conversion) walks it more than once.
    return new UplcAst.Const.ProtoList(listType, new ConsList(head, tail));
  }

  /**
   * A persistent {@code head :: tail} element list: prepending without copying. {@link #get} and
   * iteration walk the spine; the flat array is materialised once, on first repeated indexed
   * access. Never mutated after construction (the {@code ProtoList} contract), and never empty.
   */
  static final class ConsList extends java.util.AbstractList<UplcAst.Const> {
    private final UplcAst.Const head;
    private final List<UplcAst.Const> tail;
    private final UplcAst.Const.ProtoList tailProto;
    private final int size;
    private UplcAst.Const[] flat;

    ConsList(UplcAst.Const head, List<UplcAst.Const> tail) {
      this.head = Objects.requireNonNull(head, "element");
      this.tail = tail;
      this.tailProto = null;
      this.size = Math.addExact(1, tail.size());
      if (PROFILE) {
        UplcProfile.consListConstructed();
      }
    }

    ConsList(UplcAst.Const head, UplcAst.Const.ProtoList tailProto) {
      this.head = Objects.requireNonNull(head, "element");
      this.tailProto = tailProto;
      this.tail = tailProto.elements();
      this.size = Math.addExact(1, this.tail.size());
      if (PROFILE) {
        UplcProfile.consListConstructed();
      }
    }

    UplcAst.Const headVal() {
      return head;
    }

    List<UplcAst.Const> tailList() {
      return tail;
    }

    UplcAst.Const.ProtoList tailProto() {
      return tailProto;
    }

    @Override
    public int size() {
      return size;
    }

    @Override
    public boolean isEmpty() {
      return false;
    }

    @Override
    public UplcAst.Const get(int index) {
      Objects.checkIndex(index, size);
      if (index == 0) {
        return head;
      }
      return materialize()[index];
    }

    @Override
    public List<UplcAst.Const> subList(int fromIndex, int toIndex) {
      Objects.checkFromToIndex(fromIndex, toIndex, size);
      if (fromIndex == toIndex) {
        return List.of();
      }
      if (toIndex == size) {
        if (fromIndex == 0) {
          return this;
        }
        if (fromIndex == 1) {
          return tail;
        }
        List<UplcAst.Const> cur = tail;
        int rem = fromIndex - 1;
        while (rem > 0 && cur instanceof ConsList cl) {
          cur = cl.tail;
          rem--;
        }
        return rem == 0 ? cur : cur.subList(rem, cur.size());
      }
      return java.util.Arrays.asList(materialize()).subList(fromIndex, toIndex);
    }

    @Override
    public java.util.Iterator<UplcAst.Const> iterator() {
      if (flat != null) {
        return java.util.Arrays.asList(flat).iterator();
      }
      return new java.util.Iterator<>() {
        private List<UplcAst.Const> cur = ConsList.this;
        private java.util.Iterator<UplcAst.Const> tailIt;

        @Override
        public boolean hasNext() {
          if (tailIt != null) {
            return tailIt.hasNext();
          }
          return !cur.isEmpty();
        }

        @Override
        public UplcAst.Const next() {
          if (tailIt != null) {
            return tailIt.next();
          }
          if (cur instanceof ConsList cl) {
            cur = cl.tail;
            return cl.head;
          }
          tailIt = cur.iterator();
          return tailIt.next();
        }
      };
    }

    @Override
    public Object[] toArray() {
      return materialize().clone();
    }

    @SuppressWarnings("unchecked")
    @Override
    public <T> T[] toArray(T[] a) {
      UplcAst.Const[] arr = materialize();
      if (a.length < size) {
        return (T[]) java.util.Arrays.copyOf(arr, size, a.getClass());
      }
      System.arraycopy(arr, 0, a, 0, size);
      if (a.length > size) {
        a[size] = null;
      }
      return a;
    }

    private UplcAst.Const[] materialize() {
      UplcAst.Const[] arr = flat;
      if (arr != null) {
        if (PROFILE) {
          UplcProfile.consListMaterializeCached();
        }
        return arr;
      }
      arr = new UplcAst.Const[size];
      int idx = 0;
      List<UplcAst.Const> cur = this;
      while (cur instanceof ConsList cl) {
        arr[idx++] = cl.head;
        cur = cl.tail;
      }
      for (UplcAst.Const c : cur) {
        arr[idx++] = c;
      }
      flat = arr;
      if (PROFILE) {
        UplcProfile.consListMaterialized(size);
      }
      return arr;
    }
  }

  /**
   * A persistent drop-prefix view over a list's elements: the first {@code drop} elements skipped
   * without copying. A view over a view collapses by construction (the root is reused with a summed
   * offset), and cons spines keep their own {@link ConsList#subList} — so however often a script
   * drops from the front, indexing and iteration stay O(1) per element instead of degrading with a
   * chain of JDK subList views. Never mutated after construction (the {@code ProtoList} contract).
   */
  static final class DroppedHeadList extends java.util.AbstractList<UplcAst.Const>
      implements java.util.RandomAccess {
    private final List<UplcAst.Const> root;
    private final int drop;
    private final int size;
    // Slice 5.3: the only field. ProtoList already stores the element type, so one cachedTail
    // reference publishes both type and elements atomically (final-field semantics, JLS 17.5).
    private UplcAst.Const.ProtoList cachedTail;

    private DroppedHeadList(List<UplcAst.Const> root, int drop, int size) {
      this.root = root;
      this.drop = drop;
      this.size = size;
      if (PROFILE) {
        UplcProfile.droppedHeadListConstructed();
      }
    }

    /**
     * The tail of this view as a {@link UplcAst.Const.ProtoList} of {@code elementType}, cached on
     * first computation so walking a cached {@code Constr}, {@code List} or {@code Map} allocates
     * one {@code ProtoList} per spine, not per element step.
     */
    UplcAst.Const.ProtoList tailProto(UplcAst.Type elementType) {
      UplcAst.Const.ProtoList t = this.cachedTail;
      if (t != null
          && (t.elementType() == elementType || typeEquals(t.elementType(), elementType))) {
        if (PROFILE) {
          UplcProfile.tailCacheHit();
        }
        return t;
      }
      if (PROFILE) {
        // A non-null cachedTail with a different element type is a miss, not a hit: the typed
        // tail is recomputed and the cache overwritten below.
        UplcProfile.tailCacheMiss();
      }
      UplcAst.Const.ProtoList p =
          (size == 1)
              ? (elementType == UplcAst.Type.DATA
                  ? BuiltinData.NIL_DATA
                  : typeEquals(BuiltinData.PAIR_OF_DATA, elementType)
                      ? BuiltinData.NIL_PAIR_DATA
                      : new UplcAst.Const.ProtoList(elementType, List.of()))
              : new UplcAst.Const.ProtoList(
                  elementType, new DroppedHeadList(root, Math.addExact(drop, 1), size - 1));
      this.cachedTail = p;
      return p;
    }

    /**
     * Wrap a decoded root element list for caching: empty stays {@link List#of}, an existing view
     * or cons spine is reused, anything else becomes a zero-drop {@link DroppedHeadList} so its
     * whole {@code tailList} spine is cached across traversals.
     */
    static List<UplcAst.Const> wrapRoot(List<UplcAst.Const> elements) {
      if (elements.isEmpty()) {
        return List.of();
      }
      if (elements instanceof DroppedHeadList || elements instanceof ConsList) {
        return elements;
      }
      return new DroppedHeadList(elements, 0, elements.size());
    }

    /** A view of {@code elements} with the first {@code drop} elements removed (no copy). */
    static List<UplcAst.Const> of(List<UplcAst.Const> elements, int drop) {
      if (elements instanceof ConsList) {
        // Cons spines drop in O(1) through their own subList (tail link or spine walk).
        return elements.subList(drop, elements.size());
      }
      if (elements instanceof DroppedHeadList d) {
        // Collapse by construction: reuse the root with a summed offset, never nest.
        return new DroppedHeadList(d.root, Math.addExact(d.drop, drop), d.size - drop);
      }
      return new DroppedHeadList(elements, drop, elements.size() - drop);
    }

    @Override
    public int size() {
      return size;
    }

    @Override
    public boolean isEmpty() {
      return size == 0;
    }

    @Override
    public UplcAst.Const get(int index) {
      Objects.checkIndex(index, size);
      return root.get(drop + index);
    }

    /** Whether this view shows its whole root, i.e. keeps nothing reachable it does not show. */
    boolean spansRoot() {
      return drop == 0 && size == root.size();
    }

    /** The list this view reads from (and keeps reachable). */
    List<UplcAst.Const> root() {
      return root;
    }
  }

  /**
   * Whether the constant {@code c} is of type {@code type}, compared structurally: a pair by both
   * of its components, a list and an array by their element type (upstream's {@code geqL} on {@code
   * DefaultUniProtoArray `DefaultUniApply` a}, plutus-core PlutusCore/Default/Universe.hs :179-182
   * at 1.67.0.0, compares the element types, not the elements).
   *
   * <p>A list or an array built in Java without an element type does not record its whole type; for
   * such a list the answer is {@code true}, and such an array's element type is read off its first
   * element ({@code true} when it has none). The check then accepts rather than refuses a head the
   * reference evaluator may accept. No script reaches either.
   */
  /**
   * Type equality that never recurses unboundedly on the caller's stack: the record {@code equals}
   * of a deeply nested type (an ungated constant type can nest {@code MAX_TERM_DEPTH} lists) hops
   * to a DeepStack worker once the nesting crosses {@link DeepStack#DEEP_HOP_DEPTH}, exactly like
   * the Data walkers. Shallow types — every type a ledger-gated decode admits — compare inline with
   * no handoff.
   */
  static boolean typeEquals(UplcAst.Type a, UplcAst.Type b) {
    if (a == b) {
      return true;
    }
    if (a == null || b == null) {
      return false;
    }
    if (!DeepStack.onDeepStackThread()
        && (typeDepth(a) > DeepStack.DEEP_HOP_DEPTH || typeDepth(b) > DeepStack.DEEP_HOP_DEPTH)) {
      return DeepStack.run("uplc-deep-data", () -> typeEquals(a, b));
    }
    return a.equals(b);
  }

  /**
   * Nesting depth of a type, capped by {@code budget}: returns {@link Integer#MAX_VALUE} once the
   * budget runs out (any value above {@link DeepStack#DEEP_HOP_DEPTH} reads the same to the
   * caller), so the recursion itself never exceeds {@code budget} frames on the caller's stack.
   */
  private static int typeDepth(UplcAst.Type t) {
    return typeDepth(t, DeepStack.DEEP_HOP_DEPTH + 1);
  }

  private static int typeDepth(UplcAst.Type t, int budget) {
    if (budget == 0) {
      return Integer.MAX_VALUE;
    }
    return switch (t) {
      case UplcAst.Type.ListOf(var e) -> depthPlusOne(typeDepth(e, budget - 1));
      case UplcAst.Type.ArrayOf(var e) -> depthPlusOne(typeDepth(e, budget - 1));
      case UplcAst.Type.PairOf(var f, var s) ->
          depthPlusOne(Math.max(typeDepth(f, budget - 1), typeDepth(s, budget - 1)));
      default -> 1;
    };
  }

  private static int depthPlusOne(int depth) {
    return depth == Integer.MAX_VALUE ? depth : depth + 1;
  }

  private static boolean isOfType(UplcAst.Const c, UplcAst.Type type) {
    if (!DeepStack.onDeepStackThread() && typeDepth(type) > DeepStack.DEEP_HOP_DEPTH) {
      return DeepStack.run("uplc-deep-data", () -> isOfType(c, type));
    }
    return switch (type) {
      case UplcAst.Type.Ground ground ->
          switch (ground) {
            case INTEGER -> c instanceof UplcAst.Const.IntegerValue;
            case BYTESTRING -> c instanceof UplcAst.Const.ByteStringValue;
            case STRING -> c instanceof UplcAst.Const.StringValue;
            case UNIT -> c instanceof UplcAst.Const.UnitValue;
            case BOOL -> c instanceof UplcAst.Const.BoolValue;
            case DATA -> c instanceof UplcAst.Const.DataValue;
            case BLS12_381_G1_ELEMENT -> c instanceof UplcAst.Const.Bls12_381_G1_Element;
            case BLS12_381_G2_ELEMENT -> c instanceof UplcAst.Const.Bls12_381_G2_Element;
            case BLS12_381_ML_RESULT -> c instanceof UplcAst.Const.Bls12_381_MlResult;
            case VALUE -> c instanceof UplcAst.Const.ValueValue;
          };
      case UplcAst.Type.ListOf(var element) ->
          c instanceof UplcAst.Const.ProtoList list
              && (list.elementType() == null || typeEquals(list.elementType(), element));
      case UplcAst.Type.ArrayOf(var element) ->
          c instanceof UplcAst.Const.ProtoArray array
              && (array.elementType() != null
                  ? typeEquals(array.elementType(), element)
                  : array.elements().isEmpty() || isOfType(array.elements().get(0), element));
      case UplcAst.Type.PairOf(var first, var second) ->
          c instanceof UplcAst.Const.ProtoPair pair
              && isOfType(pair.fst(), first)
              && isOfType(pair.snd(), second);
    };
  }

  /**
   * The type of a constant as far as the constant records it, for an error message: {@code ?} where
   * it does not, and {@code …} below {@code depth} levels, as {@link
   * UplcAst.Type#print(UplcAst.Type)} cuts a type (a script chooses how deep its constants nest).
   */
  private static String describeType(UplcAst.Const c, int depth) {
    if (depth == 0) {
      return "…";
    }
    return switch (c) {
      case UplcAst.Const.IntegerValue _ -> UplcAst.Type.INTEGER.toString();
      case UplcAst.Const.ByteStringValue _ -> UplcAst.Type.BYTESTRING.toString();
      case UplcAst.Const.StringValue _ -> UplcAst.Type.STRING.toString();
      case UplcAst.Const.UnitValue _ -> UplcAst.Type.UNIT.toString();
      case UplcAst.Const.BoolValue _ -> UplcAst.Type.BOOL.toString();
      case UplcAst.Const.DataValue _ -> UplcAst.Type.DATA.toString();
      case UplcAst.Const.Bls12_381_G1_Element _ -> UplcAst.Type.BLS12_381_G1_ELEMENT.toString();
      case UplcAst.Const.Bls12_381_G2_Element _ -> UplcAst.Type.BLS12_381_G2_ELEMENT.toString();
      case UplcAst.Const.Bls12_381_MlResult _ -> UplcAst.Type.BLS12_381_ML_RESULT.toString();
      case UplcAst.Const.ValueValue _ -> UplcAst.Type.VALUE.toString();
      case UplcAst.Const.ProtoList list ->
          list.elementType() == null
              ? "(list ?)"
              : new UplcAst.Type.ListOf(list.elementType()).toString();
      case UplcAst.Const.ProtoArray array when array.elementType() != null ->
          new UplcAst.Type.ArrayOf(array.elementType()).toString();
      case UplcAst.Const.ProtoArray array ->
          array.elements().isEmpty()
              ? "(array ?)"
              : "(array " + describeType(array.elements().get(0), depth - 1) + ")";
      case UplcAst.Const.ProtoPair pair ->
          "(pair "
              + describeType(pair.fst(), depth - 1)
              + " "
              + describeType(pair.snd(), depth - 1)
              + ")";
    };
  }

  private static UplcAst.Const headList(List<UplcAst.Const> args) {
    checkArgCount(builtinName("headList"), args, 1);
    return headListOf(args.get(0));
  }

  /**
   * Single-constant entry for the CEK direct unary path: the same checks as {@link
   * #getNonEmptyProtoList} at index 0, without the argument-list plumbing.
   */
  static UplcAst.Const headListOf(UplcAst.Const arg) {
    if (!(arg instanceof UplcAst.Const.ProtoList pl)) {
      throw new IllegalArgumentException(
          "headList: argument 0 must be ProtoList, got " + arg.getClass().getSimpleName());
    }
    if (pl.elements().isEmpty()) {
      throw new IllegalArgumentException("headList: empty list");
    }
    return pl.elements().get(0);
  }

  private static UplcAst.Const tailList(List<UplcAst.Const> args) {
    checkArgCount(builtinName("tailList"), args, 1);
    return tailListOf(args.get(0));
  }

  /**
   * Single-constant entry for the CEK direct unary path: the same checks as {@link
   * #getNonEmptyProtoList} at index 0, then the tail spine with the same cache behavior as the
   * list-argument entry.
   */
  static UplcAst.Const tailListOf(UplcAst.Const arg) {
    if (!(arg instanceof UplcAst.Const.ProtoList list)) {
      throw new IllegalArgumentException(
          "tailList: argument 0 must be ProtoList, got " + arg.getClass().getSimpleName());
    }
    if (list.elements().isEmpty()) {
      throw new IllegalArgumentException("tailList: empty list");
    }
    // Preserve the element type so a later mkCons onto an emptied list still
    // unlifts its head as the right type. The drop-prefix view collapses repeated
    // tailList/dropList by construction instead of chaining JDK subList views.
    // Slice 5.3: a DroppedHeadList tail reuses (and caches) its ProtoList spine.
    if (list.elements() instanceof DroppedHeadList d) {
      // Hit/miss accounting lives in DroppedHeadList.tailProto (the typed cache-hit branch):
      // a non-null cachedTail alone does not establish a hit — the element type must match.
      return d.tailProto(list.elementType());
    }
    // Zero-allocation tail of a cons cell: reuse the ProtoList mkCons stored.
    if (list.elements() instanceof ConsList cl) {
      if (cl.tailProto() != null
          && (cl.tailProto().elementType() == list.elementType()
              || typeEquals(cl.tailProto().elementType(), list.elementType()))) {
        if (PROFILE) {
          UplcProfile.tailCacheHit();
        }
        return cl.tailProto();
      }
    }
    if (PROFILE) {
      UplcProfile.tailCacheMiss();
    }
    return new UplcAst.Const.ProtoList(list.elementType(), DroppedHeadList.of(list.elements(), 1));
  }

  private static UplcAst.Const nullList(List<UplcAst.Const> args) {
    checkArgCount(builtinName("nullList"), args, 1);
    return nullListOf(args.get(0));
  }

  static UplcAst.Const nullListOf(UplcAst.Const arg) {
    if (!(arg instanceof UplcAst.Const.ProtoList list)) {
      throw new IllegalArgumentException(
          "nullList: argument 0 must be ProtoList, got " + arg.getClass().getSimpleName());
    }
    return UplcAst.Const.BoolValue.of(list.elements().isEmpty());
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
    return UplcAst.Const.ByteStringValue.fromOwnedBytes(utf8);
  }

  private static UplcAst.Const decodeUtf8(List<UplcAst.Const> args) {
    checkArgCount(builtinName("decodeUtf8"), args, 1);
    byte[] data = getByteString(args, 0, "decodeUtf8");
    // decodeUtf8: BuiltinByteString -> BuiltinString
    // Must reject invalid UTF-8 sequences with evaluation failure
    try {
      String result = STRICT_UTF8_DECODER.get().decode(java.nio.ByteBuffer.wrap(data)).toString();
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
    return UplcAst.Const.BoolValue.of(a.equals(b));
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
   * INTEGER_TO_BYTE_STRING: converts an Integer to a ByteString. {@code arg0}: {@code Bool}
   * endianness ({@code true} big-endian, {@code false} little-endian). {@code arg1}: {@code
   * Integer} output width in bytes, in {@code [0, 8192]} (0 means unbounded). {@code arg2}:
   * non-negative {@code Integer} value (zero yields {@code width} zero bytes). The value must fit
   * the width; the output is the minimal bytes padded with leading zeros (then byte-reversed for
   * little-endian).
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
      if (widthBI.signum() == 0) return UplcAst.Const.ByteStringValue.EMPTY;
      byte[] result = new byte[widthBI.intValueExact()];
      return UplcAst.Const.ByteStringValue.fromOwnedBytes(result);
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
    return UplcAst.Const.ByteStringValue.fromOwnedBytes(result);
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

  private static BigInteger getRawInteger(List<UplcAst.Const> args, int idx, String name) {
    var arg = args.get(idx);
    if (!(arg instanceof UplcAst.Const.IntegerValue iv)) {
      throw new IllegalArgumentException(
          name
              + ": argument "
              + idx
              + " must be IntegerValue, got "
              + arg.getClass().getSimpleName());
    }
    return iv.rawValue();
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

  static void getUnit(List<UplcAst.Const> args, int idx, String name) {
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

  /**
   * A list argument of a builtin that takes a list of one type ({@code [Data]}, {@code [Integer]},
   * …), checked against that element type before any element is. Upstream unlifts such an argument
   * with {@code readKnownConstant}, which compares the expected type tag with the constant's whole
   * type tag and fails with "Type mismatch" when they differ (plutus-core
   * PlutusCore/Builtin/KnownType.hs:310-323 at 1.67.0.0), so an empty list of another type fails as
   * a non-empty one does. A list a script reaches carries its element type (see {@link
   * UplcAst.Const.ProtoList}); one built in Java without it is not checked here.
   */
  static UplcAst.Const.ProtoList getProtoListOf(
      List<UplcAst.Const> args, int idx, UplcAst.Type elementType, String name) {
    var list = getProtoList(args, idx, name);
    if (list.elementType() != null && !typeEquals(list.elementType(), elementType)) {
      throw new IllegalArgumentException(
          name
              + ": type mismatch — expected a list of "
              + elementType
              + ", got a list of "
              + list.elementType());
    }
    return list;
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
      if (ba != bb) return UplcAst.Const.BoolValue.of(ba < bb);
    }
    return UplcAst.Const.BoolValue.of(a.length < b.length);
  }

  private static UplcAst.Const lessThanEqualsByteString(List<UplcAst.Const> args) {
    checkArgCount(builtinName("lessThanEqualsByteString"), args, 2);
    byte[] a = getByteString(args, 0, "lessThanEqualsByteString");
    byte[] b = getByteString(args, 1, "lessThanEqualsByteString");
    int minLen = Math.min(a.length, b.length);
    for (int i = 0; i < minLen; i++) {
      int ba = a[i] & 0xFF, bb = b[i] & 0xFF;
      if (ba != bb) return UplcAst.Const.BoolValue.of(ba < bb);
    }
    return UplcAst.Const.BoolValue.of(a.length <= b.length);
  }

  // ===========================================================================
  // V3 list/array builtins (93-96)
  // ===========================================================================

  private static UplcAst.Const dropList(List<UplcAst.Const> args) {
    checkArgCount(builtinName("dropList"), args, 2);
    BigInteger n = getInteger(args, 0, "dropList");
    var list = getProtoList(args, 1, "dropList");
    if (n.signum() < 0) return list;
    // Keep the element type in every branch, as tailList does: the result is a list of the same
    // type as the argument (upstream rewraps it with the argument's type tag), so a later mkCons
    // still unlifts its head as that type.
    int size = list.elements().size();
    if (n.bitLength() > 31 || n.intValue() >= size)
      return new UplcAst.Const.ProtoList(list.elementType(), List.of());
    int dropCount = n.intValue();
    // The drop-prefix view collapses repeated tailList/dropList by construction instead of
    // chaining JDK subList views (see tailList).
    return new UplcAst.Const.ProtoList(
        list.elementType(), DroppedHeadList.of(list.elements(), dropCount));
  }

  private static UplcAst.Const lengthOfArray(List<UplcAst.Const> args) {
    checkArgCount(builtinName("lengthOfArray"), args, 1);
    return new UplcAst.Const.IntegerValue(
        BigInteger.valueOf(getArrayElements(args, 0, "lengthOfArray").size()));
  }

  private static UplcAst.Const listToArray(List<UplcAst.Const> args) {
    checkArgCount(builtinName("listToArray"), args, 1);
    // CIP-138: convert a list to a distinct Array constant (constant-time index). The array has the
    // element type of the list (upstream `fromValueOf (DefaultUniArray uniA)`, plutus-core
    // PlutusCore/Default/Builtins.hs:2381-2389 at 1.67.0.0), also when the list is empty.
    var list = getProtoList(args, 0, "listToArray");
    // An array promises constant-time indexing: keep an already random-access backing, and copy
    // any other (e.g. a lazy cons spine) into one.
    var elems =
        list.elements() instanceof java.util.RandomAccess
            ? list.elements()
            : List.copyOf(list.elements());
    return new UplcAst.Const.ProtoArray(list.elementType(), elems);
  }

  private static UplcAst.Const indexArray(List<UplcAst.Const> args) {
    checkArgCount(builtinName("indexArray"), args, 2);
    var elems = getArrayElements(args, 0, "indexArray");
    BigInteger idx = getInteger(args, 1, "indexArray");
    if (idx.signum() < 0 || idx.bitLength() > 31 || idx.intValue() >= elems.size())
      throw new CekMachine.CekException("indexArray: index out of bounds");
    return elems.get(idx.intValue());
  }

  /**
   * Elements of an Array argument.
   *
   * <p>P-ARRLENIENT: an array <em>only</em> — a {@code list} is rejected, as upstream rejects it.
   * {@code indexArrayDenotation} / {@code lengthOfArrayDenotation} unlift a {@code Vector} and fail
   * anything that is not a {@code DefaultUniArray} with {@code structuralUnliftingError "Expected
   * an array but got something else"} ({@code PlutusCore/Default/Builtins.hs} @ {@code 252301c}).
   *
   * <p>This used to tolerate a {@code ProtoList} on the reasoning that arrays come from lists via
   * {@code listToArray} and share an element representation — but no legitimate path ever produces
   * a list here: {@link #listToArray} yields a {@code ProtoArray}, and so do the textual parser and
   * the flat decoder for {@code (con (array T) …)}. The leniency only ever admitted scripts the
   * reference fails, which is a result divergence, not a tolerance.
   */
  private static List<UplcAst.Const> getArrayElements(
      List<UplcAst.Const> args, int idx, String name) {
    var a = args.get(idx);
    if (a instanceof UplcAst.Const.ProtoArray arr) return arr.elements();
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
