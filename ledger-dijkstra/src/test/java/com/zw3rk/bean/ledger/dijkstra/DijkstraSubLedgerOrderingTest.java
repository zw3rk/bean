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
package com.zw3rk.bean.ledger.dijkstra;

import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.bodyId;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.bodyWithSubTransactions;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.filled;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.mutableUtxo;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.payCred;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.subTransactionBody;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.tx3;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.viewOf;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.vkey;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.vkeyWitnessSet;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * SUBLEDGERS ordering conformance (M9.2 P1, plan §5.2). Pins how a parent's {@code
 * sub_transactions} (body key 23) relate to each other, resolved against the cardano-ledger
 * reference at the pinned commit ({@link PinnedCddl#COMMIT}).
 *
 * <h2>Verdict: intra-parent output chaining is FORBIDDEN</h2>
 *
 * The reference {@code Rules/SubLedgers.hs} runs the sub-transactions as a sequential {@code foldM}
 * over {@code [StAnnTx SubTx era]} (lines 128-135), threading a working {@code LedgerState}. It
 * would <em>seem</em> a later sub-tx could therefore spend an earlier one's freshly-produced
 * output. It cannot: {@code Rules/SubUtxo.hs} {@code dijkstraSubUtxoTransition} checks <b>every</b>
 * spending input (and reference input) against the <b>constant, pre-fold</b> {@code originalUtxo}
 * carried in {@code SubUtxoEnv} —
 *
 * <pre>
 *   runTest $ Shelley.validateBadInputsUTxO originalUtxo (inputs `Set.union` refInputs)   -- :252
 *   runTest $ Shelley.validateBadInputsUTxO (utxosUtxo utxoState) inputs                   -- :253
 * </pre>
 *
 * <p>Line 252 requires each input to exist in the <em>original</em> UTxO (which never contains a
 * sibling sub-tx's newly-created output) — so chaining is rejected as {@code SubBadInputsUTxO}.
 * Line 253 additionally requires each spend to still be unspent in the <em>working</em> state — the
 * no-double-spend invariant across sub-txs. bean resolves every level against the same read-only
 * original view (matching line 252) plus an explicit cross-level no-double-spend check (matching
 * line 253), so it reproduces the reference exactly: independent sub-txs pass, a chaining attempt
 * is a {@code BadInputsUTxO} rejection. These tests pin both sides.
 */
final class DijkstraSubLedgerOrderingTest {

  private static final byte[] ADDRESS = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);

  @Test
  void acceptsTwoIndependentSubTransactionsSpendingOriginalUtxos() {
    // (+) Parent spends parentIn (1_000_000) -> out 700_000 + fee 300_000. Two INDEPENDENT sub-txs
    // each spend a DISTINCT original UTxO: A spends subInA (400_000) -> out 400_000; B spends
    // subInB
    // (600_000) -> out 600_000. No level touches another's output, no input is shared. The
    // aggregate
    // conserves:
    //   consumed = 1_000_000 + 400_000 + 600_000 = 2_000_000
    //   produced = 700_000 + 400_000 + 600_000 (outputs) + 300_000 (the single parent fee)
    //            = 2_000_000
    // Every level is key-locked by the SEED key and self-witnessed over its own body id -> PASSES.
    byte[] parentIn = filled(32, 0xA1);
    byte[] subInA = filled(32, 0xB2);
    byte[] subInB = filled(32, 0xC3);

    byte[] subABody = subTransactionBody(subInA, 0, ADDRESS, 400_000);
    byte[] subA = tx3(subABody, vkeyWitnessSet(vkey(), bodyId(subABody)));
    byte[] subBBody = subTransactionBody(subInB, 0, ADDRESS, 600_000);
    byte[] subB = tx3(subBBody, vkeyWitnessSet(vkey(), bodyId(subBBody)));

    byte[] rawBody =
        bodyWithSubTransactions(parentIn, 0, ADDRESS, 700_000, 300_000, List.of(subA, subB));
    byte[] tx = tx3(rawBody, vkeyWitnessSet(vkey(), bodyId(rawBody)));

    Map<Transaction.Input, UtxoEntry> utxo = mutableUtxo();
    utxo.put(
        new Transaction.Input(parentIn, 0), new UtxoEntry(1_000_000, payCred(), MultiAsset.EMPTY));
    utxo.put(new Transaction.Input(subInA, 0), new UtxoEntry(400_000, payCred(), MultiAsset.EMPTY));
    utxo.put(new Transaction.Input(subInB, 0), new UtxoEntry(600_000, payCred(), MultiAsset.EMPTY));

    DijkstraLedgerValidator validator = new DijkstraLedgerValidator(viewOf(utxo));
    assertDoesNotThrow(() -> validator.validate(DijkstraTx.decodeTransaction(tx)));
  }

  @Test
  void rejectsIntraParentSubTransactionOutputChaining() {
    // (-) THE conformance vector. Sub-tx B tries to spend sub-tx A's freshly-produced output —
    // input (hash(subABody), 0). That output does NOT exist in the pre-fold UTxO; it would only
    // exist in a WORKING state after A is applied. The reference forbids this at SubUtxo.hs:252
    // (validateBadInputsUTxO ORIGINALutxo ...), so B's input is SubBadInputsUTxO. bean resolves
    // every level against the same original view, so B's input is likewise not found -> the same
    // BadInputsUTxO rejection.
    //
    // Crucially this is a clean distinguisher: had chaining been PERMITTED (a permissive sequential
    // working-view fold), this tx WOULD balance and validate —
    //   consumed = 1_000_000 (parentIn) + 500_000 (subInA) + 500_000 (A's output, spent by B)
    //   produced = 800_000 (parent out) + 500_000 (A out) + 500_000 (B out) + 200_000 (fee)
    //            = 2_000_000 == 2_000_000
    // The rejection therefore pins the FORBIDDEN semantics, not merely a stray missing input.
    byte[] parentIn = filled(32, 0xA1);
    byte[] subInA = filled(32, 0xB2);

    byte[] subABody = subTransactionBody(subInA, 0, ADDRESS, 500_000);
    byte[] subAId = bodyId(subABody); // == the txid that keys A's produced outputs
    byte[] subA = tx3(subABody, vkeyWitnessSet(vkey(), subAId));

    // B spends A's output (subAId, 0) — a freshly-created intra-parent output, never in the view.
    byte[] subBBody = subTransactionBody(subAId, 0, ADDRESS, 500_000);
    byte[] subB = tx3(subBBody, vkeyWitnessSet(vkey(), bodyId(subBBody)));

    byte[] rawBody =
        bodyWithSubTransactions(parentIn, 0, ADDRESS, 800_000, 200_000, List.of(subA, subB));
    byte[] tx = tx3(rawBody, vkeyWitnessSet(vkey(), bodyId(rawBody)));

    // The view holds ONLY the original UTxOs (parentIn, subInA) — never A's produced output.
    Map<Transaction.Input, UtxoEntry> utxo = mutableUtxo();
    utxo.put(
        new Transaction.Input(parentIn, 0), new UtxoEntry(1_000_000, payCred(), MultiAsset.EMPTY));
    utxo.put(new Transaction.Input(subInA, 0), new UtxoEntry(500_000, payCred(), MultiAsset.EMPTY));

    DijkstraLedgerValidator validator = new DijkstraLedgerValidator(viewOf(utxo));
    ValidationException e =
        assertThrows(
            ValidationException.class, () -> validator.validate(DijkstraTx.decodeTransaction(tx)));
    assertTrue(
        e.getMessage().contains("input not found in UTxO"),
        "expected a BadInputsUTxO rejection of the chained sub-tx input (FORBIDDEN chaining), was: "
            + e.getMessage());
  }
}
