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
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * C12: a pool registration on the parent of a sub-transaction hierarchy conserves ADA exactly.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}:
 *
 * <ul>
 *   <li>{@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxo.hs:402-409}: {@code
 *       validateValueNotConservedUTxO pp originalUtxo originalPState txBody}, an equality, judged
 *       against the pool set as it stood before the transaction;
 *   <li>{@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/UTxO.hs:115-128}: the produced side
 *       adds {@code getTotalDepositsTxCerts pp isRegPoolId batchTxCerts} once for the batch;
 *   <li>{@code eras/shelley/impl/src/Cardano/Ledger/Shelley/TxCert.hs:618-630}: that total charges
 *       {@code ppPoolDeposit} once per pool id that is neither registered already nor named by an
 *       earlier certificate of the same list ({@code numNewRegPoolCerts}).
 * </ul>
 *
 * <p>So the first registration of a pool pays the pool deposit, no more and no less, and a
 * registration of a pool that is already registered pays nothing. The validator is given the
 * registered-pool set and the deposit here, as the Leios closure gate gives them; without them it
 * cannot price a registration and keeps the lower bound of {@code
 * Regression_ar29_pool_registration_carveout_still_refuses_creation}.
 */
final class Regression_c12_hierarchy_pool_registration_conserves_exactly {

  private static final byte[] SEED = filled(32, 0x42);
  private static final long POOL_DEPOSIT = 500_000_000L;
  private static final ProtocolParams PP = new ProtocolParams(0, 0, 2_000_000L, POOL_DEPOSIT);

  private static final long PARENT_IN = 2_000_000_000L;
  private static final long SUB_IN = 5_000_000L;
  private static final long SUB_OUT = 5_000_000L;
  private static final long FEE = 200_000L;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] vkey() {
    return Ed25519.derivePublicKey(SEED);
  }

  /** The pool id: the operator's key hash, which is also the key every level signs with. */
  private static byte[] poolId() {
    return Blake2b.hash224(vkey());
  }

  private static byte[] rewardAccount() {
    byte[] a = new byte[29];
    a[0] = (byte) 0xE0;
    Arrays.fill(a, 1, 29, (byte) 0x73);
    return a;
  }

  /**
   * A minimal {@code pool_registration} certificate (tag 3) for {@link #poolId()}. The pledge tells
   * two certificates of one body apart: the certificates are a set, so two equal ones do not
   * decode.
   */
  private static byte[] poolRegistrationCert(long pledge) {
    return new CborWriter()
        .writeArrayHeader(10)
        .writeUInt(3)
        .writeBytes(poolId()) // operator
        .writeBytes(filled(32, 0x72)) // vrf key hash
        .writeUInt(pledge)
        .writeUInt(0) // cost
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeUInt(1) // margin 1/1
        .writeBytes(rewardAccount())
        .writeTag(258)
        .writeArrayHeader(0) // owners
        .writeArrayHeader(0) // relays
        .writeNull() // metadata
        .toByteArray();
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

  /** Parent body {0: inputs, 1: outputs, 2: fee, 4: certificates, 23: sub_transactions}. */
  private static byte[] parentBody(
      byte[] inputTxId, byte[] address, long coin, int registrations, byte[] subTx) {
    CborWriter w =
        new CborWriter()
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
            .writeUInt(FEE)
            .writeUInt(4)
            .writeTag(258)
            .writeArrayHeader(registrations);
    for (int i = 0; i < registrations; i++) {
      w.writeEncoded(poolRegistrationCert(i));
    }
    return w.writeUInt(23).writeTag(258).writeArrayHeader(1).writeEncoded(subTx).toByteArray();
  }

  private static byte[] vkeyWitnessSet(byte[] bodyId) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(vkey())
        .writeBytes(Ed25519.sign(SEED, bodyId))
        .toByteArray();
  }

  private static byte[] tx3(byte[] rawBody, byte[] rawWits) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(rawBody)
        .writeEncoded(rawWits)
        .writeNull()
        .toByteArray();
  }

  private static CertState poolAlreadyRegistered() {
    return CertState.EMPTY.registerPool(HexFormat.of().formatHex(poolId()), POOL_DEPOSIT);
  }

  /**
   * A hierarchy whose parent carries {@code registrations} certificates for the one pool and whose
   * inputs exceed its outputs and fee by {@code surplus}: what is left to pay pool deposits with.
   */
  private static Runnable hierarchy(CertState certState, int registrations, long surplus) {
    Credential payCred = Credential.keyHash(Blake2b.hash224(vkey()));
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);
    byte[] parentInId = filled(32, 0xA1);
    byte[] subInId = filled(32, 0xB2);

    byte[] subBody = subTransactionBody(subInId, address, SUB_OUT);
    byte[] subTx = tx3(subBody, vkeyWitnessSet(Blake2b.hash256(subBody)));
    long parentOut = PARENT_IN + SUB_IN - SUB_OUT - FEE - surplus;
    byte[] body = parentBody(parentInId, address, parentOut, registrations, subTx);
    byte[] tx = tx3(body, vkeyWitnessSet(Blake2b.hash256(body)));

    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        new Transaction.Input(parentInId, 0), new UtxoEntry(PARENT_IN, payCred, MultiAsset.EMPTY));
    utxo.put(new Transaction.Input(subInId, 0), new UtxoEntry(SUB_IN, payCred, MultiAsset.EMPTY));

    DijkstraLedgerValidator validator =
        new DijkstraLedgerValidator(input -> Optional.ofNullable(utxo.get(input)), PP);
    validator.setCertState(certState);
    return () -> validator.validate(DijkstraTx.decodeTransaction(tx));
  }

  private static void assertNotConserved(CertState certState, int registrations, long surplus) {
    ValidationException e =
        assertThrows(
            ValidationException.class, () -> hierarchy(certState, registrations, surplus).run());
    assertTrue(
        e.getMessage().contains("aggregate value not conserved"),
        "expected the conservation equality to fail, was: " + e.getMessage());
  }

  // ------------------------------------------------------------------ refused ----

  @Test
  void aFirstRegistrationPayingOneLovelaceMoreThanTheDepositIsRefused() {
    assertNotConserved(CertState.EMPTY, 1, POOL_DEPOSIT + 1);
  }

  @Test
  void aFirstRegistrationPayingOneLovelaceLessThanTheDepositIsRefused() {
    assertNotConserved(CertState.EMPTY, 1, POOL_DEPOSIT - 1);
  }

  @Test
  void aFirstRegistrationPayingTwoDepositsIsRefused() {
    assertNotConserved(CertState.EMPTY, 1, 2 * POOL_DEPOSIT);
  }

  @Test
  void aRegistrationOfARegisteredPoolPayingADepositIsRefused() {
    assertNotConserved(poolAlreadyRegistered(), 1, POOL_DEPOSIT);
  }

  @Test
  void twoCertificatesForOneNewPoolPayingTwoDepositsAreRefused() {
    assertNotConserved(CertState.EMPTY, 2, 2 * POOL_DEPOSIT);
  }

  // ---------------------------------------------------------- still accepted ----

  @Test
  void aFirstRegistrationPayingExactlyTheDepositIsAccepted() {
    assertDoesNotThrow(() -> hierarchy(CertState.EMPTY, 1, POOL_DEPOSIT).run());
  }

  @Test
  void aRegistrationOfARegisteredPoolPayingNothingIsAccepted() {
    assertDoesNotThrow(() -> hierarchy(poolAlreadyRegistered(), 1, 0).run());
  }

  @Test
  void twoCertificatesForOneNewPoolPayOneDeposit() {
    assertDoesNotThrow(() -> hierarchy(CertState.EMPTY, 2, POOL_DEPOSIT).run());
  }
}
