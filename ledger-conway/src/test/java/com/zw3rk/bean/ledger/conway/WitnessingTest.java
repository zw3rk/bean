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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Vkey-witness verification: signatures over the transaction id. */
final class WitnessingTest {

  private static Transaction txWithId(byte[] txId) {
    return new Transaction(txId, List.of(), List.of(), 0);
  }

  @Test
  void acceptsValidWitnessAndRejectsTampered() {
    byte[] seed = new byte[32];
    for (int i = 0; i < seed.length; i++) {
      seed[i] = (byte) (i + 1);
    }
    byte[] vkey = Ed25519.derivePublicKey(seed);
    byte[] txId = Blake2b.hash256(new byte[] {1, 2, 3, 4});
    Transaction tx = txWithId(txId);

    byte[] signature = Ed25519.sign(seed, txId);
    WitnessSet valid = new WitnessSet(List.of(new WitnessSet.VkeyWitness(vkey, signature)));
    assertTrue(Witnessing.vkeyWitnessesValid(tx, valid));

    byte[] tampered = signature.clone();
    tampered[0] ^= 0x01;
    WitnessSet bad = new WitnessSet(List.of(new WitnessSet.VkeyWitness(vkey, tampered)));
    assertFalse(Witnessing.vkeyWitnessesValid(tx, bad));
  }

  @Test
  void rejectsSignatureOverWrongTxId() {
    byte[] seed = new byte[32];
    java.util.Arrays.fill(seed, (byte) 7);
    byte[] vkey = Ed25519.derivePublicKey(seed);
    byte[] signature = Ed25519.sign(seed, Blake2b.hash256(new byte[] {9})); // signs a different id

    Transaction tx = txWithId(Blake2b.hash256(new byte[] {1}));
    WitnessSet ws = new WitnessSet(List.of(new WitnessSet.VkeyWitness(vkey, signature)));
    assertFalse(Witnessing.vkeyWitnessesValid(tx, ws));
  }

  @Test
  void emptyWitnessSetIsVacuouslyValid() {
    assertTrue(
        Witnessing.vkeyWitnessesValid(txWithId(new byte[32]), new WitnessSet(List.of())));
  }
}
