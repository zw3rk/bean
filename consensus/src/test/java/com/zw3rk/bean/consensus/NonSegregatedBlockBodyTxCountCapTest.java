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
package com.zw3rk.bean.consensus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #6365 (cardano-node 11.3.0 / {@link LeiosPrototype#W51A}): upstream's {@code
 * DijkstraBlockBodyRaw} decoder refuses more than {@code maxBound :: Word16} ({@value
 * LeiosPrototype#MAX_TXS_PER_BLOCK}, {@code TxIx} is a {@code Word16}) transactions — {@code
 * guardMaxTxsPerBlock}: "Number of transactions N exceeded 65535". Bean's raw-splitting decode
 * takes the same bound under W51A, on the definite header and while counting an indefinite array;
 * below W51A the rc-2026w51 pin decodes any count.
 *
 * <p>The boundary bodies carry one-byte placeholder transactions ({@code 0x01}) — this decoder
 * splits raw items and never reads them, so 65535 transactions cost ~70 KiB, no OOM theatre.
 */
final class NonSegregatedBlockBodyTxCountCapTest {

  @AfterEach
  void reset() {
    LeiosPrototype.resetForTesting();
  }

  /**
   * A 3-field (w36) body {@code [txs, nil, nil]} with a definite transaction array of {@code n}.
   */
  private static byte[] definiteBody(int n) {
    CborWriter w = new CborWriter(16 + n);
    w.writeArrayHeader(3).writeArrayHeader(n);
    for (int i = 0; i < n; i++) {
      w.writeUInt(1);
    }
    w.writeNull().writeNull();
    return w.toByteArray();
  }

  /** The same body with an indefinite transaction array ({@code 9f … ff}). */
  private static byte[] indefiniteBody(int n) {
    ByteArrayOutputStream out = new ByteArrayOutputStream(16 + n);
    out.write(0x83);
    out.write(0x9F);
    for (int i = 0; i < n; i++) {
      out.write(0x01);
    }
    out.write(0xFF);
    out.write(0xF6);
    out.write(0xF6);
    return out.toByteArray();
  }

  /** (+) W51A: exactly {@code maxBound :: Word16} transactions decode, definite and indefinite. */
  @Test
  void w51aAcceptsExactly65535Transactions() {
    LeiosPrototype.arm(LeiosPrototype.W51A);
    assertEquals(
        LeiosPrototype.MAX_TXS_PER_BLOCK,
        NonSegregatedBlockBody.decode(definiteBody(LeiosPrototype.MAX_TXS_PER_BLOCK))
            .transactions()
            .size());
    assertEquals(
        LeiosPrototype.MAX_TXS_PER_BLOCK,
        NonSegregatedBlockBody.decode(indefiniteBody(LeiosPrototype.MAX_TXS_PER_BLOCK))
            .transactions()
            .size());
  }

  /** (−) W51A: 65536 transactions are refused at decode with upstream's message, both framings. */
  @Test
  void w51aRejects65536Transactions() {
    LeiosPrototype.arm(LeiosPrototype.W51A);
    IllegalArgumentException definite =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                NonSegregatedBlockBody.decode(definiteBody(LeiosPrototype.MAX_TXS_PER_BLOCK + 1)));
    assertTrue(
        definite.getMessage().contains("Number of transactions 65536 exceeded 65535"),
        definite.getMessage());
    IllegalArgumentException indefinite =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                NonSegregatedBlockBody.decode(
                    indefiniteBody(LeiosPrototype.MAX_TXS_PER_BLOCK + 1)));
    assertTrue(
        indefinite.getMessage().contains("Number of transactions 65536 exceeded 65535"),
        indefinite.getMessage());
  }

  /** (−) Below W51A the rc-2026w51 pin has no Word16 cap: 65536 decode (raw split only). */
  @Test
  void w51HasNoWord16Cap() {
    LeiosPrototype.arm(LeiosPrototype.W51);
    assertEquals(
        LeiosPrototype.MAX_TXS_PER_BLOCK + 1,
        NonSegregatedBlockBody.decode(definiteBody(LeiosPrototype.MAX_TXS_PER_BLOCK + 1))
            .transactions()
            .size());
  }

  /** The generated boundary body is exactly the framing the assertions above rely on. */
  @Test
  void theBoundaryBodyFramingIsWhatItClaims() {
    byte[] body = definiteBody(3);
    assertEquals(0x83, body[0] & 0xFF);
    assertEquals(3, NonSegregatedBlockBody.decode(body).transactions().size());
    assertTrue(
        Arrays.equals(new byte[] {1}, NonSegregatedBlockBody.decode(body).transactions().get(0)));
  }
}
