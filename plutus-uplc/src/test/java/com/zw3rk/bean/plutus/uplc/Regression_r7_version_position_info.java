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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * T97 (S2-R7-C2) — a program version that overflows {@code int} fails during parsing with the
 * positioned error the parser contract promises, not with a bare {@code NumberFormatException} from
 * deep inside program assembly.
 */
final class Regression_r7_version_position_info {

  @Test
  void anOverflowingVersionCarriesPositionInfo() {
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> UplcParser.parse("(program 99999999999.0.0 (con unit ()))"));
    assertTrue(
        e.getMessage().contains("at line 1, column"),
        "the version error carries line/column info, was: " + e.getMessage());
    assertTrue(
        e.getMessage().contains("invalid version: 99999999999.0.0"),
        "the version error names its cause, was: " + e.getMessage());
  }

  @Test
  void wellFormedVersionsStillParse() {
    UplcAst.Program parsed = UplcParser.parse("(program 1.0.0 (con unit ()))");
    assertEquals(new UplcAst.Version(1, 0, 0), parsed.version());
  }
}
