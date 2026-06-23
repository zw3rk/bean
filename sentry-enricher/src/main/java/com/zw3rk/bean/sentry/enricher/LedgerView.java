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

import java.io.BufferedWriter;
import java.io.IOException;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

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
   * The classification of one tx: its {@link Verdict} and — on {@link Verdict#DOUBLE_SPENT} — the
   * <em>contending</em> block hash (the block that first spent the contested input). That contender
   * is what {@link SentryValidator} cross-references against the fork tracker's loser set: if
   * either the spending or the contending block is a fork loser, the "double-spend" is just fork
   * contention (consensus orphans one), not an adversarial double-spend. {@code contendingBlock} is
   * {@code ""} unless the verdict is DOUBLE_SPENT.
   */
  public record Result(Verdict verdict, String contendingBlock) {}

  /**
   * Default cap per tracked set (~2M outrefs ≈ a bounded recent window; ~order of a UTxO slice).
   */
  private static final int DEFAULT_MAX = 2_000_000;

  private final int max;
  private final LinkedHashSet<String> unspent = new LinkedHashSet<>();
  // outref → the block that first spent it (so a double-spend can name its contender).
  private final LinkedHashMap<String, String> spent = new LinkedHashMap<>();

  public LedgerView() {
    this(DEFAULT_MAX);
  }

  public LedgerView(int max) {
    this.max = max;
  }

  /**
   * Classify {@code (blockHash, txId, inputRefs, outputCount)} against the current view, then apply
   * it (consume the inputs, produce {@code outputCount} new outputs) so subsequent txs see its
   * effect — mirroring what the chain did.
   *
   * @param blockHash the hash of the block carrying this tx (recorded as the spender of its inputs)
   * @param txId the tx id (hex)
   * @param inputRefs the spent outrefs, each {@code "<txid-hex>#<index>"}
   * @param outputCount how many outputs the tx produced
   */
  public Result classify(String blockHash, String txId, List<String> inputRefs, int outputCount) {
    boolean doubleSpent = false;
    boolean unresolved = false;
    String contendingBlock = "";
    for (String ref : inputRefs) {
      String spender = spent.get(ref);
      if (spender != null) {
        doubleSpent = true;
        if (contendingBlock.isEmpty()) {
          contendingBlock = spender; // the block that first spent this input
        }
      } else if (!unspent.contains(ref)) {
        unresolved = true;
      }
    }
    Verdict verdict =
        doubleSpent ? Verdict.DOUBLE_SPENT : unresolved ? Verdict.UNRESOLVED : Verdict.ACCEPTED;

    // Apply (regardless of verdict — the captured chain included it): consume inputs, produce
    // outputs. The first spender of an outref is kept (putSpent doesn't overwrite), so the
    // contender
    // is always the original/legit spend.
    for (String ref : inputRefs) {
      unspent.remove(ref);
      putSpent(ref, blockHash);
    }
    for (int i = 0; i < outputCount; i++) {
      addUnspent(txId + "#" + i);
    }
    return new Result(verdict, doubleSpent ? contendingBlock : "");
  }

  /** Insert into the bounded unspent set, evicting the oldest entry when over the cap. */
  private void addUnspent(String entry) {
    if (unspent.add(entry) && unspent.size() > max) {
      Iterator<String> it = unspent.iterator();
      it.next();
      it.remove();
    }
  }

  /** Record the first spend of {@code ref} (keep the original spender), bounded + evict-oldest. */
  private void putSpent(String ref, String blockHash) {
    if (spent.putIfAbsent(ref, blockHash) == null && spent.size() > max) {
      Iterator<String> it = spent.keySet().iterator();
      it.next();
      it.remove();
    }
  }

  /** The larger of the two tracked sets (for the bound assertion / the service log). */
  public int trackedCount() {
    return Math.max(unspent.size(), spent.size());
  }

  /**
   * Serialize this view's UTxO state for a restart snapshot ({@code u <outref>} for an unspent
   * output; {@code s <outref> <block>} for a spent one). Small in practice — the captured window is
   * thousands of outrefs, not the 2M cap — so it is cheap to write each pass.
   */
  void writeState(BufferedWriter w) throws IOException {
    for (String ref : unspent) {
      w.write("u ");
      w.write(ref);
      w.write('\n');
    }
    for (Map.Entry<String, String> e : spent.entrySet()) {
      w.write("s ");
      w.write(e.getKey());
      w.write(' ');
      w.write(e.getValue());
      w.write('\n');
    }
  }

  /** Apply one serialized state line (from {@link #writeState}) when restoring from a snapshot. */
  void readStateLine(String line) {
    if (line.startsWith("u ")) {
      addUnspent(line.substring(2));
    } else if (line.startsWith("s ")) {
      int sp = line.indexOf(' ', 2);
      if (sp > 0) {
        putSpent(line.substring(2, sp), line.substring(sp + 1));
      }
    }
  }
}
