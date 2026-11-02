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

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The <b>sticky</b> record of every certified-EB closure that did not take the clean path — the
 * operator-visible state {@code EbFoldingBlockSink} writes and the periodic Leios status line
 * reports.
 *
 * <h2>Why sticky state and not a log line</h2>
 *
 * The two closure faults used to be reported by a one-shot {@code System.err} banner and nothing
 * else. On a live producer that banner scrolled past inside a 4.4 GB log and the condition ran for
 * <b>32 epochs</b> (2,120 events, epochs 25→57) before anyone noticed. A counter that rides a line
 * printed every cycle cannot scroll past, and a latched first-occurrence record answers "since
 * when, and on what" without grepping a multi-gigabyte file.
 *
 * <h2>Why two classes, never one</h2>
 *
 * The old code routed both faults through the same body-only fallback, so the log could not
 * distinguish them — which is exactly how this stayed invisible. They are not the same event:
 *
 * <ul>
 *   <li>{@link Kind#DISAGREEMENT} — bean HOLDS the closure and its own Gate B disagrees with the
 *       quorum that certified it. bean folds it anyway (the certificate outranks a local verdict:
 *       upstream applies a certified closure without re-validation, {@code Forker.hs:707-718}), so
 *       this class is <b>reported, never acted on</b>. A non-zero count is the soak evidence a
 *       future enforce flip needs — and, on a healthy net, a bug in bean's phase-1.
 *   <li>{@link Kind#UNOBTAINABLE} — the closure could not be obtained at all (no announcing parent
 *       known, or every targeted fetch failed). A genuine data-availability failure with nothing to
 *       fold: the CertRB applies body-only and the local UTxO/σ is knowably incomplete for that EB.
 * </ul>
 *
 * <h2>Counted per certifying RB</h2>
 *
 * A single certified RB is presented to <b>both</b> fold sinks (UTxO and σ), and the follow loop
 * re-presents it across a reconnect or a reorg re-advance. The count would otherwise be a multiple
 * of the real event count and would not be comparable with chain data, so an event is counted once
 * per {@code (certifying RB header hash, kind)} pair. The dedup set is bounded (FIFO eviction) —
 * past the cap an old CertRB can be counted again, which inflates a pathological run's count rather
 * than growing the map without limit.
 *
 * <h2>Threading</h2>
 *
 * The follow loop is the single writer, but the instance is shared by two sinks and read by the
 * status thread, so counters are atomics and the dedup map is guarded by its own monitor.
 */
public final class LeiosClosureDivergence {

  /** Which closure fault this is. Never conflate them — that is how the live defect hid. */
  public enum Kind {
    /** bean holds the closure; its Gate B disagrees with the quorum. Folded anyway, and reported. */
    DISAGREEMENT,
    /** The closure could not be obtained at all — nothing to fold; the CertRB applies body-only. */
    UNOBTAINABLE,
    /**
     * bean holds the closure, but Gate B could not judge it: a transaction failed a rule that read
     * account/certificate state already folded at or past the certifying RB (a boot replay below a
     * re-folded σ tracker). Folded on the certificate's authority. Not a disagreement: it never
     * moves the DISAGREEMENT count or its "since" record.
     */
    UNJUDGED_ACCOUNT_STATE_AHEAD
  }

  /**
   * The latched first occurrence of one {@link Kind}.
   *
   * @param kind which class of fault
   * @param certifySlot the certifying RB's slot — where the fault joined the applied chain
   * @param certRbHash the certifying RB's header hash (hex, short)
   * @param ebHash the certified EB's hash (hex, short), or {@code "unknown"} when the announcing
   *     parent could not be resolved and the EB was therefore never identified
   * @param reason the Gate-B rejection reason, or what could not be obtained
   */
  public record First(
      Kind kind, long certifySlot, String certRbHash, String ebHash, String reason) {}

  /** Cap on tracked {@code (certRB, kind)} pairs before FIFO eviction. */
  private static final int DEFAULT_MAX_TRACKED = 4_096;

  private final AtomicLong disagreements = new AtomicLong();
  private final AtomicLong unobtainable = new AtomicLong();
  private final AtomicLong unjudgedStateAhead = new AtomicLong();
  private final AtomicLong reuseReducedClosures = new AtomicLong();
  private final AtomicLong reuseSkippedReferences = new AtomicLong();
  private final AtomicReference<First> firstDisagreement = new AtomicReference<>();
  private final AtomicReference<First> firstUnobtainable = new AtomicReference<>();
  private final AtomicReference<First> firstUnjudgedStateAhead = new AtomicReference<>();

  /**
   * {@code certRbHex + '/' + kind} (or {@code + "/REUSE"}) → seen. Bounded, insertion-ordered,
   * FIFO eviction.
   */
  private final Map<String, Boolean> counted;

  public LeiosClosureDivergence() {
    this(DEFAULT_MAX_TRACKED);
  }

  /** As above with an explicit dedup cap (tests pin the eviction). */
  public LeiosClosureDivergence(int maxTracked) {
    int cap = Math.max(1, maxTracked);
    this.counted =
        new LinkedHashMap<>(16, 0.75f, false) {
          @Override
          protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
            return size() > cap;
          }
        };
  }

  /**
   * Record one closure fault against {@code certPoint}.
   *
   * @param ebHash the certified EB's hash, or {@code null} when it was never identified
   * @return the new count for {@code kind} when this {@code (CertRB, kind)} pair is newly counted,
   *     or {@code 0} when it was already counted (the sibling fold sink, a reconnect re-present, a
   *     reorg re-advance) — so a caller can throttle its log off the same decision that keeps the
   *     count honest
   */
  public long record(Kind kind, LedgerPoint certPoint, byte[] ebHash, String reason) {
    String certRb = HexFormat.of().formatHex(certPoint.hash());
    String key = certRb + '/' + kind;
    synchronized (counted) {
      // A re-delivered CertRB already judged a DISAGREEMENT (the tracker has since passed it) is
      // that one event, not also an unjudged one.
      if (kind == Kind.UNJUDGED_ACCOUNT_STATE_AHEAD
          && counted.containsKey(certRb + '/' + Kind.DISAGREEMENT)) {
        return 0;
      }
      if (counted.put(key, Boolean.TRUE) != null) {
        return 0;
      }
    }
    long n = counter(kind).incrementAndGet();
    firstRef(kind)
        .compareAndSet(
            null,
            new First(
                kind, certPoint.slot(), shortHex(certPoint.hash()), shortHex(ebHash), reason));
    return n;
  }

  /**
   * Record that the CIP-0164 work-reuse set ({@link LeiosEbReuseSet}) reduced one certified
   * closure by {@code skippedReferences} already-folded transactions.
   *
   * <p><b>Why a counter and not just the log line.</b> The reduction already logs, but a mitigation
   * that has never fired is indistinguishable from one that is working until someone greps a
   * multi-gigabyte log for the absence of a line — which is how {@code LeiosEbReuseSet} went
   * unmeasured. A number on the periodic status answers "has it ever fired?" directly, and a
   * standing zero is then a measurement rather than a silence.
   *
   * <p><b>Counted once per certifying RB</b>, like {@link #record}. Every fold sink that shares
   * this record (UTxO, σ, governance) keeps its OWN reuse set, so each one reduces the same closure
   * and reports it; without the dedup the counters read a multiple of the real event count
   * (R-REUSE3X).
   *
   * @param certPoint the certifying RB whose closure was reduced — the dedup key
   * @param skippedReferences how many references the reduction dropped ({@code > 0})
   */
  public void reuseReduced(LedgerPoint certPoint, int skippedReferences) {
    if (skippedReferences <= 0) {
      return;
    }
    String key = HexFormat.of().formatHex(certPoint.hash()) + "/REUSE";
    synchronized (counted) {
      if (counted.put(key, Boolean.TRUE) != null) {
        return;
      }
    }
    reuseReducedClosures.incrementAndGet();
    reuseSkippedReferences.addAndGet(skippedReferences);
  }

  /** How many certified closures the work-reuse set has reduced (diagnostics / tests). */
  public long reuseReducedClosures() {
    return reuseReducedClosures.get();
  }

  /** How many references the work-reuse set has skipped in total (diagnostics / tests). */
  public long reuseSkippedReferences() {
    return reuseSkippedReferences.get();
  }

  /** How many distinct certifying RBs have hit {@code kind}. */
  public long count(Kind kind) {
    return counter(kind).get();
  }

  /** The latched first occurrence of {@code kind}, if any. */
  public Optional<First> first(Kind kind) {
    return Optional.ofNullable(firstRef(kind).get());
  }

  /**
   * The operator-facing summary carried on the periodic Leios status line. Always names every
   * counter (a missing field would be indistinguishable from zero) and appends the latched first
   * occurrence of each non-zero class.
   */
  public String statusLine() {
    StringBuilder sb = new StringBuilder("eb-closure: folded-on-cert=");
    sb.append(disagreements.get()).append(" unobtainable=").append(unobtainable.get());
    // Beside the two fault classes, zero included: a boot replay's unjudged verdicts are counted
    // here instead of inflating folded-on-cert.
    sb.append(" unjudged-state-ahead=").append(unjudgedStateAhead.get());
    // Always printed, zero included: the work-reuse set's inertness is itself the finding.
    sb.append(" reuse-reduced=")
        .append(reuseReducedClosures.get())
        .append(" reuse-skipped-refs=")
        .append(reuseSkippedReferences.get());
    appendFirst(sb, firstDisagreement.get(), "since");
    appendFirst(sb, firstUnobtainable.get(), "since");
    appendFirst(sb, firstUnjudgedStateAhead.get(), "first");
    return sb.toString();
  }

  private static void appendFirst(StringBuilder sb, First f, String label) {
    if (f == null) {
      return;
    }
    sb.append(" | ")
        .append(f.kind())
        .append(' ')
        .append(label)
        .append(" slot ")
        .append(f.certifySlot())
        .append(" (rb ")
        .append(f.certRbHash())
        .append(", eb ")
        .append(f.ebHash())
        .append(") [")
        .append(f.reason())
        .append(']');
  }

  private AtomicLong counter(Kind kind) {
    return switch (kind) {
      case DISAGREEMENT -> disagreements;
      case UNOBTAINABLE -> unobtainable;
      case UNJUDGED_ACCOUNT_STATE_AHEAD -> unjudgedStateAhead;
    };
  }

  private AtomicReference<First> firstRef(Kind kind) {
    return switch (kind) {
      case DISAGREEMENT -> firstDisagreement;
      case UNOBTAINABLE -> firstUnobtainable;
      case UNJUDGED_ACCOUNT_STATE_AHEAD -> firstUnjudgedStateAhead;
    };
  }

  private static String shortHex(byte[] b) {
    if (b == null) {
      return "unknown";
    }
    String h = HexFormat.of().formatHex(b);
    return h.substring(0, Math.min(12, h.length()));
  }
}
