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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.plutus.uplc.Builtins;
import com.zw3rk.bean.plutus.uplc.CekMachine;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import java.math.BigInteger;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression for deep-review finding PLUTUS-2 / C3: {@code readBit} and {@code writeBits} truncated
 * their {@code BigInteger} bit index via {@code BigInteger.longValue()} <b>before</b> the bounds
 * check.
 *
 * <p>{@code BigInteger.longValue()} keeps only the low 64 bits, so an index {@code 2^64 + k} wrapped
 * to {@code k} and slipped past {@code bitIndex / 8 >= s.length}, returning/writing bit {@code k} —
 * whereas CIP-122 (and cardano-node) treats any index {@code i >= 8·len} as an <b>evaluation
 * error</b>. Because these are constant-cost builtins, the execution budget never intervenes, so the
 * wrap was a silent accept↔reject flip on a live V3 chain (a fork-class consensus divergence). The
 * siblings {@code shiftByteString}/{@code rotateByteString} already used {@code longValueExact()}
 * correctly.
 *
 * <p>Spec: CIP-122 (bitwise builtins) — the bit index is counted from the end of the string; valid
 * indices are exactly {@code [0, 8·len)}; anything outside errors.
 *
 * <p>The fix compares the full {@code BigInteger} index against {@code [0, 8·len)} before any
 * narrowing, so an out-of-64-bit index fails identically to an in-64-bit out-of-range index.
 */
final class Regression_plutus2_readbit_index_no_truncation {

  /** {@code 0x01}: only bit 0 (LSB of the single byte) is set; bits 1..7 are clear. */
  private static UplcAst.Const oneByte01() {
    return new UplcAst.Const.ByteStringValue(new byte[] {0x01});
  }

  private static UplcAst.Const integer(BigInteger n) {
    return new UplcAst.Const.IntegerValue(n);
  }

  private static UplcAst.Const integer(long n) {
    return integer(BigInteger.valueOf(n));
  }

  /** 2^64 + 3 — wraps to 3 under {@code longValue()}; 3 is a valid in-range index for a 1-byte str. */
  private static final BigInteger TWO_POW_64_PLUS_3 =
      BigInteger.ONE.shiftLeft(64).add(BigInteger.valueOf(3));

  // ---- readBit ---------------------------------------------------------------------------------

  @Test
  void readBit_indexAbove64Bits_errors_notWrappedToBit3() {
    // For 0x01, bit 3 is CLEAR. Under the truncating bug, 2^64+3 -> longValue() == 3 -> returned
    // bit 3 == false (a value!) instead of erroring. Must be an out-of-bounds evaluation error.
    assertThrows(
        CekMachine.CekException.class,
        () ->
            Builtins.evaluateBuiltin(
                UplcAst.BuiltinFunction.READ_BIT, List.of(oneByte01(), integer(TWO_POW_64_PLUS_3))));
  }

  @Test
  void readBit_indexAtOrAbove8Len_butUnder64Bits_stillErrors() {
    // len == 1 -> valid indices are [0, 8). Index 8 must error (existing behaviour preserved).
    assertThrows(
        CekMachine.CekException.class,
        () -> Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.READ_BIT, List.of(oneByte01(), integer(8))));
    // A huge-but-representable index also errors.
    assertThrows(
        CekMachine.CekException.class,
        () ->
            Builtins.evaluateBuiltin(
                UplcAst.BuiltinFunction.READ_BIT,
                List.of(oneByte01(), integer(Long.MAX_VALUE))));
  }

  @Test
  void readBit_validInRangeIndex_stillWorks() {
    // bit 0 of 0x01 is set; bit 3 is clear.
    UplcAst.Const bit0 =
        Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.READ_BIT, List.of(oneByte01(), integer(0)));
    assertTrue(((UplcAst.Const.BoolValue) bit0).value());
    UplcAst.Const bit3 =
        Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.READ_BIT, List.of(oneByte01(), integer(3)));
    assertFalse(((UplcAst.Const.BoolValue) bit3).value());
  }

  // ---- writeBits -------------------------------------------------------------------------------

  private static UplcAst.Const positions(BigInteger... ns) {
    UplcAst.Const[] elems = new UplcAst.Const[ns.length];
    for (int i = 0; i < ns.length; i++) elems[i] = integer(ns[i]);
    return new UplcAst.Const.ProtoList(List.of(elems));
  }

  @Test
  void writeBits_indexAbove64Bits_errors_notWrappedToBit3() {
    // Under the bug, 2^64+3 -> longValue() == 3 -> would set bit 3 and return a bytestring.
    // Must instead be an out-of-bounds evaluation error.
    assertThrows(
        CekMachine.CekException.class,
        () ->
            Builtins.evaluateBuiltin(
                UplcAst.BuiltinFunction.WRITE_BITS,
                List.of(oneByte01(), positions(TWO_POW_64_PLUS_3), new UplcAst.Const.BoolValue(true))));
  }

  @Test
  void writeBits_indexAtOrAbove8Len_butUnder64Bits_stillErrors() {
    assertThrows(
        CekMachine.CekException.class,
        () ->
            Builtins.evaluateBuiltin(
                UplcAst.BuiltinFunction.WRITE_BITS,
                List.of(oneByte01(), positions(BigInteger.valueOf(8)), new UplcAst.Const.BoolValue(true))));
  }

  @Test
  void writeBits_validInRangeIndex_stillWorks() {
    // Set bit 1 of 0x01 -> 0x03.
    UplcAst.Const r =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.WRITE_BITS,
            List.of(oneByte01(), positions(BigInteger.ONE), new UplcAst.Const.BoolValue(true)));
    byte[] out = ((UplcAst.Const.ByteStringValue) r).bytes();
    org.junit.jupiter.api.Assertions.assertArrayEquals(new byte[] {0x03}, out);
  }
}
