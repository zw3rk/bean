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

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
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
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * SOAK-F2: the POOL_VRF_DUPLICATE rule had a divergence counter but no judged counter, so a soak
 * report could not tell "judged nothing" from "judged and clean". The judged count is one per
 * {@code PoolRegister} certificate that passed the source / major / empty guards, the same pattern
 * as {@link MonitoredRule#POOL_MIN_COST}.
 *
 * <p>(+) a registration is counted, clean or duplicate, one per certificate. (-) nothing is counted
 * without the ownership source, below the threshold major, with no certificates, or for a chain
 * invalid transaction (no CERTS rule runs).
 */
final class Regression_soakf2_pool_vrf_judged_count {

  private static final long POOL_DEPOSIT = 500_000_000L;
  private static final ProtocolParams PP = new ProtocolParams(0, 0, 0, POOL_DEPOSIT, 0, 0);
  private static final byte[] POOL_A = filled(28, 0x11);
  private static final byte[] POOL_B = filled(28, 0x22);
  private static final byte[] POOL_C = filled(28, 0x23);
  private static final byte[] VRF_SHARED = filled(32, 0xAA);
  private static final byte[] VRF_B = filled(32, 0xBB);
  private static final byte[] VRF_C = filled(32, 0xCC);

  /** Collateral, so a chain-invalid ({@code is_valid = false}) transaction can be applied. */
  private static final Transaction.Input COLLATERAL = new Transaction.Input(filled(32, 0x02), 0);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static LedgerState ledgerWithPoolARegistered() {
    LedgerState ls = new LedgerState();
    PoolParameters params =
        new PoolParameters(0L, 0L, Ratio.ZERO, Credential.keyHash(filled(28, 0x33)), List.of());
    ls.applyStakeCerts(
        new StakeDelegationCerts.TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(new StakeDelegationCerts.PoolRegistration(POOL_A, VRF_SHARED, params)),
            List.of()));
    return ls;
  }

  /** One tx registering every (pool, vrf) pair: in 5 000 == out + fee 2 + a deposit per cert. */
  private static Transaction registerTx(int fill, byte[]... poolAndVrfPairs) {
    List<Cert> certs = new java.util.ArrayList<>();
    for (int i = 0; i < poolAndVrfPairs.length; i += 2) {
      certs.add(new Cert.PoolRegister(poolAndVrfPairs[i], poolAndVrfPairs[i + 1]));
    }
    int n = certs.size();
    Transaction.Input spent = new Transaction.Input(filled(32, fill), 0);
    long out = 5_000_000_000L - 2_000_000L - n * POOL_DEPOSIT;
    return new Transaction(
        filled(32, 0x40 + fill),
        List.of(spent),
        List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(out))),
        2_000_000,
        0,
        0,
        new Certificates(0, 0, true, 0, 0, certs),
        new Transaction.Collateral(List.of(COLLATERAL), null, 0));
  }

  private static LedgerValidator validator(Transaction tx, int major, boolean wireSource) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(tx.inputs().get(0), UtxoEntry.ofCoin(5_000_000_000L));
    utxo.put(COLLATERAL, UtxoEntry.ofCoin(5_000_000L));
    LedgerValidator v = new LedgerValidator(utxo, PP);
    v.setCertState(CertState.EMPTY);
    if (wireSource) {
      v.setPoolVrfKeyHashSource(ledgerWithPoolARegistered()::poolVrfKeyHashOwner);
    }
    v.setProtocolMajor(major);
    return v;
  }

  private static ConwayBlockBody.BlockTransaction block(Transaction tx, boolean valid) {
    return new ConwayBlockBody.BlockTransaction(
        tx, filled(20, 0), new WitnessSet(List.of()), filled(10, 0), null, valid);
  }

  /** (+) A clean registration is judged once and is not a divergence. */
  @Test
  void aCleanRegistrationIsJudgedOnce() {
    Transaction tx = registerTx(0x11, POOL_B, VRF_B);
    LedgerValidator v = validator(tx, 11, true);
    assertDoesNotThrow(() -> v.applyBlockTransaction(block(tx, true), 0L));
    assertEquals(1L, v.monitoredJudged(MonitoredRule.POOL_VRF_DUPLICATE));
    assertEquals(0L, v.monitoredDivergenceCount(MonitoredRule.POOL_VRF_DUPLICATE));
  }

  /** (+) A duplicate is judged once and is also a divergence. */
  @Test
  void aDuplicateIsJudgedAndCountedAsADivergence() {
    Transaction tx = registerTx(0x12, POOL_B, VRF_SHARED);
    LedgerValidator v = validator(tx, 11, true);
    assertDoesNotThrow(() -> v.applyBlockTransaction(block(tx, true), 0L));
    assertEquals(1L, v.monitoredJudged(MonitoredRule.POOL_VRF_DUPLICATE));
    assertEquals(1L, v.monitoredDivergenceCount(MonitoredRule.POOL_VRF_DUPLICATE));
  }

  /** (+) The count is per certificate, not per transaction. */
  @Test
  void theCountIsOnePerRegistrationCertificate() {
    Transaction tx = registerTx(0x13, POOL_B, VRF_B, POOL_C, VRF_C);
    LedgerValidator v = validator(tx, 12, true);
    assertDoesNotThrow(() -> v.applyBlockTransaction(block(tx, true), 0L));
    assertEquals(2L, v.monitoredJudged(MonitoredRule.POOL_VRF_DUPLICATE));
  }

  /** (-) Without the ownership source the rule is inert and judges nothing. */
  @Test
  void anAbsentSourceJudgesNothing() {
    Transaction tx = registerTx(0x14, POOL_B, VRF_SHARED);
    LedgerValidator v = validator(tx, 11, false);
    assertDoesNotThrow(() -> v.applyBlockTransaction(block(tx, true), 0L));
    assertEquals(0L, v.monitoredJudged(MonitoredRule.POOL_VRF_DUPLICATE));
    assertEquals(0L, v.monitoredDivergenceCount(MonitoredRule.POOL_VRF_DUPLICATE));
  }

  /** (-) Below the threshold major the rule does not bind and judges nothing. */
  @Test
  void aPreMajorJudgesNothing() {
    Transaction tx = registerTx(0x15, POOL_B, VRF_SHARED);
    LedgerValidator v = validator(tx, 10, true);
    assertDoesNotThrow(() -> v.applyBlockTransaction(block(tx, true), 0L));
    assertEquals(0L, v.monitoredJudged(MonitoredRule.POOL_VRF_DUPLICATE));
  }

  /** (-) A chain-invalid transaction runs no CERTS rule: its registration is not judged. */
  @Test
  void aChainInvalidTransactionJudgesNothing() {
    Transaction tx = registerTx(0x16, POOL_B, VRF_SHARED);
    LedgerValidator v = validator(tx, 11, true);
    assertDoesNotThrow(() -> v.applyBlockTransaction(block(tx, false), 0L));
    assertEquals(0L, v.monitoredJudged(MonitoredRule.POOL_VRF_DUPLICATE));
  }
}
