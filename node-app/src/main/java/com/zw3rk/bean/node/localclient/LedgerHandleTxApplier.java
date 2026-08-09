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
package com.zw3rk.bean.node.localclient;

import com.zw3rk.bean.consensus.leios.LeiosEbApplicator;
import com.zw3rk.bean.consensus.utxo.UtxoBlockDiff;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.UtxoLookup;

/**
 * Binds the generic Leios EB applicator's seam — {@link LeiosEbApplicator.TxApplier
 * TxApplier&lt;S&gt;} — to a real {@link LedgerHandle} ({@code S = LedgerHandle}), the Linear Leios
 * D1 task ({@code lode/plan/multi-fork-leios-handoff.md}). One {@code apply(state, txBytes)} step:
 *
 * <ol>
 *   <li><b>decode</b> the standalone Dijkstra transaction ({@link DijkstraTx#decodeTransaction});
 *   <li><b>validate</b> it phase-1 against the handle's UTxO view — {@link DijkstraLedgerValidator}
 *       resolves each input through a {@link DijkstraLedgerValidator.UtxoView} adapted from {@link
 *       LedgerHandle#lookup} (raw Conway TxOut bytes → {@link UtxoEntry} via {@link
 *       ConwayTx#decodeTxOutEntry}, exactly as {@link RawUtxoEntryView} does for the off-heap
 *       base);
 *   <li>on success, <b>extend</b> the handle with the transaction's forward diff: {@code
 *       state.apply(UtxoBlockDiff.ofValidTx(txId, inputs, rawOutputs), slot)} — a new O(1)-forkable
 *       successor layer at this applier's {@code slot}.
 * </ol>
 *
 * <p><b>No partial apply (reject ⇒ handle unchanged).</b> Validation runs to completion
 * <em>before</em> the handle is touched; {@link DijkstraLedgerValidator#validate} throws a {@code
 * ValidationException} on the first failure (missing input, bad witness, value not conserved, …),
 * which propagates out of {@link #apply} <em>without</em> ever calling {@link LedgerHandle#apply}.
 * Because a handle is immutable and {@code apply} only ever returns a fresh successor (never
 * mutating the receiver), the caller's {@code state} reference is observably unchanged on rejection
 * — there is no in-place edit to roll back. The view adapter is read-only (it never writes the
 * handle), so resolving inputs for validation cannot advance the state either.
 *
 * <p><b>Slot.</b> The {@code TxApplier} contract carries only {@code (state, txBytes)} — no slot —
 * so every layer this applier stamps uses the {@code slot} it was constructed with. In Leios that
 * is the anchoring RB/EB slot shared by all of an EB's transactions: stacking them at one slot
 * keeps {@link LedgerHandle#foldThrough}/{@link LedgerHandle#truncateTo} (which partition by {@code
 * layer.slot()}) treating the whole EB as one settle/rollback unit, matching the protocol's
 * all-or-nothing certification of an EB. Construct a fresh applier per EB with that EB's slot.
 *
 * <p><b>Immutable + side-effect free.</b> The applier holds only its {@code slot} and optional
 * validation parameters; it shares no mutable state across virtual threads, so the same instance
 * can fan out over independent speculative forks.
 */
public final class LedgerHandleTxApplier implements LeiosEbApplicator.TxApplier<LedgerHandle> {

  private final long slot;
  private final ProtocolParams pparams; // null ⇒ skip fee/size/min-UTxO rules (bare validation)
  private final int networkId;

  /** live reward-account state for the withdrawal drain rule; null => fails closed (#204). */
  private RewardAccountView rewardAccounts; // -1 ⇒ skip the network-id rules

  /**
   * Validate against the handle view alone (UTXO inputs-exist, UTXOW witnessing, value
   * conservation) — no fee/size/network rules. Layers are stamped at {@code slot}.
   */
  public LedgerHandleTxApplier(long slot) {
    this(slot, null, -1);
  }

  /** As above, also enforcing the {@code pparams} fee / size / min-UTxO rules. */
  public LedgerHandleTxApplier(long slot, ProtocolParams pparams) {
    this(slot, pparams, -1);
  }

  /**
   * As above, also requiring output / body addresses to be on {@code networkId} (0 testnet, 1
   * mainnet); pass {@code -1} to skip the network checks.
   */
  public LedgerHandleTxApplier(long slot, ProtocolParams pparams, int networkId) {
    this.slot = slot;
    this.pparams = pparams;
    this.networkId = networkId;
  }

  /** Wire the live reward-account state the withdrawal drain rule needs (#204). */
  public void setRewardAccounts(RewardAccountView rewardAccounts) {
    this.rewardAccounts = rewardAccounts;
  }

  /**
   * Decode, phase-1-validate against {@code state}, and (only on success) return the extended
   * handle. On a validation failure the {@code ValidationException} propagates and {@code state} is
   * returned to no one — the caller keeps its original, unadvanced reference (no partial apply).
   */
  @Override
  public LedgerHandle apply(LedgerHandle state, byte[] txBytes) {
    DijkstraTx.DecodedTransaction decoded = DijkstraTx.decodeTransaction(txBytes);

    // (2) Validate first — throws on any phase-1 failure, BEFORE the handle is touched.
    DijkstraLedgerValidator validator =
        new DijkstraLedgerValidator(viewOf(state), pparams, networkId);
    // #204: without live account state the withdrawal drain rule cannot run, and the validator
    // refuses withdrawal-bearing transactions rather than applying one whose withdrawal is short.
    validator.setRewardAccounts(rewardAccounts);
    validator.validate(decoded);

    // (3) Success: extend the handle with this tx's forward diff (a standalone Dijkstra tx is
    // always phase-1 valid, so it spends its inputs and creates all its outputs). The id is the
    // canonical one over the original body bytes; the outputs are the verbatim raw TxOut CBOR.
    var diff =
        UtxoBlockDiff.ofValidTx(
            decoded.body().txId(), decoded.body().inputs(), ConwayTx.rawOutputs(decoded.rawBody()));
    return state.apply(diff, slot);
  }

  /**
   * Adapt a {@link LedgerHandle} into the ledger-dijkstra {@link DijkstraLedgerValidator.UtxoView}:
   * a transaction input resolves to its {@link UtxoEntry} iff the handle's 3-state lookup returns a
   * live {@link UtxoLookup.Present} (a spent — tombstoned — or absent input yields {@link
   * java.util.Optional#empty()}). The present value is the raw Conway TxOut bytes, decoded on
   * demand to a {@code UtxoEntry} ({@link ConwayTx#decodeTxOutEntry}) — the same raw-bytes→entry
   * decode the off-heap {@link RawUtxoEntryView} uses. Read-only: it never writes the handle, so
   * validation cannot advance the state.
   */
  static DijkstraLedgerValidator.UtxoView viewOf(LedgerHandle state) {
    return input -> state.get(input.txId(), input.index()).map(ConwayTx::decodeTxOutEntry);
  }
}
