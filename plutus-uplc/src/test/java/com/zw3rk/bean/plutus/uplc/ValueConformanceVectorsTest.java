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

import java.util.List;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

/**
 * CIP-153 multi-asset Value conformance vectors <b>ported verbatim from upstream</b>
 * {@code IntersectMBO/plutus plutus-conformance/.../builtin/semantics}. Our PluC
 * corpus predates the Value builtins, so these golden (program, expected) pairs
 * are the authoritative differential check for {@code lookupCoin}/{@code unionValue}
 * etc. Each is run through the same pipeline as {@link ConformanceTest}
 * (parse → de Bruijn → evaluate → format → normalize).
 *
 * <p>Note the empty-bytestring keys ({@code #}) in the unionValue vector.
 */
class ValueConformanceVectorsTest {

  private record Vec(String name, String program, String expected) {}

  // Ported verbatim from plutus-conformance test-cases/uplc/evaluation/builtin/semantics/<dir>.
  private static final List<Vec> VECTORS = List.of(
      new Vec("lookupCoin/present",
          "(program 1.0.0 [ (builtin lookupCoin) (con bytestring #aa) (con bytestring #aa) "
              + "(con value [(#aa, [(#aa, 100)]), (#bb, [(#aa, 1)])]) ])",
          "(program 1.0.0 (con integer 100))"),
      new Vec("lookupCoin/absent",
          "(program 1.0.0 [ (builtin lookupCoin) (con bytestring #aa) (con bytestring #bb) "
              + "(con value [(#aa, [(#aa, 100)]), (#bb, [(#aa, 1)])]) ])",
          "(program 1.0.0 (con integer 0))"),
      new Vec("unionValue/combine",
          "(program 1.0.0 [ (builtin unionValue) (con value [(#, [(#, 100000)])]) "
              + "(con value [(#, [(#, 100000)])]) ])",
          "(program 1.0.0 (con value [(#, [(#, 200000)])]))"));

  @TestFactory
  List<DynamicTest> valueVectors() {
    return VECTORS.stream()
        .map(v -> DynamicTest.dynamicTest(v.name(), () -> {
          var program = UplcParser.toDeBruijn(UplcParser.parse(v.program()));
          var result = CekMachine.evaluateWithBudget(program.term());
          String actual = ConformanceTest.normalize(ConformanceTest.formatValue(result.value()));
          String expected = ConformanceTest.normalize(ConformanceTest.extractTerm(v.expected()));
          assertEquals(expected, actual, "mismatch for " + v.name());
        }))
        .toList();
  }
}
