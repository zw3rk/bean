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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborException;
import java.io.ByteArrayOutputStream;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * An endorser-block closure entry is read at the era-neutral decoder version 12 ({@code
 * ConwayTx.decodeTransaction(byte[])}), where the update of a parameter-change proposal is typed
 * with {@code Word64} ratio terms. An entry a Conway-era decode accepted but version 12 refuses (a
 * ratio whose term is a bignum, legal below 12) is therefore refused here, with a {@code
 * RuntimeException} that {@code MempoolPruneBlockSink#addCertifiedEbSpentInputs} turns into "the
 * set is partial", the full pass. An entry with a well-formed update still yields its inputs.
 */
final class MempoolPruneBlockSinkParamUpdateTest {

  private static byte[] hex(String s) {
    return HexFormat.of().parseHex(s.replace(" ", ""));
  }

  private static byte[] cat(byte[]... parts) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (byte[] p : parts) {
      out.write(p, 0, p.length);
    }
    return out.toByteArray();
  }

  /** A standalone transaction spending one input and proposing a parameter change. */
  private static byte[] standaloneTx(byte[] update) {
    byte[] txId = new byte[32];
    byte[] body =
        cat(
            hex("a4 00 81 82 5820"),
            txId,
            hex("00 01 80 02 01 14 81 84 01 581d e0"),
            new byte[28],
            hex("8400f6"),
            update,
            hex("f6 82 60 5820"),
            new byte[32]);
    return cat(hex("84"), body, hex("a0 f5 f6"));
  }

  @Test
  void aClosureEntryWithAWellFormedUpdateYieldsItsInputs() {
    assertEquals(
        1,
        MempoolPruneBlockSink.closureEntryInputs(standaloneTx(hex("a1 09 d81e9f0102ff"))).size());
  }

  /** The bignum ratio term is legal at decoder version 9 and refused at 12. */
  @Test
  void aClosureEntryWithAnUpdateVersion12RefusesIsRefused() {
    assertThrows(
        CborException.class,
        () ->
            MempoolPruneBlockSink.closureEntryInputs(
                standaloneTx(hex("a1 09 d81e82 c24101 02"))));
    assertThrows(
        CborException.class,
        () -> MempoolPruneBlockSink.closureEntryInputs(standaloneTx(hex("a1 04 1a00010000"))));
  }
}
