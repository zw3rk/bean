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

import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.List;
import java.util.Optional;

/**
 * A decoded Dijkstra transaction body. The Conway-identical fields (keys 0-22) are carried by the
 * embedded {@link Transaction} — decoded by reusing {@link
 * com.zw3rk.bean.ledger.conway.ConwayTx} — so this record adds only what the Dijkstra delta
 * introduces:
 *
 * <ul>
 *   <li>the transaction id over the <em>original</em> body bytes ({@code txId}) — the embedded
 *       Conway {@link Transaction}'s own id is computed over a Conway-only re-projection of the
 *       body (with the Dijkstra keys stripped) and is therefore <b>not</b> authoritative; always
 *       read {@link #txId()} here;
 *   <li>the new body keys, preserved as raw CBOR so the validator increment can interpret them
 *       without re-decoding the whole body: {@code guards} (key 14), {@code subTransactions} (key
 *       23), {@code requiredTopLevelGuards} (key 24 — only present in a {@code
 *       sub_transaction_body}), {@code directDeposits} (key 25), {@code accountBalanceIntervals}
 *       (key 26). Each is {@link Optional#empty()} when the body omits that key.
 * </ul>
 *
 * <p>This record is shared by the top-level {@code transaction_body} and the {@code
 * sub_transaction_body} of a sub-transaction (key 23). The sub-tx body is a strict subset that
 * never carries a fee (key 2), collateral (keys 13/16/17) or nested sub-transactions (key 23), but
 * may carry {@code required_top_level_guards} (key 24), which the top-level body never has. The
 * {@code conway.fee()} of a sub-tx body is therefore always 0 (the single fee is the parent's,
 * accounted at the aggregate — see {@link DijkstraLedgerValidator}).
 *
 * <p>The {@code byte[]} fields are defensively copied in the compact constructor; the generated
 * accessors return the internal arrays, which callers must treat as read-only.
 */
public record DijkstraTransaction(
    byte[] txId,
    Transaction conway,
    Optional<byte[]> guards,
    Optional<byte[]> subTransactions,
    Optional<byte[]> requiredTopLevelGuards,
    Optional<byte[]> directDeposits,
    Optional<byte[]> accountBalanceIntervals,
    Optional<byte[]> startingAccountBalanceIntervals,
    LeiosPrototype prototype) {

  /** Defensive copy of the txid and the preserved raw-CBOR fields (each Optional may be empty). */
  public DijkstraTransaction {
    txId = txId.clone();
    guards = guards.map(byte[]::clone);
    subTransactions = subTransactions.map(byte[]::clone);
    requiredTopLevelGuards = requiredTopLevelGuards.map(byte[]::clone);
    directDeposits = directDeposits.map(byte[]::clone);
    accountBalanceIntervals = accountBalanceIntervals.map(byte[]::clone);
    startingAccountBalanceIntervals = startingAccountBalanceIntervals.map(byte[]::clone);
    java.util.Objects.requireNonNull(prototype, "prototype");
  }

  // ----- Conway-shared field delegates (so callers need not reach through `conway()`) -----

  /** The spending inputs (body key 0). */
  public List<Transaction.Input> inputs() {
    return conway.inputs();
  }

  /** The outputs (body key 1). */
  public List<Transaction.Output> outputs() {
    return conway.outputs();
  }

  /** The fee in lovelace (body key 2). */
  public long fee() {
    return conway.fee();
  }

  /** The certificate summary (body key 4) — tags 0/1 are rejected at decode (Dijkstra delta). */
  public Certificates certificates() {
    return conway.certificates();
  }

  /** The mint/burn bundle (body key 9). */
  public MultiAsset mint() {
    return conway.mint();
  }

  /** The reference inputs (body key 18) — read, not spent. */
  public List<Transaction.Input> referenceInputs() {
    return conway.referenceInputs();
  }

  /** The total withdrawals coin (body key 5). */
  public long withdrawals() {
    return conway.withdrawals();
  }

  /**
   * The typed {@code guards} (body key 14), decoded from the preserved raw CBOR — {@link
   * Optional#empty()} when the body carries no guards. The raw form ({@link #guards()}) is retained
   * verbatim for re-emission and hashing; this is the structured view the validator consumes to map
   * each guard credential to its witness obligation (key-hash → vkey witness, script-hash →
   * guarding-script need). Decoded on demand (the body's id is over the raw bytes, never this).
   */
  public Optional<DijkstraGuards> guardsDecoded() {
    return guards.map(DijkstraGuards::decode);
  }

  /**
   * The typed {@code sub_transactions} (body key 23), decoded from the preserved raw CBOR — {@link
   * Optional#empty()} when the body carries none. Each element is a {@link SubTransaction} (its own
   * {@code sub_transaction_body} + witness set), decoded on demand. The list preserves wire order
   * and is non-empty when present (the CDDL {@code nonempty_oset}). The validator folds each
   * sub-tx's consumed/produced value into the parent's aggregate and phase-1-checks each level (see
   * {@link DijkstraLedgerValidator}). Decoded on demand (the body's id is over the raw bytes, never
   * this).
   */
  public Optional<List<SubTransaction>> subTransactionsDecoded() {
    return subTransactions.map(raw -> SubTransaction.decodeOrderedSet(raw, prototype));
  }

  /**
   * The typed {@code required_top_level_guards} (sub_transaction_body key 24), decoded from the
   * preserved raw CBOR — {@link Optional#empty()} when the body carries none (it is present only in
   * a {@code sub_transaction_body}). A non-empty map from a {@code credential} to a {@code
   * plutus_data} or {@code nil}. The validator enforces the {@code SubMalformedGuardDatums} subset
   * bean can decide with no state — a key-hash credential must carry a nil datum (see {@link
   * RequiredTopLevelGuards} + {@link DijkstraLedgerValidator}). Decoded on demand (the body's id is
   * over the raw bytes).
   */
  public Optional<RequiredTopLevelGuards> requiredTopLevelGuardsDecoded() {
    return requiredTopLevelGuards.map(RequiredTopLevelGuards::decode);
  }

  /**
   * The typed {@code direct_deposits} (body key 25), decoded from the preserved raw CBOR — {@link
   * Optional#empty()} when the body carries none. A non-empty map from a 29-byte {@code
   * reward_account} to a {@code coin}. The validator enforces the reward-account network-id check
   * ({@code WrongNetworkInDirectDeposit}); {@code direct_deposits} is <em>not</em> a
   * value-conservation term (confirmed against Dijkstra {@code UTxO.hs} — see {@link
   * DirectDeposits}). Decoded on demand (the body's id is over the raw bytes, never this).
   */
  public Optional<DirectDeposits> directDepositsDecoded() {
    return directDeposits.map(DirectDeposits::decode);
  }

  /**
   * The typed {@code account_balance_intervals} (body key 26), decoded from the preserved raw CBOR
   * — {@link Optional#empty()} when the body carries none. A non-empty map from a {@code
   * credential} to a per-account balance bound {@code [lower, upper)}. bean enforces the interval's
   * structural validity at decode (a well-formed 2-element interval, both bounds not nil); the
   * balance-bound check itself is state-dependent and currently unenforced even by the reference
   * ledger, so it is deferred (see {@link AccountBalanceIntervals} + {@link
   * DijkstraLedgerValidator}). Decoded on demand (the body's id is over the raw bytes, never this).
   */
  public Optional<AccountBalanceIntervals> accountBalanceIntervalsDecoded() {
    return accountBalanceIntervals.map(raw -> AccountBalanceIntervals.decode(raw, prototype));
  }

  /**
   * The typed {@code starting_account_balance_intervals} ({@code prototype-2026w36} body key 27),
   * decoded from the preserved raw CBOR — {@link Optional#empty()} when the body carries none, as
   * it always does under {@code prototype-2026w35}, which has no such key. Same grammar as key 26
   * (a non-empty {@code reward_account} map); upstream admits it at the TOP level only ({@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxBody.hs:454-461}, guarded {@code | STopTx <-
   * sTxLevel}). Decoded on demand (the body's id is over the raw bytes, never this).
   */
  public Optional<AccountBalanceIntervals> startingAccountBalanceIntervalsDecoded() {
    return startingAccountBalanceIntervals.map(
        raw -> AccountBalanceIntervals.decode(raw, prototype));
  }
}
