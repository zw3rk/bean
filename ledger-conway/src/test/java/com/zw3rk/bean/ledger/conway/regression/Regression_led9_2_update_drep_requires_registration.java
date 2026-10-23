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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * LED9-2: an {@code UpdateDRep} certificate is judged against the DRep registrations like {@code
 * RegDRep} and {@code UnRegDRep} — updating an unregistered DRep is {@code
 * ConwayDRepNotRegistered}.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}, {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/GovCert.hs:255-258}: the update branch looks the
 * credential up in {@code vsDReps} and refuses when it is absent.
 *
 * <p>bean's GOVCERT registration rule ({@link LedgerValidator#requireDRepRegistrations}) and its
 * pass-scoping helpers ({@code readsDRepRegistrations}, {@code drepCredentials}) saw only {@code
 * RegDRep} and {@code UnRegDRep}: a transaction updating a DRep nobody registered passed the rule,
 * and a mempool pass over such a transaction never even resolved the credential at the tip.
 */
final class Regression_led9_2_update_drep_requires_registration {

  private static final Credential REGISTERED = Credential.keyHash(filled(28, 0xD1));
  private static final Credential UNREGISTERED = Credential.keyHash(filled(28, 0xD2));

  // ---- the defect ---------------------------------------------------------------------------

  /** (−) Updating a DRep nobody registered fails with {@code DRepNotRegistered}. */
  @Test
  void updateOfAnUnregisteredDRepIsRefused() {
    ValidationException refused =
        judge(certs(new Cert.UpdateDRep(UNREGISTERED)), tipWithRegistered());
    assertInstanceOf(
        ConwayApplyTxErr.DRepNotRegistered.class,
        refused.structuredError().orElse(null),
        refused.getMessage());
  }

  /** (−) Updating a DRep the same transaction just deregistered fails too. */
  @Test
  void updateAfterDeregistrationInTheSameTransactionIsRefused() {
    ValidationException refused =
        judge(
            certs(new Cert.UnRegDRep(REGISTERED, 0), new Cert.UpdateDRep(REGISTERED)),
            tipWithRegistered());
    assertInstanceOf(
        ConwayApplyTxErr.DRepNotRegistered.class,
        refused.structuredError().orElse(null),
        refused.getMessage());
  }

  /**
   * (−) The pass-scoping helpers see the update: it reads registrations and names its credential.
   */
  @Test
  void anUpdateReadsDRepRegistrationsAndNamesItsCredential() {
    Transaction tx = certsTx(certs(new Cert.UpdateDRep(UNREGISTERED)));
    assertTrue(LedgerValidator.readsDRepRegistrations(tx), "an update reads the registrations");
    assertEquals(
        Set.of(UNREGISTERED), LedgerValidator.drepCredentials(List.of(tx)), "its credential");
  }

  // ---- the valid neighbours -----------------------------------------------------------------

  /** (+) Updating a registered DRep passes. */
  @Test
  void updateOfARegisteredDRepPasses() {
    assertDoesNotThrow(
        () -> judgeOrThrow(certs(new Cert.UpdateDRep(REGISTERED)), tipWithRegistered()));
  }

  /** (+) Registering and updating in one transaction passes: CERTS judges in order. */
  @Test
  void registerThenUpdateInTheSameTransactionPasses() {
    assertDoesNotThrow(
        () ->
            judgeOrThrow(
                certs(
                    new Cert.RegDRep(UNREGISTERED, 500_000_000L),
                    new Cert.UpdateDRep(UNREGISTERED)),
                tipWithoutRegistered()));
  }

  /** (+) A transaction with no DRep certificate reads nothing and judges nothing. */
  @Test
  void aTransactionWithoutDRepCertificatesReadsNothing() {
    Transaction tx = certsTx(Certificates.NONE);
    assertFalse(LedgerValidator.readsDRepRegistrations(tx), "no DRep certificate");
    assertTrue(LedgerValidator.drepCredentials(List.of(tx)).isEmpty(), "no DRep credential");
    assertDoesNotThrow(() -> judgeOrThrow(Certificates.NONE, tipWithoutRegistered()));
  }

  // ---- fixtures --------------------------------------------------------------------------------

  private static CertState tipWithRegistered() {
    return CertState.EMPTY.registerDRep(REGISTERED, 500_000_000L);
  }

  private static CertState tipWithoutRegistered() {
    return CertState.EMPTY;
  }

  private static Certificates certs(Cert... certs) {
    return new Certificates(0, 0, false, 0, 0, List.of(certs));
  }

  /** Judge {@code certificates} with an armed validator pinned at {@code tip}. */
  private static ValidationException judge(Certificates certificates, CertState tip) {
    try {
      judgeOrThrow(certificates, tip);
    } catch (ValidationException refused) {
      return refused;
    }
    fail("expected the DRep registration rule to refuse " + certificates.certs());
    throw new AssertionError("unreachable");
  }

  private static void judgeOrThrow(Certificates certificates, CertState tip) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    LedgerValidator validator = new LedgerValidator(utxo, new ProtocolParams(0, 0));
    validator.enforceRegistrationRules();
    validator.pinDRepRegistrations(new CertState.DRepRegistrations(tip));
    try {
      requireDRepRegistrations().invoke(validator, certsTx(certificates));
    } catch (InvocationTargetException e) {
      if (e.getCause() instanceof ValidationException refused) {
        throw refused;
      }
      throw new AssertionError(e.getCause());
    } catch (ReflectiveOperationException e) {
      throw new AssertionError(e);
    }
  }

  private static Method requireDRepRegistrations() {
    try {
      Method m =
          LedgerValidator.class.getDeclaredMethod("requireDRepRegistrations", Transaction.class);
      m.setAccessible(true);
      return m;
    } catch (NoSuchMethodException e) {
      throw new AssertionError(e);
    }
  }

  private static Transaction certsTx(Certificates certificates) {
    return new Transaction(
        filled(32, 0x5A),
        List.of(),
        List.of(),
        0,
        0,
        0,
        certificates,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(),
        -1,
        -1,
        List.of(),
        List.of(),
        List.of(),
        true,
        new Governance.TxGovernance(List.of(), Map.of()));
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
