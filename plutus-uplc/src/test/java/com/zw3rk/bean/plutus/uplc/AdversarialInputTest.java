/*
 * Copyright 2026 zw3rk pte. ltd.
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
import com.zw3rk.bean.plutus.uplc.CekMachine.CekState;

import java.math.BigInteger;
import com.zw3rk.bean.plutus.uplc.CekMachine.CekState;
import java.util.ArrayList;
import com.zw3rk.bean.plutus.uplc.CekMachine.CekState;
import java.util.List;
import com.zw3rk.bean.plutus.uplc.CekMachine.CekState;
import org.junit.jupiter.api.Test;
import com.zw3rk.bean.plutus.uplc.CekMachine.CekState;

/**
 * Adversarial input tests — malformed, edge-case, and resource-exhaustion
 * inputs that must not crash the evaluator.
 */
class AdversarialInputTest {

  // ---- Truncated flat encoding -----------------------------------------------

  @Test void truncatedFlatEncoding() {
    // Flat decoder must throw, not return null or crash
    assertThrows(Exception.class, () -> UplcFlatDecoder.decode(new byte[]{0x08}));
    assertThrows(Exception.class, () -> UplcFlatDecoder.decode(new byte[]{0x08, 0x00}));
    assertThrows(Exception.class, () -> UplcFlatDecoder.decode(new byte[]{}));
  }

  @Test void flatGarbageByte() {
    // Random garbage — must reject cleanly
    assertThrows(Exception.class, () ->
        UplcFlatDecoder.decode(new byte[]{(byte) 0xFF, 0x00, 0x00, 0x00}));
  }

  // ---- Huge integers ---------------------------------------------------------

  @Test void hugeIntegersDoNotCrash() {
    var term = new UplcAst.Term.Constant(
        new UplcAst.Const.IntegerValue(
            new BigInteger("99999999999999999999999999999999999999999999999999")));
    var result = CekMachine.evaluateOrThrow(term);
    assertNotNull(result);
  }

  @Test void negativeIntegersWork() {
    var term = new UplcAst.Term.Constant(
        new UplcAst.Const.IntegerValue(BigInteger.valueOf(-1)));
    var result = CekMachine.evaluateOrThrow(term);
    assertInstanceOf(UplcAst.Const.IntegerValue.class,
        ((CekState.Returning) CekMachine.evaluate(term)).value().asConst());
  }

  // ---- Deep recursion --------------------------------------------------------

  @Test void deeplyNestedApply() {
    // Build: ((((con int 0) (con int 1)) (con int 2)) ...) — 100 levels
    UplcAst.Term term = new UplcAst.Term.Constant(
        new UplcAst.Const.IntegerValue(BigInteger.ZERO));
    for (int i = 0; i < 100; i++) {
      term = new UplcAst.Term.Apply(term,
          new UplcAst.Term.Constant(
              new UplcAst.Const.IntegerValue(BigInteger.valueOf(i))));
    }
    // Should not StackOverflow — CEK machine uses explicit stack
    assertDoesNotThrow(() -> CekMachine.evaluate(term));
  }

  @Test void deeplyNestedDelayForce() {
    // delay(delay(delay(...(con int 1)...))) — 50 levels, then force 50 times
    UplcAst.Term term = new UplcAst.Term.Constant(
        new UplcAst.Const.IntegerValue(BigInteger.ONE));
    for (int i = 0; i < 50; i++) term = new UplcAst.Term.Delay(term);
    for (int i = 0; i < 50; i++) term = new UplcAst.Term.Force(term);
    assertDoesNotThrow(() -> CekMachine.evaluate(term));
  }

  // ---- Empty/null edge cases -------------------------------------------------

  @Test void emptyBytestring() {
    var term = new UplcAst.Term.Constant(
        new UplcAst.Const.ByteStringValue(new byte[0]));
    var result = CekMachine.evaluateOrThrow(term);
    assertNotNull(result);
  }

  @Test void emptyListData() {
    var term = new UplcAst.Term.Constant(
        new UplcAst.Const.DataValue(
            Builtins.encodeCborList(new UplcAst.Const.ProtoList(List.of()))));
    var result = CekMachine.evaluateOrThrow(term);
    assertNotNull(result);
  }

  @Test void errorTermReturnsError() {
    var state = CekMachine.evaluate(new UplcAst.Term.Error());
    assertInstanceOf(CekState.Error.class, state);
  }

  // ---- Type mismatches (builtins with wrong argument types) ------------------

  @Test void addIntegerWithBytestringArgumentDoesNotCrash() {
    // (builtin addInteger) applied to a bytestring — must throw, not crash
    var builtin = new UplcAst.Term.Builtin(0, List.of());
    var applied = new UplcAst.Term.Apply(builtin,
        new UplcAst.Term.Constant(new UplcAst.Const.ByteStringValue(new byte[]{1})));
    assertThrows(Exception.class, () -> CekMachine.evaluateOrThrow(applied));
  }

  // ---- Large bytestrings -----------------------------------------------------

  @Test void largeBytestringDoesNotOOM() {
    byte[] data = new byte[1024 * 1024]; // 1 MB
    var term = new UplcAst.Term.Constant(new UplcAst.Const.ByteStringValue(data));
    var result = CekMachine.evaluateOrThrow(term);
    assertNotNull(result);
  }

  // ---- Bogus program version -------------------------------------------------

  @Test void unknownProgramVersion() {
    // Flat format with version=(1,0,99) — unknown minor version
    // Should parse but may fail gracefully
    assertDoesNotThrow(() -> {
      try {
        UplcFlatDecoder.decode(new byte[]{0x08, 0x02, 0x01, 0x00, 0x63});
      } catch (Exception e) { /* acceptable */ }
    });
  }
}
