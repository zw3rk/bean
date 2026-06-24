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

import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Phase-1 validator for <em>Conway-shaped</em> Dijkstra transactions (Increment 1b). The Dijkstra
 * transaction body keys 0-22 are byte-identical to Conway (see {@link DijkstraTx}), so this
 * validator <em>reuses</em> ledger-conway's {@link LedgerValidator} rather than re-implementing the
 * checks: it resolves the transaction's inputs through a read-only {@link UtxoView}, materialises a
 * throwaway {@code TxIn -> UtxoEntry} map of just those entries, and delegates the embedded Conway
 * {@link Transaction} to {@link LedgerValidator#applyTransaction}. That run enforces, byte-for-byte
 * with Conway:
 *
 * <ul>
 *   <li><b>UTXO</b> — inputs-exist (every input is resolved in the view);
 *   <li><b>UTXOW</b> — every present vkey witness verifies over the tx id, every key-locked input /
 *       explicit required-signer is witnessed, and every native script locking a spent input,
 *       minting policy or reward account is satisfied (Plutus / reference scripts defer);
 *   <li><b>value conservation</b> — ADA ({@code Σ in + withdrawals + refunds == Σ out + fee +
 *       deposits + donation}) and native-asset ({@code Σ out − Σ in == mint});
 *   <li>and, when {@link ProtocolParams} / {@code networkId} are supplied, the min-fee, max-size,
 *       min-UTxO, value-size, ex-units, network-id and stateless-governance checks Conway exposes.
 * </ul>
 *
 * <p><b>Side-effect free.</b> The Conway delegate mutates the map it is handed, but that map is a
 * private per-call copy of the resolved entries — the caller's {@link UtxoView} is never touched.
 * The validator therefore only ever <em>decides</em> (it throws {@link ValidationException} on a
 * phase-1 failure and returns normally on success); applying the resulting UTxO change to a real
 * store (the D1 {@code TxApplier<LedgerHandle>} binding) is the next, cross-module increment.
 *
 * <h2>Deferred Dijkstra-only features — assert-absent</h2>
 *
 * The Dijkstra delta adds four body keys Conway has no notion of: 14 {@code guards}, 23 {@code
 * sub_transactions}, 25 {@code direct_deposits}, 26 {@code account_balance_intervals}. Each carries
 * extra witnessing / conservation semantics this increment does not yet implement. Rather than
 * silently skip those checks — which would risk <em>accepting</em> a transaction the Dijkstra
 * network rejects (e.g. a {@code direct_deposits} term unaccounted in conservation) — the validator
 * <b>asserts they are absent</b>: a transaction carrying any of them is rejected as out-of-scope.
 * The decoder ({@link DijkstraTx}) already preserves these keys raw, so a later increment can lift
 * the restriction and validate them fully. Likewise a Dijkstra witness-set novelty (a {@code
 * guarding} redeemer, a Plutus V4 script) makes the typed Conway witness decode {@link
 * Optional#empty()}; this increment requires the typed witness set to be present (a Conway-shaped
 * witness set), so such a transaction is also deferred. CDDL pinned: {@link PinnedCddl#COMMIT}.
 */
public final class DijkstraLedgerValidator {

  /**
   * A read-only resolver from a transaction input to its UTxO entry — the validator's only view of
   * ledger state. Returns {@link Optional#empty()} when the input is not in the UTxO (an unspent or
   * already-spent output). Designed to be backed equally by an in-memory test map and, later, the
   * D1 {@code LedgerHandle} (which resolves raw off-heap {@code TxOut} bytes to a {@link
   * UtxoEntry}).
   */
  @FunctionalInterface
  public interface UtxoView {
    Optional<UtxoEntry> resolve(Transaction.Input input);
  }

  private final UtxoView view;
  private final ProtocolParams pparams; // null => skip the fee/size/min-UTxO checks
  private final int networkId; // -1 => skip the network-id checks

  /** Validate against {@code view} alone (no fee/size/network rules — the bare test path). */
  public DijkstraLedgerValidator(UtxoView view) {
    this(view, null, -1);
  }

  /** As above, with protocol parameters so the fee / size / min-UTxO rules are enforced. */
  public DijkstraLedgerValidator(UtxoView view, ProtocolParams pparams) {
    this(view, pparams, -1);
  }

  /**
   * As above, also requiring output addresses / body network-id to be on {@code networkId} (0
   * testnet, 1 mainnet); pass {@code -1} to skip the network checks.
   */
  public DijkstraLedgerValidator(UtxoView view, ProtocolParams pparams, int networkId) {
    this.view = view;
    this.pparams = pparams;
    this.networkId = networkId;
  }

  /**
   * Validate a decoded Dijkstra transaction's Conway-shaped phase-1 rules against the view. Throws
   * {@link ValidationException} on the first failure (UTXO / UTXOW / conservation / fee / network /
   * governance) and returns normally when the transaction is phase-1 valid. Rejects a transaction
   * carrying a deferred Dijkstra-only feature (assert-absent — see the class Javadoc).
   */
  public void validate(DijkstraTx.DecodedTransaction decoded) {
    requireNoDeferredFeatures(decoded.body());
    WitnessSet witnessSet = requireTypedWitnessSet(decoded);
    Transaction conway = decoded.body().conway();

    // Resolve the spending inputs (and reference inputs, which the min-fee ref-script surcharge and
    // the reference-script witness deferral read) into a private map the Conway delegate may
    // mutate.
    // The mutation stays on this copy; the caller's view is read-only and never written.
    Map<Transaction.Input, UtxoEntry> resolved = resolveInputs(conway);

    LedgerValidator delegate = new LedgerValidator(resolved, pparams, networkId);
    delegate.applyTransaction(conway, witnessSet);
  }

  /**
   * Reject a transaction carrying any of the four Dijkstra-only body keys (14 guards / 23
   * sub_transactions / 25 direct_deposits / 26 account_balance_intervals). This increment validates
   * only the Conway-shaped subset; the extra witnessing / conservation semantics those keys imply
   * are a later increment. Asserting they are absent (rather than skipping them) ensures the
   * validator never accepts a transaction whose Dijkstra-only terms it cannot yet account.
   */
  private static void requireNoDeferredFeatures(DijkstraTransaction body) {
    if (body.guards().isPresent()) {
      throw new ValidationException(
          "Dijkstra guards (body key 14) not yet validated (deferred) in tx " + idHex(body));
    }
    if (body.subTransactions().isPresent()) {
      throw new ValidationException(
          "Dijkstra sub_transactions (body key 23) not yet validated (deferred) in tx "
              + idHex(body));
    }
    if (body.directDeposits().isPresent()) {
      throw new ValidationException(
          "Dijkstra direct_deposits (body key 25) not yet validated (deferred) in tx "
              + idHex(body));
    }
    if (body.accountBalanceIntervals().isPresent()) {
      throw new ValidationException(
          "Dijkstra account_balance_intervals (body key 26) not yet validated (deferred) in tx "
              + idHex(body));
    }
  }

  /**
   * The witness set typed through the reused Conway decoder. {@link Optional#empty()} signals a
   * Dijkstra witness-set novelty Conway cannot type (a {@code guarding} redeemer, a Plutus V4
   * script) — out of scope this increment, so a transaction with such a witness set is deferred.
   */
  private static WitnessSet requireTypedWitnessSet(DijkstraTx.DecodedTransaction decoded) {
    return decoded
        .witnessSet()
        .orElseThrow(
            () ->
                new ValidationException(
                    "Dijkstra witness-set novelty (guarding redeemer / Plutus V4) not yet validated"
                        + " (deferred) in tx "
                        + idHex(decoded.body())));
  }

  /**
   * Materialise the entries the Conway delegate needs — the spending inputs and reference inputs —
   * from the read-only view into a fresh map. Inputs missing from the view are simply absent from
   * the map; the delegate's UTXO rule reports them as {@code BadInputsUTxO}. A reference input not
   * in the view contributes nothing (its absence is a separate validation concern Conway already
   * tolerates).
   */
  private Map<Transaction.Input, UtxoEntry> resolveInputs(Transaction conway) {
    Map<Transaction.Input, UtxoEntry> resolved = new HashMap<>();
    for (Transaction.Input input : conway.inputs()) {
      view.resolve(input).ifPresent(entry -> resolved.put(input, entry));
    }
    for (Transaction.Input input : conway.referenceInputs()) {
      view.resolve(input).ifPresent(entry -> resolved.put(input, entry));
    }
    for (Transaction.Input input : conway.collateral().inputs()) {
      view.resolve(input).ifPresent(entry -> resolved.put(input, entry));
    }
    return resolved;
  }

  private static String idHex(DijkstraTransaction body) {
    return java.util.HexFormat.of().formatHex(body.txId());
  }
}
