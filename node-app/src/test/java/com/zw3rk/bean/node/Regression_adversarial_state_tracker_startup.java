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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** Producer startup must not silently run full validation without its mutable parent state. */
final class Regression_adversarial_state_tracker_startup {

  private static final long POOL_DEPOSIT = 500_000_000L;

  @Test
  void fullValidationProducerFailsExplicitlyWhenARequiredTrackerIsUnavailable() {
    IllegalStateException unavailable =
        assertThrows(
            IllegalStateException.class,
            () ->
                FullNodeMain.requireProducerValidationStateSource(
                    true, true, false, "certificate/reward ledger state"));

    assertTrue(unavailable.getMessage().contains("certificate/reward ledger state"));
  }

  @Test
  void followOnlyMonitorAndRelaxedProducerRemainLiveWithoutTrackers() {
    assertDoesNotThrow(
        () ->
            FullNodeMain.requireProducerValidationStateSource(
                false, true, false, "governance state"));
    assertDoesNotThrow(
        () ->
            FullNodeMain.requireProducerValidationStateSource(
                true, false, false, "governance state"));
  }

  /**
   * The boot step that arms the certificate rules, driven with real collaborators. Its order is
   * construct, require availability, wire the source, then arm: the require must refuse before
   * anything is published or armed, and the source must be wired before the arm, because arming
   * re-validates every held transaction against the source.
   */
  @Test
  void availableTrackerPreservesFullValidationProducerLivenessAndRealWiringOrder() {
    assertDoesNotThrow(
        () ->
            FullNodeMain.requireProducerValidationStateSource(
                true, true, true, "governance state"));

    // (−) require BEFORE wire and arm: a missing tracker refuses the boot with nothing armed.
    for (boolean ledgerMissing : new boolean[] {true, false}) {
      Transaction.Input in = input(1);
      Mempool mempool = fullValidationMempool(in);
      AtomicReference<LedgerStateTracker> treasury = new AtomicReference<>();
      AtomicReference<LedgerStateTracker> sigma = new AtomicReference<>();
      IllegalStateException refused =
          assertThrows(
              IllegalStateException.class,
              () ->
                  StatefulValidationWiring.armLedgerStateSources(
                      true,
                      mempool,
                      ledgerMissing ? null : new LedgerStateTracker(),
                      ledgerMissing ? new GovernanceTracker() : null,
                      null,
                      treasury,
                      sigma));
      assertTrue(
          refused
              .getMessage()
              .contains(ledgerMissing ? "certificate/reward ledger state" : "governance state"),
          refused.getMessage());
      assertFalse(
          mempool.forgeValidationState().certStateRequired(),
          "the require refuses before the certificate rule is armed");
      assertNull(mempool.forgeValidationState().certState(), "and before its source is wired");
      assertNull(treasury.get(), "and before the tracker is published to the treasury holder");
      assertNull(sigma.get(), "and before it is published to the σ census");
    }

    // (+) wire BEFORE arm: a registration already held when the rule is armed stays live. Arming
    // re-validates the held transactions; armed first, the missing source would fail it closed.
    Transaction.Input in = input(2);
    Mempool mempool = fullValidationMempool(in);
    assertTrue(mempool.add(MempoolTxs.signedOf(registration(2, in))));
    LedgerStateTracker ledger = new LedgerStateTracker();
    AtomicReference<LedgerStateTracker> treasury = new AtomicReference<>();
    AtomicReference<LedgerStateTracker> sigma = new AtomicReference<>();

    StatefulValidationWiring.armLedgerStateSources(
        true, mempool, ledger, new GovernanceTracker(), null, treasury, sigma);

    assertTrue(mempool.forgeValidationState().certStateRequired(), "the rule is armed");
    assertEquals(
        1, mempool.snapshot().size(), "the held registration survived the arm's re-validation");
    assertSame(ledger, treasury.get(), "the tracker is published to the treasury holder");
    assertSame(ledger, sigma.get(), "and to the σ census");

    // Control: the check above has teeth. Armed before its source, the same held registration
    // fails closed and is dropped.
    Transaction.Input controlIn = input(3);
    Mempool armedFirst = fullValidationMempool(controlIn);
    assertTrue(armedFirst.add(MempoolTxs.signedOf(registration(3, controlIn))));
    armedFirst.requireCertState();
    assertTrue(armedFirst.snapshot().isEmpty(), "armed before its source, the tx is dropped");
  }

  private static Mempool fullValidationMempool(Transaction.Input in) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    tip.put(in, UtxoEntry.ofCoin(992_000_000L));
    return new Mempool(tip, new ProtocolParams(0, 0, 0, POOL_DEPOSIT, 0, 0), -1, 1 << 20);
  }

  /**
   * A pool registration whose operator is a test-ring key (its witness is real, HC29) and whose
   * reward account is the operator's own testnet account: HC29 encodes the certificate, and the
   * wire has no empty reward account.
   */
  private static Cert.PoolRegister poolRegistration(byte[] poolId) {
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE0;
    System.arraycopy(poolId, 0, rewardAccount, 1, 28);
    return new Cert.PoolRegister(
        poolId, new byte[32], null, 0L, 0L, 0.0, rewardAccount, List.of(), List.of());
  }

  /** A first pool registration paying the deposit: valid only once certificate state is read. */
  private static Transaction registration(int tag, Transaction.Input in) {
    Certificates certs =
        new Certificates(
            0,
            0,
            true,
            0,
            0,
            List.of(poolRegistration(MempoolTxs.keyHash(tag))));
    return new Transaction(
        Blake2b.hash256(new byte[] {(byte) tag}),
        List.of(in),
        List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.noCredential(), Transaction.Value.ada(490_000_000L))),
        2_000_000L,
        0,
        0,
        certs);
  }

  private static WitnessSet noWits() {
    return new WitnessSet(List.of());
  }

  private static Transaction.Input input(int tag) {
    return new Transaction.Input(filled(32, tag), 0);
  }

  private static byte[] filled(int n, int value) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) value);
    return out;
  }
}
