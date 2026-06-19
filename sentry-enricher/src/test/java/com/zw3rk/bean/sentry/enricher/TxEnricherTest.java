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
package com.zw3rk.bean.sentry.enricher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import org.junit.jupiter.api.Test;

final class TxEnricherTest {

  /** A minimal standalone Conway tx: [emptyBody, emptyWits, isValid, nullAux]. */
  private static byte[] minimalTx() {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeMapHeader(0) // body
        .writeMapHeader(0) // witness set
        .writeBool(true) // is_valid
        .writeNull() // auxiliary data
        .toByteArray();
  }

  @Test
  void computesTheCardanoTxIdFromRawBytes() {
    TxIdentity id = TxEnricher.enrich("bb".repeat(32), minimalTx());
    assertTrue(id.decoded());
    assertEquals(64, id.txId().length(), "Blake2b-256 of the body is a 32-byte hex");
    assertTrue(id.txId().matches("[0-9a-f]{64}"));
    assertEquals("bb".repeat(32), id.txCborSha256());
    // Deterministic: same bytes → same id.
    assertEquals(id.txId(), TxEnricher.enrich("bb".repeat(32), minimalTx()).txId());
  }

  @Test
  void undecodableTxIsFlaggedNotThrown() {
    TxIdentity id = TxEnricher.enrich("cc".repeat(32), new byte[] {0x00, 0x01});
    assertFalse(id.decoded());
    assertEquals("", id.txId());
  }
}
