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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.crypto.sodium.Bls12381;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * T98 — {@code blsG1AddAggregate}/{@code blsG2AddAggregate} must aggregate against the compressed
 * point at infinity ({@code 0xC0} followed by zeroes), not an all-zero array, which blst refuses to
 * uncompress. Aggregating the generator with the identity must return the generator.
 */
final class Regression_r7_bls_aggregate_identity {

  @Test
  void g1AddAggregateWithIdentityReturnsTheElement() {
    byte[] generator = Bls12381.g1Generator();
    var result =
        assertInstanceOf(
            UplcAst.Const.Bls12_381_G1_Element.class,
            assertDoesNotThrow(
                () ->
                    BuiltinBls.blsG1AddAggregate(
                        List.of(new UplcAst.Const.Bls12_381_G1_Element(generator)))));
    assertArrayEquals(generator, result.compressed());
  }

  @Test
  void g2AddAggregateWithIdentityReturnsTheElement() {
    byte[] generator = Bls12381.g2Generator();
    var result =
        assertInstanceOf(
            UplcAst.Const.Bls12_381_G2_Element.class,
            assertDoesNotThrow(
                () ->
                    BuiltinBls.blsG2AddAggregate(
                        List.of(new UplcAst.Const.Bls12_381_G2_Element(generator)))));
    assertArrayEquals(generator, result.compressed());
  }
}
