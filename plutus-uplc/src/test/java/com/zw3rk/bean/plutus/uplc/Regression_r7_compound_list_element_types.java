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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * T99 (S2-R7-C4) — list/pair element checking must recurse into compound element types instead of
 * accepting any literal under an unrecognized type name. An integer is not a pair, so {@code (con
 * (list (pair bool unit)) [1])} is rejected with a positioned error, while the well-typed {@code
 * (con (list (pair bool unit)) [(True, ())])} still parses.
 */
final class Regression_r7_compound_list_element_types {

  @Test
  void anIntegerIsNotAPairElement() {
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> UplcParser.parse("(program 1.0.0 (con (list (pair bool unit)) [1]))"));
    assertTrue(
        e.getMessage().contains("at line 1, column"),
        "the element error carries line/column info, was: " + e.getMessage());
  }

  @Test
  void aWellTypedPairListStillParses() {
    assertDoesNotThrow(
        () -> UplcParser.parse("(program 1.0.0 (con (list (pair bool unit)) [(True, ())]))"));
  }
}
