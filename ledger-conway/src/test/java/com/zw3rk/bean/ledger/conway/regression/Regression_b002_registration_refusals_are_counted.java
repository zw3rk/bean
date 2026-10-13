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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerValidator.RegistrationRule;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Every refusal by a registration rule is counted on the mempool, per rule, wherever it happens: at
 * admission, on the revalidation after a block, and at the forge re-check.
 *
 * <p>The count is how a gap in bean's own record becomes visible. The rules judge against that
 * record; where it misses a registration (a DRep, after a restore from a checkpoint that predates
 * the DRep record) they refuse a transaction the network accepts. That keeps it out of bean's block
 * and costs nothing else, but an operator has to be able to see it happening.
 */
final class Regression_b002_registration_refusals_are_counted {

  private static final long DREP_DEPOSIT = 500_000_000L;
  private static final long FEE = 1_000_000L;
  private static final long INPUT = 11_000_000L;

  private static final ProtocolParams PP =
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
          CostModels.EMPTY,
          Ratio.ZERO,
          Ratio.ZERO,
          0,
          0,
          0,
          DREP_DEPOSIT);

  private static final Credential DREP = Credential.keyHash(filled(28, 0x44));
  private static final CertState REGISTERED = CertState.EMPTY.registerDRep(DREP, DREP_DEPOSIT);

  /** GOVCERT {@code ConwayDRepNotRegistered} (GovCert.hs:241), at each of the three sites. */
  @Test
  void aDRepNotRegisteredRefusalIsCountedAtAdmissionRevalidationAndForge() {
    Transaction.Input first = input(1);
    Transaction.Input second = input(2);
    AtomicReference<CertState> tipState = new AtomicReference<>(CertState.EMPTY);
    Mempool mempool = mempool(tipState, first, second);
    assertEquals(0, mempool.registrationRefusals().total());

    assertFalse(mempool.add(held(unregDRep(1, first))));
    assertEquals(1, mempool.registrationRefusals().count(RegistrationRule.DREP_NOT_REGISTERED));

    tipState.set(REGISTERED);
    assertTrue(mempool.add(held(unregDRep(1, first))));
    List<Mempool.Tx> held = mempool.snapshot();
    tipState.set(CertState.EMPTY);
    assertTrue(Mempool.retainForgeable(held, held, null, mempool.forgeValidationState()).isEmpty());
    assertEquals(2, mempool.registrationRefusals().count(RegistrationRule.DREP_NOT_REGISTERED));

    mempool.revalidate();
    assertTrue(mempool.snapshot().isEmpty());
    assertEquals(3, mempool.registrationRefusals().count(RegistrationRule.DREP_NOT_REGISTERED));
    assertEquals(3, mempool.registrationRefusals().total());
  }

  /** A refusal by any other rule is not a registration refusal. */
  @Test
  void anotherRulesRefusalIsNotCounted() {
    Transaction.Input in = input(3);
    Mempool mempool = mempool(new AtomicReference<>(REGISTERED), in);
    Certificates certs =
        new Certificates(
            0, 0, false, 0, DREP_DEPOSIT, List.of(new Cert.UnRegDRep(DREP, DREP_DEPOSIT)));

    assertFalse(
        mempool.add(held(tx(3, in, INPUT + DREP_DEPOSIT, certs))),
        "pays out the fee as well: value is not conserved");
    assertEquals(0, mempool.registrationRefusals().total());
  }

  private static Mempool mempool(AtomicReference<CertState> tip, Transaction.Input... inputs) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    for (Transaction.Input in : inputs) {
      utxo.put(in, UtxoEntry.ofCoin(INPUT));
    }
    Mempool mempool = new Mempool(utxo, PP, -1, 1 << 20);
    mempool.setCertStateSource((credentials, pools) -> tip.get());
    mempool.requireCertState();
    return mempool;
  }

  private static Transaction unregDRep(int seed, Transaction.Input in) {
    Certificates certs =
        new Certificates(
            0, 0, false, 0, DREP_DEPOSIT, List.of(new Cert.UnRegDRep(DREP, DREP_DEPOSIT)));
    return tx(seed, in, INPUT + DREP_DEPOSIT - FEE, certs);
  }

  private static Transaction tx(int seed, Transaction.Input in, long out, Certificates certs) {
    return new Transaction(
        Blake2b.hash256(new byte[] {0x50, 0x00, (byte) seed}),
        List.of(in),
        List.of(new Transaction.Output(filled(29, 0x00), Transaction.Value.ada(out))),
        FEE,
        0,
        0,
        certs);
  }

  private static Mempool.Tx held(Transaction tx) {
    return new Mempool.Tx(tx, new WitnessSet(List.of()), 100);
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
