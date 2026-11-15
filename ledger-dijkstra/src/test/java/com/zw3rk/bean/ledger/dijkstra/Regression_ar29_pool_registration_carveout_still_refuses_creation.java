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
package com.zw3rk.bean.ledger.dijkstra;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * BEAN-AR-20260818-29 — a pool registration must not disable ADA conservation for the whole
 * hierarchy.
 *
 * <p>{@code requireAggregateConservation} returned early — checking NOTHING — as soon as any level
 * carried a pool registration, because a first-time registration's deposit depends on
 * registered-pool state this validator does not track. That is more than the uncertainty requires:
 * {@code producedBig} omits pool deposits entirely, so the true produced is
 * {@code produced + k * poolDeposit} for some {@code k >= 0}, and conservation therefore implies
 * {@code consumed - produced = k * poolDeposit >= 0} whatever {@code k} is.
 *
 * <p>So {@code consumed >= produced} holds for every legitimate hierarchy — it cannot false-reject
 * the first-time registration the carve-out exists to protect — while still refusing outright fund
 * CREATION, which was previously unchecked here.
 */
final class Regression_ar29_pool_registration_carveout_still_refuses_creation {

  private static final byte[] SEED = filled(32, 0x42);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A minimal {@code pool_registration} certificate (cert array tag 3). */
  private static byte[] poolRegistrationCert(byte[] operatorKeyHash) {
    return new CborWriter()
        .writeArrayHeader(10)
        .writeUInt(3) // pool_registration
        // The operator IS a key hash, and a pool registration requires its vkey witness — so it has
        // to be the key this fixture signs with, or the tx is rejected for a missing witness long
        // before conservation is reached.
        .writeBytes(operatorKeyHash) // operator
        .writeBytes(filled(32, 0x72)) // vrf keyhash
        .writeUInt(0) // pledge
        .writeUInt(0) // cost
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeUInt(1) // margin 1/1
        .writeBytes(rewardAccount()) // reward account
        .writeTag(258)
        .writeArrayHeader(0) // pool owners
        .writeArrayHeader(0) // relays
        .writeNull() // pool metadata
        .toByteArray();
  }

  private static byte[] rewardAccount() {
    byte[] a = new byte[29];
    a[0] = (byte) 0xE0;
    Arrays.fill(a, 1, 29, (byte) 0x73);
    return a;
  }

  private static byte[] subTransactionBody(byte[] inputTxId, byte[] address, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(inputTxId)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static byte[] subTransaction(byte[] subBody, byte[] subWits) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(subBody)
        .writeEncoded(subWits)
        .writeNull()
        .toByteArray();
  }

  /** Parent body {0: inputs, 1: outputs, 2: fee, 4: certs (a pool reg), 23: sub_transactions}. */
  private static byte[] parentBodyWithPoolRegistration(
      byte[] inputTxId, byte[] address, long coin, long fee, byte[] subTx, byte[] operatorKeyHash) {
    return new CborWriter()
        .writeMapHeader(5)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(inputTxId)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(2)
        .writeUInt(fee)
        .writeUInt(4) // certificates
        .writeTag(258)
        .writeArrayHeader(1)
        .writeEncoded(poolRegistrationCert(operatorKeyHash))
        .writeUInt(23)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeEncoded(subTx)
        .toByteArray();
  }

  private static byte[] vkeyWitnessSet(byte[] vkey, byte[] bodyId) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(vkey)
        .writeBytes(Ed25519.sign(SEED, bodyId))
        .toByteArray();
  }

  private static byte[] standaloneTx(byte[] rawBody, byte[] rawWits) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(rawBody)
        .writeEncoded(rawWits)
        .writeNull()
        .toByteArray();
  }

  private static DijkstraLedgerValidator.UtxoView viewOf(Map<Transaction.Input, UtxoEntry> utxo) {
    return input -> Optional.ofNullable(utxo.get(input));
  }

  /** parentOut + fee + subOut against inputs of parentIn + subIn, with a pool reg on the parent. */
  private static ValidationException validateHierarchy(
      long parentIn, long subIn, long parentOut, long fee, long subOut, boolean expectThrow) {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    Credential payCred = Credential.keyHash(Blake2b.hash224(vkey));
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);
    byte[] parentInId = filled(32, 0xA1);
    byte[] subInId = filled(32, 0xB2);

    byte[] subBody = subTransactionBody(subInId, address, subOut);
    byte[] subTx = subTransaction(subBody, vkeyWitnessSet(vkey, Blake2b.hash256(subBody)));
    byte[] body =
        parentBodyWithPoolRegistration(
            parentInId, address, parentOut, fee, subTx, Blake2b.hash224(vkey));
    byte[] tx = standaloneTx(body, vkeyWitnessSet(vkey, Blake2b.hash256(body)));

    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(new Transaction.Input(parentInId, 0), new UtxoEntry(parentIn, payCred, MultiAsset.EMPTY));
    utxo.put(new Transaction.Input(subInId, 0), new UtxoEntry(subIn, payCred, MultiAsset.EMPTY));

    DijkstraLedgerValidator validator = new DijkstraLedgerValidator(viewOf(utxo));
    if (expectThrow) {
      return assertThrows(
          ValidationException.class, () -> validator.validate(DijkstraTx.decodeTransaction(tx)));
    }
    assertDoesNotThrow(() -> validator.validate(DijkstraTx.decodeTransaction(tx)));
    return null;
  }

  @Test
  void aHierarchyThatCREATESAdaIsRefusedEvenWithAPoolRegistration() {
    // consumed 1_500_000; produced 900_000 + 200_000 fee + 600_000 = 1_700_000. A pool deposit only
    // ADDS to produced, so no value of k can make this conserve — it is outright creation, and the
    // carve-out used to let it through unchecked.
    ValidationException e =
        validateHierarchy(1_000_000, 500_000, 900_000, 200_000, 600_000, true);
    assertTrue(
        e.getMessage().contains("aggregate value created"),
        "expected the creation guard to fire, was: " + e.getMessage());
  }

  @Test
  void aHierarchyLeavingRoomForAnUnknownPoolDepositIsStillAccepted() {
    // The whole reason the carve-out exists: consumed exceeds produced by 500_000, which is exactly
    // what an unknown first-time pool deposit looks like. This must NOT be rejected.
    validateHierarchy(1_000_000, 500_000, 500_000, 200_000, 300_000, false);
  }
}
