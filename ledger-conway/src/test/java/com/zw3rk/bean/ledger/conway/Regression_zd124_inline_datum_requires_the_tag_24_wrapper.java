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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * ZD124: the inline arm of an output's {@code datum_option} is {@code [1, data]} with {@code data =
 * #6.24(bytes .cbor plutus_data)}, read by {@code decodeNestedCborBytes}, which fails on an item
 * that is not tag 24 (cardano-ledger {@code 9df9f98c}, {@code Plutus/Data.hs:303-319}). The
 * transaction-part walk refuses a bare datum, but the typed output decoder took the else arm of
 * {@code peekMajorType() == 6} as the datum itself, and so was laxer than the walk.
 */
final class Regression_zd124_inline_datum_requires_the_tag_24_wrapper {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A map-form output carrying {@code [1, <datum bytes as written>]}. */
  private static byte[] output(byte[] datumItem) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10))
        .writeUInt(1)
        .writeUInt(1_000_000)
        .writeUInt(2)
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeEncoded(datumItem)
        .toByteArray();
  }

  private static Transaction.Output decode(byte[] output) {
    return ConwayOutputCodec.decodeSizedOutput(
        new CborReader(MemorySegment.ofArray(output)), false, false);
  }

  /** (−) A bare, untagged datum is refused. */
  @Test
  void aBareInlineDatumIsRefused() {
    byte[] bare = new CborWriter().writeMapHeader(1).writeUInt(0).writeUInt(0).toByteArray();
    assertThrows(RuntimeException.class, () -> decode(output(bare)));
    byte[] integer = new CborWriter().writeUInt(7).toByteArray();
    assertThrows(RuntimeException.class, () -> decode(output(integer)));
  }

  /** (+) The wrapped datum decodes to the inner plutus_data. */
  @Test
  void aWrappedInlineDatumDecodes() {
    byte[] data = new CborWriter().writeMapHeader(1).writeUInt(0).writeUInt(0).toByteArray();
    byte[] wrapped = new CborWriter().writeCborInCbor(data).toByteArray();
    assertArrayEquals(data, decode(output(wrapped)).datum().inline());
  }
}
