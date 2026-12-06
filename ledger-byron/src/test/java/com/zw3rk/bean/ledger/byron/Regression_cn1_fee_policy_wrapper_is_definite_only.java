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
package com.zw3rk.bean.ledger.byron;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import java.io.ByteArrayOutputStream;
import java.lang.foreign.MemorySegment;
import org.junit.jupiter.api.Test;

/**
 * CN1: a block-carried Byron update-proposal {@code TxFeePolicy} is {@code [0, #6.24(bstr)]}, and
 * upstream reads the wrapper with {@code decodeNestedCborBytes >> decodeBytes} at {@code
 * byronProtVer = 1} — definite-only below decoder version 12. An indefinite byte string inside the
 * tag is refused; the definite spelling is still accepted.
 */
final class Regression_cn1_fee_policy_wrapper_is_definite_only {

  private static byte[] inner() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(1_000_000_000L) // 1 lovelace in nano units
        .writeUInt(0)
        .toByteArray();
  }

  private static byte[] definite() {
    return new CborWriter().writeArrayHeader(2).writeUInt(0).writeCborInCbor(inner()).toByteArray();
  }

  /** {@code [0, #6.24(_ h'chunk')]}: tag 24 over an indefinite byte string of one chunk. */
  private static byte[] indefinite() {
    byte[] inner = inner();
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(0x82); // array(2)
    out.write(0x00); // policy tag 0
    out.write(0xD8); // tag 24
    out.write(0x18);
    out.write(0x5F); // indefinite byte string
    out.write(0x40 + inner.length); // one definite chunk (< 24 bytes)
    out.writeBytes(inner);
    out.write(0xFF); // break
    return out.toByteArray();
  }

  private static ByronTxRules.FeePolicy read(byte[] encoded) {
    return ByronTxRules.readFeePolicy(
        new com.zw3rk.bean.cbor.CborReader(MemorySegment.ofArray(encoded)));
  }

  /** (+) the definite spelling still decodes. */
  @Test
  void aDefiniteWrapperIsAccepted() {
    assertEquals(1L, read(definite()).summand());
  }

  /** (-) and regression: the indefinite spelling is refused. */
  @Test
  void anIndefiniteWrapperIsRefused() {
    assertThrows(RuntimeException.class, () -> read(indefinite()));
  }
}
