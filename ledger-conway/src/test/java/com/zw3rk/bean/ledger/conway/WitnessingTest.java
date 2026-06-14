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
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Vkey-witness verification: signatures over the transaction id. */
final class WitnessingTest {

  private static Transaction txWithId(byte[] txId) {
    return new Transaction(txId, List.of(), List.of(), 0);
  }

  private static byte[] seedFor(int n) {
    byte[] s = new byte[32];
    java.util.Arrays.fill(s, (byte) n);
    return s;
  }

  /** A transaction whose single vkey witness correctly signs its own id (with seed {@code n}). */
  private static Witnessing.TxWitnesses signedTx(byte[] txId, int n) {
    byte[] seed = seedFor(n);
    byte[] vkey = Ed25519.derivePublicKey(seed);
    byte[] sig = Ed25519.sign(seed, txId);
    return new Witnessing.TxWitnesses(
        txWithId(txId), new WitnessSet(List.of(new WitnessSet.VkeyWitness(vkey, sig))));
  }

  /** A transaction whose witness signs a DIFFERENT id, so its single witness is invalid. */
  private static Witnessing.TxWitnesses badlySignedTx(byte[] txId, int n) {
    byte[] seed = seedFor(n);
    byte[] vkey = Ed25519.derivePublicKey(seed);
    byte[] wrongSig = Ed25519.sign(seed, Blake2b.hash256(new byte[] {(byte) (n + 100)}));
    return new Witnessing.TxWitnesses(
        txWithId(txId), new WitnessSet(List.of(new WitnessSet.VkeyWitness(vkey, wrongSig))));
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
    assertTrue(Witnessing.vkeyWitnessesValid(txWithId(new byte[32]), new WitnessSet(List.of())));
  }

  // --- batch verification (T2): all of a block's witnesses verified together (in parallel) -----

  @Test
  void batchAcceptsManyValidTransactions() {
    List<Witnessing.TxWitnesses> batch = new ArrayList<>();
    for (int i = 1; i <= 8; i++) {
      batch.add(signedTx(Blake2b.hash256(new byte[] {(byte) i}), i));
    }
    assertTrue(Witnessing.allVkeyWitnessesValid(batch));
  }

  @Test
  void batchRejectsWhenAnyWitnessInvalid() {
    List<Witnessing.TxWitnesses> batch = new ArrayList<>();
    for (int i = 1; i <= 8; i++) {
      batch.add(signedTx(Blake2b.hash256(new byte[] {(byte) i}), i));
    }
    batch.add(badlySignedTx(Blake2b.hash256(new byte[] {99}), 3)); // one bad witness fails the lot
    assertFalse(Witnessing.allVkeyWitnessesValid(batch));
  }

  @Test
  void emptyBatchAndWitnesslessTxAreVacuouslyValid() {
    assertTrue(Witnessing.allVkeyWitnessesValid(List.of()));
    assertTrue(
        Witnessing.allVkeyWitnessesValid(
            List.of(
                new Witnessing.TxWitnesses(txWithId(new byte[32]), new WitnessSet(List.of())))));
  }

  @Test
  void batchEqualsThePerTransactionConjunction() {
    // The batch result must be exactly AND over each tx's per-tx vkeyWitnessesValid — including
    // when one tx is invalid, so the parallel path is provably behaviour-identical to the serial.
    List<Witnessing.TxWitnesses> batch = new ArrayList<>();
    batch.add(signedTx(Blake2b.hash256(new byte[] {1}), 1));
    batch.add(signedTx(Blake2b.hash256(new byte[] {2}), 2));
    batch.add(badlySignedTx(Blake2b.hash256(new byte[] {3}), 3));

    boolean perTx = true;
    for (Witnessing.TxWitnesses w : batch) {
      perTx &= Witnessing.vkeyWitnessesValid(w.tx(), w.witnessSet());
    }
    assertFalse(perTx); // the conjunction is false (one tx is invalid)…
    assertFalse(Witnessing.allVkeyWitnessesValid(batch)); // …and the batch agrees

    batch.remove(2); // drop the invalid one — now all valid
    boolean perTxAllValid = true;
    for (Witnessing.TxWitnesses w : batch) {
      perTxAllValid &= Witnessing.vkeyWitnessesValid(w.tx(), w.witnessSet());
    }
    assertTrue(perTxAllValid);
    assertTrue(Witnessing.allVkeyWitnessesValid(batch));
  }
}
