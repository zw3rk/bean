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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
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
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * <b>L-REFUND-DREPSEED</b> — the live ledger keeps each DRep's recorded deposit, so a
 * cross-block {@code unreg_drep_cert} (tag 17) is judged by upstream's exact equality.
 *
 * <p>Upstream (cardano-ledger {@code a8202cd7f3}, {@code Conway/Rules/GovCert.hs:210-255}) stores
 * {@code drepDeposit = ppDRepDeposit} in the DRep's {@code DRepState} at {@code ConwayRegDRep} (tag
 * 16, whose declared deposit must equal that parameter), and {@code ConwayUnRegDRep} (tag 17) fails
 * {@code ConwayDRepIncorrectRefund} unless the declared refund equals it. No other certificate
 * changes it: {@code ConwayUpdateDRep} (18) moves only the expiry and anchor, and Dijkstra reuses the
 * Conway GovCert unchanged.
 *
 * <p>bean recorded no DRep deposit anywhere a later block could read it: {@code LedgerState} had no
 * DRep field, and both validation projections ({@code LedgerStateTracker.validationCertState},
 * {@link LedgerState#certStateAt}) passed an empty DRep map. Every cross-block DRep
 * deregistration — before or after the bootstrap snapshot — therefore fell to the parameter bound.
 * The bound is one-sided, so it (a) accepted an under-refund the network rejects, and (b)
 * false-rejected a chain-valid refund of a deposit paid before governance LOWERED {@code
 * drepDeposit} — the follower-wedge class.
 */
final class Regression_lrefund_drepseed_drep_deposit_record {

  private static final long DREP_DEPOSIT = 500_000_000L;

  /** The parameter after a governance decrease: an older DRep refunds more than this. */
  private static final long LOWERED = 100_000_000L;

  /** (−) A followed tag-16 registration is visible to the next block's validation projection. */
  @Test
  void aFollowedRegistrationRecordsItsDeposit() {
    Credential drep = cred(0x31);
    LedgerState s = journaled();
    block(s, 100, regDRepBody(drep, DREP_DEPOSIT));
    block(s, 200, null);

    CertState at200 = s.certStateAt(pt(200), List.of(drep), List.of()).orElseThrow();
    assertEquals(
        OptionalLong.of(DREP_DEPOSIT),
        at200.drepDeposit(drep),
        "the recorded deposit must reach the validation projection");
  }

  /** (−) After a governance decrease, the recorded (higher) refund is chain-valid. */
  @Test
  void aRefundAboveTheLoweredParameterIsAcceptedWhenRecorded() {
    Credential drep = cred(0x32);
    LedgerState s = journaled();
    block(s, 100, regDRepBody(drep, DREP_DEPOSIT));
    CertState parent = s.certStateAt(pt(100), List.of(drep), List.of()).orElseThrow();

    Transaction.Input spent = input(0x32);
    Transaction t = unregDRepTx(0x32, spent, drep, DREP_DEPOSIT);
    assertDoesNotThrow(
        () -> validator(spent, pp(LOWERED), parent).applyTransaction(t, noWits()),
        "refund == recorded deposit is chain-valid even above today's ppDRepDeposit");
  }

  /** (−) An under-refund against a recorded deposit fails ConwayDRepIncorrectRefund. */
  @Test
  void anUnderRefundIsRejected() {
    Credential drep = cred(0x33);
    LedgerState s = journaled();
    block(s, 100, regDRepBody(drep, DREP_DEPOSIT));
    CertState parent = s.certStateAt(pt(100), List.of(drep), List.of()).orElseThrow();

    Transaction.Input spent = input(0x33);
    Transaction t = unregDRepTx(0x33, spent, drep, DREP_DEPOSIT - 1);
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> validator(spent, pp(DREP_DEPOSIT), parent).applyTransaction(t, noWits()));
    assertTrue(
        rejected.getMessage().contains("ConwayDRepIncorrectRefund"), rejected.getMessage());
  }

  /** (+) A deregistration drops the record; a rollback and a historical read both restore it. */
  @Test
  void deregistrationDropsTheRecordAndIsReorgSafe() {
    Credential drep = cred(0x34);
    LedgerState s = journaled();
    block(s, 100, regDRepBody(drep, DREP_DEPOSIT));
    block(s, 200, unregDRepBody(drep, DREP_DEPOSIT));

    assertEquals(
        OptionalLong.empty(),
        s.certStateAt(pt(200), List.of(drep), List.of()).orElseThrow().drepDeposit(drep),
        "a deregistered DRep has no recorded deposit");
    assertEquals(
        OptionalLong.of(DREP_DEPOSIT),
        s.certStateAt(pt(100), List.of(drep), List.of()).orElseThrow().drepDeposit(drep),
        "the historical read reconstructs the deposit at the earlier point");

    s.rollbackTo(pt(100));
    assertEquals(
        OptionalLong.of(DREP_DEPOSIT),
        s.certStateAt(pt(100), List.of(drep), List.of()).orElseThrow().drepDeposit(drep),
        "rolling back the deregistration restores the record");
  }

  // ---- fixture ---------------------------------------------------------------------------------

  private static LedgerState journaled() {
    LedgerState s = new LedgerState();
    s.enableJournal(10);
    return s;
  }

  /** One block at {@code slot} folding {@code txBody}'s certificates (none when null). */
  private static void block(LedgerState s, long slot, byte[] txBody) {
    s.beginBlock(pt(slot));
    if (txBody != null) {
      s.applyStakeCerts(StakeDelegationCerts.fromTxBody(txBody));
    }
    s.commitBlock();
  }

  /** {@code {4: [[16, [0, h], coin, null]]}} — reg_drep_cert with no anchor. */
  private static byte[] regDRepBody(Credential drep, long deposit) {
    CborWriter w = new CborWriter().writeMapHeader(1).writeUInt(4).writeArrayHeader(1);
    w.writeArrayHeader(4).writeUInt(16);
    writeCredential(w, drep);
    w.writeUInt(deposit).writeNull();
    return w.toByteArray();
  }

  /** {@code {4: [[17, [0, h], coin]]}} — unreg_drep_cert. */
  private static byte[] unregDRepBody(Credential drep, long refund) {
    CborWriter w = new CborWriter().writeMapHeader(1).writeUInt(4).writeArrayHeader(1);
    w.writeArrayHeader(3).writeUInt(17);
    writeCredential(w, drep);
    w.writeUInt(refund);
    return w.toByteArray();
  }

  private static void writeCredential(CborWriter w, Credential c) {
    w.writeArrayHeader(2).writeUInt(c.isScript() ? 1 : 0).writeBytes(c.hash());
  }

  private static ProtocolParams pp(long drepDeposit) {
    return new ProtocolParams(
        0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0, 0, CostModels.EMPTY, Ratio.ZERO, Ratio.ZERO, 0,
        0, 0, drepDeposit);
  }

  private static LedgerValidator validator(
      Transaction.Input spent, ProtocolParams pparams, CertState certState) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(spent, UtxoEntry.ofCoin(11_000_000));
    LedgerValidator v = new LedgerValidator(utxo, pparams);
    v.setCertState(certState);
    return v;
  }

  /** in 11 ADA + refund == out (10 ADA + refund) + fee 1 ADA. */
  private static Transaction unregDRepTx(
      int seed, Transaction.Input spent, Credential drep, long refund) {
    return new Transaction(
        Blake2b.hash256(new byte[] {0x7D, (byte) seed}),
        List.of(spent),
        List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(10_000_000 + refund))),
        1_000_000,
        0,
        0,
        new Certificates(0, 0, false, 0, refund, List.of(new Cert.UnRegDRep(drep, refund))));
  }

  private static WitnessSet noWits() {
    return new WitnessSet(List.of());
  }

  private static LedgerPoint pt(long slot) {
    return new LedgerPoint(slot, filled(32, (int) (slot & 0x7F)));
  }

  private static Transaction.Input input(int b) {
    return new Transaction.Input(filled(32, b), 0);
  }

  private static Credential cred(int b) {
    return Credential.keyHash(filled(28, b));
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
