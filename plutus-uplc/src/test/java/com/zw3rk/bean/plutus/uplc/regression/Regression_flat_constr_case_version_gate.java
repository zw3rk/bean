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

import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatDecoder;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import java.math.BigInteger;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression: the sums-of-products terms {@code Constr} and {@code Case} exist only from UPLC version
 * 1.1.0, and the flat (on-chain) decoder must enforce that just as the textual parser does. The
 * {@code Constr} tag is a {@code Word64}, so the decoder must also accept its full range.
 *
 * <p>Two independent divergences lived here:
 *
 * <ul>
 *   <li><b>Fail-open.</b> {@code decodeProgram} read the version and never passed it to term
 *       decoding, so tags 8/9 were accepted unconditionally. cardano-node rejects a 1.0.0 program
 *       containing {@code Constr} at script deserialization; bean decoded it, charged the finite
 *       {@code cekConstrCost} leaf, evaluated to a {@code ConstrApp}, and — because a validator
 *       succeeds iff it evaluates without error, the result value being ignored — returned VALID.
 *       Bean accepted a transaction the network rejects.
 *   <li><b>Fail-closed.</b> The tag was read through {@code readNaturalLong}, which fails above 63
 *       bits, while upstream's tag is a {@code Word64}. A legal {@code (constr 18446744073709551615)}
 *       evaluated fine upstream and died at decode in bean, rejecting a valid transaction. The AST
 *       already models the tag as an unbounded {@link BigInteger}; only the decoder's guard (and the
 *       encoder's {@code longValueExact}) blocked it.
 * </ul>
 */
class Regression_flat_constr_case_version_gate {

  private static final UplcAst.Version V1_0_0 = new UplcAst.Version(1, 0, 0);
  private static final UplcAst.Version V1_1_0 = new UplcAst.Version(1, 1, 0);

  private static UplcAst.Term constr(BigInteger tag) {
    return new UplcAst.Term.Constr(tag, List.of());
  }

  private static UplcAst.Term caseTerm() {
    return new UplcAst.Term.Case(
        constr(BigInteger.ZERO),
        List.of(new UplcAst.Term.Branch(0, List.of(), new UplcAst.Term.Error())));
  }

  private static byte[] flat(UplcAst.Version version, UplcAst.Term term) {
    return UplcFlatEncoder.encode(new UplcAst.Program(version, term));
  }

  // ---- the fail-open half: 1.0.0 must not carry sums-of-products ----------------

  @Test
  void constrAtVersion100IsRejected() {
    byte[] bytes = flat(V1_0_0, constr(BigInteger.ZERO));
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> UplcFlatDecoder.decode(bytes),
            "a constr term in a 1.0.0 program must be rejected at decode, as the node does");
    assertEquals(
        true,
        e.getMessage().contains("1.1.0"),
        "the failure must name the required version, got: " + e.getMessage());
  }

  @Test
  void caseAtVersion100IsRejected() {
    byte[] bytes = flat(V1_0_0, caseTerm());
    assertThrows(
        IllegalArgumentException.class,
        () -> UplcFlatDecoder.decode(bytes),
        "a case term in a 1.0.0 program must be rejected at decode");
  }

  @Test
  void constrAtVersion110IsAccepted() {
    UplcAst.Program p = UplcFlatDecoder.decode(flat(V1_1_0, constr(BigInteger.valueOf(3))));
    UplcAst.Term.Constr decoded = assertInstanceOf(UplcAst.Term.Constr.class, p.term());
    assertEquals(BigInteger.valueOf(3), decoded.tag());
  }

  @Test
  void caseAtVersion110IsAccepted() {
    UplcAst.Program p = UplcFlatDecoder.decode(flat(V1_1_0, caseTerm()));
    assertInstanceOf(UplcAst.Term.Case.class, p.term());
  }

  // ---- the fail-closed half: the constr tag is a Word64 ------------------------

  @Test
  void constrTagAtWord64MaxRoundTrips() {
    BigInteger word64Max = BigInteger.TWO.pow(64).subtract(BigInteger.ONE);
    UplcAst.Program p = UplcFlatDecoder.decode(flat(V1_1_0, constr(word64Max)));
    UplcAst.Term.Constr decoded = assertInstanceOf(UplcAst.Term.Constr.class, p.term());
    assertEquals(word64Max, decoded.tag(), "a Word64-max constr tag must survive a flat round trip");
  }

  @Test
  void constrTagAboveSignedLongRoundTrips() {
    // The old readNaturalLong guard fired at exactly this boundary.
    BigInteger justAboveSignedLong = BigInteger.TWO.pow(63);
    UplcAst.Program p = UplcFlatDecoder.decode(flat(V1_1_0, constr(justAboveSignedLong)));
    UplcAst.Term.Constr decoded = assertInstanceOf(UplcAst.Term.Constr.class, p.term());
    assertEquals(justAboveSignedLong, decoded.tag());
  }

  @Test
  void constrTagAboveWord64IsRejected() {
    // 2^64 is outside Word64, so it is malformed rather than merely large.
    byte[] bytes = flat(V1_1_0, constr(BigInteger.TWO.pow(64)));
    assertThrows(
        IllegalArgumentException.class,
        () -> UplcFlatDecoder.decode(bytes),
        "a constr tag above Word64 must be rejected");
  }
}
