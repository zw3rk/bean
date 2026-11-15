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
package com.zw3rk.bean.ledger.dijkstra.regression;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/**
 * C13: the value of {@code starting_account_balance_intervals} (body key 27, {@code
 * prototype-2026w36}) is decoded when the transaction is validated, as key 26 is.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}: {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxBody.hs:454-461} decodes key 27 of a top-level
 * body with {@code decCBOR} of {@code AccountBalanceIntervals} and fails when the map is empty.
 * That type is {@code Map AccountAddress (AccountBalanceInterval era)} ({@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Scripts.hs:699-703}): a map with no repeated key,
 * each key an account address ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:938-955}), each value a bare coin or a
 * two-element record whose bounds are not both nil ({@code Scripts.hs:668-680}). A body whose key
 * 27 is anything else does not decode, so the transaction that carries it is no transaction.
 */
final class Regression_c13_starting_account_balance_intervals_are_decoded {

  private static final byte[] SEED = filled(32, 0x42);
  private static final byte[] INPUT_TX_ID = filled(32, 0xAB);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A reward account: header {@code 0xE0}, then a 28-byte key hash. */
  private static byte[] account(int fill) {
    byte[] a = filled(29, fill);
    a[0] = (byte) 0xE0;
    return a;
  }

  /**
   * A signed top-level transaction {0: inputs, 1: outputs, 2: fee, 27: value} that conserves, so
   * the only thing left to judge is the value of key 27.
   */
  private static DijkstraTx.DecodedTransaction txWithKey27(Consumer<CborWriter> value) {
    CborWriter body =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(INPUT_TX_ID)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00))
            .writeUInt(1)
            .writeUInt(1_000_000)
            .writeUInt(2)
            .writeUInt(170_000)
            .writeUInt(27);
    value.accept(body);
    byte[] rawBody = body.toByteArray();
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] wits =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(vkey)
            .writeBytes(Ed25519.sign(SEED, Blake2b.hash256(rawBody)))
            .toByteArray();
    byte[] tx =
        new CborWriter()
            .writeArrayHeader(3)
            .writeEncoded(rawBody)
            .writeEncoded(wits)
            .writeNull()
            .toByteArray();
    // The body decodes: key 27 is kept as one raw item. What is judged below is validation.
    return DijkstraTx.decodeTransaction(tx, LeiosPrototype.W42);
  }

  private static DijkstraLedgerValidator validator() {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        new Transaction.Input(INPUT_TX_ID, 0),
        new UtxoEntry(1_170_000, Credential.keyHash(Blake2b.hash224(vkey)), MultiAsset.EMPTY));
    return new DijkstraLedgerValidator(input -> Optional.ofNullable(utxo.get(input)));
  }

  private static void assertRefused(Consumer<CborWriter> value, String expected) {
    DijkstraTx.DecodedTransaction decoded = txWithKey27(value);
    assertTrue(decoded.body().startingAccountBalanceIntervals().isPresent());
    RuntimeException e = assertThrows(RuntimeException.class, () -> validator().validate(decoded));
    assertTrue(
        String.valueOf(e.getMessage()).contains(expected),
        "expected a refusal naming '" + expected + "', was: " + e);
  }

  // ------------------------------------------------------------------ refused ----

  @Test
  void anEmptyMapIsRefused() {
    // HC1 (Dijkstra-only keys): the body decoder itself refuses an empty key 27 now, as upstream's
    // failOnNull does at decode (TxBody.hs:454-461); before, only validation refused it.
    IllegalStateException e =
        assertThrows(IllegalStateException.class, () -> txWithKey27(w -> w.writeMapHeader(0)));
    assertTrue(String.valueOf(e.getMessage()).contains("non-empty"), String.valueOf(e));
  }

  @Test
  void aRepeatedAccountIsRefused() {
    assertRefused(
        w ->
            w.writeMapHeader(2)
                .writeBytes(account(0x11))
                .writeUInt(1)
                .writeBytes(account(0x11))
                .writeUInt(2),
        "duplicate");
  }

  @Test
  void aKeyThatIsACredentialIsRefused() {
    assertRefused(
        w ->
            w.writeMapHeader(1)
                .writeArrayHeader(2)
                .writeUInt(0)
                .writeBytes(filled(28, 0x11))
                .writeArrayHeader(2)
                .writeUInt(1)
                .writeNull(),
        "reward_account");
  }

  @Test
  void aKeyThatIsNoAccountAddressIsRefused() {
    assertRefused(w -> w.writeMapHeader(1).writeBytes(filled(28, 0xE0)).writeUInt(1), "29 bytes");
  }

  @Test
  void anIntervalWithBothBoundsNilIsRefused() {
    assertRefused(
        w ->
            w.writeMapHeader(1)
                .writeBytes(account(0x11))
                .writeArrayHeader(2)
                .writeNull()
                .writeNull(),
        "nil");
  }

  @Test
  void aValueThatIsNoMapIsRefused() {
    // A non-empty array reaches validation, which refuses it; an EMPTY array is refused by the
    // body decoder's emptiness rule already (HC1).
    DijkstraTx.DecodedTransaction decoded = txWithKey27(w -> w.writeArrayHeader(1).writeUInt(1));
    assertTrue(decoded.body().startingAccountBalanceIntervals().isPresent());
    assertThrows(RuntimeException.class, () -> validator().validate(decoded));
    assertThrows(IllegalStateException.class, () -> txWithKey27(w -> w.writeArrayHeader(0)));
  }

  // ---------------------------------------------------------- still accepted ----

  @Test
  void aWellFormedMapIsAccepted() {
    DijkstraTx.DecodedTransaction decoded =
        txWithKey27(
            w ->
                w.writeMapHeader(2)
                    .writeBytes(account(0x11))
                    .writeArrayHeader(2)
                    .writeUInt(1_000_000)
                    .writeNull()
                    .writeBytes(account(0x22))
                    .writeUInt(4_200_000));
    assertDoesNotThrow(() -> validator().validate(decoded));
  }
}
