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
package com.zw3rk.bean.sentry.enricher;

import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * The quarantined ledger view behind {@link SentryValidator} — the param-free core of Cardano's
 * UTXO rule, applied to the captured block stream. It is a deliberately small, self-accumulated
 * UTxO: as blocks arrive in chain order each tx's outputs become unspent outrefs and each input
 * consumes one, so we can judge every captured tx as:
 *
 * <ul>
 *   <li>{@link Verdict#ACCEPTED} — all inputs resolve to a known, still-unspent output;
 *   <li>{@link Verdict#DOUBLE_SPENT} — an input was already consumed (the headline adversarial
 *       signal, and bootstrap-independent: a double-spend is detectable regardless of how far back
 *       we have seen);
 *   <li>{@link Verdict#UNRESOLVED} — an input refers to an output created before our capture window
 *       (unknown, not invalid).
 * </ul>
 *
 * <p>This is intentionally the UTXO rule only — the foundational, protocol-parameter-free check.
 * Witness verification (UTXOW), value conservation (needs the deposits/params), and Plutus phase-2
 * are the documented deepening (see lode/research/bean-sentry/validity-labeling.md); they need a
 * snapshot-bootstrapped ledger state and are a separate milestone. A clean live feed therefore
 * yields only ACCEPTED/UNRESOLVED with zero double-spends — the validator agreeing with consensus
 * is the cross-check that it works; a non-zero double-spend count is a real, actionable finding.
 *
 * <p><b>Bounded</b> (the OOM lesson, [[memory-oom-rca]]): both tracked sets are capped and evict
 * oldest-first, so an unbounded output stream can never grow the heap without limit. Beyond the
 * window an outref is simply treated as UNRESOLVED, which is correct.
 */
public final class LedgerView {

  /** The verdict for one captured transaction under the UTXO rule. */
  public enum Verdict {
    ACCEPTED,
    DOUBLE_SPENT,
    UNRESOLVED;

    /** The lower-case label written to {@code sentry.block_validation_result}. */
    public String wire() {
      return name().toLowerCase();
    }
  }

  /**
   * Default cap per tracked set (~2M outrefs ≈ a bounded recent window; ~order of a UTxO slice).
   */
  private static final int DEFAULT_MAX = 2_000_000;

  private final int max;
  private final LinkedHashSet<String> unspent = new LinkedHashSet<>();
  private final LinkedHashSet<String> spent = new LinkedHashSet<>();

  public LedgerView() {
    this(DEFAULT_MAX);
  }

  public LedgerView(int max) {
    this.max = max;
  }

  /**
   * Classify {@code (txId, inputRefs, outputCount)} against the current view, then apply it
   * (consume the inputs, produce {@code outputCount} new outputs) so subsequent txs see its effect
   * — mirroring what the chain did.
   *
   * @param txId the tx id (hex)
   * @param inputRefs the spent outrefs, each {@code "<txid-hex>#<index>"}
   * @param outputCount how many outputs the tx produced
   */
  public Verdict classify(String txId, List<String> inputRefs, int outputCount) {
    boolean doubleSpent = false;
    boolean unresolved = false;
    for (String ref : inputRefs) {
      if (spent.contains(ref)) {
        doubleSpent = true;
      } else if (!unspent.contains(ref)) {
        unresolved = true;
      }
    }
    Verdict verdict =
        doubleSpent ? Verdict.DOUBLE_SPENT : unresolved ? Verdict.UNRESOLVED : Verdict.ACCEPTED;

    // Apply (regardless of verdict — the captured chain included it): consume inputs, produce
    // outputs.
    for (String ref : inputRefs) {
      unspent.remove(ref);
      add(spent, ref);
    }
    for (int i = 0; i < outputCount; i++) {
      add(unspent, txId + "#" + i);
    }
    return verdict;
  }

  /** Insert into a bounded set, evicting the oldest entry when over the cap. */
  private void add(LinkedHashSet<String> set, String entry) {
    if (set.add(entry) && set.size() > max) {
      Iterator<String> it = set.iterator();
      it.next();
      it.remove();
    }
  }

  /** The larger of the two tracked sets (for the bound assertion / the service log). */
  public int trackedCount() {
    return Math.max(unspent.size(), spent.size());
  }
}
