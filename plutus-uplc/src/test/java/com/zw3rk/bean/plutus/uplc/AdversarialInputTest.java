package com.zw3rk.bean.plutus.uplc;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigInteger;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Adversarial input tests — malformed, edge-case, and resource-exhaustion
 * inputs that must not crash the evaluator.
 */
class AdversarialInputTest {

  // ---- Truncated flat encoding ----

  @Test void truncatedFlat() {
    assertThrows(Exception.class, () -> UplcFlatDecoder.decode(new byte[]{0x08}));
    assertThrows(Exception.class, () -> UplcFlatDecoder.decode(new byte[0]));
  }

  // ---- Huge / negative integers ----

  @Test void hugeInteger() {
    var v = new BigInteger("9".repeat(50));
    var r = CekMachine.evaluateOrThrow(new UplcAst.Term.Constant(new UplcAst.Const.IntegerValue(v)));
    assertNotNull(r);
  }

  @Test void negativeInteger() {
    var r = CekMachine.evaluateOrThrow(new UplcAst.Term.Constant(
        new UplcAst.Const.IntegerValue(BigInteger.valueOf(-1))));
    assertNotNull(r);
  }

  // ---- Deep recursion (CEK stack must not StackOverflow) ----

  @Test void deepApply() {
    UplcAst.Term t = new UplcAst.Term.Constant(new UplcAst.Const.IntegerValue(BigInteger.ZERO));
    for (int i = 0; i < 100; i++)
      t = new UplcAst.Term.Apply(t, new UplcAst.Term.Constant(new UplcAst.Const.IntegerValue(BigInteger.valueOf(i))));
    var tFinal = t; assertDoesNotThrow(() -> CekMachine.evaluate(tFinal));
  }

  @Test void deepDelayForce() {
    UplcAst.Term t = new UplcAst.Term.Constant(new UplcAst.Const.IntegerValue(BigInteger.ONE));
    for (int i = 0; i < 50; i++) t = new UplcAst.Term.Delay(t);
    for (int i = 0; i < 50; i++) t = new UplcAst.Term.Force(t);
    var tFinal2 = t;
    assertDoesNotThrow(() -> CekMachine.evaluate(tFinal2));
  }

  // ---- Empty/edge ----

  @Test void emptyBytestring() {
    assertNotNull(CekMachine.evaluateOrThrow(
        new UplcAst.Term.Constant(new UplcAst.Const.ByteStringValue(new byte[0]))));
  }

  @Test void errorTerm() {
    var s = CekMachine.evaluate(new UplcAst.Term.Error());
    assertInstanceOf(CekMachine.CekState.Error.class, s);
  }

  // ---- Type mismatch ----

  @Test void addIntegerWithByteStringArgument() {
    var builtin = new UplcAst.Term.Builtin(0, List.of());
    var applied = new UplcAst.Term.Apply(builtin,
        new UplcAst.Term.Constant(new UplcAst.Const.ByteStringValue(new byte[]{1})));
    assertThrows(Exception.class, () -> CekMachine.evaluateOrThrow(applied));
  }

  // ---- Large data ----

  @Test void largeBytestring() {
    var r = CekMachine.evaluateOrThrow(
        new UplcAst.Term.Constant(new UplcAst.Const.ByteStringValue(new byte[1024 * 1024])));
    assertNotNull(r);
  }
}
