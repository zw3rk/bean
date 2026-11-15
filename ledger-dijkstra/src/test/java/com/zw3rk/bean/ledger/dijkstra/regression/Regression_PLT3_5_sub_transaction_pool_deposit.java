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
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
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
 * PLT3-5: {@code DijkstraLedgerValidator.requireAggregateConservation} prices the pool deposits of
 * every level — including sub-transactions — and enforces exact {@code consumed == produced}.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}: {@code Rules/Utxo.hs:402-409} judges the whole
 * batch with {@code validateValueNotConservedUTxO}, and {@code UTxO.hs:166-195} {@code produced}
 * adds one {@code poolDeposit} per newly registered pool of the batch. Before the fix any
 * sub-transaction {@code PoolRegister} forced {@code poolDepositsPriced = false}, so the aggregate
 * fell back to the {@code consumed >= produced} carve-out: a sub-transaction could register a new
 * pool without paying the 500 ADA deposit, or burn arbitrary excess ADA, and bean accepted what
 * {@code cardano-node} refuses.
 */
final class Regression_PLT3_5_sub_transaction_pool_deposit {

  private static final byte[] SEED = filled(32, 0x42);
  private static final byte[] SEED2 = filled(32, 0x43);
  private static final long POOL_DEPOSIT = 500_000_000L;
  private static final ProtocolParams PP = new ProtocolParams(0, 0, 2_000_000L, POOL_DEPOSIT);

  private static final long PARENT_IN = 2_000_000_000L;
  private static final long SUB_IN = 5_000_000L;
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

  /** A second pool operated by a second key, which must co-sign levels registering it. */
  private static byte[] otherPoolId() {
    return Blake2b.hash224(Ed25519.derivePublicKey(SEED2));
  }

  private static byte[] rewardAccount() {
    byte[] a = new byte[29];
    a[0] = (byte) 0xE0;
    Arrays.fill(a, 1, 29, (byte) 0x73);
    return a;
  }

  /**
   * A minimal {@code pool_registration} certificate (tag 3) for {@code pool}, mirroring {@code
   * Regression_c12_hierarchy_pool_registration_conserves_exactly}.
   */
  private static byte[] poolRegistrationCert(byte[] pool, long pledge) {
    return new CborWriter()
        .writeArrayHeader(10)
        .writeUInt(3)
        .writeBytes(pool) // operator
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

  private static byte[] subTransactionBody(
      byte[] inputTxId, byte[] address, long coin, byte[][] certs) {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(certs.length == 0 ? 2 : 3)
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
            .writeUInt(coin);
    if (certs.length != 0) {
      w.writeUInt(4).writeTag(258).writeArrayHeader(certs.length);
      for (byte[] cert : certs) {
        w.writeEncoded(cert);
      }
    }
    return w.toByteArray();
  }

  /** Parent body {0: inputs, 1: outputs, 2: fee, 23: sub_transactions}. */
  private static byte[] parentBody(byte[] inputTxId, byte[] address, long coin, byte[] subTx) {
    return new CborWriter()
        .writeMapHeader(4)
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
        .writeUInt(23)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeEncoded(subTx)
        .toByteArray();
  }

  private static byte[] vkeyWitnessSet(byte[] bodyId, byte[]... seeds) {
    CborWriter w = new CborWriter().writeMapHeader(1).writeUInt(0).writeArrayHeader(seeds.length);
    for (byte[] seed : seeds) {
      w.writeArrayHeader(2)
          .writeBytes(Ed25519.derivePublicKey(seed))
          .writeBytes(Ed25519.sign(seed, bodyId));
    }
    return w.toByteArray();
  }

  private static byte[] tx3(byte[] rawBody, byte[] rawWits) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(rawBody)
        .writeEncoded(rawWits)
        .writeNull()
        .toByteArray();
  }

  /**
   * A hierarchy whose sub-transaction carries {@code subCerts} and whose inputs exceed outputs and
   * fee by {@code surplus}: what is left to pay pool deposits with. The sub-transaction is judged
   * at {@link LeiosPrototype#W42}, the generation that folds sub-level certificates.
   */
  private static Runnable hierarchy(byte[][] subCerts, long surplus) {
    return hierarchy(CertState.EMPTY, subCerts, surplus, new byte[][] {SEED});
  }

  /** {@link #hierarchy(byte[][], long)} against {@code certState} as the registered-pool set. */
  private static Runnable hierarchy(CertState certState, byte[][] subCerts, long surplus) {
    return hierarchy(certState, subCerts, surplus, new byte[][] {SEED});
  }

  /**
   * {@link #hierarchy(CertState, byte[][], long)} with the sub-transaction co-signed by {@code
   * subSeeds} — one entry per key operating a registered pool.
   */
  private static Runnable hierarchy(
      CertState certState, byte[][] subCerts, long surplus, byte[][] subSeeds) {
    Credential payCred = Credential.keyHash(Blake2b.hash224(vkey()));
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);
    byte[] parentInId = filled(32, 0xA1);
    byte[] subInId = filled(32, 0xB2);

    long subOut = SUB_IN;
    long parentOut = PARENT_IN + SUB_IN - subOut - FEE - surplus;
    byte[] subBody = subTransactionBody(subInId, address, subOut, subCerts);
    byte[] subTx = tx3(subBody, vkeyWitnessSet(Blake2b.hash256(subBody), subSeeds));
    byte[] body = parentBody(parentInId, address, parentOut, subTx);
    byte[] tx = tx3(body, vkeyWitnessSet(Blake2b.hash256(body), SEED));

    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        new Transaction.Input(parentInId, 0), new UtxoEntry(PARENT_IN, payCred, MultiAsset.EMPTY));
    utxo.put(new Transaction.Input(subInId, 0), new UtxoEntry(SUB_IN, payCred, MultiAsset.EMPTY));

    DijkstraLedgerValidator validator =
        new DijkstraLedgerValidator(input -> Optional.ofNullable(utxo.get(input)), PP);
    validator.setCertState(certState);
    return () -> validator.validate(DijkstraTx.decodeTransaction(tx, LeiosPrototype.W42));
  }

  private static void assertNotConserved(byte[][] subCerts, long surplus, byte[][] subSeeds) {
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> hierarchy(CertState.EMPTY, subCerts, surplus, subSeeds).run());
    assertTrue(
        e.getMessage().contains("aggregate value not conserved"),
        "expected the conservation equality to fail, was: " + e.getMessage());
  }

  private static void assertNotConserved(byte[][] subCerts, long surplus) {
    assertNotConserved(subCerts, surplus, new byte[][] {SEED});
  }

  private static byte[][] subRegistersNewPool() {
    return new byte[][] {poolRegistrationCert(poolId(), 0)};
  }

  // ------------------------------------------------------------------ refused ----

  /**
   * (−) A sub-transaction that registers a new pool without paying the deposit is refused. Before
   * the fix the sub registration forced the {@code consumed >= produced} carve-out and this exact
   * hierarchy was accepted with a free registration.
   */
  @Test
  void anUnpaidSubTransactionRegistrationIsRefused() {
    assertNotConserved(subRegistersNewPool(), 0);
  }

  /**
   * (−) A sub-transaction registration that overpays by one lovelace is refused: conservation is
   * exact, not a lower bound. Before the fix the carve-out accepted any surplus.
   */
  @Test
  void anOverpayingSubTransactionRegistrationIsRefused() {
    assertNotConserved(subRegistersNewPool(), POOL_DEPOSIT + 1);
  }

  /**
   * (−) A sub-transaction registration that underpays by one lovelace is refused. Before the fix
   * the carve-out accepted any surplus, including this shortfall.
   */
  @Test
  void anUnderpayingSubTransactionRegistrationIsRefused() {
    assertNotConserved(subRegistersNewPool(), POOL_DEPOSIT - 1);
  }

  // ------------------------------------------------------------------ accepted ----

  /**
   * (+) A sub-transaction registration that pays exactly one deposit is accepted — here and on
   * {@code cardano-node}. This passed before the fix too (the carve-out accepts every surplus).
   */
  @Test
  void anExactlyPaidSubTransactionRegistrationIsAccepted() {
    assertDoesNotThrow(() -> hierarchy(subRegistersNewPool(), POOL_DEPOSIT).run());
  }

  /**
   * (+) A pool first registered by the sub-transaction counts as a re-registration later in the
   * batch: registering a second, distinct pool still costs exactly one more deposit.
   */
  @Test
  void aSecondDistinctPoolCostsExactlyOneMoreDeposit() {
    byte[][] twoPools =
        new byte[][] {poolRegistrationCert(poolId(), 0), poolRegistrationCert(otherPoolId(), 1)};
    byte[][] bothOperators = new byte[][] {SEED, SEED2};
    assertDoesNotThrow(
        () -> hierarchy(CertState.EMPTY, twoPools, 2 * POOL_DEPOSIT, bothOperators).run());
    assertNotConserved(twoPools, POOL_DEPOSIT, bothOperators);
  }

  /** The pool ids this test registers, as {@link CertState} keys them. */
  private static String poolHex(byte[] pool) {
    return HexFormat.of().formatHex(pool);
  }

  /** (+) Two sub certificates for one new pool pay a single deposit. */
  @Test
  void twoSubCertificatesForOneNewPoolPayOneDeposit() {
    byte[][] twoCertsOnePool =
        new byte[][] {poolRegistrationCert(poolId(), 0), poolRegistrationCert(poolId(), 1)};
    assertDoesNotThrow(() -> hierarchy(twoCertsOnePool, POOL_DEPOSIT).run());
    assertNotConserved(twoCertsOnePool, 0);
  }

  /** (+) A sub-transaction re-registration of an already registered pool pays nothing. */
  @Test
  void aSubRegistrationOfARegisteredPoolPaysNothing() {
    CertState registered = CertState.EMPTY.registerPool(poolHex(poolId()), POOL_DEPOSIT);
    assertDoesNotThrow(() -> hierarchy(registered, subRegistersNewPool(), 0).run());
  }
}
