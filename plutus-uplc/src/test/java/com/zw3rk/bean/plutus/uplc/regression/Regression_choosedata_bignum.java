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
import java.math.BigInteger;
import org.junit.jupiter.api.Test;

/**
 * Regression: the CEK machine's {@code CHOOSE_DATA} special path must classify a {@code Data} value
 * by its <em>Plutus</em> shape, not by raw CBOR major type — so a <b>bignum</b> integer must select
 * the <em>integer</em> branch, not the {@code Constr} branch.
 *
 * <p>A Plutus {@code Data} {@code I n} with {@code |n| > 2^64} encodes as a CBOR <b>bignum</b>:
 * tag&nbsp;2 ({@code 0xC2}, positive) or tag&nbsp;3 ({@code 0xC3}, negative). Both are CBOR
 * <em>major type 6</em> — the same major type as a {@code Constr} tag (121–127 / 1280–1400 / 102).
 * The old inline classifier in {@code CekMachine.case CHOOSE_DATA} routed <em>all</em> major-type-6
 * values (incl. {@code 0xC2}/{@code 0xC3}) to the {@code Constr} branch. A script that then applied
 * {@code unConstrData} to the bignum failed with {@code unConstrData: not a constructor (tag 2)} —
 * the dominant from-genesis preprod phase-2 V3-SPEND reject class (498 occurrences). The
 * ScriptContext was byte-correct; the bug was purely this classifier.
 *
 * <p>The fix delegates the classification to the existing correct {@code Builtins.classifyData},
 * which reads the CBOR tag and maps tag&nbsp;2/3 → integer. See
 * lode/research/plutus/choosedata-bignum-misclassify.md.
 *
 * <p>This drives the production CEK path: a forced {@code chooseData} applied to a {@code Data}
 * value plus six distinguishable integer branches {@code [data, fConstr, fMap, fList, fInteger,
 * fByteString]} = {@code [_, 1, 2, 3, 4, 5]}. The integer the machine returns IS the index of the
 * branch it selected, so the assertion pins the exact routing.
 */
class Regression_choosedata_bignum {

  // Branch sentinels: each branch returns its own (small, native-width) integer, so the result
  // value of `chooseData` directly identifies which branch was selected.
  private static final int CONSTR_BRANCH = 1;
  private static final int MAP_BRANCH = 2;
  private static final int LIST_BRANCH = 3;
  private static final int INTEGER_BRANCH = 4;
  private static final int BYTESTRING_BRANCH = 5;

  /** Evaluate {@code chooseData data 1 2 3 4 5} and return the selected branch index. */
  private static int branchSelectedFor(byte[] dataCbor) {
    // chooseData needs ONE force, then 6 applied arguments.
    UplcAst.Term term = new UplcAst.Term.Force(new UplcAst.Term.Builtin(36)); // CHOOSE_DATA
    term = apply(term, new UplcAst.Const.DataValue(dataCbor)); // arg[0] = data
    term = apply(term, intConst(CONSTR_BRANCH)); // arg[1] = fConstr
    term = apply(term, intConst(MAP_BRANCH)); // arg[2] = fMap
    term = apply(term, intConst(LIST_BRANCH)); // arg[3] = fList
    term = apply(term, intConst(INTEGER_BRANCH)); // arg[4] = fInteger
    term = apply(term, intConst(BYTESTRING_BRANCH)); // arg[5] = fByteString

    CekMachine.CekValue result = CekMachine.evaluate(term);
    if (result instanceof CekMachine.CekValue.Con(UplcAst.Const.IntegerValue(BigInteger n))) {
      return n.intValueExact();
    }
    throw new AssertionError("chooseData did not return an integer branch: " + result);
  }

  private static UplcAst.Term apply(UplcAst.Term fn, UplcAst.Const arg) {
    return new UplcAst.Term.Apply(fn, new UplcAst.Term.Constant(arg));
  }

  private static UplcAst.Const intConst(int n) {
    return new UplcAst.Const.IntegerValue(BigInteger.valueOf(n));
  }

  // ── The bug: a bignum must take the INTEGER branch, never Constr ──────────

  @Test
  void positiveBignumSelectsIntegerBranch() {
    // 0xC2 = CBOR tag 2 (positive bignum) + a 27-byte magnitude (> 2^64). This is the exact
    // shape from the RCA's block_info VRF/leader value: c2 581b 0778240000…
    byte[] positiveBignum = hex("c2581b077824000000000000000000000000000000000000000000000000");
    assertEquals(
        INTEGER_BRANCH,
        branchSelectedFor(positiveBignum),
        "positive bignum (CBOR tag 2, major type 6) must select the INTEGER branch, not Constr");
  }

  @Test
  void negativeBignumSelectsIntegerBranch() {
    // 0xC3 = CBOR tag 3 (negative bignum) + a 27-byte magnitude (< -2^64).
    byte[] negativeBignum = hex("c3581b077824000000000000000000000000000000000000000000000000");
    assertEquals(
        INTEGER_BRANCH,
        branchSelectedFor(negativeBignum),
        "negative bignum (CBOR tag 3, major type 6) must select the INTEGER branch, not Constr");
  }

  // ── Lock the rest of the classifier (these passed before; must stay) ──────

  @Test
  void realConstrSelectsConstrBranch() {
    // tag 121 = 0xD8 0x79, with an empty field array 0x80 → Constr 0 [].
    assertEquals(CONSTR_BRANCH, branchSelectedFor(hex("d87980")), "tag-121 Constr → Constr branch");
  }

  @Test
  void constrTag102SelectsConstrBranch() {
    // The general Constr encoding: tag 102 (0xD8 0x66), array [tag, fields].
    assertEquals(
        CONSTR_BRANCH,
        branchSelectedFor(hex("d866820080")),
        "tag-102 general Constr → Constr branch");
  }

  @Test
  void nativeWidthIntegerSelectsIntegerBranch() {
    // major type 0 (positive) — 0x01 = I 1.
    assertEquals(
        INTEGER_BRANCH, branchSelectedFor(hex("01")), "native-width positive int → Integer branch");
    // major type 1 (negative) — 0x20 = I -1.
    assertEquals(
        INTEGER_BRANCH, branchSelectedFor(hex("20")), "native-width negative int → Integer branch");
  }

  @Test
  void byteStringSelectsByteStringBranch() {
    // major type 2 — 0x41 0xff = B (1 byte 0xff).
    assertEquals(
        BYTESTRING_BRANCH,
        branchSelectedFor(hex("41ff")),
        "byte string (mt 2) → ByteString branch");
  }

  @Test
  void listSelectsListBranch() {
    // major type 4 — 0x80 = List [].
    assertEquals(LIST_BRANCH, branchSelectedFor(hex("80")), "list (mt 4) → List branch");
  }

  @Test
  void mapSelectsMapBranch() {
    // major type 5 — 0xA0 = Map {}.
    assertEquals(MAP_BRANCH, branchSelectedFor(hex("a0")), "map (mt 5) → Map branch");
  }

  private static byte[] hex(String s) {
    int n = s.length() / 2;
    byte[] out = new byte[n];
    for (int i = 0; i < n; i++) {
      out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
    }
    return out;
  }
}
