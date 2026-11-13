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
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.LongUnaryOperator;
import java.util.function.Predicate;

/**
 * H1 (count only): bean's phase-2 verdicts on the from-genesis mempool against the network's, so
 * script-bearing transactions can be allowed into bean's ranking blocks only on evidence ({@code
 * -Dcardano.bean.fromgenesis.rbPlutus}, default off).
 *
 * <p><b>The inclusion oracle.</b> A transaction the network carries in an adopted ranking block, or
 * in the closure of an endorser block the network certified, was judged by the network's (Haskell)
 * nodes. The ranking block's producer applied it. The closure was validated by every voter before
 * it voted: ouroboros-consensus {@code 2416493b} (and the live W42 {@code 840e789b}), {@code
 * LeiosVoting.hs} {@code validateEbClosure} applies each closure tx with {@code applyTx lcfg
 * Intervene slot tx st} (scripts run; a tx its own tx-cache validated before is re-checked with
 * {@code reapplyTx}), and only {@code EbClosureValid} reaches {@code signLeiosVote}; {@code
 * EbClosureInvalid} throws {@code EbTxsInvalid} and no vote is cast. A certified closure therefore
 * carries only transactions a quorum of voters applied. A ranking block marks a transaction whose
 * scripts failed in {@code invalid_transactions} (bean's {@link
 * ConwayBlockBody.BlockTransaction#valid}).
 *
 * <p><b>What it cannot see.</b> The bad case, bean admitting what the network refuses, mostly does
 * NOT come back as a carried-invalid tx: a Dijkstra mempool transaction cannot declare {@code
 * is_valid = false} (cardano-ledger {@code 9df9f98c} {@code decodeDijkstraTopTx} forces it valid),
 * and a Haskell mempool refuses a failing script outright, so such a tx is simply never carried.
 * Hence {@code admitted_never_carried}: a script tx bean admitted that left bean's mempool (expiry,
 * eviction, capacity, a double spend, a rebuild) without the network carrying it. It is not a
 * disagreement by itself (a wallet's double spend lands there too), so the first {@value #EXAMPLES}
 * are logged for triage, and the flip needs it near 0 once triaged. {@link Phase2SubmitOracle}
 * (configured, off by default) adds a direct verdict from a Haskell node.
 *
 * <ul>
 *   <li><b>agree</b>: bean admitted and the network carried it valid, or bean's scripts failed and
 *       the network carried it invalid.
 *   <li><b>dangerous</b>: bean admitted, the network carried it INVALID.
 *   <li><b>safe_direction</b>: bean's scripts failed (or did not evaluate), the network carried it
 *       valid.
 *   <li><b>admitted_never_carried</b>: see above.
 *   <li><b>unseen</b>: the network carried a script-bearing transaction bean never judged.
 * </ul>
 *
 * Caveats: a ranking block bean forged itself is not evidence (with the flag off it carries no
 * script tx). A tx carried again after a rollback is recognised ({@code recarried}) and not counted
 * twice. Fed by the multi-peer prune sink (with EB closures) and the single-peer follow (ranking
 * blocks only).
 *
 * <p>Thread-safe. Lock order: the admission thread records while holding the mempool monitor, so
 * this object never calls into the mempool while holding its own lock ({@link #sweepLeft}).
 */
final class Phase2InclusionDifferential {

  private static final System.Logger LOG =
      System.getLogger(Phase2InclusionDifferential.class.getName());

  static final int CAP = 16_384;
  static final int EXAMPLES = 20;

  /**
   * A departed tx is finalised {@code admitted_never_carried} only after this many slots without a
   * carry: bean's mempool age-out (3600) plus a margin. {@code -D<HORIZON_PROPERTY>} overrides.
   */
  static final String HORIZON_PROPERTY =
      "cardano.bean.phase2.differential.neverCarriedHorizonSlots";

  static final long DEFAULT_HORIZON_SLOTS = 3_600 + 600;

  /** Bound on the departed-but-undecided txids; the oldest is finalised first when exceeded. */
  static final int PENDING_CAP = 16_384;

  /** Bound on the held checks of one sweep (one adopted block). */
  static final int SWEEP_MAX = 4_096;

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
    SAFE_DIRECTION("safe_direction"),
    ADMITTED_NEVER_CARRIED("admitted_never_carried");

    final String label;

    Outcome(String label) {
      this.label = label;
    }
  }

  private final LongUnaryOperator epochOf;
  private final long horizonSlots;
  private volatile Predicate<byte[]> held;
  private volatile Phase2SubmitOracle oracle;

  private long bookEvicted;

  private final Map<String, Verdict> book =
      new LinkedHashMap<>() {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Verdict> eldest) {
          if (size() > CAP) {
            bookEvicted++;
            return true;
          }
          return false;
        }
      };

  /** Ids already resolved (carried or left), so a re-carry after a rollback is not "unseen". */
  private final Set<String> resolved = new LinkedHashSet<>();

  /**
   * Ids already counted {@code admitted_never_carried}. {@link #record} re-books a tx that is
   * judged again (re-admitted after a drop or rebuild), and its second departure would be counted
   * a second time: live, one tx was logged at slots 1336847 and 1336925. Each id counts once.
   */
  private final Set<String> neverCarriedCounted = new LinkedHashSet<>();

  /**
   * Ids whose first carry was already compared. {@link #record} drops such an id from {@link
   * #resolved} when it is judged again, so without this a tx the network carried, a rollback
   * returned and the client resubmitted would be counted a second time (E47: depth-16 rollback of
   * 2026-11-02, f7098b51 and its child 08bc7d6b).
   */
  private final Set<String> carriedBefore = new LinkedHashSet<>();

  private final long[] judged = new long[Verdict.values().length];
  private final long[] outcomes = new long[Outcome.values().length];
  private long unseen;
  private long recarried;
  private int examples;
  private int leftExamples;
  private long epoch = Long.MIN_VALUE;
  private final long[] epochOutcomes = new long[Outcome.values().length];

  /**
   * Departed from bean's mempool, not yet carried: id to the slot it was seen gone. Provisional:
   * Haskell nodes that still hold the tx may carry it later (live: 287123de, dropped on a rollback,
   * carried afterwards), so it is only counted {@code admitted_never_carried} once the horizon
   * passes. Insertion order is departure order.
   */
  private final Map<String, Long> pending = new LinkedHashMap<>();

  private long pendingCapped;

  Phase2InclusionDifferential(LongUnaryOperator epochOf) {
    this(epochOf, horizonFromProperty());
  }

  Phase2InclusionDifferential(LongUnaryOperator epochOf, long horizonSlots) {
    this.epochOf = epochOf;
    this.horizonSlots = Math.max(0, horizonSlots);
  }

  private static long horizonFromProperty() {
    String v = System.getProperty(HORIZON_PROPERTY, "").trim();
    if (v.isEmpty()) {
      return DEFAULT_HORIZON_SLOTS;
    }
    try {
      return Long.parseLong(v);
    } catch (NumberFormatException bad) {
      LOG.log(
          System.Logger.Level.WARNING,
          "PHASE2-DIFFERENTIAL bad -D" + HORIZON_PROPERTY + "=" + v + "; using "
              + DEFAULT_HORIZON_SLOTS);
      return DEFAULT_HORIZON_SLOTS;
    }
  }

  /** Whether the mempool still holds a tx id; enables {@code admitted_never_carried}. */
  void setHeld(Predicate<byte[]> held) {
    this.held = held;
  }

  /** The direct Haskell verdict source, or {@code null} (the default). */
  void setOracle(Phase2SubmitOracle oracle) {
    this.oracle = oracle;
  }

  Phase2SubmitOracle oracle() {
    return oracle;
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

  /**
   * Record bean's verdict (admission thread, under the mempool monitor: O(1)); hand the tx to the
   * oracle when one is configured. {@code standalone} may be null (no oracle submission).
   */
  void record(byte[] txId, Verdict verdict, byte[] standalone) {
    if (verdict == null) {
      return;
    }
    synchronized (this) {
      judged[verdict.ordinal()]++;
      String id = HEX.formatHex(txId);
      book.put(id, verdict);
      resolved.remove(id);
      pending.remove(id); // re-admitted: judged afresh, the departure is void
    }
    Phase2SubmitOracle o = oracle;
    if (o != null && standalone != null) {
      o.offer(txId, verdict, standalone);
    }
  }

  /** As {@link #record(byte[], Verdict, byte[])} with no oracle submission. */
  void record(byte[] txId, Verdict verdict) {
    record(txId, verdict, null);
  }

  /**
   * An adopted block at {@code slot}: its transactions with their {@code valid} flags, and the ids
   * of the endorser-block closure it certifies (all valid). Fold thread. Then the sweep for script
   * txs bean admitted that its mempool no longer holds.
   */
  void onBlock(long slot, ConwayBlockBody body, Collection<byte[]> certifiedClosureIds) {
    synchronized (this) {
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
    sweepLeft(slot);
  }

  /**
   * {@code admitted_never_carried}: every VALID book entry the mempool no longer holds left without
   * the network carrying it (a carried one was resolved by {@link #compare} first). The held checks
   * run OUTSIDE this lock (see the class note).
   */
  void sweepLeft(long slot) {
    Predicate<byte[]> h = held;
    if (h == null) {
      return;
    }
    List<String> candidates = new ArrayList<>();
    synchronized (this) {
      for (Map.Entry<String, Verdict> e : book.entrySet()) {
        if (e.getValue() == Verdict.VALID) {
          candidates.add(e.getKey());
          if (candidates.size() >= SWEEP_MAX) {
            break;
          }
        }
      }
    }
    List<String> left = new ArrayList<>();
    for (String id : candidates) {
      try {
        if (!h.test(HEX.parseHex(id))) {
          left.add(id);
        }
      } catch (RuntimeException e) {
        // the mempool cannot answer now; the next sweep asks again
      }
    }
    synchronized (this) {
      for (String id : left) {
        if (book.get(id) != Verdict.VALID) {
          continue; // resolved (or re-judged) meanwhile
        }
        book.remove(id);
        if (neverCarriedCounted.contains(id)) {
          remember(id);
          continue; // re-booked and left again after it was already counted
        }
        pending.put(id, slot);
        LOG.log(
            System.Logger.Level.DEBUG,
            "[phase2-differential] departed tx=" + id + " at slot " + slot + " (pending)");
        while (pending.size() > PENDING_CAP) {
          var oldest = pending.entrySet().iterator().next();
          pendingCapped++;
          finalise(oldest.getKey(), oldest.getValue(), slot);
        }
      }
      // Finalise what stayed uncarried past the horizon (departure order: stop at the first young).
      var it = pending.entrySet().iterator();
      while (it.hasNext()) {
        var e = it.next();
        if (slot - e.getValue() < horizonSlots) {
          break;
        }
        it.remove();
        finalise(e.getKey(), e.getValue(), slot);
      }
    }
  }

  /** Count a departed tx {@code admitted_never_carried}, once per txid (caller holds the lock). */
  private void finalise(String id, long departedSlot, long slot) {
    pending.remove(id);
    remember(id);
    if (!neverCarriedCounted.add(id)) {
      return;
    }
    if (neverCarriedCounted.size() > CAP) {
      var it = neverCarriedCounted.iterator();
      it.next();
      it.remove();
    }
    outcomes[Outcome.ADMITTED_NEVER_CARRIED.ordinal()]++;
    epochOutcomes[Outcome.ADMITTED_NEVER_CARRIED.ordinal()]++;
    if (leftExamples++ < EXAMPLES) {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              Locale.ROOT,
              "[phase2-differential] ADMITTED_NEVER_CARRIED tx=%s left bean's mempool at slot %d,"
                  + " still uncarried at slot %d (horizon %d slots; triage: expired, double spend,"
                  + " eviction, or a network refusal)",
              id,
              departedSlot,
              slot,
              horizonSlots));
    }
  }

  private void compare(byte[] txId, boolean networkValid, boolean scripted, long slot) {
    String id = HEX.formatHex(txId);
    Verdict mine = book.remove(id);
    if (mine == null && pending.remove(id) != null) {
      mine = Verdict.VALID; // departed, then carried within the horizon: judged like a booked tx
    }
    if (mine == null) {
      if (resolved.contains(id)) {
        recarried++; // carried again after a rollback: already counted
      } else if (scripted) {
        unseen++;
      }
      return;
    }
    remember(id);
    Outcome o;
    if (mine == Verdict.VALID) {
      o = networkValid ? Outcome.AGREE : Outcome.DANGEROUS;
    } else {
      o = networkValid ? Outcome.SAFE_DIRECTION : Outcome.AGREE;
    }
    boolean carriedAlready = !carriedBefore.add(id);
    if (carriedBefore.size() > CAP) {
      var it = carriedBefore.iterator();
      it.next();
      it.remove();
    }
    if (carriedAlready && o == Outcome.AGREE) {
      // Resubmitted after a rollback and carried again: the first carry counted it. Only the
      // benign repeat is folded; a repeat that disagrees is still evidence and is counted.
      recarried++;
      return;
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

  private void remember(String id) {
    resolved.add(id);
    if (resolved.size() > CAP) {
      var it = resolved.iterator();
      it.next();
      it.remove();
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
            "PHASE2-DIFFERENTIAL epoch=%d agree=%d dangerous=%d safe_direction=%d"
                + " admitted_never_carried=%d (totals: agree=%d dangerous=%d safe_direction=%d"
                + " admitted_never_carried=%d unseen=%d)",
            epoch,
            epochOutcomes[Outcome.AGREE.ordinal()],
            epochOutcomes[Outcome.DANGEROUS.ordinal()],
            epochOutcomes[Outcome.SAFE_DIRECTION.ordinal()],
            epochOutcomes[Outcome.ADMITTED_NEVER_CARRIED.ordinal()],
            outcomes[Outcome.AGREE.ordinal()],
            outcomes[Outcome.DANGEROUS.ordinal()],
            outcomes[Outcome.SAFE_DIRECTION.ordinal()],
            outcomes[Outcome.ADMITTED_NEVER_CARRIED.ordinal()],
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

  synchronized long recarried() {
    return recarried;
  }

  synchronized long judged(Verdict v) {
    return judged[v.ordinal()];
  }

  synchronized long pendingDeparted() {
    return pending.size();
  }

  synchronized long pendingCapped() {
    return pendingCapped;
  }

  synchronized long bookEvicted() {
    return bookEvicted;
  }

  void prometheus(StringBuilder out) {
    synchronized (this) {
      out.append("# HELP bean_phase2_differential_total Script-bearing txs bean judged, by outcome")
          .append(" against the network: agree; dangerous (bean admitted, the network carried it")
          .append(" invalid); safe_direction (bean refused its scripts, the network carried it")
          .append(" valid); admitted_never_carried (bean admitted, it left bean's mempool and no")
          .append(" adopted block carried it: triage, the bad case hides here).\n")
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
      out.append("# HELP bean_phase2_differential_recarried_total Txs carried again after a")
          .append(" rollback, already counted once.\n")
          .append("# TYPE bean_phase2_differential_recarried_total counter\n")
          .append("bean_phase2_differential_recarried_total ")
          .append(recarried)
          .append('\n');
      out.append("# HELP bean_phase2_differential_pending_departed Admitted txs that left bean's")
          .append(" mempool and are awaiting a carry before admitted_never_carried is final.\n")
          .append("# TYPE bean_phase2_differential_pending_departed gauge\n")
          .append("bean_phase2_differential_pending_departed ")
          .append(pending.size())
          .append('\n');
      out.append("# HELP bean_phase2_differential_pending_capped_total Departed txs finalised")
          .append(" early because the pending set was full.\n")
          .append("# TYPE bean_phase2_differential_pending_capped_total counter\n")
          .append("bean_phase2_differential_pending_capped_total ")
          .append(pendingCapped)
          .append('\n');
      out.append("# HELP bean_phase2_differential_book_evicted_total Verdicts dropped from the")
          .append(" bounded book unresolved (neither carried nor seen leaving).\n")
          .append("# TYPE bean_phase2_differential_book_evicted_total counter\n")
          .append("bean_phase2_differential_book_evicted_total ")
          .append(bookEvicted)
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
    Phase2SubmitOracle o = oracle;
    if (o != null) {
      o.prometheus(out);
    }
  }
}
