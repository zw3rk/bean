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

import com.zw3rk.bean.node.EbFoldingBlockSink.CertVerdict;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * The record of what local Leios certificate verification concluded, per certifying block.
 *
 * <p><b>Recorded, and acted on by default (F5, owner 2026-11-14).</b> The fold sinks refuse a
 * freshly applied CertRB whose verdict is not VALID, as upstream does; this class counts every
 * verdict whatever the posture. {@code -Dcardano.bean.leios.cert.enforce=false} restores the old
 * observe-only posture, in which a certified closure folds whatever the verdict.
 *
 * <p>One instance is shared by every fold sink on a node (UTxO, σ, governance). The verdict is
 * computed once per certifying block and cached, so a block seen by three sinks costs one pairing
 * and counts once. {@link #rollbackTo} drops verdicts for blocks after that slot. The evidence book
 * drops those certificates on the same rollback, and the supplier is what records them; a cached
 * verdict would skip that recording when the same block is adopted again.
 */
public final class LeiosCertObservation {

  private static final System.Logger LOG = System.getLogger(LeiosCertObservation.class.getName());

  /** Certifying blocks whose verdict is remembered; far more than any rollback depth in flight. */
  private static final int REMEMBERED = 512;

  /** A cached verdict together with the slot of the block that carried it. */
  private record Observation(long slot, CertVerdict verdict) {}

  private final Map<String, Observation> byBlock =
      new LinkedHashMap<>(64, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Observation> eldest) {
          return size() > REMEMBERED;
        }
      };

  private final AtomicLong verified = new AtomicLong();
  private final AtomicLong localInvalid = new AtomicLong();
  private final AtomicLong noCommittee = new AtomicLong();
  private final AtomicLong malformed = new AtomicLong();
  private final AtomicLong error = new AtomicLong();

  /**
   * F5 (review R2-1): why the forge did not embed a proven certificate it held. Each is a lost
   * certification (a plain RB was forged instead of a CertRB this node would itself refuse).
   */
  public enum SelfCheckRefusal {
    /** The certificate does not verify against the ledger committee. */
    INVALID,
    /** No committee for the parent's epoch, or no parent slot. */
    UNVERIFIABLE,
    /** The committee was not built yet; building it is not waited for inside the embed budget. */
    COLD_COMMITTEE,
    /** The check ran over the embed budget. */
    BUDGET,
    /** The check threw or was interrupted. */
    ERROR;

    String label() {
      return name().toLowerCase(java.util.Locale.ROOT).replace('_', '-');
    }
  }

  private final java.util.EnumMap<SelfCheckRefusal, AtomicLong> selfCheckRefused =
      new java.util.EnumMap<>(SelfCheckRefusal.class);

  {
    for (SelfCheckRefusal r : SelfCheckRefusal.values()) {
      selfCheckRefused.put(r, new AtomicLong());
    }
  }

  /** Count one proven certificate the forge refused to embed, by reason. */
  public void selfCheckRefused(SelfCheckRefusal reason) {
    selfCheckRefused.get(reason).incrementAndGet();
  }

  public long selfCheckRefusedCount(SelfCheckRefusal reason) {
    return selfCheckRefused.get(reason).get();
  }

  public long selfCheckRefusedCount() {
    long n = 0;
    for (AtomicLong c : selfCheckRefused.values()) {
      n += c.get();
    }
    return n;
  }

  /**
   * The verdict for the certificate carried by {@code certBlockHex} at {@code certifyingSlot}:
   * computed by {@code verify} the first time this block is seen, counted then, and returned from
   * the cache afterwards. {@code certifyingSlot} is what {@link #rollbackTo} matches.
   */
  public CertVerdict observe(String certBlockHex, Supplier<CertVerdict> verify) {
    return observe(certBlockHex, Long.MAX_VALUE, verify);
  }

  /**
   * As {@link #observe(String, Supplier)}, also recording the certifying block's {@code slot} so a
   * later {@link #rollbackAbove} past this block evicts the entry. Eviction matters because the
   * cached verdict skips {@code verify}, whose VALID arm records seat evidence: a rolled-back
   * {@code CertRB} re-adopted within the cache would otherwise never re-record its evidence.
   *
   * <p>Without a slot (the two-argument form) the entry is evicted by every {@link #rollbackAbove},
   * so it is re-verified rather than served stale. The fold path always knows the certifying slot
   * and uses this form.
   */
  public CertVerdict observe(String certBlockHex, long slot, Supplier<CertVerdict> verify) {
    synchronized (byBlock) {
      Observation known = byBlock.get(certBlockHex);
      if (known != null) {
        return known.verdict();
      }
    }
    CertVerdict verdict;
    try {
      verdict = verify.get();
    } catch (RuntimeException failed) {
      // R1: building the committee can throw (parameters, seating, Math.addExact). Observation
      // must never cost the block: count it as its own class and treat it as UNVERIFIABLE, so
      // MONITOR folds as before and ENFORCE rejects as for any other unverified certificate.
      long n = error.incrementAndGet();
      if (Long.bitCount(n) == 1) {
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "🌿 Leios cert: block %s — verification FAILED (%s); treated as"
                    + " UNVERIFIABLE. %s",
                shortHex(certBlockHex), failed, statusLine()));
      }
      synchronized (byBlock) {
        byBlock.putIfAbsent(certBlockHex, new Observation(slot, CertVerdict.UNVERIFIABLE));
      }
      return CertVerdict.UNVERIFIABLE;
    }
    synchronized (byBlock) {
      Observation raced = byBlock.putIfAbsent(certBlockHex, new Observation(slot, verdict));
      if (raced != null) {
        return raced.verdict(); // another sink got here first and already counted it
      }
    }
    long n =
        switch (verdict) {
          case VALID -> verified.incrementAndGet();
          case INVALID -> localInvalid.incrementAndGet();
          case UNVERIFIABLE -> noCommittee.incrementAndGet();
        };
    if (verdict != CertVerdict.VALID && Long.bitCount(n) == 1) { // 1, 2, 4, 8, …
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "🌿 Leios cert: block %s — %s. Under certificate enforcement (the default) a"
                  + " freshly applied CertRB is refused and its closure does not fold; with"
                  + " -Dcardano.bean.leios.cert.enforce=false the closure folds anyway. %s",
              shortHex(certBlockHex),
              verdict == CertVerdict.INVALID
                  ? "the certificate does NOT verify against bean's committee"
                  : "no committee to verify against",
              statusLine()));
    }
    return verdict;
  }

  /**
   * Forget every cached verdict for a block after {@code slot}, so a rolled-back {@code CertRB}
   * re-adopted later re-runs verification (and re-records its seat evidence). Malformed entries
   * carry no slot and survive: they record a structural fact, not a skipped verification.
   */
  public void rollbackAbove(long slot) {
    synchronized (byBlock) {
      byBlock.entrySet().removeIf(e -> e.getValue().slot() > slot);
    }
  }

  /** Forget every cached verdict, as for a rollback to genesis. */
  public void clear() {
    synchronized (byBlock) {
      byBlock.clear();
    }
  }

  public boolean malformed(String certBlockHex, String what) {
    return malformed(certBlockHex, Long.MIN_VALUE, what);
  }

  /**
   * A structurally inconsistent block: {@code leios_certified} disagrees with the body's
   * certificate segment, or a certifying block has no parent. Counted once per block.
   *
   * @return {@code true} the first time this block is reported, {@code false} for a repeat
   */
  public boolean malformed(String certBlockHex, long certifyingSlot, String what) {
    synchronized (byBlock) {
      if (byBlock.putIfAbsent(
              "malformed/" + certBlockHex, new Observation(Long.MIN_VALUE, CertVerdict.INVALID))
          != null) {
        return false;
      }
    }
    long n = malformed.incrementAndGet();
    if (Long.bitCount(n) == 1) {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "🌿 Leios cert: block %s %s — malformed (refused under the structural check; a block"
                  + " claiming leios_certified is also refused under the certificate check; neither"
                  + " acts while the node reapplies its own chain). %s",
              shortHex(certBlockHex), what, statusLine()));
    }
    return true;
  }

  /**
   * Forget verdicts whose certifying block is after {@code slot}. The same cutoff as {@link
   * LeiosSeatEvidenceBook#rollbackTo}: a certificate in a rolled-back block is no longer evidence,
   * and adopting that block again must call {@code verify} so the book can record it again.
   */
  public void rollbackTo(long slot) {
    rollbackAbove(slot);
  }

  public long verifiedCount() {
    return verified.get();
  }

  public long localInvalidCount() {
    return localInvalid.get();
  }

  public long noCommitteeCount() {
    return noCommittee.get();
  }

  public long malformedCount() {
    return malformed.get();
  }

  /** Verifications that threw, each treated as UNVERIFIABLE (not counted as no-committee). */
  public long errorCount() {
    return error.get();
  }

  /** For the periodic status line. Every counter prints its zero. */
  public String statusLine() {
    return "leios-cert: verified="
        + verified.get()
        + " local-invalid="
        + localInvalid.get()
        + " no-committee="
        + noCommittee.get()
        + " malformed="
        + malformed.get()
        + " error="
        + error.get()
        + " self-check-refused="
        + selfCheckRefusedCount()
        + selfCheckBreakdown();
  }

  /** The non-zero self-check refusal reasons, as {@code [invalid=1 cold-committee=2]}, or "". */
  private String selfCheckBreakdown() {
    StringBuilder b = new StringBuilder();
    for (SelfCheckRefusal r : SelfCheckRefusal.values()) {
      long n = selfCheckRefused.get(r).get();
      if (n > 0) {
        b.append(b.length() == 0 ? "[" : " ").append(r.label()).append('=').append(n);
      }
    }
    return b.length() == 0 ? "" : b.append(']').toString();
  }

  /**
   * The five verdict counters as Prometheus text (F5): {@code bean_leios_cert_*_total}. They were
   * on the periodic status line only; the flip of {@code -Dcardano.bean.leios.cert.enforce} waits
   * on a read of {@code local_invalid} over the live chain, so they must be scrapeable.
   */
  public String prometheus() {
    StringBuilder b = new StringBuilder(512);
    metric(b, "verified", "certificates that verified against bean's committee", verified.get());
    metric(
        b,
        "local_invalid",
        "certificates that did NOT verify against bean's committee (the enforce-flip gate)",
        localInvalid.get());
    metric(
        b, "no_committee", "certificates with no committee to verify against", noCommittee.get());
    metric(
        b,
        "malformed",
        "blocks whose header leios_certified bit and body certificate/txs disagree",
        malformed.get());
    metric(b, "error", "certificate verifications that threw (unverifiable)", error.get());
    String full = "bean_leios_cert_self_check_refused_total";
    b.append("# HELP ")
        .append(full)
        .append(" proven certificates the forge did not embed: its own certificate check refused")
        .append(" them (a lost certification)\n");
    b.append("# TYPE ").append(full).append(" counter\n");
    for (SelfCheckRefusal r : SelfCheckRefusal.values()) {
      b.append(full)
          .append("{reason=\"")
          .append(r.label())
          .append("\"} ")
          .append(selfCheckRefused.get(r).get())
          .append('\n');
    }
    return b.toString();
  }

  private static void metric(StringBuilder b, String name, String help, long value) {
    String full = "bean_leios_cert_" + name + "_total";
    b.append("# HELP ").append(full).append(' ').append(help).append('\n');
    b.append("# TYPE ").append(full).append(" counter\n");
    b.append(full).append(' ').append(value).append('\n');
  }

  private static String shortHex(String hex) {
    return hex.length() > 8 ? hex.substring(0, 8) : hex;
  }
}
