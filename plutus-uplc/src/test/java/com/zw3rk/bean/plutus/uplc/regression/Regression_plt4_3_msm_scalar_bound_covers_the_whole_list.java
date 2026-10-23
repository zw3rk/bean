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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.plutus.uplc.CekMachine;
import com.zw3rk.bean.plutus.uplc.ExBudget;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * PLT4-3: {@code bls12_381_G1_multiScalarMul} and {@code bls12_381_G2_multiScalarMul} must enforce
 * the 4096-bit scalar bound ({@code checkMsmScalarBound}) on <em>every</em> element of the scalar
 * list — not just the {@code min(scalars, points)} prefix that is zipped. Upstream {@code
 * plutus-core} ({@code G1.hs}/{@code G2.hs}) evaluates {@code any msmScalarOutOfBounds ss} before
 * zipping, so a program whose unpaired scalar tail is out of range fails there; bean used to
 * succeed and return the identity point — a phase-2 consensus split.
 */
final class Regression_plt4_3_msm_scalar_bound_covers_the_whole_list {

  private static final ExBudget BUDGET = new ExBudget(10_000_000_000L, 14_000_000L);

  /** 2^4096: one past the largest in-range scalar (2^4095 - 1). */
  private static final BigInteger OUT_OF_RANGE = BigInteger.ONE.shiftLeft(4096);

  /** -(2^4095) - 1: one past the smallest in-range scalar (-2^4095). */
  private static final BigInteger NEG_OUT_OF_RANGE =
      BigInteger.ONE.shiftLeft(4095).negate().subtract(BigInteger.ONE);

  private enum Group {
    G1("bls12_381_G1", "bls12_381_G1_element", 48),
    G2("bls12_381_G2", "bls12_381_G2_element", 96);

    final String prefix;
    final String elementType;
    final int compressedBytes;

    Group(String prefix, String elementType, int compressedBytes) {
      this.prefix = prefix;
      this.elementType = elementType;
      this.compressedBytes = compressedBytes;
    }

    String infinity() {
      return "[ (builtin "
          + prefix
          + "_uncompress) (con bytestring #c0"
          + "00".repeat(compressedBytes - 1)
          + ") ]";
    }

    String emptyPoints() {
      return "(con (list " + elementType + ") [])";
    }

    String msm(String scalars, String points) {
      return "[ [ (builtin " + prefix + "_multiScalarMul) " + scalars + " ] " + points + " ]";
    }

    String equal(String a, String b) {
      return "[ [ (builtin " + prefix + "_equal) " + a + " ] " + b + " ]";
    }
  }

  private record Program(String name, String source) {
    @Override
    public String toString() {
      return name;
    }
  }

  /** A program the reference evaluator fails: an out-of-range scalar past the zipped prefix. */
  static Stream<Program> programsTheReferenceFails() {
    return Arrays.stream(Group.values())
        .flatMap(
            g ->
                Stream.of(
                    new Program(
                        g + ": out-of-range scalar with no points at all",
                        "(program 1.0.0 "
                            + g.msm("(con (list integer) [" + OUT_OF_RANGE + "])", g.emptyPoints())
                            + ")"),
                    new Program(
                        g + ": out-of-range scalar in the unpaired tail",
                        "(program 1.0.0 "
                            + g.msm(
                                "(con (list integer) [1, " + OUT_OF_RANGE + "])",
                                "[ [ (force (builtin mkCons)) "
                                    + g.infinity()
                                    + " ] "
                                    + g.emptyPoints()
                                    + " ]")
                            + ")"),
                    new Program(
                        g + ": negative out-of-range scalar with no points at all",
                        "(program 1.0.0 "
                            + g.msm(
                                "(con (list integer) [" + NEG_OUT_OF_RANGE + "])", g.emptyPoints())
                            + ")")));
  }

  /** A program the reference evaluator accepts: in-range scalars, including past the prefix. */
  static Stream<Program> programsTheReferenceAccepts() {
    return Arrays.stream(Group.values())
        .flatMap(
            g ->
                Stream.of(
                    new Program(
                        g + ": in-range scalars with no points give the identity",
                        "(program 1.0.0 "
                            + g.equal(
                                g.msm("(con (list integer) [1, 2])", g.emptyPoints()), g.infinity())
                            + ")"),
                    new Program(
                        g + ": boundary scalars with no points give the identity",
                        "(program 1.0.0 "
                            + g.equal(
                                g.msm(
                                    "(con (list integer) ["
                                        + BigInteger.ONE.shiftLeft(4095).subtract(BigInteger.ONE)
                                        + ", "
                                        + BigInteger.ONE.shiftLeft(4095).negate()
                                        + "])",
                                    g.emptyPoints()),
                                g.infinity())
                            + ")")));
  }

  static Stream<Arguments> fails() {
    return programsTheReferenceFails().map(Program::source).map(Arguments::of);
  }

  static Stream<Arguments> accepts() {
    return programsTheReferenceAccepts().map(Program::source).map(Arguments::of);
  }

  private static CekMachine.EvalResult eval(String source) {
    return CekMachine.evaluateWithinBudget(
        UplcParser.toDeBruijn(UplcParser.parse(source)).term(), BUDGET);
  }

  @ParameterizedTest(name = "(−) out-of-range tail scalar fails: {0}")
  @MethodSource("fails")
  void outOfRangeScalarAnywhereInTheListFails(String source) {
    var e = assertThrows(CekMachine.CekException.class, () -> eval(source));
    assertTrue(
        e.getMessage().contains("scalar out of range"),
        "evaluation must fail on the scalar bound, got: " + e.getMessage());
  }

  @ParameterizedTest(name = "(+) in-range list still evaluates: {0}")
  @MethodSource("accepts")
  void inRangeScalarsStillEvaluate(String source) {
    var result = eval(source);
    var con = assertInstanceOf(CekMachine.CekValue.Con.class, result.value());
    assertEquals(new UplcAst.Const.BoolValue(true), con.value());
  }
}
