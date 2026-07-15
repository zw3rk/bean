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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * Regression for C1 / DOS-01 / DEEP PLUTUS-1: {@link BuiltinCbor#decodeCborByteString} read the CBOR
 * byte-string length as a <em>signed</em> {@code long}, so the bounds guard {@code pos + len >
 * cbor.length} was bypassed when {@code len} was negative (a length header with the high bit set,
 * e.g. {@code 0x5b 80 00 00 00 7f ff ff ff}). The subsequent {@code new byte[(int) len]} then
 * requested a ~2&nbsp;GB array from the low 32 bits, {@code OutOfMemoryError}. Because that fires
 * during cost measurement / {@code serialiseData} — inside CEK eval on the DeepStack, which rethrows
 * {@code Error} — the OOM escaped {@code Phase2Validator}'s {@code catch (Exception)} and was NOT
 * fail-closed (PLUTUS-3).
 *
 * <p>The fix rejects {@code len < 0 || Long.compareUnsigned(len, cbor.length - pos) > 0} before
 * allocating. These tests assert a clean {@link IllegalArgumentException} (never {@code
 * OutOfMemoryError}) for the adversarial header, both directly and through a CEK evaluation of {@code
 * [(builtin serialiseData) (con data #5b800000007fffffff)]} — the "adversarial script reaching
 * decodeCborByteString" path from the review's acceptance criterion.
 */
final class Regression_C1_plutus_cbor_bytestring_overalloc {

  private static byte[] hex(String h) {
    return HexFormat.of().parseHex(h.replace(" ", ""));
  }

  /** The exact adversarial vector from the review: a byte-string length with the sign bit set. */
  private static final byte[] ADVERSARIAL = hex("5b 80 00 00 00 7f ff ff ff");

  @Test
  void negativeSignedLengthIsRejectedNotAllocated() {
    // Pre-fix this bypassed the truncation guard and allocated new byte[0x7fffffff] → OOM.
    assertThrows(
        IllegalArgumentException.class, () -> BuiltinCbor.decodeCborByteString(ADVERSARIAL));
  }

  @Test
  void truncatedPositiveLengthIsRejected() {
    // Declares 16 payload bytes (0x10) but carries none → over the remaining bytes → rejected.
    assertThrows(
        IllegalArgumentException.class,
        () -> BuiltinCbor.decodeCborByteString(hex("5b 00 00 00 00 00 00 00 10")));
  }

  @Test
  void validBoundedByteStringStillDecodes() {
    // 0x43 = major type 2, length 3 → [aa bb cc]. The guard must not reject a legitimate string.
    assertArrayEquals(hex("aabbcc"), BuiltinCbor.decodeCborByteString(hex("43 aabbcc")));
  }

  @Test
  void adversarialScriptViaSerialiseDataFailsCleanlyNotOom() {
    // [(builtin serialiseData) (con data #5b800000007fffffff)] — the malformed Data reaches
    // decodeCborByteString via serialiseData's cost measurement + canonical re-encode. The fix
    // turns the former OutOfMemoryError (an Error) into a clean RuntimeException (script failure).
    UplcAst.Term applied =
        new UplcAst.Term.Apply(
            new UplcAst.Term.Builtin(51), // SERIALISE_DATA
            new UplcAst.Term.Constant(new UplcAst.Const.DataValue(ADVERSARIAL)));

    // assertThrows(RuntimeException) also asserts the Throwable is NOT an Error (OutOfMemoryError):
    // JUnit reports an OOM here as "unexpected exception type", so the pre-fix build fails RED.
    assertThrows(RuntimeException.class, () -> CekMachine.evaluateWithBudget(applied));
  }
}
