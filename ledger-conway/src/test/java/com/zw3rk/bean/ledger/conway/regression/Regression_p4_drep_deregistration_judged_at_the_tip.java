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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MempoolTxs;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * P4: an {@code unreg_drep_cert} is judged against the DRep registrations at the tip, at admission,
 * after every adopted block and before signing.
 *
 * <p>The rule is GOVCERT's, cardano-ledger {@code a8202cd7f3}, {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/GovCert.hs:234-242} (the relays' {@code
 * cardano-ledger-conway-1.22.1.0} has the same text at {@code :237-245}):
 *
 * <pre>{@code
 * ConwayUnRegDRep cred refund -> do
 *   let mDRepState = Map.lookup cred (certState ^. certVStateL . vsDRepsL)
 *   ...
 *   isJust mDRepState ?! (injectFailure . ConwayDRepNotRegistered) cred          -- :241
 *   failOnJust drepRefundMismatch $ injectFailure . ConwayDRepIncorrectRefund ... -- :242
 * }</pre>
 *
 * <p>The mempool used to look a DRep up nowhere: it took a certificate snapshot only for a pool
 * registration or a proposal, and its re-check after a block covered no DRep certificate. A
 * deregistration that was valid when it was admitted stayed held after the chain deregistered that
 * DRep, and was packed. Each refund it declares is credited to the consumed side of value
 * conservation, so the block also pays out a deposit nobody holds any more.
 */
final class Regression_p4_drep_deregistration_judged_at_the_tip {

  private static final long DREP_DEPOSIT = 500_000_000L;
  private static final long FEE = 1_000_000L;
  private static final long INPUT = 11_000_000L;

  /** keyDeposit unset, drepDeposit set: only the DRep certificates are priced. */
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

  private static final Credential DREP = Credential.keyHash(MempoolTxs.keyHash(0x44));

  /** The DRep is registered at the tip, having paid the deposit its deregistration refunds. */
  private static final CertState REGISTERED = CertState.EMPTY.registerDRep(DREP, DREP_DEPOSIT);

  // ---------------------------------------------------------------------------------------------
  // (−) the deregistration the tip no longer allows
  // ---------------------------------------------------------------------------------------------

  /**
   * (−) Held while valid, then another transaction deregisters the DRep on chain. The next
   * revalidation must drop it: upstream's mempool re-applies it to the new tip and gets {@code
   * ConwayDRepNotRegistered}.
   */
  @Test
  void aHeldDeregistrationIsDroppedOnceTheTipDeregistersThatDRep() {
    Transaction.Input in = input(1);
    AtomicReference<CertState> tipState = new AtomicReference<>(REGISTERED);
    Mempool mempool = mempool(tipState, in);
    assertTrue(mempool.add(held(unregDRep(1, in))), "valid while the DRep is registered");

    tipState.set(CertState.EMPTY); // the chain deregistered it
    mempool.revalidate();

    assertTrue(
        mempool.snapshot().isEmpty(),
        "the DRep is gone at the tip, so the held deregistration is ConwayDRepNotRegistered");
  }

  /**
   * (−) The same change of the tip between the last revalidation and the forge: the re-check before
   * signing must withhold the transaction.
   */
  @Test
  void aDeregistrationIsNotPackedOnceTheTipDeregistersThatDRep() {
    Transaction.Input in = input(2);
    AtomicReference<CertState> tipState = new AtomicReference<>(REGISTERED);
    Mempool mempool = mempool(tipState, in);
    assertTrue(mempool.add(held(unregDRep(2, in))));
    List<Mempool.Tx> held = mempool.snapshot();

    tipState.set(CertState.EMPTY);

    assertTrue(
        Mempool.retainForgeable(held, held, null, mempool.forgeValidationState()).isEmpty(),
        "a deregistration of a DRep the tip does not hold must not be signed into a block");
  }

  /**
   * (−) A deregistration of a DRep the tip never held, refunding exactly {@code drepDeposit}. The
   * refund bound alone lets it through, and conservation then pays the refund out.
   */
  @Test
  void aDeregistrationOfAnUnregisteredDRepIsRefusedAtAdmission() {
    Transaction.Input in = input(3);
    Mempool mempool = mempool(new AtomicReference<>(CertState.EMPTY), in);

    assertFalse(
        mempool.add(held(unregDRep(3, in))),
        "no registration recorded the deposit this transaction takes out");
  }

  /**
   * (−) Two deregistrations of one DRep from different inputs. Each is valid against the tip; the
   * second is not valid behind the first.
   */
  @Test
  void aSecondDeregistrationBehindAHeldOneIsRefused() {
    Transaction.Input first = input(4);
    Transaction.Input second = input(5);
    Mempool mempool = mempool(new AtomicReference<>(REGISTERED), first, second);

    assertTrue(mempool.add(held(unregDRep(4, first))));
    assertFalse(
        mempool.add(held(unregDRep(5, second))),
        "the held deregistration already removed the DRep the second one names");
  }

  // ---------------------------------------------------------------------------------------------
  // (+) the valid neighbours
  // ---------------------------------------------------------------------------------------------

  /** (+) A registered DRep refunding its recorded deposit is admitted, kept and packed. */
  @Test
  void aDeregistrationOfARegisteredDRepIsAdmittedKeptAndPacked() {
    Transaction.Input in = input(6);
    Mempool mempool = mempool(new AtomicReference<>(REGISTERED), in);

    assertTrue(mempool.add(held(unregDRep(6, in))));
    mempool.revalidate();
    List<Mempool.Tx> held = mempool.snapshot();
    assertEquals(1, held.size(), "the tip still holds the DRep");
    assertEquals(
        1, Mempool.retainForgeable(held, held, null, mempool.forgeValidationState()).size());
  }

  /** (+) Registering and deregistering in one transaction never touches the tip's DRep set. */
  @Test
  void registeringAndDeregisteringInOneTransactionIsAdmitted() {
    Transaction.Input in = input(7);
    Mempool mempool = mempool(new AtomicReference<>(CertState.EMPTY), in);
    Certificates certs =
        new Certificates(
            0,
            0,
            false,
            DREP_DEPOSIT,
            DREP_DEPOSIT,
            List.of(
                new Cert.RegDRep(DREP, DREP_DEPOSIT, Optional.empty()),
                new Cert.UnRegDRep(DREP, DREP_DEPOSIT)));

    assertTrue(mempool.add(held(tx(7, in, INPUT - FEE, certs))));
  }

  /** (+) A deregistration behind the held registration of the same DRep is admitted. */
  @Test
  void aDeregistrationBehindAHeldRegistrationIsAdmitted() {
    Transaction.Input first = input(8);
    Transaction.Input second = input(9);
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    tip.put(first, UtxoEntry.ofCoin(DREP_DEPOSIT + INPUT));
    tip.put(second, UtxoEntry.ofCoin(INPUT));
    Mempool mempool = new Mempool(tip, PP, -1, 1 << 20);
    mempool.setCertStateSource((credentials, pools) -> CertState.EMPTY);
    mempool.requireCertState();
    Certificates registration =
        new Certificates(
            0,
            0,
            false,
            DREP_DEPOSIT,
            0,
            List.of(new Cert.RegDRep(DREP, DREP_DEPOSIT, Optional.empty())));

    assertTrue(mempool.add(held(tx(8, first, INPUT - FEE, registration))));
    assertTrue(
        mempool.add(held(unregDRep(9, second))), "the held registration is what it deregisters");
  }

  /**
   * (+) A followed block carrying a deregistration that claims no refund is not judged by this
   * rule. Verdicts on blocks stay logged only, and a tightening there needs a history replay
   * first: bean's DRep record has gaps a canonical block must never be refused over. A
   * refund-claiming deregistration is different: Audit Wave B2 (S2-1) enforces it on the block
   * path too, because conservation would otherwise pay the refund out of a deposit nobody holds
   * (see {@code BlockNonexistentDeregistrationRefundTest}) — so this neighbour claims a zero
   * refund, where there is nothing to pay out.
   */
  @Test
  void aFollowedBlockIsNotJudgedByThisRule() {
    Transaction.Input in = input(10);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(in, UtxoEntry.ofCoin(INPUT));
    LedgerValidator blockPath = new LedgerValidator(utxo, PP);
    blockPath.setCertState(CertState.EMPTY);
    Certificates certs =
        new Certificates(
            0, 0, false, 0, 0, List.of(new Cert.UnRegDRep(DREP, 0)));
    ConwayBlockBody.BlockTransaction inBlock =
        new ConwayBlockBody.BlockTransaction(
            tx(10, in, INPUT - FEE, certs), filled(10, 0), noWits(), filled(10, 0), null, true);

    blockPath.beginBlock();
    assertDoesNotThrow(() -> blockPath.applyBlockTransaction(inBlock));
  }

  // ---------------------------------------------------------------------------------------------
  // fixture
  // ---------------------------------------------------------------------------------------------

  /** A full-validation mempool over {@code inputs}, judging DRep membership from {@code tip}. */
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

  /** {@code unreg_drep_cert} of {@link #DREP}, refunding {@code drepDeposit} into the output. */
  private static Transaction unregDRep(int seed, Transaction.Input in) {
    Certificates certs =
        new Certificates(
            0, 0, false, 0, DREP_DEPOSIT, List.of(new Cert.UnRegDRep(DREP, DREP_DEPOSIT)));
    return tx(seed, in, INPUT + DREP_DEPOSIT - FEE, certs);
  }

  private static Transaction tx(int seed, Transaction.Input in, long out, Certificates certs) {
    return new Transaction(
        Blake2b.hash256(new byte[] {0x50, 0x04, (byte) seed}),
        List.of(in),
        List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(out))),
        FEE,
        0,
        0,
        certs);
  }

  private static Mempool.Tx held(Transaction tx) {
    return MempoolTxs.signedOf(tx);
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
