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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MempoolTxs;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** H-03: pool registrations never bypass ADA conservation because certificate state is absent. */
final class Regression_adversarial_h03_cert_state_validation {

  private static final long DEPOSIT = 500_000_000L;
  private static final ProtocolParams PP = new ProtocolParams(0, 0, 0, DEPOSIT, 0, 0);

  @Test
  void missingCertificateStateFailsClosedForPoolRegistration() {
    Transaction.Input in = input(1);
    Transaction invalid = registration(2, in, 990_000_000L);
    LedgerValidator validator = new LedgerValidator(tip(in), PP);
    validator.requireCertState();

    assertThrows(
        ValidationException.class,
        () -> validator.applyTransaction(invalid, new WitnessSet(List.of())),
        "an unwired validator must not preserve the old ADA-conservation carve-out");
  }

  @Test
  void wiredMempoolAdmitsAValidFirstRegistrationAndRejectsAnUnbalancedOne() {
    Transaction.Input validIn = input(3);
    Transaction.Input invalidIn = input(4);
    Map<Transaction.Input, UtxoEntry> tip = tip(validIn);
    tip.put(invalidIn, UtxoEntry.ofCoin(992_000_000L));
    Mempool mempool = new Mempool(tip, PP, -1, 1 << 20);
    mempool.setCertStateSource((credentials, pools) -> CertState.EMPTY);
    mempool.requireCertState();

    assertTrue(
        mempool.add(MempoolTxs.signedOf(registration(5, validIn, 490_000_000L))),
        "valid first registration remains live when the state is wired");
    assertFalse(
        mempool.add(MempoolTxs.signedOf(registration(6, invalidIn, 990_000_000L))),
        "a registration that omits its deposit is rejected");
  }

  @Test
  void incrementalRevalidationDropsRegistrationWhoseParentMembershipChanged() {
    Transaction.Input in = input(7);
    byte[] poolId = MempoolTxs.keyHash(0x71);
    AtomicReference<CertState> parent = new AtomicReference<>(CertState.EMPTY);
    Mempool mempool = new Mempool(tip(in), PP, -1, 1 << 20);
    mempool.setCertStateSource((credentials, pools) -> parent.get());
    mempool.requireCertState();

    assertTrue(
        mempool.add(MempoolTxs.signedOf(registration(7, in, poolId, 490_000_000L))),
        "a first registration paying the deposit is initially valid");

    parent.set(
        CertState.registeredPools(java.util.Set.of(java.util.HexFormat.of().formatHex(poolId))));
    mempool.revalidate();

    assertTrue(
        mempool.snapshot().isEmpty(),
        "after the chain registers the pool, the held tx overpays the now-zero deposit and must"
            + " drop");
  }

  @Test
  void incrementalRevalidationKeepsRegistrationWhenUnrelatedMembershipChanges() {
    Transaction.Input in = input(8);
    byte[] poolId = MempoolTxs.keyHash(0x72);
    AtomicReference<CertState> parent = new AtomicReference<>(CertState.EMPTY);
    Mempool mempool = new Mempool(tip(in), PP, -1, 1 << 20);
    mempool.setCertStateSource((credentials, pools) -> parent.get());
    mempool.requireCertState();

    assertTrue(mempool.add(MempoolTxs.signedOf(registration(8, in, poolId, 490_000_000L))));
    parent.set(CertState.registeredPools(java.util.Set.of("deadbeef")));
    mempool.revalidate();

    assertTrue(mempool.snapshot().size() == 1, "unrelated pool membership preserves liveness");
  }

  @Test
  void forgeSubsetRechecksPoolDepositSequence() {
    Transaction.Input firstIn = input(9);
    Transaction.Input reregistrationIn = input(10);
    byte[] poolId = MempoolTxs.keyHash(0x73);
    Map<Transaction.Input, UtxoEntry> tip = tip(firstIn);
    tip.put(reregistrationIn, UtxoEntry.ofCoin(992_000_000L));
    Mempool mempool = new Mempool(tip, PP, -1, 1 << 20);
    mempool.setCertStateSource((credentials, pools) -> CertState.EMPTY);
    mempool.requireCertState();
    Mempool.Tx first = MempoolTxs.signedOf(registration(9, firstIn, poolId, 490_000_000L));
    Mempool.Tx reregistration =
        MempoolTxs.signedOf(registration(10, reregistrationIn, poolId, 990_000_000L));

    assertTrue(mempool.add(first));
    assertTrue(mempool.add(reregistration));
    List<Mempool.Tx> held = mempool.snapshot();

    assertTrue(
        Mempool.retainForgeable(held, List.of(reregistration), null, mempool.forgeValidationState())
            .isEmpty(),
        "dropping the first registration makes the packed re-registration underpay its deposit");
    assertTrue(
        Mempool.retainForgeable(held, held, null, mempool.forgeValidationState()).size() == 2,
        "the complete valid registration sequence remains forgeable");
  }

  private static WitnessSet noWits() {
    return new WitnessSet(List.of());
  }

  private static Transaction registration(int tag, Transaction.Input in, long outputCoin) {
    return registration(tag, in, MempoolTxs.keyHash(tag), outputCoin);
  }

  private static Transaction registration(
      int tag, Transaction.Input in, byte[] poolId, long outputCoin) {
    Certificates certs = new Certificates(0, 0, true, 0, 0, List.of(poolRegistration(poolId)));
    return new Transaction(
        Blake2b.hash256(new byte[] {(byte) tag}),
        List.of(in),
        List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.noCredential(), Transaction.Value.ada(outputCoin))),
        2_000_000L,
        0,
        0,
        certs);
  }

  /**
   * A pool registration whose operator is a test-ring key (its witness is real, HC29) and whose
   * reward account is the operator's own testnet account: the certificate is encoded on the wire,
   * which has no empty reward account.
   */
  private static Cert.PoolRegister poolRegistration(byte[] poolId) {
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE0;
    System.arraycopy(poolId, 0, rewardAccount, 1, 28);
    return new Cert.PoolRegister(
        poolId, new byte[32], null, 0L, 0L, 0.0, rewardAccount, List.of(), List.of());
  }

  private static Transaction.Input input(int tag) {
    return new Transaction.Input(filled(32, tag), 0);
  }

  private static Map<Transaction.Input, UtxoEntry> tip(Transaction.Input in) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    tip.put(in, UtxoEntry.ofCoin(992_000_000L));
    return tip;
  }

  private static byte[] filled(int n, int value) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) value);
    return out;
  }
}
