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
package com.zw3rk.bean.node.leios;

import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.UtxoLookup;
import java.util.List;

/**
 * <b>Why a {@code BadInputsUTxO} really failed</b> — the forensic half of Gate B's phase-1 refusal,
 * and nothing else. It changes no verdict.
 *
 * <h2>The evidence phase-1 cannot keep</h2>
 *
 * bean's UTxO backing is <b>three</b>-state ({@link UtxoLookup.Present} / {@link
 * UtxoLookup.Tombstone} / {@link UtxoLookup.Absent}, resolved by {@link LedgerHandle#lookup}), but
 * the Conway rule that raises {@code BadInputsUTxO} sees only a two-state map: on the Leios path
 * {@code DijkstraLedgerValidator.resolveInputs} materialises the inputs it can resolve through a
 * {@code UtxoView} — {@code LedgerHandle::get}, which maps <em>both</em> Tombstone and Absent to
 * {@code Optional.empty()} — and hands the Conway validator that throwaway map. By the time {@code
 * LedgerValidator.requireInputs} tests {@code utxo.containsKey(input)}, the distinction is two
 * layers gone, and {@code ledger-conway} cannot recover it: {@code storage} is a clean leaf that no
 * ledger module depends on (ADR-0010), so {@code UtxoLookup} is not even on its classpath.
 *
 * <p>That distinction is the whole question a vote-time refusal poses:
 *
 * <ul>
 *   <li><b>spent</b> (Tombstone) — bean already applied the transaction that consumed this input.
 *       The closure entry is a legitimate re-reference across consecutive EBs (CIP-0164 §9 work
 *       reuse; the fold path's twin of this defect is pinned by {@code
 *       Regression_gateb_reref_across_ebs}), and the refusal is <b>bean's</b>, not the EB's.
 *   <li><b>never</b> (Absent) — the output is not on bean's chain at all: either the EB is
 *       genuinely invalid, or bean's ledger view has a real hole. <em>Caveat:</em> an LSM tombstone
 *       is dropped at the oldest compaction level when nothing survives beneath it ({@code
 *       LsmUtxoStore}), so a long-settled spend can also read Absent. "never" therefore means "no
 *       record", not a proof the output never existed.
 *   <li><b>live</b> (Present) — the handle HAS the output while phase-1 said it did not. That is a
 *       bean input-resolution defect, not a network event; it must always read zero.
 * </ul>
 *
 * <h2>Cost</h2>
 *
 * Nothing here runs unless a transaction has already failed phase-1, and at most {@link
 * #CLASSIFY_CAP} inputs are looked up per failure — a closure runs to thousands of transactions and
 * this sits on the block-application path as well as the vote path. A storage fault during
 * classification is swallowed (reported as {@code lookup-faulted}): a diagnostic must never turn a
 * measured rejection into a thrown one.
 */
public final class MissingInputStates {

  /** At most this many missing inputs are classified per failure. Bounded by construction. */
  public static final int CLASSIFY_CAP = 4;

  private MissingInputStates() {}

  /**
   * The tally for one failure. {@code missing} is how many inputs the ledger reported; {@code
   * checked} is how many of them this classified (≤ {@link #CLASSIFY_CAP}), so {@code checked <
   * missing} says the report is truncated, not that the rest are fine.
   */
  public record Summary(
      int missing, int checked, int spent, int neverSeen, int live, boolean faulted) {

    /** Nothing to report — not a {@code BadInputsUTxO}, or no handle to ask. */
    public static final Summary NONE = new Summary(0, 0, 0, 0, 0, false);

    public boolean isEmpty() {
      return missing == 0 && !faulted;
    }

    /**
     * The compact operator-facing form, e.g. {@code missing=3 checked=3 spent=3 never=0 live=0}.
     */
    public String render() {
      if (isEmpty()) {
        return "";
      }
      return "missing="
          + missing
          + " checked="
          + checked
          + " spent="
          + spent
          + " never="
          + neverSeen
          + " live="
          + live
          + (faulted ? " lookup-faulted" : "");
    }
  }

  /**
   * Classify the inputs a phase-1 {@code BadInputsUTxO} named, against {@code view} — the very
   * handle the failing transaction was validated against, so an intra-closure predecessor's spend
   * is visible exactly as validation saw it. {@link Summary#NONE} when there is no handle or the
   * failure is not a {@code BadInputsUTxO} (a bad witness, unconserved value, …) — there is then
   * nothing about the UTxO to say.
   */
  public static Summary classify(LedgerHandle view, ValidationException failure) {
    if (view == null || failure == null) {
      return Summary.NONE;
    }
    return failure.structuredError().orElse(null)
            instanceof ConwayApplyTxErr.BadInputsUtxo badInputs
        ? classify(view, badInputs.inputs(), CLASSIFY_CAP)
        : Summary.NONE;
  }

  /** As above, over an explicit input list and cap. */
  public static Summary classify(LedgerHandle view, List<Transaction.Input> missing, int cap) {
    int reported = missing.size();
    int limit = Math.min(reported, Math.max(0, cap));
    int checked = 0;
    int spent = 0;
    int neverSeen = 0;
    int live = 0;
    for (int i = 0; i < limit; i++) {
      Transaction.Input input = missing.get(i);
      UtxoLookup at;
      try {
        at = view.lookup(input.txId(), input.index());
      } catch (RuntimeException storageFault) {
        // A diagnostic may not escalate. Report what was learned and mark the rest unknown.
        return new Summary(reported, checked, spent, neverSeen, live, true);
      }
      checked++;
      if (at instanceof UtxoLookup.Tombstone) {
        spent++;
      } else if (at instanceof UtxoLookup.Present) {
        live++;
      } else {
        neverSeen++;
      }
    }
    return new Summary(reported, checked, spent, neverSeen, live, false);
  }
}
