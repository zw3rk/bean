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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression for <b>BEAN-AR2-02</b> — the collateral rule family bound only on the chain-invalid
 * branch of a followed block, so the mempool admitted (and {@code retainForgeable} then packed) a
 * redeemers-bearing transaction whose collateral every stock node's mempool refuses.
 *
 * <p>Upstream (cardano-ledger {@code 9edd1c664054803348e5f9edfa13529e4e844284},
 * {@code eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:187-197}):
 *
 * <pre>{@code
 *  in sequenceA_
 *       [ -- Part 1: minfee pp tx ≤ txfee txBody
 *         failureUnless (minFee <= theFee) (…FeeTooSmallUTxO…)
 *       , -- Part 2: (txrdmrs tx ≠ ∅ ⇒ validateCollateral)
 *         unless (null $ tx ^. witsTxL . rdmrsTxWitsL . unRedeemersL) $
 *           validateTotalCollateral pp txBody utxoCollateral
 *       ]
 * }</pre>
 *
 * <p>{@code feesOK} is invoked once per transaction by the UTXO rule ({@code Utxo.hs:370-371},
 * reached in Conway via {@code Babbage.babbageUtxoValidation}), i.e. on the mempool admission path
 * and on both branches of a followed block — {@code is_valid} plays no part in the gate. The gate is
 * the <em>redeemers</em>, nothing else. The five parts are (Utxo.hs:226-242):
 *
 * <pre>{@code
 * validateTotalCollateral pp txBody utxoCollateral =
 *   sequenceA_
 *     [ Alonzo.validateScriptsNotPaidUTxO utxoCollateral          -- Part 3: vkey-locked only
 *     , validateCollateralContainsNonADA txBody utxoCollateral    -- Part 4: ada-only balance
 *     , Alonzo.validateInsufficientCollateral pp txBody bal       -- Part 5: bal*100 >= txfee*pct
 *     , validateCollateralEqBalance bal (txBody ^. totalCollateralTxBodyL)  -- Part 6
 *     , failureIf (null utxoCollateral) (Alonzo.NoCollateralInputs @era)    -- Part 7
 *     ]
 * }</pre>
 *
 * <p>and {@code allInputs = spendInputs ∪ collInputs ∪ refInputs} must resolve in the UTxO
 * ({@code Utxo.hs:373-375}) — {@link Transaction#readInputs()} excluded collateral, so bean did not
 * check that either.
 *
 * <p>Before the fix, {@link LedgerValidator#applyTransaction} ran {@code requireCollateralInputs}
 * alone — the {@code maxCollateralInputs} <em>count cap</em> — and every case below was admitted.
 */
final class Regression_ar2_02_collateral_family_at_admission {

  private static final byte[] SEED = filled(32, 0x42);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static WitnessSet witnessWithRedeemer(byte[] txId) {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    return new WitnessSet(
        List.of(new WitnessSet.VkeyWitness(vkey, Ed25519.sign(SEED, txId))),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(
            new WitnessSet.Redeemer(
                WitnessSet.Redeemer.Tag.SPEND, 0, new byte[] {(byte) 0xF6}, null, 1, 1)));
  }

  private static WitnessSet witnessWithoutRedeemer(byte[] txId) {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    return new WitnessSet(List.of(new WitnessSet.VkeyWitness(vkey, Ed25519.sign(SEED, txId))));
  }

  /** collateralPercentage = 150, no other limit engaged. */
  private static ProtocolParams pp() {
    return new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.ZERO, 150);
  }

  private static final byte[] TX_ID = Blake2b.hash256(new byte[] {0x2A});
  private static final Transaction.Input SPENT = new Transaction.Input(filled(32, 0x01), 0);
  private static final Transaction.Input COLLATERAL = new Transaction.Input(filled(32, 0x02), 0);

  /** A chain-VALID transaction paying {@code fee}, spending {@link #SPENT}, with {@code collateral}. */
  private static Transaction tx(long fee, Transaction.Collateral collateral) {
    return new Transaction(
        TX_ID, List.of(SPENT), List.of(), fee, 0, 0, Certificates.NONE, collateral);
  }

  private static Map<Transaction.Input, UtxoEntry> utxo(UtxoEntry collateralEntry, long spentCoin) {
    Map<Transaction.Input, UtxoEntry> u = new HashMap<>();
    u.put(SPENT, UtxoEntry.ofCoin(spentCoin));
    if (collateralEntry != null) {
      u.put(COLLATERAL, collateralEntry);
    }
    return u;
  }

  // ---- admission (mempool) ------------------------------------------------

  @Test
  void admissionRejectsARedeemerTxWithNoCollateralAtAll() {
    // Part 7. fee 1_000_000 conserves against the spent input; no collateral is pledged.
    Transaction t = tx(1_000_000, Transaction.Collateral.NONE);
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () ->
                new LedgerValidator(utxo(null, 1_000_000), pp())
                    .applyTransaction(t, witnessWithRedeemer(TX_ID)),
            "a redeemers-bearing tx with no collateral is refused by the node's mempool");
    assertInstanceOf(ConwayApplyTxErr.NoCollateralInputs.class, e.structuredError().orElse(null));
  }

  @Test
  void admissionRejectsACollateralInputMissingFromTheUtxo() {
    // validateBadInputsUTxO over allInputs: the collateral input is not in the UTxO.
    Transaction t = tx(1_000_000, new Transaction.Collateral(List.of(COLLATERAL), null, 0));
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () ->
                new LedgerValidator(utxo(null, 1_000_000), pp())
                    .applyTransaction(t, witnessWithRedeemer(TX_ID)),
            "collateral inputs join the spend/reference inputs in the BadInputsUTxO set");
    // No collateral input resolves, so upstream's Part 7 (`null utxoCollateral`) is the verdict.
    assertInstanceOf(ConwayApplyTxErr.NoCollateralInputs.class, e.structuredError().orElse(null));
  }

  @Test
  void admissionRejectsScriptLockedCollateral() {
    // Part 3 (validateScriptsNotPaidUTxO / vKeyLocked): collateral must be vkey-locked.
    UtxoEntry scriptLocked =
        new UtxoEntry(
            10_000_000L, Credential.scriptHash(filled(28, 0x5C)), MultiAsset.EMPTY);
    Transaction t = tx(1_000_000, new Transaction.Collateral(List.of(COLLATERAL), null, 0));
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () ->
                new LedgerValidator(utxo(scriptLocked, 1_000_000), pp())
                    .applyTransaction(t, witnessWithRedeemer(TX_ID)),
            "a script-locked collateral input is ScriptsNotPaidUTxO");
    assertInstanceOf(ConwayApplyTxErr.ScriptsNotPaidUtxo.class, e.structuredError().orElse(null));
  }

  @Test
  void admissionRejectsCollateralBelowTheDeclaredFeePercentage() {
    // Part 5: bal * 100 >= txfee * collateralPercentage. fee 1_000_000 * 150% = 1_500_000 required;
    // 1_000_000 of collateral is short.
    UtxoEntry thin = UtxoEntry.ofCoin(1_000_000L);
    Transaction t = tx(1_000_000, new Transaction.Collateral(List.of(COLLATERAL), null, 0));
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () ->
                new LedgerValidator(utxo(thin, 1_000_000), pp())
                    .applyTransaction(t, witnessWithRedeemer(TX_ID)),
            "insufficient collateral is refused at admission, not only inside a followed block");
    assertInstanceOf(ConwayApplyTxErr.InsufficientCollateral.class, e.structuredError().orElse(null));

    // 2_000_000 clears 1.5 x the fee → admitted.
    assertDoesNotThrow(
        () ->
            new LedgerValidator(utxo(UtxoEntry.ofCoin(2_000_000L), 1_000_000), pp())
                .applyTransaction(t, witnessWithRedeemer(TX_ID)));
  }

  @Test
  void admissionRejectsAMismatchedDeclaredTotalCollateral() {
    // Part 6: (txcoll ≠ ◇) ⇒ balance = txcoll. Σ inputs 5_000_000, no return, declared 4_000_000.
    Transaction t =
        tx(1_000_000, new Transaction.Collateral(List.of(COLLATERAL), null, 4_000_000));
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () ->
                new LedgerValidator(utxo(UtxoEntry.ofCoin(5_000_000L), 1_000_000), pp())
                    .applyTransaction(t, witnessWithRedeemer(TX_ID)),
            "a bogus total_collateral field is refused at admission");
    assertInstanceOf(ConwayApplyTxErr.IncorrectTotalCollateral.class, e.structuredError().orElse(null));
  }

  @Test
  void admissionRejectsANonAdaCollateralBalance() {
    // Part 4: the collateral BALANCE must be ada-only; here nothing returns the asset.
    Map<AssetId, BigInteger> assets = new HashMap<>();
    assets.put(new AssetId(filled(28, 0xAB), new byte[] {0x42}), BigInteger.valueOf(7));
    UtxoEntry withAssets = new UtxoEntry(5_000_000L, null, new MultiAsset(assets));
    Transaction t = tx(1_000_000, new Transaction.Collateral(List.of(COLLATERAL), null, 0));
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () ->
                new LedgerValidator(utxo(withAssets, 1_000_000), pp())
                    .applyTransaction(t, witnessWithRedeemer(TX_ID)),
            "a non-ada collateral balance is refused at admission");
    assertInstanceOf(ConwayApplyTxErr.NonAdaCollateral.class, e.structuredError().orElse(null));
  }

  @Test
  void admissionLeavesARedeemerlessTransactionAlone() {
    // The gate is the redeemers (feesOK Part 2). A tx with NO redeemers and no collateral at all
    // must still be admitted — tightening past upstream here would false-reject every ordinary
    // payment.
    Transaction t = tx(1_000_000, Transaction.Collateral.NONE);
    assertDoesNotThrow(
        () ->
            new LedgerValidator(utxo(null, 1_000_000), pp())
                .applyTransaction(t, witnessWithoutRedeemer(TX_ID)));
  }

  // ---- followed block, chain-VALID branch --------------------------------

  @Test
  void theChainValidBlockBranchEnforcesTheFamilyToo() {
    // feesOK runs before the is_valid split, so an is_valid=TRUE tx with short collateral makes the
    // whole block invalid upstream. bean folded it.
    Transaction t = tx(1_000_000, new Transaction.Collateral(List.of(COLLATERAL), null, 0));
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(
            t, filled(10, 0), witnessWithRedeemer(TX_ID), filled(10, 0), null, true);
    assertThrows(
        ValidationException.class,
        () ->
            new LedgerValidator(utxo(UtxoEntry.ofCoin(1_000_000L), 1_000_000), pp())
                .applyBlockTransaction(blockTx),
        "a chain-valid redeemers-bearing tx with short collateral is rejected on the block path");
  }

  @Test
  void aRedeemerlessBlockTransactionIsUnaffected() {
    Transaction t = tx(1_000_000, Transaction.Collateral.NONE);
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(
            t, filled(10, 0), witnessWithoutRedeemer(TX_ID), filled(10, 0), null, true);
    assertDoesNotThrow(
        () -> new LedgerValidator(utxo(null, 1_000_000), pp()).applyBlockTransaction(blockTx));
  }
}
