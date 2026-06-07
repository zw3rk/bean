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

import com.zw3rk.bean.crypto.Ed25519;

/**
 * The cryptographic core of the Conway UTXOW rule: every vkey witness must be a
 * valid Ed25519 signature over the transaction id (the Blake2b-256 of the tx
 * body). Witness <em>completeness</em> (that all required signers — derived from
 * the spent inputs' addresses and required_signers — are present) needs the
 * resolved UTxO and arrives with forward validation (M2.6).
 */
public final class Witnessing {

  private Witnessing() {}

  /**
   * True iff every vkey witness in {@code witnessSet} is a valid Ed25519
   * signature, by its vkey, over {@code tx}'s id. An empty witness set is
   * vacuously valid (there are no invalid witnesses).
   */
  public static boolean vkeyWitnessesValid(Transaction tx, WitnessSet witnessSet) {
    for (WitnessSet.VkeyWitness witness : witnessSet.vkeyWitnesses()) {
      if (!Ed25519.verify(witness.vkey(), tx.txId(), witness.signature())) {
        return false;
      }
    }
    return true;
  }
}
