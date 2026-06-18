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

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Verifies the CLAUDE.md byte[]-in-record rule: mutating a constructor argument after construction
 * must not affect the stored value (the record defensively copies in its compact constructor).
 */
final class ByteArrayDefensiveCopyTest {

  @Test
  @DisplayName("RawTx copies body/witnessSet/auxiliaryData")
  void rawTxClonesArrays() {
    byte[] body = {1, 2};
    byte[] wit = {3, 4};
    byte[] aux = {5, 6};
    RawTx tx = new RawTx(body, wit, aux, true);
    body[0] = 99;
    wit[0] = 99;
    aux[0] = 99;
    assertEquals(1, tx.body()[0]);
    assertEquals(3, tx.witnessSet()[0]);
    assertEquals(5, tx.auxiliaryData()[0]);
  }

  @Test
  @DisplayName("LedgerPoint copies hash")
  void ledgerPointClonesHash() {
    byte[] h = {7, 8};
    LedgerPoint p = new LedgerPoint(42, h);
    h[0] = 99;
    assertEquals(7, p.hash()[0]);
  }

  @Test
  @DisplayName("UtxoEntry copies referenceScriptHash")
  void utxoEntryClonesRefScriptHash() {
    byte[] hash = {0x11, 0x22};
    UtxoEntry e =
        new UtxoEntry(10L, null, null, MultiAsset.EMPTY, null, hash, null, 0);
    hash[0] = 99;
    assertEquals(0x11, e.referenceScriptHash()[0]);
  }

  @Test
  @DisplayName("WitnessSet.VkeyWitness copies vkey/signature")
  void vkeyWitnessClonesArrays() {
    byte[] vk = {1};
    byte[] sig = {2};
    WitnessSet.VkeyWitness w = new WitnessSet.VkeyWitness(vk, sig);
    vk[0] = 99;
    sig[0] = 99;
    assertEquals(1, w.vkey()[0]);
    assertEquals(2, w.signature()[0]);
  }
}
