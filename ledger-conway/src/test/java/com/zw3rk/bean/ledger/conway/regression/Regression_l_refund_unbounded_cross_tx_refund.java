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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Credential;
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
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * Regression (L-REFUND, the 2026-09-21 adversarial review): a <em>cross-transaction</em> {@code
 * unreg_cert} refund was completely unbounded, so a declared refund balanced value conservation out
 * of nothing and bean minted ADA that does not exist.
 *
 * <p><b>The defect.</b> {@code LedgerValidator.requireCertificateDeposits} compared a declared
 * refund against the deposit only when {@code registeredInTx.remove(u.stake())} succeeded — i.e.
 * only when the SAME transaction had registered the credential. A credential registered by an
 * EARLIER transaction took no check at all, while {@code requireValueConservation} credits the
 * declared coin verbatim:
 *
 * <pre>
 *   consumed = u64(tx.withdrawals()).add(u64(certs.explicitRefunds()))
 * </pre>
 *
 * and {@code ConwayTx} accumulates {@code explicitRefunds} straight off the wire for tags 8 and 17.
 * So: register a stake key (2 ADA); one block later spend one 2 ADA input with {@code (8, cred,
 * 1_000_000_000_000_000)} and one ~1e15 output, signed with the attacker's own key. bean computes
 * {@code consumed = 2e6 + 1e15}, {@code produced = fee + output}, the arrays balance, and the
 * transaction is admitted, diffused, packed and forged. Every stock node rejects that block, and
 * bean's local UTxO then holds 1e15 lovelace that was never minted. Reachable by default on the
 * mempool path ({@code applyTransaction}) and on block apply ({@code applyBlockTransaction}).
 *
 * <p><b>What is fixed here, and what is deliberately not.</b> Upstream ({@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Deleg.hs:242-259} at bean's pinned revision
 * {@code 9edd1c664054803348e5f9edfa13529e4e844284}) runs {@code checkInvalidRefund}
 * <em>unconditionally</em>, comparing the declared refund against {@code accountState ^.
 * depositAccountStateL} — the deposit actually recorded — and failing {@code RefundIncorrectDELEG}.
 * That full equality needs the deposit projection, which bean does not have and which the {@code
 * requireCertificateDeposits} javadoc correctly defers (the validation projection stores {@code 0L}
 * membership markers and an empty DRep map, and the registered set is provably incomplete after a
 * snapshot bootstrap — {@code Regression_156_sigma7_bootstrap_registration_set_incomplete}).
 *
 * <p>What IS enforced is the <b>bound</b>: {@code refund <= keyDeposit} (tag 8) and {@code refund
 * <= drepDeposit} (tag 17). It needs no cross-transaction state. Upstream writes the recorded
 * deposit as {@code ppKeyDeposit} / {@code ppDRepDeposit} at registration time ({@code
 * Deleg.hs:239,:301} {@code registerConwayAccount stakeCred ppKeyDepositCompact}) and refunds
 * exactly that, so the refund the chain will pay is always <em>some</em> historical value of the
 * parameter. The bound is one-sided and inclusive, so the routine direction — the deposit was
 * RAISED since registration, hence the refund is BELOW today's parameter — keeps settling (pinned
 * below), and {@code refund == keyDeposit}, the ordinary honest deregistration, is accepted.
 *
 * <p><b>The one residual edge, stated plainly.</b> The bound compares against <em>today's</em>
 * parameter, not the parameter in force when the account registered. If governance ever LOWERS
 * {@code keyDeposit} (or {@code drepDeposit}), an account registered under the older, higher value
 * refunds that higher value, and this bound would false-reject that chain-valid deregistration. So
 * the finding's blanket "a bound cannot false-reject a chain-valid transaction" holds only while
 * the parameter is non-decreasing over an account's lifetime. It has never decreased on mainnet
 * ({@code keyDeposit} has been 2 ADA since Shelley, {@code drepDeposit} 500 ADA since Conway), and
 * the trade is deliberate: an unbounded mint is remotely exploitable by anyone today, whereas the
 * false reject needs a governance decrease first. The real fix is the deposit projection, and when
 * it lands this bound should be replaced by upstream's unconditional equality rather than kept
 * alongside it.
 */
final class Regression_l_refund_unbounded_cross_tx_refund {

  private static final long KEY_DEPOSIT = 2_000_000L; // the mainnet stake-key deposit
  private static final long DREP_DEPOSIT = 500_000_000L; // the Conway DRep deposit
  private static final long MINT = 1_000_000_000_000_000L; // the finding's 1e15 lovelace
  private static final long FEE = 1_000_000L;

  /** keyDeposit set, drepDeposit unset: isolates the stake-key arm. */
  private static final ProtocolParams PP_KEY = new ProtocolParams(0, 0, KEY_DEPOSIT, 0, 0, 0);

  /** keyDeposit unset, drepDeposit set: isolates the DRep arm (mirrors the AR4-01 DRep test). */
  private static final ProtocolParams PP_DREP =
      new ProtocolParams(
          0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0, 0, CostModels.EMPTY, Ratio.ZERO, Ratio.ZERO,
          0, 0, 0, DREP_DEPOSIT);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential cred(int b) {
    return Credential.keyHash(filled(28, b));
  }

  private static Transaction.Output output(long coin) {
    return new Transaction.Output(filled(29, 0x00), Transaction.Value.ada(coin));
  }

  /** A validator over one funded input, with pparams and an empty (wired) certificate state. */
  private static LedgerValidator validator(
      Transaction.Input spent, long coin, ProtocolParams pparams) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(spent, UtxoEntry.ofCoin(coin));
    LedgerValidator v = new LedgerValidator(utxo, pparams);
    v.setCertState(CertState.EMPTY);
    return v;
  }

  private static Transaction tx(int seed, Transaction.Input spent, long out, Certificates certs) {
    return new Transaction(
        Blake2b.hash256(new byte[] {0x5A, (byte) seed}),
        List.of(spent),
        List.of(output(out)),
        FEE,
        0,
        0,
        certs);
  }

  /** A cross-transaction {@code unreg_cert} (tag 8) declaring {@code refund}, nothing else. */
  private static Certificates crossTxUnreg(Credential c, long refund) {
    return new Certificates(
        0, 0, false, 0, refund, List.of(new Cert.UnRegStaking(c, OptionalLong.of(refund))));
  }

  /** A cross-transaction {@code unreg_drep_cert} (tag 17) declaring {@code refund}. */
  private static Certificates crossTxUnregDRep(Credential c, long refund) {
    return new Certificates(0, 0, false, 0, refund, List.of(new Cert.UnRegDRep(c, refund)));
  }

  // ---------------------------------------------------------------------------------------------
  // (−) the attack
  // ---------------------------------------------------------------------------------------------

  /**
   * (−) The finding's exact shape on the MEMPOOL path: one 2 ADA input, a cross-tx {@code (8, cred,
   * 1e15)} and one ~1e15 output. {@code consumed = 2e6 + 1e15 == produced = fee + output}, so
   * conservation alone can never catch it — the refund itself is the counterfeit. Upstream fails
   * {@code RefundIncorrectDELEG}; the bound {@code refund <= keyDeposit} rejects it with no
   * cross-transaction state.
   */
  @Test
  void theUnboundedCrossTxRefundIsRejectedAtAdmission() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    // in 2e6 + declared refund 1e15 == out (1e15 + 2e6 - fee) + fee 1e6. It balances exactly.
    Transaction t = tx(1, spent, MINT + KEY_DEPOSIT - FEE, crossTxUnreg(cred(0x11), MINT));

    ValidationException failure =
        assertThrows(
            ValidationException.class,
            () ->
                validator(spent, KEY_DEPOSIT, PP_KEY)
                    .applyTransaction(t, new WitnessSet(List.of())),
            "a cross-tx refund of 1e15 against a 2 ADA keyDeposit mints 1e15 lovelace — reject it");
    assertTrue(
        failure.getMessage().contains("refund"),
        "the rejection must name the refund, not some downstream conservation artefact: "
            + failure.getMessage());
  }

  /**
   * (−) The same transaction arriving inside a BLOCK. {@code applyBlockTransaction} runs {@code
   * requireCertificateDeposits} on its own pre-is_valid sequence, so the bound has to bind there
   * too — otherwise bean follows a block every stock node rejects and its UTxO diverges.
   */
  @Test
  void theUnboundedCrossTxRefundIsRejectedAtBlockApply() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x02), 0);
    Transaction t = tx(2, spent, MINT + KEY_DEPOSIT - FEE, crossTxUnreg(cred(0x12), MINT));
    ConwayBlockBody.BlockTransaction bt =
        new ConwayBlockBody.BlockTransaction(
            t, filled(10, 0), new WitnessSet(List.of()), filled(10, 0), null, true);

    LedgerValidator v = validator(spent, KEY_DEPOSIT, PP_KEY);
    v.beginBlock();
    assertThrows(
        ValidationException.class,
        () -> v.applyBlockTransaction(bt),
        "the block-apply path credits the same declared refund and must reject it identically");
  }

  /**
   * (−) The tag-17 twin. {@code ConwayTx} accumulates tags 8 and 17 into the same {@code
   * explicitRefunds} sum, so an {@code unreg_drep_cert} for a DRep registered by an earlier
   * transaction mints exactly as freely.
   */
  @Test
  void theUnboundedCrossTxDRepRefundIsRejected() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x03), 0);
    Transaction t = tx(3, spent, MINT + KEY_DEPOSIT - FEE, crossTxUnregDRep(cred(0x13), MINT));

    assertThrows(
        ValidationException.class,
        () -> validator(spent, KEY_DEPOSIT, PP_DREP).applyTransaction(t, new WitnessSet(List.of())),
        "a cross-tx unreg_drep refund above ppDRepDeposit mints the difference — reject it");
  }

  // ---------------------------------------------------------------------------------------------
  // (+) the bound must be INCLUSIVE, and one-sided
  // ---------------------------------------------------------------------------------------------

  /**
   * (+) THE BOUNDARY. A legitimate deregistration refunds exactly what was deposited, so {@code
   * refund == keyDeposit} is the single most common chain-valid shape there is. An exclusive bound
   * would reject every honest deregistration on the network — a follow-path chain split. This test
   * is the reason the comparison is {@code >} and not {@code >=}.
   */
  @Test
  void aCrossTxRefundExactlyEqualToTheKeyDepositIsAccepted() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x04), 0);
    // in 11 + refund 2 == out 12 + fee 1.
    Transaction t = tx(4, spent, 12_000_000, crossTxUnreg(cred(0x14), KEY_DEPOSIT));

    assertDoesNotThrow(
        () -> validator(spent, 11_000_000, PP_KEY).applyTransaction(t, new WitnessSet(List.of())),
        "refund == keyDeposit is the honest deregistration — the bound must be inclusive");
  }

  /** (+) The same boundary for the DRep arm: {@code refund == ppDRepDeposit} is honest. */
  @Test
  void aCrossTxDRepRefundExactlyEqualToTheDRepDepositIsAccepted() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x05), 0);
    // in 11 + refund 500 == out (10 + 500) + fee 1.
    Transaction t =
        tx(5, spent, 10_000_000 + DREP_DEPOSIT, crossTxUnregDRep(cred(0x15), DREP_DEPOSIT));

    assertDoesNotThrow(
        () -> validator(spent, 11_000_000, PP_DREP).applyTransaction(t, new WitnessSet(List.of())),
        "refund == ppDRepDeposit is the honest DRep deregistration");
  }

  /**
   * (+) The bound is ONE-SIDED by design. The routine history is that governance RAISES a deposit,
   * so an account registered earlier refunds LESS than today's parameter. bean has no deposit
   * projection to tell that apart from anything else, and rejecting it would be a false reject on a
   * canonical block — so a below-parameter refund must keep settling.
   */
  @Test
  void aCrossTxRefundBelowTheKeyDepositIsStillAccepted() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x06), 0);
    long lowered = KEY_DEPOSIT / 2;
    // in 11 + refund 1 == out 11 + fee 1.
    Transaction t = tx(6, spent, 11_000_000, crossTxUnreg(cred(0x16), lowered));

    assertDoesNotThrow(
        () -> validator(spent, 11_000_000, PP_KEY).applyTransaction(t, new WitnessSet(List.of())),
        "a refund below the current parameter is a raised-deposit history, not a mint");
  }

  /**
   * (+) The same-transaction register-then-deregister round trip is untouched: the existing
   * equality arm still decides it, and the new bound must not change its verdict.
   */
  @Test
  void aSameTxRegisterThenDeregisterStillApplies() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x07), 0);
    Credential c = cred(0x17);
    Certificates certs =
        new Certificates(
            0,
            0,
            false,
            KEY_DEPOSIT,
            KEY_DEPOSIT,
            List.of(
                new Cert.RegStaking(c, OptionalLong.of(KEY_DEPOSIT)),
                new Cert.UnRegStaking(c, OptionalLong.of(KEY_DEPOSIT))));
    // in 11 + refund 2 == out 10 + fee 1 + deposit 2.
    Transaction t = tx(7, spent, 10_000_000, certs);

    assertDoesNotThrow(
        () -> validator(spent, 11_000_000, PP_KEY).applyTransaction(t, new WitnessSet(List.of())),
        "the in-tx round trip cancels — unchanged by the cross-tx bound");
  }

  /**
   * (+) The gate is unchanged: with no protocol parameters there is no bound to apply, so the
   * tool/test posture stays exactly as it was (the same posture every other deposit arm takes).
   */
  @Test
  void withoutProtocolParametersTheBoundDoesNotFire() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x08), 0);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(spent, UtxoEntry.ofCoin(KEY_DEPOSIT));
    Transaction t = tx(8, spent, MINT + KEY_DEPOSIT - FEE, crossTxUnreg(cred(0x18), MINT));

    assertDoesNotThrow(
        () -> new LedgerValidator(utxo).applyTransaction(t, new WitnessSet(List.of())),
        "no pparams ⇒ no parameter to bound against (unchanged behaviour)");
  }
}
