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
package com.zw3rk.bean.ledger.dijkstra.regression;

import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.BALANCE;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.decode;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.filled;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.hierarchyUtxo;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.hierarchyWithParentWithdrawal;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.plutusV3;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.refs;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.registeredAccounts;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.scriptRewardAccount;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.scriptRewardCredential;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.subEntryWithReferenceScript;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.validator;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Finding 2, adversarial follow-up — {@code getScriptsProvided} is <b>RECURSIVE</b> over
 * sub-transactions, so a PARENT-needed Plutus V1–V3 script supplied only at SUB level still puts
 * the top transaction in legacy mode.
 *
 * <p>cardano-ledger {@code 1587f21a7d1306dc590c2749a5c66232ef66aad0}, {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/UTxO.hs:166-185}: {@code
 * getDijkstraScriptsProvided} for a {@code TopTx} unions {@code getBabbageScriptsProvided} over the
 * top transaction <em>and every sub-transaction</em>, each contributing its witness scripts and the
 * reference scripts on its {@code referenceInputs ∪ inputs}. {@code Dijkstra.hs:128-130} states it
 * outright: "getScriptsProvided is recursive and will collect all scripts from sub-transactions."
 * {@code getScriptsNeeded}, by contrast, is per body ({@code UTxO.hs:187-197}) — so the needed set
 * stays the parent's while the provided set spans the whole hierarchy.
 *
 * <p><b>The transaction this pins.</b> The parent withdraws {@code D < B} from a SCRIPT-credential
 * reward account, which makes that script hash <em>needed</em> by the parent (the rewarding
 * purpose). The V3 script itself is a reference script on a SUB-transaction's input. The parent
 * also carries one reference input, so the parent's missing-script-witness check defers ({@code
 * usesReferenceScripts}) and nothing else rejects the transaction.
 *
 * <p>Upstream resolves that V3 recursively ⇒ {@code legacyMode} ⇒ exact drain ⇒ the network REJECTS
 * the partial withdrawal. A parent-only provided set does not see it ⇒ {@code UP_TO_BALANCE} ⇒ bean
 * ACCEPTS, folds, votes for and may forge a transaction the network rejects. That is a silent,
 * consensus-unsafe legacy-mode false negative — the single most dangerous way to get this rule
 * wrong.
 *
 * <p><b>Not</b> fixed by failing closed on "this transaction has sub-transactions": that would
 * refuse the network-valid non-legacy hierarchy partial withdrawal that {@code
 * Regression_w36_parent_partial_withdrawal} pins as accepted. The provided set has to actually be
 * computed over the hierarchy, intersected with the same parent needed-set.
 *
 * <p>The sibling shape — a V3 in a sub WITNESS SET — is already shadowed by the sub level's own
 * {@code requireNoExtraneousScriptWitnesses}, which rejects the whole transaction. That is at worst
 * too strict, so it is out of scope here.
 */
final class Regression_w36_legacy_reference_script_on_sub_input {

  private static final WitnessSet.PlutusScript V3 = plutusV3(0x7C);

  private static final byte[] PARENT_IN = filled(32, 0xD1);
  private static final byte[] SUB_IN = filled(32, 0xD2);
  private static final byte[] PARENT_REF = filled(32, 0xD3);

  private static final long DECLARED = BALANCE - 40_000L;

  // ---- (−) THE TEETH: the sub-level reference script makes the PARENT legacy ----

  @Test
  void aV3ReferenceScriptOnASubInputKeepsTheParentOnTheExactDrainBranch() {
    byte[] tx =
        hierarchyWithParentWithdrawal(
            PARENT_IN, SUB_IN, scriptRewardAccount(V3.scriptHash()), DECLARED, refs(PARENT_REF));

    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () ->
                validator(utxoWithSubReferenceScript(), accounts())
                    .validate(decode(tx, LeiosPrototype.W36)),
            "getScriptsProvided is recursive: the V3 the PARENT needs resolves against a SUB's"
                + " reference script, so legacyMode holds and the partial withdrawal must be"
                + " rejected exactly as the network rejects it");
    assertInstanceOf(
        ConwayApplyTxErr.IncompleteWithdrawals.class,
        rejected.structuredError().orElseThrow(),
        "the legacy branch reports IncompleteWithdrawals, never the non-legacy"
            + " ExceededBalancesInWithdrawals");
  }

  // ---- (+) the legacy branch still accepts what it always accepted -------------

  @Test
  void anExactDrainIsStillValidUnderThatSameHierarchy() {
    byte[] tx =
        hierarchyWithParentWithdrawal(
            PARENT_IN, SUB_IN, scriptRewardAccount(V3.scriptHash()), BALANCE, refs(PARENT_REF));

    assertDoesNotThrow(
        () ->
            validator(utxoWithSubReferenceScript(), accounts())
                .validate(decode(tx, LeiosPrototype.W36)),
        "legacyMode restores the OLD rule, not a stricter one");
  }

  // ---- (+) the CONTROL: no sub-level script ⇒ still non-legacy ⇒ still accepted --

  @Test
  void theSameHierarchyWithoutTheSubScriptStaysNonLegacy() {
    byte[] tx =
        hierarchyWithParentWithdrawal(
            PARENT_IN, SUB_IN, scriptRewardAccount(V3.scriptHash()), DECLARED, refs(PARENT_REF));

    // Identical body; the only difference is that NOTHING in the hierarchy provides the V3. A
    // needed hash that resolves to nothing contributes nothing to languagesUsed (Dijkstra.hs:149),
    // so the transaction is non-legacy and the partial withdrawal is admissible. This is the guard
    // against "fail closed whenever sub-transactions exist", which would be a false reject.
    assertDoesNotThrow(
        () ->
            validator(utxoWithoutAnyScript(), accounts()).validate(decode(tx, LeiosPrototype.W36)),
        "an unresolvable needed hash must not force the exact-drain branch");
  }

  // ---- fixtures ---------------------------------------------------------------

  private static com.zw3rk.bean.ledger.conway.RewardAccountView accounts() {
    return registeredAccounts(Map.of(scriptRewardCredential(V3.scriptHash()), BALANCE));
  }

  /**
   * The sub's spend input carries the V3 as a reference script; the parent's ref input is plain.
   */
  private static Map<Transaction.Input, UtxoEntry> utxoWithSubReferenceScript() {
    Map<Transaction.Input, UtxoEntry> utxo = utxoWithoutAnyScript();
    utxo.put(new Transaction.Input(SUB_IN, 0), subEntryWithReferenceScript(V3));
    return utxo;
  }

  private static Map<Transaction.Input, UtxoEntry> utxoWithoutAnyScript() {
    Map<Transaction.Input, UtxoEntry> utxo = hierarchyUtxo(PARENT_IN, SUB_IN);
    utxo.put(
        new Transaction.Input(PARENT_REF, 0),
        new UtxoEntry(
            1_000L,
            W36WithdrawalFixtures.keyRewardCredential(),
            com.zw3rk.bean.ledger.conway.MultiAsset.EMPTY,
            1));
    return utxo;
  }
}
