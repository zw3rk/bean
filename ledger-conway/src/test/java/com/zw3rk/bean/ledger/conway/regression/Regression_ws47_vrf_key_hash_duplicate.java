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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * WS47: {@code VRFKeyHashAlreadyRegistered} (POOL Sum 6, cardano-ledger {@code a8202cd7f3} {@code
 * Shelley/Rules/Pool.hs:264-306}) — a pool registration reusing a VRF key already registered to a
 * DIFFERENT pool. Gated on protocol major 11 ({@code hardforkConwayDisallowDuplicatedVRFKeys},
 * {@code Shelley/Era.hs:262}: {@code pvMajor pv > natVersion @10}). Enforced at admission
 * unconditionally; the block path only counts and logs it ({@link MonitoredRule#POOL_VRF_DUPLICATE}),
 * matching every other newly-added rule pending soak evidence.
 *
 * <p>Pool A is already registered (in a real {@link LedgerState}, exercised through {@link
 * LedgerState#poolVrfKeyHashOwner} rather than a mock) with VRF {@code vrfA}. Pool B — a distinct,
 * new pool — then tries to register with that SAME VRF.
 */
final class Regression_ws47_vrf_key_hash_duplicate {

  private static final long POOL_DEPOSIT = 500_000_000L; // 500 ADA
  private static final ProtocolParams PP = new ProtocolParams(0, 0, 0, POOL_DEPOSIT, 0, 0);

  private static final byte[] POOL_A = filled(28, 0x11);
  private static final byte[] POOL_B = filled(28, 0x22);
  private static final byte[] VRF_SHARED = filled(32, 0xAA);
  private static final byte[] VRF_B = filled(32, 0xBB);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static PoolParameters poolParams() {
    return new PoolParameters(
        0L, 0L, Ratio.ZERO, Credential.keyHash(filled(28, 0x33)), List.of());
  }

  /** A real, followed {@link LedgerState} with pool A already registered under {@code VRF_SHARED}. */
  private static LedgerState ledgerWithPoolARegistered() {
    LedgerState ls = new LedgerState();
    ls.applyStakeCerts(
        new StakeDelegationCerts.TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(new StakeDelegationCerts.PoolRegistration(POOL_A, VRF_SHARED, poolParams())),
            List.of()));
    return ls;
  }

  private static Cert.PoolRegister register(byte[] poolId, byte[] vrf) {
    return new Cert.PoolRegister(poolId, vrf);
  }

  private static Transaction.Output output(long coin) {
    return new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(coin));
  }

  private static Map<Transaction.Input, UtxoEntry> utxoWith(Transaction.Input input, long coin) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(input, UtxoEntry.ofCoin(coin));
    return utxo;
  }

  /** Pool B registers with {@code vrf}; in 992 == out 490 + fee 2 + one poolDeposit 500. */
  private static Transaction registerPoolBTx(byte[] vrf, int fill) {
    Certificates certs = new Certificates(0, 0, true, 0, 0, List.of(register(POOL_B, vrf)));
    Transaction.Input spent = new Transaction.Input(filled(32, fill), 0);
    byte[] txId = filled(32, 0x40 + fill);
    return new Transaction(
        txId, List.of(spent), List.of(output(490_000_000)), 2_000_000, 0, 0, certs);
  }

  private static LedgerValidator validatorAt(int protocolMajor, Transaction tx) {
    LedgerValidator v = new LedgerValidator(utxoWith(tx.inputs().get(0), 992_000_000), PP);
    v.setCertState(CertState.EMPTY); // pool B is new to this (unrelated) projection too
    LedgerState ls = ledgerWithPoolARegistered();
    v.setPoolVrfKeyHashSource(ls::poolVrfKeyHashOwner);
    v.setProtocolMajor(protocolMajor);
    return v;
  }

  // ---- admission: enforced --------------------------------------------------------------------

  @Test
  void admissionRefusesADuplicateVrfAtTheThresholdMajor() {
    Transaction tx = registerPoolBTx(VRF_SHARED, 0x01);
    LedgerValidator v = validatorAt(11, tx);
    ValidationException rejected =
        assertThrows(
            ValidationException.class, () -> v.applyTransaction(tx, new WitnessSet(List.of())));
    // byte[]-bearing records compare by reference under the default equals, so pin the shape via
    // instanceof + field checks rather than record equality (Arrays.equals on the two fields).
    ConwayApplyTxErr.StakePoolVrfKeyAlreadyRegistered err =
        assertInstanceOf(
            ConwayApplyTxErr.StakePoolVrfKeyAlreadyRegistered.class,
            rejected.structuredError().orElseThrow());
    assertTrue(Arrays.equals(POOL_B, err.poolKeyHash()));
    assertTrue(Arrays.equals(VRF_SHARED, err.vrfKeyHash()));
    assertTrue(rejected.getMessage().contains("VRFKeyHashAlreadyRegistered"));
  }

  @Test
  void admissionRefusesADuplicateVrfAboveTheThresholdMajor() {
    Transaction tx = registerPoolBTx(VRF_SHARED, 0x02);
    LedgerValidator v = validatorAt(12, tx);
    assertThrows(
        ValidationException.class, () -> v.applyTransaction(tx, new WitnessSet(List.of())));
  }

  @Test
  void admissionAcceptsADuplicateVrfBelowTheThresholdMajor() {
    Transaction tx = registerPoolBTx(VRF_SHARED, 0x03);
    LedgerValidator v = validatorAt(10, tx);
    assertDoesNotThrow(() -> v.applyTransaction(tx, new WitnessSet(List.of())));
  }

  @Test
  void admissionAcceptsADistinctVrfAtOrAboveTheThreshold() {
    Transaction tx = registerPoolBTx(VRF_B, 0x04);
    LedgerValidator v = validatorAt(11, tx);
    assertDoesNotThrow(
        () -> v.applyTransaction(tx, new WitnessSet(List.of())),
        "pool B's own, unshared VRF is never a collision");
  }

  @Test
  void anUnwiredSourceIsNotAMismatch() {
    Transaction tx = registerPoolBTx(VRF_SHARED, 0x05);
    LedgerValidator v = validatorAt(11, tx);
    v.setPoolVrfKeyHashSource(null);
    assertDoesNotThrow(
        () -> v.applyTransaction(tx, new WitnessSet(List.of())),
        "no live source wired: fail-open, like every other optional context in this validator");
  }

  // ---- block path: counted, and rejected only when enforced ------------------------------------

  @Test
  void theBlockPathCountsAChainValidDuplicateAndAppliesTheTx() {
    Transaction tx = registerPoolBTx(VRF_SHARED, 0x06);
    LedgerValidator v = validatorAt(11, tx);
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(
            tx, filled(20, 0), new WitnessSet(List.of()), filled(10, 0), null, true);
    assertDoesNotThrow(() -> v.applyBlockTransaction(blockTx, 0L));
    assertEquals(1, v.monitoredDivergenceCount(MonitoredRule.POOL_VRF_DUPLICATE));
  }

  @Test
  void theBlockPathRejectsAChainValidDuplicateWhenEnforced() {
    Transaction tx = registerPoolBTx(VRF_SHARED, 0x07);
    LedgerValidator v = validatorAt(11, tx);
    v.setBlockEnforce(MonitoredRule.POOL_VRF_DUPLICATE, true);
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(
            tx, filled(20, 0), new WitnessSet(List.of()), filled(10, 0), null, true);
    assertThrows(ValidationException.class, () -> v.applyBlockTransaction(blockTx, 0L));
  }
}
