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
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.fundedUtxo;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.plutusV3;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.refs;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.registeredAccounts;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.scriptRewardAccount;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.scriptRewardCredential;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.validator;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.withReferenceScript;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.withdrawalTx;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Finding 2, test 5 — a LEGACY (Plutus V1–V3) transaction still has to drain the account exactly,
 * and both of upstream's script-resolution sources must be seen.
 *
 * <p>{@code legacyMode} at cardano-ledger {@code 1587f21a7d1306dc590c2749a5c66232ef66aad0} is
 *
 * <pre>
 *   (newStAnnTxCache, plutusScriptsUsed) =
 *     resolveNeededPlutusScriptsWithPurpose protVer scriptsProvided scriptsNeeded stAnnTxCache
 *   languagesUsed = Set.fromList [plutusLanguage spr | (_, SupportedPlutusRunnable spr) &lt;- plutusScriptsUsed]
 *   dsattPlutusLegacyMode = not $ Set.null $ Set.filter (&lt;= PlutusV3) languagesUsed
 * </pre>
 *
 * ({@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra.hs:126-156}) — the needed ∧ RESOLVED Plutus
 * scripts, where {@code scriptsNeeded = getDijkstraScriptsNeeded} covers the <b>rewarding</b>
 * purpose (a script-credential reward account) and {@code scriptsProvided = getScriptsProvided
 * utxo tx} is the witness set <b>plus reference scripts</b> ({@code Dijkstra/UTxO.hs:164-197}).
 *
 * <p>This is the single most dangerous way to get this fix wrong. A legacy-mode FALSE NEGATIVE
 * applies the permissive rule to a transaction the network judges by exact drain, so bean admits,
 * forges and votes for a partial drain the network rejects — self-orphaned blocks, with no loud
 * symptom. Both variants below exist because each pins one resolution source.
 *
 * <p><b>Teeth:</b> compute {@code plutusLegacyMode} from the witness set alone and the
 * reference-script variant goes green-when-it-should-be-red; drop the needed-set intersection and
 * an unrelated provided script starts forcing legacy mode.
 */
final class Regression_w36_legacy_script_tx_exact_drain {

  private static final WitnessSet.PlutusScript V3 = plutusV3(0x5A);
  private static final long DECLARED = BALANCE - 40_000L;

  /** Variant 1 — the V3 script is supplied in the WITNESS SET (resolution source 1). */
  @Test
  void aWitnessSetV3ScriptKeepsTheTransactionOnTheExactDrainBranch() {
    byte[] input = filled(32, 0xA5);
    byte[] tx =
        withdrawalTx(
            input, scriptRewardAccount(V3.scriptHash()), DECLARED, List.of(V3), List.of());

    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> legacyValidator(fundedUtxo(input)).validate(decode(tx, LeiosPrototype.W36)),
            "the withdrawal's own reward account is script-locked, so the V3 script is NEEDED and"
                + " RESOLVED — legacyMode holds and exact drain still binds");
    assertInstanceOf(
        ConwayApplyTxErr.IncompleteWithdrawals.class,
        rejected.structuredError().orElseThrow(),
        "the legacy branch reports IncompleteWithdrawals (Entities.hs:113), never the non-legacy"
            + " ExceededBalancesInWithdrawals");
  }

  /** Variant 2 — the same V3 script arrives as a REFERENCE SCRIPT (resolution source 2). */
  @Test
  void aReferenceScriptV3KeepsTheTransactionOnTheExactDrainBranch() {
    byte[] input = filled(32, 0xA6);
    byte[] reference = filled(32, 0xA7);
    byte[] tx =
        withdrawalTx(
            input,
            scriptRewardAccount(V3.scriptHash()),
            DECLARED,
            List.of(),
            refs(reference));

    Map<Transaction.Input, UtxoEntry> utxo = fundedUtxo(input);
    utxo.put(new Transaction.Input(reference, 0), withReferenceScript(V3));

    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> legacyValidator(utxo).validate(decode(tx, LeiosPrototype.W36)),
            "getScriptsProvided reads reference scripts too, so the needed V3 resolves and"
                + " legacyMode still holds — a witness-set-only predicate misses this and silently"
                + " applies the permissive rule to a legacy transaction");
    assertInstanceOf(
        ConwayApplyTxErr.IncompleteWithdrawals.class,
        rejected.structuredError().orElseThrow());
  }

  /** The legacy branch must still ACCEPT the exact drain it always accepted. */
  @Test
  void aLegacyTransactionThatDrainsExactlyIsStillValid() {
    byte[] input = filled(32, 0xA8);
    byte[] tx =
        withdrawalTx(input, scriptRewardAccount(V3.scriptHash()), BALANCE, List.of(V3), List.of());
    assertDoesNotThrow(
        () -> legacyValidator(fundedUtxo(input)).validate(decode(tx, LeiosPrototype.W36)),
        "legacyMode restores the OLD rule, not a stricter one");
  }

  private static DijkstraLedgerValidator legacyValidator(Map<Transaction.Input, UtxoEntry> utxo) {
    return validator(
        utxo, registeredAccounts(Map.of(scriptRewardCredential(V3.scriptHash()), BALANCE)));
  }
}
