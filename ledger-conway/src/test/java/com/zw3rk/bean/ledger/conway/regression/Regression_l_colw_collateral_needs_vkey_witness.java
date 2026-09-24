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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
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
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * L-COLW — collateral inputs belong to the vkey-witness need set, and collateral inputs must
 * resolve in the UTxO even when the transaction carries no redeemers.
 *
 * <p><b>Half one — the witness need set (catalogue UTX-32, CONSENSUS-CRITICAL).</b> {@code
 * getShelleyWitsVKeyNeeded} folds over {@code spendableInputsTxBodyF}, which for Babbage/Conway is
 * {@code inputs ∪ collateralInputs} ({@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/TxBody.hs:341-342}, used by {@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/UTxO.hs:217}); reference inputs are never included.
 * bean computed exactly that set — {@code bootstrapSpendableInputs} — but wired it into {@code
 * neededKeyInputs} only when the Byron bootstrap gate was on ({@code --enforce-validation}
 * <em>and</em> {@code -Dcardano.bean.bootstrap-witness.enforce=true}, default false), so by default
 * the need set was the spending inputs alone.
 *
 * <p>The attack: a Plutus transaction names a third party's vkey-locked UTxO as collateral and
 * carries no signature from them. Upstream raises {@code MissingVKeyWitnessesUTXOW}; bean admitted
 * it, diffused it and packed it (a self-orphan), and on the {@code is_valid=false} branch seized
 * the victim's collateral.
 *
 * <p><b>Half two — the missing-input scan.</b> {@code requireInputs} scanned {@link
 * Transaction#readInputs()} = {@code inputs ∪ referenceInputs}, and the collateral family that
 * covers collateral existence is gated on {@code !redeemers.isEmpty()}. Upstream's {@code
 * validateBadInputsUTxO utxo allInputs} with {@code allInputs = spend ∪ collateral ∪ reference}
 * runs for <em>every</em> transaction ({@code
 * eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:373-375}) — catalogue FEE-51: "A
 * collateral input naming a non-existent {@code TxIn} fails with {@code BadInputsUTxO} whether or
 * not there are redeemers." So a redeemer-less transaction naming a non-existent collateral input
 * escaped the check entirely.
 *
 * <p>The positive cases pin that a transaction which <em>does</em> sign its collateral is still
 * admitted unchanged: the fix tightens both admission and the block path, so the no-false-reject
 * side is load-bearing (#156).
 */
final class Regression_l_colw_collateral_needs_vkey_witness {

  private static final HexFormat HEX = HexFormat.of();

  /** The transaction author; signs the spending input. */
  private static final byte[] ALICE_SEED = filled(32, 0x11);

  /** A third party whose UTxO is named as collateral without their consent. */
  private static final byte[] VICTIM_SEED = filled(32, 0x22);

  private static final byte[] ALICE_HASH = Blake2b.hash224(Ed25519.derivePublicKey(ALICE_SEED));
  private static final byte[] VICTIM_HASH = Blake2b.hash224(Ed25519.derivePublicKey(VICTIM_SEED));

  private static final byte[] TX_ID = Blake2b.hash256(new byte[] {0x2A});
  private static final Transaction.Input SPENT = new Transaction.Input(filled(32, 0x01), 0);
  private static final Transaction.Input COLLATERAL = new Transaction.Input(filled(32, 0x02), 0);

  private static final long FEE = 1_000_000L;

  /** collateralPercentage = 150 → 2_000_000 clears the 1_500_000 the fee demands. */
  private static final long COLLATERAL_COIN = 2_000_000L;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static ProtocolParams pp() {
    return new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.ZERO, 150);
  }

  /** A chain-VALID tx spending {@link #SPENT} and pledging {@code collateral}. */
  private static Transaction tx(Transaction.Collateral collateral) {
    return new Transaction(
        TX_ID, List.of(SPENT), List.of(), FEE, 0, 0, Certificates.NONE, collateral);
  }

  private static Transaction.Collateral pledging(Transaction.Input... inputs) {
    return new Transaction.Collateral(List.of(inputs), null, 0);
  }

  private static WitnessSet.VkeyWitness signature(byte[] seed) {
    return new WitnessSet.VkeyWitness(Ed25519.derivePublicKey(seed), Ed25519.sign(seed, TX_ID));
  }

  private static List<WitnessSet.VkeyWitness> signatures(byte[]... seeds) {
    return Arrays.stream(seeds)
        .map(Regression_l_colw_collateral_needs_vkey_witness::signature)
        .toList();
  }

  /** A redeemer-bearing witness set signed by the listed seeds — i.e. a Plutus transaction. */
  private static WitnessSet plutusWitnessSignedBy(byte[]... seeds) {
    return new WitnessSet(
        signatures(seeds),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(
            new WitnessSet.Redeemer(
                WitnessSet.Redeemer.Tag.SPEND, 0, new byte[] {(byte) 0xF6}, null, 1, 1)));
  }

  private static WitnessSet redeemerlessWitnessSignedBy(byte[]... seeds) {
    return new WitnessSet(signatures(seeds));
  }

  private static UtxoEntry keyLocked(long coin, byte[] keyHash) {
    return new UtxoEntry(coin, Credential.keyHash(keyHash), MultiAsset.EMPTY);
  }

  /** {@link #SPENT} locked to Alice; {@link #COLLATERAL} locked to {@code collateralOwner}. */
  private static Map<Transaction.Input, UtxoEntry> utxo(byte[] collateralOwner) {
    Map<Transaction.Input, UtxoEntry> u = new HashMap<>();
    u.put(SPENT, keyLocked(FEE, ALICE_HASH));
    if (collateralOwner != null) {
      u.put(COLLATERAL, keyLocked(COLLATERAL_COIN, collateralOwner));
    }
    return u;
  }

  // ---- (−) half one: unsigned third-party collateral ----------------------

  @Test
  void admissionRejectsAPlutusTxWhoseCollateralIsAnUnsignedThirdPartyUtxo() {
    Transaction t = tx(pledging(COLLATERAL));
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () ->
                new LedgerValidator(utxo(VICTIM_HASH), pp())
                    .applyTransaction(t, plutusWitnessSignedBy(ALICE_SEED)),
            "collateral is part of spendableInputsTxBodyF, so the victim's payment key must sign");
    ConwayApplyTxErr.MissingSignatories missing =
        assertInstanceOf(
            ConwayApplyTxErr.MissingSignatories.class, e.structuredError().orElse(null));
    assertTrue(
        missing.keyHashes().stream().anyMatch(h -> Arrays.equals(h, VICTIM_HASH)),
        "the reject names the victim's key hash; got " + render(missing));
  }

  @Test
  void theChainValidBlockBranchRejectsUnsignedThirdPartyCollateralToo() {
    Transaction t = tx(pledging(COLLATERAL));
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(
            t,
            filled(10, 0),
            plutusWitnessSignedBy(ALICE_SEED),
            filled(10, 0),
            null,
            /* valid= */ true);
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> new LedgerValidator(utxo(VICTIM_HASH), pp()).applyBlockTransaction(blockTx),
            "UTXOW runs before the is_valid split, so the block path must reject it as well");
    assertInstanceOf(ConwayApplyTxErr.MissingSignatories.class, e.structuredError().orElse(null));
  }

  // ---- (−) half two: redeemer-less tx with unresolvable collateral --------

  @Test
  void admissionRejectsARedeemerlessTxNamingANonExistentCollateralInput() {
    // No redeemers, so upstream's feesOK collateral family is skipped — but validateBadInputsUTxO
    // over allInputs still runs, and this collateral input does not resolve.
    Transaction t = tx(pledging(COLLATERAL));
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () ->
                new LedgerValidator(utxo(null), pp())
                    .applyTransaction(t, redeemerlessWitnessSignedBy(ALICE_SEED)),
            "allInputs = spend ∪ collateral ∪ reference is scanned for every tx (FEE-51)");
    ConwayApplyTxErr.BadInputsUtxo bad =
        assertInstanceOf(ConwayApplyTxErr.BadInputsUtxo.class, e.structuredError().orElse(null));
    assertTrue(bad.inputs().contains(COLLATERAL), "the reject names the collateral input");
  }

  @Test
  void theBlockPathRejectsARedeemerlessTxNamingANonExistentCollateralInput() {
    Transaction t = tx(pledging(COLLATERAL));
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(
            t,
            filled(10, 0),
            redeemerlessWitnessSignedBy(ALICE_SEED),
            filled(10, 0),
            null,
            /* valid= */ true);
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> new LedgerValidator(utxo(null), pp()).applyBlockTransaction(blockTx),
            "the followed-block path runs the same unconditional scan");
    assertInstanceOf(ConwayApplyTxErr.BadInputsUtxo.class, e.structuredError().orElse(null));
  }

  // ---- (+) the well-formed transaction is untouched -----------------------

  @Test
  void aPlutusTxThatSignsItsOwnCollateralIsStillAdmitted() {
    // The collateral owner's key now signs — i.e. it is the author's own collateral. Nothing about
    // this transaction changed, and tightening the need set must not touch it.
    Transaction t = tx(pledging(COLLATERAL));
    assertDoesNotThrow(
        () ->
            new LedgerValidator(utxo(VICTIM_HASH), pp())
                .applyTransaction(t, plutusWitnessSignedBy(ALICE_SEED, VICTIM_SEED)));
  }

  @Test
  void aPlutusTxWhoseCollateralIsItsOwnSpendingInputIsStillAdmitted() {
    // Collateral ∪ inputs dedupes: Alice's single signature covers both occurrences of SPENT.
    Map<Transaction.Input, UtxoEntry> u = new HashMap<>();
    u.put(SPENT, keyLocked(FEE, ALICE_HASH));
    u.put(COLLATERAL, keyLocked(COLLATERAL_COIN, ALICE_HASH));
    Transaction t = tx(pledging(SPENT, COLLATERAL));
    assertDoesNotThrow(
        () -> new LedgerValidator(u, pp()).applyTransaction(t, plutusWitnessSignedBy(ALICE_SEED)));
  }

  @Test
  void aRedeemerlessTxWithNoCollateralAtAllIsStillAdmitted() {
    // The empty union must stay empty: an ordinary payment pledges no collateral, and the
    // missing-input scan must not invent one.
    Transaction t = tx(Transaction.Collateral.NONE);
    assertDoesNotThrow(
        () ->
            new LedgerValidator(utxo(null), pp())
                .applyTransaction(t, redeemerlessWitnessSignedBy(ALICE_SEED)));
  }

  @Test
  void aByronLockedCollateralInputStillNeedsNoShelleyVkeyWitness() {
    // A bootstrap (Byron) collateral output has no Shelley payment credential; upstream's
    // isKeyHashAddr accepts it and the Shelley need set contributes nothing for it. The Byron
    // bootstrap arm stays behind its own gate, so this must remain admitted.
    Map<Transaction.Input, UtxoEntry> u = new HashMap<>();
    u.put(SPENT, keyLocked(FEE, ALICE_HASH));
    u.put(COLLATERAL, UtxoEntry.ofCoin(COLLATERAL_COIN));
    Transaction t = tx(pledging(COLLATERAL));
    assertDoesNotThrow(
        () -> new LedgerValidator(u, pp()).applyTransaction(t, plutusWitnessSignedBy(ALICE_SEED)));
  }

  private static String render(ConwayApplyTxErr.MissingSignatories missing) {
    return missing.keyHashes().stream().map(HEX::formatHex).toList().toString();
  }
}
