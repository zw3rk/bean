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
package com.zw3rk.bean.node;

import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.LongUnaryOperator;

/**
 * H1 (count only): bean's phase-2 verdicts on the from-genesis mempool against the network's, so
 * script-bearing transactions can be allowed into bean's ranking blocks only on evidence ({@code
 * -Dcardano.bean.fromgenesis.rbPlutus}, default off).
 *
 * <p><b>The oracle.</b> A transaction the network carries in an adopted ranking block, or in the
 * closure of an endorser block the network certified, was judged by the network's (Haskell) nodes:
 * the block's producer applied it, and the voters validated the closure before certifying. A
 * ranking block marks a transaction whose scripts failed in {@code invalid_transactions} (bean's
 * {@link ConwayBlockBody.BlockTransaction#valid}); a certified closure carries only valid ones.
 * bean's verdict is the mempool's own admission verdict for that transaction id (phase 1 and phase
 * 2 under the parameters it ran on), remembered for the last {@value #CAP} script-bearing ids.
 *
 * <ul>
 *   <li><b>agree</b>: bean admitted and the network carried it valid, or bean's scripts failed and
 *       the network carried it invalid.
 *   <li><b>dangerous</b>: bean admitted, the network carried it INVALID. bean would have signed it
 *       as valid: an invalid ranking block. Must stay 0.
 *   <li><b>safe_direction</b>: bean's scripts failed (or did not evaluate), the network carried it
 *       valid. bean would leave out a good transaction.
 *   <li><b>unseen</b>: the network carried a script-bearing transaction bean never judged (no
 *       evidence either way).
 * </ul>
 *
 * Caveat: a ranking block bean forged itself is not evidence. With the flag off (the default) bean
 * puts no script-bearing transaction in its ranking blocks, so only network blocks and certified
 * closures count; with it on, its own blocks would count as agreements.
 *
 * <p>Thread-safe: the mempool's admission thread records, the fold thread observes, metrics read.
 */
final class Phase2InclusionDifferential {

  private static final System.Logger LOG =
      System.getLogger(Phase2InclusionDifferential.class.getName());

  static final int CAP = 16_384;
  static final int EXAMPLES = 20;
  private static final HexFormat HEX = HexFormat.of();

  /** What bean decided for a script-bearing transaction. */
  enum Verdict {
    VALID,
    SCRIPT_FAILED,
    EVALUATION_ERROR
  }

  enum Outcome {
    AGREE("agree"),
    DANGEROUS("dangerous"),
    SAFE_DIRECTION("safe_direction");

    final String label;

    Outcome(String label) {
      this.label = label;
    }
  }

  private final LongUnaryOperator epochOf;
  private final Map<String, Verdict> book =
      new LinkedHashMap<>() {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Verdict> eldest) {
          return size() > CAP;
        }
      };

  private final long[] judged = new long[Verdict.values().length];
  private final long[] outcomes = new long[Outcome.values().length];
  private long unseen;
  private int examples;
  private long epoch = Long.MIN_VALUE;
  private final long[] epochOutcomes = new long[Outcome.values().length];

  Phase2InclusionDifferential(LongUnaryOperator epochOf) {
    this.epochOf = epochOf;
  }

  /**
   * The mempool's verdict for a script-bearing transaction, or {@code null} for a phase-1 refusal
   * (no phase-2 verdict was reached, so nothing to compare).
   */
  static Verdict classify(boolean admitted, String rejectReason) {
    if (admitted) {
      return Verdict.VALID;
    }
    if (rejectReason == null) {
      return null;
    }
    if (rejectReason.startsWith("phase-2 script validation failed")) {
      return Verdict.SCRIPT_FAILED;
    }
    if (rejectReason.startsWith("phase-2 evaluation error")) {
      return Verdict.EVALUATION_ERROR;
    }
    return null;
  }

  /** Record bean's verdict (admission thread, under the mempool monitor: O(1)). */
  synchronized void record(byte[] txId, Verdict verdict) {
    if (verdict == null) {
      return;
    }
    judged[verdict.ordinal()]++;
    book.put(HEX.formatHex(txId), verdict);
  }

  /**
   * An adopted block at {@code slot}: its transactions with their {@code valid} flags, and the ids
   * of the endorser-block closure it certifies (all valid). Fold thread.
   */
  synchronized void onBlock(
      long slot, ConwayBlockBody body, Collection<byte[]> certifiedClosureIds) {
    closeEpochsBefore(epochOf.applyAsLong(slot));
    if (body != null) {
      for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
        boolean scripted = bt.decoded() && !bt.witnessSet().redeemers().isEmpty();
        compare(bt.tx().txId(), bt.valid(), scripted, slot);
      }
    }
    if (certifiedClosureIds != null) {
      for (byte[] id : certifiedClosureIds) {
        compare(id, true, false, slot);
      }
    }
  }

  private void compare(byte[] txId, boolean networkValid, boolean scripted, long slot) {
    String id = HEX.formatHex(txId);
    Verdict mine = book.remove(id);
    if (mine == null) {
      if (scripted) {
        unseen++;
      }
      return;
    }
    Outcome o;
    if (mine == Verdict.VALID) {
      o = networkValid ? Outcome.AGREE : Outcome.DANGEROUS;
    } else {
      o = networkValid ? Outcome.SAFE_DIRECTION : Outcome.AGREE;
    }
    outcomes[o.ordinal()]++;
    epochOutcomes[o.ordinal()]++;
    if (o != Outcome.AGREE && examples++ < EXAMPLES) {
      LOG.log(
          o == Outcome.DANGEROUS ? System.Logger.Level.ERROR : System.Logger.Level.WARNING,
          String.format(
              Locale.ROOT,
              "[phase2-differential] %s tx=%s slot=%d bean=%s network=%s",
              o.label.toUpperCase(Locale.ROOT),
              id,
              slot,
              mine,
              networkValid ? "valid" : "invalid"));
    }
  }

  private void closeEpochsBefore(long next) {
    if (epoch == Long.MIN_VALUE || next <= epoch) {
      epoch = Math.max(epoch, next);
      return;
    }
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            Locale.ROOT,
            "PHASE2-DIFFERENTIAL epoch=%d agree=%d dangerous=%d safe_direction=%d (totals:"
                + " agree=%d dangerous=%d safe_direction=%d unseen=%d)",
            epoch,
            epochOutcomes[Outcome.AGREE.ordinal()],
            epochOutcomes[Outcome.DANGEROUS.ordinal()],
            epochOutcomes[Outcome.SAFE_DIRECTION.ordinal()],
            outcomes[Outcome.AGREE.ordinal()],
            outcomes[Outcome.DANGEROUS.ordinal()],
            outcomes[Outcome.SAFE_DIRECTION.ordinal()],
            unseen));
    java.util.Arrays.fill(epochOutcomes, 0);
    epoch = next;
  }

  synchronized long outcome(Outcome o) {
    return outcomes[o.ordinal()];
  }

  synchronized long unseen() {
    return unseen;
  }

  synchronized long judged(Verdict v) {
    return judged[v.ordinal()];
  }

  synchronized void prometheus(StringBuilder out) {
    out.append("# HELP bean_phase2_differential_total Script-bearing txs bean judged and the")
        .append(" network then carried, by outcome: agree, dangerous (bean admitted, the network")
        .append(" marked it invalid; must be 0), safe_direction (bean refused its scripts, the")
        .append(" network carried it valid).\n")
        .append("# TYPE bean_phase2_differential_total counter\n");
    for (Outcome o : Outcome.values()) {
      out.append("bean_phase2_differential_total{outcome=\"")
          .append(o.label)
          .append("\"} ")
          .append(outcomes[o.ordinal()])
          .append('\n');
    }
    out.append("# HELP bean_phase2_differential_unseen_total Script-bearing txs the network")
        .append(" carried that bean's mempool never judged.\n")
        .append("# TYPE bean_phase2_differential_unseen_total counter\n")
        .append("bean_phase2_differential_unseen_total ")
        .append(unseen)
        .append('\n');
    out.append("# HELP bean_phase2_differential_judged_total bean's phase-2 verdicts on")
        .append(" script-bearing txs, by verdict.\n")
        .append("# TYPE bean_phase2_differential_judged_total counter\n");
    for (Verdict v : Verdict.values()) {
      out.append("bean_phase2_differential_judged_total{verdict=\"")
          .append(v.name().toLowerCase(Locale.ROOT))
          .append("\"} ")
          .append(judged[v.ordinal()])
          .append('\n');
    }
  }
}
