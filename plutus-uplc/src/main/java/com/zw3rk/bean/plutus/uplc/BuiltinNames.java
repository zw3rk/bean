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

/**
 * Canonical UPLC builtin names — the single owner of the {@code DefaultFun -> String} mapping
 * previously embedded in the textual tooling parser. Both the parser's reverse index and production
 * cost-model loading resolve names through this helper, so runtime metadata no longer depends on
 * the textual grammar owner.
 */
final class BuiltinNames {

  private BuiltinNames() {}

  /**
   * The canonical UPLC textual name of a builtin (e.g. {@code addInteger}, {@code
   * bls12_381_G1_add}) — matches the cost-model JSON keys.
   */
  static String of(UplcAst.BuiltinFunction b) {
    return switch (b) {
      case ADD_INTEGER -> "addInteger";
      case SUBTRACT_INTEGER -> "subtractInteger";
      case MULTIPLY_INTEGER -> "multiplyInteger";
      case DIVIDE_INTEGER -> "divideInteger";
      case QUOTIENT_INTEGER -> "quotientInteger";
      case REMAINDER_INTEGER -> "remainderInteger";
      case MOD_INTEGER -> "modInteger";
      case EQUALS_INTEGER -> "equalsInteger";
      case LESS_THAN_INTEGER -> "lessThanInteger";
      case LESS_THAN_EQUALS_INTEGER -> "lessThanEqualsInteger";
      case APPEND_BYTESTRING -> "appendByteString";
      case CONS_BYTESTRING -> "consByteString";
      case SLICE_BYTESTRING -> "sliceByteString";
      case LENGTH_OF_BYTESTRING -> "lengthOfByteString";
      case INDEX_BYTESTRING -> "indexByteString";
      case EQUALS_BYTESTRING -> "equalsByteString";
      case SHA2_256 -> "sha2_256";
      case SHA3_256 -> "sha3_256";
      case BLAKE2B_256 -> "blake2b_256";
      case VERIFY_ED25519_SIGNATURE -> "verifyEd25519Signature";
      case VERIFY_ECDSA_SECP256K1_SIGNATURE -> "verifyEcdsaSecp256k1Signature";
      case VERIFY_SCHNORR_SECP256K1_SIGNATURE -> "verifySchnorrSecp256k1Signature";
      case APPEND_STRING -> "appendString";
      case EQUALS_STRING -> "equalsString";
      case ENCODE_UTF8 -> "encodeUtf8";
      case DECODE_UTF8 -> "decodeUtf8";
      case IF_THEN_ELSE -> "ifThenElse";
      case CHOOSE_UNIT -> "chooseUnit";
      case TRACE -> "trace";
      case FST_PAIR -> "fstPair";
      case SND_PAIR -> "sndPair";
      case CHOOSE_LIST -> "chooseList";
      case MK_CONS -> "mkCons";
      case HEAD_LIST -> "headList";
      case TAIL_LIST -> "tailList";
      case NULL_LIST -> "nullList";
      case CHOOSE_DATA -> "chooseData";
      case CONSTR_DATA -> "constrData";
      case MAP_DATA -> "mapData";
      case LIST_DATA -> "listData";
      case I_DATA -> "iData";
      case B_DATA -> "bData";
      case UN_CONSTR_DATA -> "unConstrData";
      case UN_MAP_DATA -> "unMapData";
      case UN_LIST_DATA -> "unListData";
      case UN_I_DATA -> "unIData";
      case UN_B_DATA -> "unBData";
      case EQUALS_DATA -> "equalsData";
      case SERIALISE_DATA -> "serialiseData";
      case MK_PAIR_DATA -> "mkPairData";
      case MK_NIL_DATA -> "mkNilData";
      case MK_NIL_PAIR_DATA -> "mkNilPairData";
      case BLS12_381_G1_ADD -> "bls12_381_G1_add";
      case BLS12_381_G1_NEG -> "bls12_381_G1_neg";
      case BLS12_381_G1_SCALAR_MUL -> "bls12_381_G1_scalarMul";
      case BLS12_381_G1_EQUAL -> "bls12_381_G1_equal";
      case BLS12_381_G1_HASH_TO_GROUP -> "bls12_381_G1_hashToGroup";
      case BLS12_381_G1_COMPRESS -> "bls12_381_G1_compress";
      case BLS12_381_G1_UNCOMPRESS -> "bls12_381_G1_uncompress";
      case BLS12_381_G2_ADD -> "bls12_381_G2_add";
      case BLS12_381_G2_NEG -> "bls12_381_G2_neg";
      case BLS12_381_G2_SCALAR_MUL -> "bls12_381_G2_scalarMul";
      case BLS12_381_G2_EQUAL -> "bls12_381_G2_equal";
      case BLS12_381_G2_HASH_TO_GROUP -> "bls12_381_G2_hashToGroup";
      case BLS12_381_G2_COMPRESS -> "bls12_381_G2_compress";
      case BLS12_381_G2_UNCOMPRESS -> "bls12_381_G2_uncompress";
      case BLS12_381_MILLER_LOOP -> "bls12_381_millerLoop";
      case BLS12_381_MUL_ML_RESULT -> "bls12_381_mulMlResult";
      case BLS12_381_FINAL_VERIFY -> "bls12_381_finalVerify";
      case BYTE_STRING_TO_INTEGER -> "byteStringToInteger";
      case INTEGER_TO_BYTE_STRING -> "integerToByteString";
      case KECCAK_256 -> "keccak_256";
      case BLAKE2B_224 -> "blake2b_224";
      case RIPEMD_160 -> "ripemd_160";
      case LESS_THAN_BYTESTRING -> "lessThanByteString";
      case LESS_THAN_EQUALS_BYTESTRING -> "lessThanEqualsByteString";
      case DROP_LIST -> "dropList";
      case BLS12_381_G1_ADD_AGGREGATE -> "bls12_381_G1_add_aggregate";
      case BLS12_381_G2_ADD_AGGREGATE -> "bls12_381_G2_add_aggregate";
      case BLS12_381_G1_VERIFY_AGGREGATE -> "bls12_381_G1_verify_aggregate";
      case BLS12_381_G2_VERIFY_AGGREGATE -> "bls12_381_G2_verify_aggregate";
      case BLS12_381_GG_VERIFY_AGGREGATE -> "bls12_381_GG_verify_aggregate";
      case AND_BYTE_STRING -> "andByteString";
      case OR_BYTE_STRING -> "orByteString";
      case XOR_BYTE_STRING -> "xorByteString";
      case COMPLEMENT_BYTE_STRING -> "complementByteString";
      case READ_BIT -> "readBit";
      case WRITE_BITS -> "writeBits";
      case REPLICATE_BYTE -> "replicateByte";
      case SHIFT_BYTE_STRING -> "shiftByteString";
      case ROTATE_BYTE_STRING -> "rotateByteString";
      case COUNT_SET_BITS -> "countSetBits";
      case FIND_FIRST_SET_BIT -> "findFirstSetBit";
      case EXP_MOD_INTEGER -> "expModInteger";
      case LENGTH_OF_ARRAY -> "lengthOfArray";
      case LIST_TO_ARRAY -> "listToArray";
      case INDEX_ARRAY -> "indexArray";
      case BLS12_381_G1_MULTI_SCALAR_MUL -> "bls12_381_G1_multiScalarMul";
      case BLS12_381_G2_MULTI_SCALAR_MUL -> "bls12_381_G2_multiScalarMul";
      case INSERT_COIN -> "insertCoin";
      case LOOKUP_COIN -> "lookupCoin";
      case UNION_VALUE -> "unionValue";
      case VALUE_CONTAINS -> "valueContains";
      case VALUE_DATA -> "valueData";
      case UN_VALUE_DATA -> "unValueData";
      case SCALE_VALUE -> "scaleValue";
      case MULTI_INDEX_ARRAY -> "multiIndexArray";
      case POLICIES -> "policies";
      case ASSET_COUNT -> "assetCount";
      case KEEP_POLICIES -> "keepPolicies";
      case DROP_POLICIES -> "dropPolicies";
    };
  }
}
