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

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

/** ZD230/ZD231: sentinel aggregate builtins are not addressable from UPLC text. */
class Regression_zd230_zd231_parser_surface {

  @Test
  void sentinelAggregateBuiltinsAreRefusedByName() {
    for (String name :
        new String[] {
          "bls12_381_G1_add_aggregate",
          "bls12_381_G2_add_aggregate",
          "bls12_381_G1_verify_aggregate",
          "bls12_381_G2_verify_aggregate",
          "bls12_381_GG_verify_aggregate"
        }) {
      IllegalArgumentException e =
          assertThrows(
              IllegalArgumentException.class,
              () -> UplcParser.parse("(program 1.0.0 (builtin " + name + "))"),
              name);
      assertTrue(e.getMessage().contains("unknown builtin"), e.getMessage());
    }
  }

  @Test
  void canonicalBuiltinsStillParse() {
    assertNotNull(UplcParser.parse("(program 1.0.0 (builtin addInteger))"));
    assertNotNull(UplcParser.parse("(program 1.0.0 (builtin bls12_381_G1_add))"));
  }

  @Test
  void positionalCaseBranchesStillParse() {
    assertNotNull(
        UplcParser.parse("(program 1.1.0 (case (constr 0) (delay (con integer 5))))"));
  }
}
