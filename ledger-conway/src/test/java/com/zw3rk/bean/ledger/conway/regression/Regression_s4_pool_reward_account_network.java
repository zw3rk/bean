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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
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
 * S4: a pool registration whose reward account is on another network is refused with {@code
 * WrongNetworkPOOL}.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}, {@code eras/shelley/impl/src/Cardano/Ledger/
 * Shelley/Rules/Pool.hs:229-242}: for {@code RegPool}, {@code when
 * (hardforkAlonzoValidatePoolAccountAddressNetID pv)} the network of {@code sppAccountAddress} must
 * equal the node's, else {@code WrongNetworkPOOL (Mismatch supplied expected) sppId}. The gate is
 * {@code pvMajor pv > 4} ({@code Shelley/Era.hs:248-251}): Shelley, Allegra and Mary did not check
 * it. POOL runs under CERTS, which LEDGER runs only for a phase-2-valid transaction ({@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:377}), so the rule does not bind on an
 * {@code is_valid = false} transaction.
 *
 * <p>bean's network rule read output addresses, withdrawal accounts and the collateral return, and
 * never a certificate.
 */
final class Regression_s4_pool_reward_account_network {

  private static final int MAINNET = 1;
  private static final int TESTNET = 0;
  private static final long SLOT = 500L * 86_400 + 17;
  private static final long FUNDED = 10_000_000L;

  private static final Transaction.Input SPENT = input(0x01);
  private static final Transaction.Input COLLATERAL = input(0x02);
  private static final byte[] POOL_ID = filled(28, 0xA7);

  /** A reward account: header byte ‖ 28-byte stake credential hash. */
  private static byte[] account(int header) {
    byte[] account = filled(29, 0x33);
    account[0] = (byte) header;
    return account;
  }

  private static Certificates registering(byte[] rewardAccount) {
    return new Certificates(
        0,
        0,
        true,
        0,
        0,
        List.of(
            new Cert.PoolRegister(
                POOL_ID, filled(32, 0x44), null, 0, 0, 0.0, rewardAccount, List.of(), List.of())));
  }

  // ---- the defect ---------------------------------------------------------------------------

  /** (−) A followed, phase-2-valid transaction: a testnet reward account on mainnet. */
  @Test
  void aChainValidRegistrationWithAnotherNetworksRewardAccountIsRefused() {
    LedgerValidator validator = validator(MAINNET);
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> validator.applyBlockTransaction(blockTx(MAINNET, account(0xE0), true), SLOT));
    ConwayApplyTxErr.WrongNetworkPool failure =
        assertInstanceOf(
            ConwayApplyTxErr.WrongNetworkPool.class,
            refused.structuredError().orElse(null),
            refused.getMessage());
    assertEquals(MAINNET, failure.expectedNetId());
    assertEquals(TESTNET, failure.suppliedNetId());
    assertArrayEquals(POOL_ID, failure.poolKeyHash());
    assertTrue(validator.contains(SPENT), "a refused registration spends nothing");
  }

  /** (−) Mempool admission, both directions, key and script accounts. */
  @Test
  void admissionRefusesARegistrationWithAnotherNetworksRewardAccount() {
    for (int[] c :
        new int[][] {{MAINNET, 0xE0}, {MAINNET, 0xF0}, {TESTNET, 0xE1}, {TESTNET, 0xF1}}) {
      LedgerValidator validator = validator(c[0]);
      ValidationException refused =
          assertThrows(
              ValidationException.class,
              () ->
                  validator.applyTransaction(
                      tx(c[0], account(c[1]), false), new WitnessSet(List.of())),
              "network " + c[0] + ", account header " + Integer.toHexString(c[1]));
      assertInstanceOf(
          ConwayApplyTxErr.WrongNetworkPool.class,
          refused.structuredError().orElse(null),
          refused.getMessage());
    }
  }

  /** (−) The rule binds from protocol major 5 ({@code pvMajor pv > 4}). */
  @Test
  void theRuleBindsFromProtocolMajorFive() {
    LedgerValidator validator = validator(MAINNET);
    validator.setProtocolMajor(5);
    assertThrows(
        ValidationException.class,
        () -> validator.applyBlockTransaction(blockTx(MAINNET, account(0xE0), true), SLOT));
  }

  // ---- the valid neighbours -----------------------------------------------------------------

  /** (+) A reward account on the node's network registers, on both paths. */
  @Test
  void aRegistrationWithThisNetworksRewardAccountIsAccepted() {
    for (int[] c :
        new int[][] {{MAINNET, 0xE1}, {MAINNET, 0xF1}, {TESTNET, 0xE0}, {TESTNET, 0xF0}}) {
      LedgerValidator followed = validator(c[0]);
      assertDoesNotThrow(
          () -> followed.applyBlockTransaction(blockTx(c[0], account(c[1]), true), SLOT));
      assertFalse(followed.contains(SPENT), "the registration is applied");

      LedgerValidator admitting = validator(c[0]);
      assertDoesNotThrow(
          () ->
              admitting.applyTransaction(
                  tx(c[0], account(c[1]), false), new WitnessSet(List.of())));
      assertFalse(admitting.contains(SPENT), "the registration is admitted");
    }
  }

  /**
   * (+) Up to protocol major 4 the rule is off: a Shelley, Allegra or Mary block that registers a
   * pool with another network's reward account is one every stock node adopted.
   */
  @Test
  void beforeProtocolMajorFiveTheRegistrationIsAccepted() {
    for (int major : new int[] {2, 3, 4}) {
      LedgerValidator followed = validator(MAINNET);
      followed.setProtocolMajor(major);
      assertDoesNotThrow(
          () -> followed.applyBlockTransaction(blockTx(MAINNET, account(0xE0), true), SLOT),
          "protocol major " + major);

      LedgerValidator admitting = validator(MAINNET);
      admitting.setProtocolMajor(major);
      assertDoesNotThrow(
          () ->
              admitting.applyTransaction(
                  tx(MAINNET, account(0xE0), false), new WitnessSet(List.of())),
          "protocol major " + major);
    }
  }

  /**
   * (+) A chain-invalid transaction runs no CERTS rule: its registration is never judged, and the
   * block that carries it is adopted (the #156 false-reject class if bean refused it).
   */
  @Test
  void aChainInvalidRegistrationIsNotJudged() {
    LedgerValidator validator = validator(MAINNET);
    assertDoesNotThrow(
        () -> validator.applyBlockTransaction(blockTx(MAINNET, account(0xE0), false), SLOT));
    assertTrue(validator.contains(SPENT), "a chain-invalid transaction spends its collateral only");
    assertFalse(validator.contains(COLLATERAL));
  }

  /** (+) A validator with no expected network judges no network rule. */
  @Test
  void withoutAnExpectedNetworkTheRuleIsOff() {
    assertDoesNotThrow(
        () ->
            validator(-1)
                .applyTransaction(tx(MAINNET, account(0xE0), false), new WitnessSet(List.of())));
  }

  // ---- fixtures --------------------------------------------------------------------------------

  private static LedgerValidator validator(int networkId) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(SPENT, UtxoEntry.ofCoin(FUNDED));
    utxo.put(COLLATERAL, UtxoEntry.ofCoin(5_000_000L));
    LedgerValidator validator =
        new LedgerValidator(
            utxo,
            new ProtocolParams(
                0,
                0,
                0,
                0,
                0,
                0,
                Ratio.ZERO,
                0,
                0,
                0,
                0,
                0,
                0,
                null,
                Ratio.ZERO,
                Ratio.ZERO,
                0,
                0,
                0,
                0,
                18),
            networkId);
    validator.setCertState(CertState.EMPTY);
    validator.setEpochOfSlot(slot -> slot / 86_400);
    return validator;
  }

  /** A balanced transaction (no fee, no pool deposit) paying to {@code network}. */
  private static Transaction tx(int network, byte[] rewardAccount, boolean withCollateral) {
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x55);
    address[0] = (byte) (0x60 | network); // enterprise, key payment
    return new Transaction(
        filled(32, 0x5A),
        List.of(SPENT),
        List.of(new Transaction.Output(address, Transaction.Value.ada(FUNDED))),
        0,
        0,
        0,
        registering(rewardAccount),
        withCollateral
            ? new Transaction.Collateral(List.of(COLLATERAL), null, 0)
            : Transaction.Collateral.NONE);
  }

  private static ConwayBlockBody.BlockTransaction blockTx(
      int network, byte[] rewardAccount, boolean valid) {
    return new ConwayBlockBody.BlockTransaction(
        tx(network, rewardAccount, true),
        filled(20, 0),
        new WitnessSet(List.of()),
        filled(10, 0),
        null,
        valid);
  }

  private static Transaction.Input input(int fill) {
    return new Transaction.Input(filled(32, fill), 0);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
