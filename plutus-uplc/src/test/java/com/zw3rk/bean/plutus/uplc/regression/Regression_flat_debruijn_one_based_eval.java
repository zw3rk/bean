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
package com.zw3rk.bean.plutus.uplc.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.plutus.uplc.CekMachine;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatDecoder;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.math.BigInteger;
import org.junit.jupiter.api.Test;

/**
 * Regression: de Bruijn indices must be <b>1-based</b> consistently across the flat wire codec,
 * {@code toDeBruijn}, and the CEK environment.
 *
 * <p>The flat encoding used by on-chain scripts is 1-based (index 1 = innermost binder, index 0 =
 * free variable), matching Cardano and the PluC reference. A previous state had the CEK environment
 * look up <em>0-based</em> while the flat decoder kept the 1-based wire index — an off-by-one that
 * the textual conformance corpus (named variables) could never surface, but which would
 * mis-evaluate every variable in a real flat-decoded script.
 *
 * <p>These tests flat-encode a program containing a bound variable, decode it, and evaluate it,
 * asserting the bound value is resolved correctly.
 */
class Regression_flat_debruijn_one_based_eval {

  private static BigInteger evalToInt(UplcAst.Term term) {
    CekMachine.CekValue v = CekMachine.evaluate(term);
    return ((UplcAst.Const.IntegerValue) ((CekMachine.CekValue.Con) v).value()).value();
  }

  @Test
  void identityAppRoundTripsThroughFlatAndEvaluates() {
    // [(lam x x) 42] — innermost binder referenced by de Bruijn index 1.
    UplcAst.Program prog =
        UplcParser.toDeBruijn(UplcParser.parse("(program 1.0.0 [(lam x x) (con integer 42)])"));

    UplcAst.Program decoded = UplcFlatDecoder.decode(UplcFlatEncoder.encode(prog));

    assertEquals(BigInteger.valueOf(42), evalToInt(decoded.term()));
  }

  @Test
  void outerBinderRoundTripsThroughFlatAndEvaluates() {
    // [[(lam x (lam y x)) 10] 20] → 10 — the outer binder is index 2 from the
    // body, exercising a non-innermost lookup after a flat round-trip.
    UplcAst.Program prog =
        UplcParser.toDeBruijn(
            UplcParser.parse(
                "(program 1.0.0 [[(lam x (lam y x)) (con integer 10)] (con integer 20)])"));

    UplcAst.Program decoded = UplcFlatDecoder.decode(UplcFlatEncoder.encode(prog));

    assertEquals(BigInteger.valueOf(10), evalToInt(decoded.term()));
  }
}
