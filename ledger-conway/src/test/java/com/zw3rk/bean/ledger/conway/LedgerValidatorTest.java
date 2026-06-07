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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Forward application: inputs-exist + witness checks, then UTxO update. */
final class LedgerValidatorTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] seed() {
    byte[] s = new byte[32];
    Arrays.fill(s, (byte) 0x42);
    return s;
  }

  @Test
  void appliesValidTransaction() {
    byte[] seed = seed();
    byte[] vkey = Ed25519.derivePublicKey(seed);
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    Set<Transaction.Input> utxo = new HashSet<>();
    utxo.add(spent);
    LedgerValidator validator = new LedgerValidator(utxo);

    byte[] txId = Blake2b.hash256(new byte[] {7});
    Transaction tx =
        new Transaction(
            txId,
            List.of(spent),
            List.of(new Transaction.Output(filled(29, 0x00), Transaction.Value.ada(1_000_000))),
            170_000);
    WitnessSet ws =
        new WitnessSet(List.of(new WitnessSet.VkeyWitness(vkey, Ed25519.sign(seed, txId))));

    validator.applyTransaction(tx, ws);
    assertFalse(validator.contains(spent), "spent input must be removed");
    assertTrue(validator.contains(new Transaction.Input(txId, 0)), "new output must be added");
  }

  @Test
  void rejectsMissingInput() {
    LedgerValidator validator = new LedgerValidator(new HashSet<>());
    Transaction tx =
        new Transaction(
            Blake2b.hash256(new byte[] {1}),
            List.of(new Transaction.Input(filled(32, 0x09), 0)),
            List.of(),
            0);
    assertThrows(
        ValidationException.class,
        () -> validator.applyTransaction(tx, new WitnessSet(List.of())));
  }

  @Test
  void rejectsInvalidWitness() {
    byte[] seed = seed();
    byte[] vkey = Ed25519.derivePublicKey(seed);
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    Set<Transaction.Input> utxo = new HashSet<>();
    utxo.add(spent);
    LedgerValidator validator = new LedgerValidator(utxo);

    byte[] txId = Blake2b.hash256(new byte[] {7});
    Transaction tx = new Transaction(txId, List.of(spent), List.of(), 0);
    // Signature over a different id.
    byte[] wrongSig = Ed25519.sign(seed, Blake2b.hash256(new byte[] {8}));
    WitnessSet ws = new WitnessSet(List.of(new WitnessSet.VkeyWitness(vkey, wrongSig)));

    assertThrows(ValidationException.class, () -> validator.applyTransaction(tx, ws));
    assertTrue(validator.contains(spent), "a rejected tx must not mutate the UTxO");
  }

  @Test
  void enforcesMinFee() {
    ProtocolParams pp = new ProtocolParams(44, 155_381);
    byte[] seed = seed();
    byte[] vkey = Ed25519.derivePublicKey(seed);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    Transaction.Input in = new Transaction.Input(filled(32, 0x01), 0);
    WitnessSet ws =
        new WitnessSet(List.of(new WitnessSet.VkeyWitness(vkey, Ed25519.sign(seed, txId))));
    byte[] body = filled(100, 0x00);
    byte[] wits = filled(40, 0x00);
    // tx size = 1 (array head) + 100 + 40 + 1 + 1 = 143 => min-fee = 143*44 + 155381 = 161_673.

    Transaction adequate = new Transaction(txId, List.of(in), List.of(), 200_000);
    Set<Transaction.Input> utxo = new HashSet<>(List.of(in));
    new LedgerValidator(utxo, pp)
        .applyBlockTransaction(
            new ConwayBlockBody.BlockTransaction(adequate, body, ws, wits, null, true));

    Transaction underpaid = new Transaction(txId, List.of(in), List.of(), 1_000);
    Set<Transaction.Input> utxo2 = new HashSet<>(List.of(in));
    assertThrows(
        ValidationException.class,
        () ->
            new LedgerValidator(utxo2, pp)
                .applyBlockTransaction(
                    new ConwayBlockBody.BlockTransaction(underpaid, body, ws, wits, null, true)));
  }
}
