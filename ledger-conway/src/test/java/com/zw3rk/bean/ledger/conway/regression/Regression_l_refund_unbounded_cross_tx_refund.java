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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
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
 * <p><b>The rule, in two tiers.</b> Upstream ({@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Deleg.hs:242-259} at bean's pinned revision
 * {@code 9edd1c664054803348e5f9edfa13529e4e844284}) runs {@code checkInvalidRefund}
 * <em>unconditionally</em>, comparing the declared refund against {@code accountState ^.
 * depositAccountStateL} — the deposit actually recorded — and failing {@code RefundIncorrectDELEG}.
 * bean reproduces that equality wherever its projection can name the recorded amount, and falls
 * back to a parameter bound where it cannot:
 *
 * <pre>
 *   recorded deposit known   → refund == recorded          (exact, upstream-equivalent)
 *   recorded deposit unknown → refund &lt;= today's parameter (safe, the L-REFUND bound)
 * </pre>
 *
 * <p><b>The exact tier</b> reads {@code CertState.stakeDeposits} / {@code drepDeposits}, seeded on
 * a snapshot boot from {@code SnapshotLoader.loadAccountDeposits} via {@code
 * LedgerState.seedStakeDeposits}, folded from every post-snapshot cert, and handed to the validator
 * per block and per transaction by {@code LedgerStateTracker.certStateForValidation}.
 *
 * <p><b>The fallback tier</b> is what a bound buys with no cross-transaction state at all: upstream
 * writes the recorded deposit as {@code ppKeyDeposit} / {@code ppDRepDeposit} at registration time
 * ({@code Deleg.hs:239,:301} {@code registerConwayAccount stakeCred ppKeyDepositCompact}) and
 * refunds exactly that, so the refund the chain will pay is always <em>some</em> historical value of
 * the parameter. It is one-sided and inclusive, so the routine direction — the deposit was RAISED
 * since registration, hence the refund is BELOW today's parameter — keeps settling (pinned below),
 * and {@code refund == keyDeposit}, the ordinary honest deregistration, is accepted.
 *
 * <p><b>Why both tiers, stated plainly.</b> The bound alone is wrong in both directions. It passes
 * an under-parameter refund that no account ever deposited — a smaller mint, but a mint — and it
 * false-rejects the chain-valid deregistration a governance <em>decrease</em> leaves behind, since
 * an account registered under the older, higher value refunds that higher value. The record fixes
 * both. Conversely an unconditional "no record ⇒ reject" would false-reject real deregistrations
 * wherever the projection is incomplete: the registered set is provably incomplete after a snapshot
 * bootstrap ({@code Regression_156_sigma7_bootstrap_registration_set_incomplete}), the bootstrap
 * seeds stake deposits but NOT DRep ones ({@code SnapshotGovStateLoader} skips {@code DRepState}'s
 * {@code drepDeposit}), a deprecated tag-0 registration records no coin at all, and the
 * point-in-time reconstruction journals registration flags without amounts. That is the #156 wedge
 * class — strictly worse than the bound it would replace — so unknown degrades to the bound, never
 * to a rejection ({@code CertState.DEPOSIT_UNKNOWN}).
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
    return new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(coin));
  }

  /** A validator over one funded input, with pparams and an empty (wired) certificate state. */
  private static LedgerValidator validator(
      Transaction.Input spent, long coin, ProtocolParams pparams) {
    return validator(spent, coin, pparams, CertState.EMPTY);
  }

  /** The same, over a given certificate-state projection (the recorded-deposit source). */
  private static LedgerValidator validator(
      Transaction.Input spent, long coin, ProtocolParams pparams, CertState certState) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(spent, UtxoEntry.ofCoin(coin));
    LedgerValidator v = new LedgerValidator(utxo, pparams);
    v.setCertState(certState);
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
   * so an account registered earlier refunds LESS than today's parameter. With no record to compare
   * against (the projection here is empty), rejecting it would be a false reject on a canonical
   * block — so a below-parameter refund must keep settling.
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

  // ---------------------------------------------------------------------------------------------
  // The RECORDED deposit — upstream's exact equality, wherever the projection knows the amount
  //
  // The bound above is a fallback, not the rule. Upstream's checkInvalidRefund
  // (Deleg.hs:242-259) compares the declared refund against `accountState ^. depositAccountStateL`
  // — the deposit the account ACTUALLY PAID — and the projection that carries it already exists:
  // CertState.stakeDeposits / drepDeposits, populated by registerStakeKey/registerDRep, seeded on
  // a snapshot boot from SnapshotLoader.loadAccountDeposits via LedgerState.seedStakeDeposits, and
  // handed to the validator per block/per transaction by
  // LedgerStateTracker.certStateForValidation. So the rule is two-tier, and BOTH tiers matter:
  //
  //   recorded deposit known   → refund == recorded          (exact, upstream-equivalent)
  //   recorded deposit unknown → refund <= today's parameter (safe, the L-REFUND bound)
  //
  // The fallback is not a nicety. An unconditional "no record ⇒ reject" would false-reject real
  // deregistrations on any node whose projection is incomplete — the #156 wedge class, strictly
  // worse than the bound it replaces.
  // ---------------------------------------------------------------------------------------------

  /**
   * (−) THE CASE THE BOUND ALONE GETS WRONG. The credential's recorded deposit is 2 ADA; the
   * transaction declares a 1 ADA refund. That is <em>under</em> today's parameter, so the bound
   * passes it — and value conservation then credits 1 ADA that no account ever deposited. Upstream
   * fails {@code RefundIncorrectDELEG} on the inequality alone. Wherever the projection knows the
   * amount, bean must too.
   */
  @Test
  void aCrossTxRefundUnequalToTheRecordedDepositIsRejectedEvenBelowTheParameter() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x09), 0);
    Credential c = cred(0x19);
    long recorded = KEY_DEPOSIT; // 2 ADA, as this credential's registration recorded
    long declared = KEY_DEPOSIT / 2; // 1 ADA — under the parameter, so the BOUND lets it through
    // in 11 + refund 1 == out 11 + fee 1: it balances, so only the refund rule can catch it.
    Transaction t = tx(9, spent, 11_000_000, crossTxUnreg(c, declared));

    ValidationException failure =
        assertThrows(
            ValidationException.class,
            () ->
                validator(
                        spent,
                        11_000_000,
                        PP_KEY,
                        CertState.EMPTY.registerStakeKey(c, recorded))
                    .applyTransaction(t, new WitnessSet(List.of())),
            "the recorded deposit is 2 ADA; a 1 ADA refund is RefundIncorrectDELEG even though the"
                + " parameter bound would pass it");
    assertTrue(
        failure.getMessage().contains("refund"),
        "the rejection must name the refund: " + failure.getMessage());
  }

  /**
   * (+) THE REASON THE RECORD IS CONSULTED AT ALL. Governance LOWERS {@code keyDeposit} from 4 ADA
   * to 2 ADA. An account registered under the old value recorded 4 ADA and, per upstream, refunds
   * exactly 4 ADA — a chain-valid deregistration that the bound alone false-rejects (4 &gt; 2), and
   * a false reject on the follow path is a chain split. With the record consulted it settles.
   */
  @Test
  void aCrossTxRefundEqualToTheRecordedDepositIsAcceptedAboveTodaysParameter() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x0A), 0);
    Credential c = cred(0x1A);
    long recorded = 2 * KEY_DEPOSIT; // 4 ADA: the parameter in force when it registered
    // in 11 + refund 4 == out 14 + fee 1.
    Transaction t = tx(10, spent, 14_000_000, crossTxUnreg(c, recorded));

    assertDoesNotThrow(
        () ->
            validator(spent, 11_000_000, PP_KEY, CertState.EMPTY.registerStakeKey(c, recorded))
                .applyTransaction(t, new WitnessSet(List.of())),
        "refund == the recorded deposit is chain-valid however far today's parameter has moved");
  }

  /**
   * (+) NO RECORD ⇒ THE BOUND STILL APPLIES, in both directions. This is the shape a projection
   * produces for a credential it knows is registered but whose deposit it cannot name — a
   * deprecated tag-0 registration, a pre-snapshot DRep, a point-in-time reconstruction ({@link
   * CertState#DEPOSIT_UNKNOWN}). It must degrade to the bound, never to a rejection.
   */
  @Test
  void aRegisteredCredentialWithAnUnknownDepositFallsBackToTheBound() {
    Credential c = cred(0x1B);
    CertState unknown =
        new CertState(
            Map.of(c, CertState.DEPOSIT_UNKNOWN), Map.of(), Map.of(), Map.of(), Map.of());
    assertTrue(
        unknown.isStakeRegistered(c), "the credential is registered — only the amount is unknown");
    assertTrue(
        unknown.stakeDeposit(c).isEmpty(),
        "DEPOSIT_UNKNOWN must never read back as the deposit 0, which would reject every refund");

    Transaction.Input over = new Transaction.Input(filled(32, 0x0B), 0);
    Transaction mints = tx(11, over, MINT + KEY_DEPOSIT - FEE, crossTxUnreg(c, MINT));
    assertThrows(
        ValidationException.class,
        () ->
            validator(over, KEY_DEPOSIT, PP_KEY, unknown)
                .applyTransaction(mints, new WitnessSet(List.of())),
        "unknown amount still gets the bound — the 1e15 mint stays rejected");

    Transaction.Input under = new Transaction.Input(filled(32, 0x0C), 0);
    // in 11 + refund 1 == out 11 + fee 1.
    Transaction honest = tx(12, under, 11_000_000, crossTxUnreg(c, KEY_DEPOSIT / 2));
    assertDoesNotThrow(
        () ->
            validator(under, 11_000_000, PP_KEY, unknown)
                .applyTransaction(honest, new WitnessSet(List.of())),
        "and a below-parameter refund still settles — unknown means fall back, not reject");
  }

  /** (−) The tag-17 twin of the recorded-deposit inequality ({@code ConwayDRepIncorrectRefund}). */
  @Test
  void aCrossTxDRepRefundUnequalToTheRecordedDepositIsRejectedEvenBelowTheParameter() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x0D), 0);
    Credential c = cred(0x1D);
    long declared = DREP_DEPOSIT / 2;
    // in 11 + refund 250 == out (11 + 250 - 1) + fee 1.
    Transaction t = tx(13, spent, 10_000_000 + declared, crossTxUnregDRep(c, declared));

    assertThrows(
        ValidationException.class,
        () ->
            validator(spent, 11_000_000, PP_DREP, CertState.EMPTY.registerDRep(c, DREP_DEPOSIT))
                .applyTransaction(t, new WitnessSet(List.of())),
        "the reg_drep recorded 500 ADA; refunding 250 mints the difference");
  }

  /** (+) The tag-17 twin of the governance-decrease acceptance. */
  @Test
  void aCrossTxDRepRefundEqualToTheRecordedDepositIsAcceptedAboveTodaysParameter() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x0E), 0);
    Credential c = cred(0x1E);
    long recorded = 2 * DREP_DEPOSIT; // registered before a governance decrease to DREP_DEPOSIT
    // in 11 + refund 1000 == out (10 + 1000) + fee 1.
    Transaction t = tx(14, spent, 10_000_000 + recorded, crossTxUnregDRep(c, recorded));

    assertDoesNotThrow(
        () ->
            validator(spent, 11_000_000, PP_DREP, CertState.EMPTY.registerDRep(c, recorded))
                .applyTransaction(t, new WitnessSet(List.of())),
        "refund == the reg_drep's recorded deposit is chain-valid above today's ppDRepDeposit");
  }

  /**
   * (+) THE SEED SURVIVES A RESTART. The recorded deposit for a credential registered
   * <em>before</em> the bootstrap snapshot comes from {@code
   * SnapshotLoader.loadAccountDeposits} → {@code LedgerState.seedStakeDeposits}, and the validation
   * projection reads it back through {@code LedgerState.stakeDepositOf}. If the checkpoint dropped
   * it, every restart would silently demote those accounts to {@link CertState#DEPOSIT_UNKNOWN} —
   * still safe (the bound), but it would quietly undo the exactness this change buys. Pin the round
   * trip through the real checkpoint codec, at the current {@code FORMAT_VERSION}.
   */
  @Test
  void theCheckpointRoundTripPreservesTheSeededDeposits() {
    Credential preSnapshot = cred(0x1F);
    Credential folded = cred(0x20);
    LedgerState s = new LedgerState();
    s.seedStakeDeposits(new HashMap<>(Map.of(preSnapshot, 2 * KEY_DEPOSIT)));
    s.applyStakeCerts(
        new StakeDelegationCerts.TxStakeCerts(
            List.of(),
            List.of(folded),
            List.of(),
            List.of(),
            List.of(),
            new HashMap<>(Map.of(folded, KEY_DEPOSIT))));

    LedgerState back = new LedgerState();
    back.restore(
        LedgerStateCheckpointCodec.decode(LedgerStateCheckpointCodec.encode(s.snapshot())));

    assertEquals(
        2 * KEY_DEPOSIT,
        back.stakeDepositOf(preSnapshot).orElseThrow(),
        "the snapshot-seeded (pre-snapshot) deposit must survive the checkpoint");
    assertEquals(
        KEY_DEPOSIT,
        back.stakeDepositOf(folded).orElseThrow(),
        "and so must the folded post-snapshot one");
  }
}
