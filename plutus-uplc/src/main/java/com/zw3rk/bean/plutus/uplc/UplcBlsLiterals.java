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
import java.util.function.Function;

/**
 * BLS12-381 G1/G2 constant-literal validation for {@link UplcParser} — split out so the parser's
 * recursive-descent grammar code is not also doing native curve validation inline.
 *
 * <p>The parser still owns error-position formatting (line/column/offset are tracked on its
 * tokenizer state), so each method here takes the parser's {@code error} callback and invokes it
 * verbatim on every rejection path. That keeps the validation logic, exception type, and every
 * message byte-for-byte identical to the inline form this replaces — only the call site moved.
 */
final class UplcBlsLiterals {

  private UplcBlsLiterals() {}

  /**
   * Validate a G1 element literal and return it as the <b>tagged</b> constant.
   *
   * <p>Shared by the scalar literal {@code (con bls12_381_G1_element 0x…)} and the list literal
   * {@code (con (list bls12_381_G1_element) [0x…])}: before AR2-07 only the scalar form produced
   * a tagged element, list elements stayed {@code ByteStringValue}, and the BLS builtins carried
   * a bytestring fallback to compensate. That fallback was a verdict-semantics leak (upstream
   * unlifts BLS arguments through the tagged uni type and fails on a mismatch — see {@code
   * BuiltinBls.g1Elem}), so the literal decoding is fixed here instead.
   */
  static UplcAst.Const g1Literal(byte[] bytes, Function<String, RuntimeException> error) {
    if (bytes.length != 48)
      throw error.apply("BLS12-381 G1 element must be 48 bytes, got " + bytes.length);
    int topBits = bytes[0] & 0xC0;
    if (topBits != 0xC0 && topBits != 0x80)
      throw error.apply("BLS12-381 G1 element: invalid compression/zero bits");
    if (topBits == 0xC0) {
      if ((bytes[0] & 0x20) != 0)
        throw error.apply("BLS12-381 G1 element: sign bit set on infinity encoding");
      if (!isAllZero(bytes, 1))
        throw error.apply("BLS12-381 G1 element: non-zero data in infinity encoding");
    }
    // Full validation via blst (CIP-0381): the bytes must encode a point on the curve AND in the
    // prime-order subgroup G1. An off-curve or out-of-subgroup literal is a parse error.
    byte[] g1Canonical;
    try {
      g1Canonical = Bls12381.g1Uncompress(bytes);
    } catch (RuntimeException e) {
      throw error.apply("BLS12-381 G1 element: " + e.getMessage());
    }
    return new UplcAst.Const.Bls12_381_G1_Element(g1Canonical);
  }

  /** Validate a G2 element literal and return it as the tagged constant — see {@link
   * #g1Literal}. */
  static UplcAst.Const g2Literal(byte[] bytes, Function<String, RuntimeException> error) {
    if (bytes.length != 96)
      throw error.apply("BLS12-381 G2 element must be 96 bytes, got " + bytes.length);
    int topBits = bytes[0] & 0xC0;
    if (topBits != 0xC0 && topBits != 0x80)
      throw error.apply("BLS12-381 G2 element: invalid compression/zero bits");
    if (topBits == 0xC0) {
      if ((bytes[0] & 0x20) != 0)
        throw error.apply("BLS12-381 G2 element: sign bit set on infinity encoding");
      if (!isAllZero(bytes, 1))
        throw error.apply("BLS12-381 G2 element: non-zero data in infinity encoding");
    }
    // Full validation via blst (CIP-0381): on-curve AND in subgroup G2.
    byte[] g2Canonical;
    try {
      g2Canonical = Bls12381.g2Uncompress(bytes);
    } catch (RuntimeException e) {
      throw error.apply("BLS12-381 G2 element: " + e.getMessage());
    }
    return new UplcAst.Const.Bls12_381_G2_Element(g2Canonical);
  }

  private static boolean isAllZero(byte[] bytes, int fromIndex) {
    for (int i = fromIndex; i < bytes.length; i++) {
      if (bytes[i] != 0) return false;
    }
    return true;
  }
}
