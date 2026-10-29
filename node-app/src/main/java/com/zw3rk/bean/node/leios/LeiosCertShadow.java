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

import com.zw3rk.bean.network.protocols.leios.LeiosCert;
import com.zw3rk.bean.node.EbFoldingBlockSink.CertVerdict;
import com.zw3rk.bean.node.EbFoldingBlockSink.CertVerifier;
import com.zw3rk.bean.node.perf.MetricsSections;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * SHADOW, count only: would a certificate over EVERY collected vote have verified?
 *
 * <p>The producer embeds only the bits network-adopted certificates prove (WS93). When those miss
 * tau it forges a plain RB, although bean's ledger-built committee verifies every network
 * certificate it sees. This class measures what embedding the full certificate would have done,
 * without ever embedding it: for each certify decision on a mature announcer it builds the
 * certificate over all collected votes, verifies it with the SAME verifier that judges network
 * certificates ({@link LeiosLedgerCertVerifier}, the one behind {@link LeiosCertObservation}), and
 * counts the verdict. It changes no decision and no block byte.
 *
 * <p>The second half is the zero-disagreement oracle: when a network RB arrives with a certificate
 * for an RB we evaluated, its signer seats are compared with ours ({@link #onNetworkCert}). Equal
 * seat sets, or one set containing the other (the two sides saw different vote subsets), are
 * <em>agree</em>. Each side holding a seat the other lacks is <em>disagree</em>. That can also
 * happen innocently with different vote subsets, so the decisive evidence is {@code
 * full-invalid=0}; the seat comparison is the cross-check.
 *
 * <p>All work runs on a private single-thread executor with a bounded queue (overflow drops the
 * evaluation and counts it); the forge thread pays only the enqueue.
 */
public final class LeiosCertShadow {

  private static final System.Logger LOG = System.getLogger(LeiosCertShadow.class.getName());

  /** Evaluated RBs remembered for the network comparison. */
  private static final int REMEMBERED = 256;

  /** What the certificate over all collected votes would have been. */
  public enum Outcome {
    FULL_VERIFIED,
    FULL_INVALID,
    BELOW_TAU,
    NO_COMMITTEE
  }

  private record Evaluated(Set<Integer> seats, boolean[] compared) {}

  private static MetricsSections.Registration registration;

  private final CertVerifier verifier;
  private final ThreadPoolExecutor executor;
  private final Map<String, Evaluated> byRb =
      new LinkedHashMap<>(64, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Evaluated> eldest) {
          return size() > REMEMBERED;
        }
      };

  private final AtomicLong evaluated = new AtomicLong();
  private final AtomicLong fullVerified = new AtomicLong();
  private final AtomicLong fullInvalid = new AtomicLong();
  private final AtomicLong belowTau = new AtomicLong();
  private final AtomicLong noCommittee = new AtomicLong();
  private final AtomicLong errors = new AtomicLong();
  private final AtomicLong provenOk = new AtomicLong();
  private final AtomicLong networkAgree = new AtomicLong();
  private final AtomicLong networkDisagree = new AtomicLong();
  private final AtomicLong dropped = new AtomicLong();
  private final AtomicLong evalNanos = new AtomicLong();
  private final AtomicLong evalMaxNanos = new AtomicLong();
  private final AtomicLong submitMaxNanos = new AtomicLong();

  /**
   * @param verifier judges a certificate against the ledger committee of the parent's epoch; the
   *     same object that judges network certificates
   */
  public LeiosCertShadow(CertVerifier verifier) {
    this.verifier = java.util.Objects.requireNonNull(verifier, "verifier");
    this.executor =
        new ThreadPoolExecutor(
            1,
            1,
            0L,
            TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(32),
            r -> {
              Thread t = new Thread(r, "leios-cert-shadow");
              t.setDaemon(true);
              return t;
            },
            (r, ex) -> dropped.incrementAndGet());
  }

  /** Queue {@code work} off the caller's thread; never blocks and never throws. */
  public void submit(Runnable work) {
    long t0 = System.nanoTime();
    try {
      executor.execute(work);
    } catch (RuntimeException e) {
      dropped.incrementAndGet();
    }
    submitMaxNanos.accumulateAndGet(System.nanoTime() - t0, Math::max);
  }

  /** Test seam: wait until everything queued so far has run. */
  void drain() throws InterruptedException {
    CountDownLatch done = new CountDownLatch(1);
    executor.execute(done::countDown);
    if (!done.await(30, TimeUnit.SECONDS)) {
      throw new IllegalStateException("shadow executor did not drain");
    }
  }

  /**
   * Judge the certificate over all collected votes of {@code rbHash}.
   *
   * @param parentSlot slot of the announcing RB (selects the committee epoch)
   * @param collected votes the tally accepted
   * @param quorum whether those votes reach tau under the tally's committee
   * @param full the unrestricted certificate, empty when there is no quorum or the votes cancelled
   * @param committeeSize seats of the committee, to expand the bitfield
   * @param provenOk whether the proven-bit path produced a certificate for embedding
   */
  public Outcome evaluate(
      byte[] rbHash,
      long parentSlot,
      int collected,
      boolean quorum,
      Optional<LeiosCert> full,
      int committeeSize,
      boolean provenOk) {
    long t0 = System.nanoTime();
    Outcome outcome;
    Set<Integer> seats = Set.of();
    try {
      if (!quorum) {
        outcome = Outcome.BELOW_TAU;
      } else if (full.isEmpty()) {
        outcome = Outcome.FULL_INVALID; // the votes cancelled to the identity
      } else {
        LeiosCert cert = full.get();
        seats = new TreeSet<>(cert.voterIds(committeeSize));
        CertVerdict verdict = verifier.verify(cert.encode(), rbHash, parentSlot);
        outcome =
            switch (verdict) {
              case VALID -> Outcome.FULL_VERIFIED;
              case INVALID -> Outcome.FULL_INVALID;
              case UNVERIFIABLE -> Outcome.NO_COMMITTEE;
            };
      }
    } catch (RuntimeException e) {
      errors.incrementAndGet();
      LOG.log(System.Logger.Level.WARNING, "🏅 cert-shadow: evaluation failed: " + e);
      return Outcome.NO_COMMITTEE;
    }
    long dt = System.nanoTime() - t0;
    evalNanos.addAndGet(dt);
    evalMaxNanos.accumulateAndGet(dt, Math::max);
    evaluated.incrementAndGet();
    switch (outcome) {
      case FULL_VERIFIED -> fullVerified.incrementAndGet();
      case FULL_INVALID -> fullInvalid.incrementAndGet();
      case BELOW_TAU -> belowTau.incrementAndGet();
      case NO_COMMITTEE -> noCommittee.incrementAndGet();
    }
    if (provenOk) {
      this.provenOk.incrementAndGet();
    }
    if (!seats.isEmpty()) {
      synchronized (byRb) {
        byRb.put(HexFormat.of().formatHex(rbHash), new Evaluated(seats, new boolean[1]));
      }
    }
    LOG.log(
        System.Logger.Level.DEBUG,
        String.format(
            "🏅 cert-shadow: rb=%s outcome=%s collected=%d full-bits=%d proven-ok=%s eval=%.2fms",
            shortHex(rbHash), outcome, collected, seats.size(), provenOk, dt / 1e6));
    return outcome;
  }

  /**
   * A network RB carries a certificate for {@code parentHash}: compare its signer seats with the
   * ones we would have embedded. Counted once per evaluated RB; unknown RBs are ignored.
   */
  public void onNetworkCert(byte[] parentHash, Collection<Integer> networkSeats) {
    Evaluated ours;
    synchronized (byRb) {
      ours = byRb.get(HexFormat.of().formatHex(parentHash));
      if (ours == null || ours.compared()[0]) {
        return;
      }
      ours.compared()[0] = true;
    }
    Set<Integer> net = new TreeSet<>(networkSeats);
    boolean agree = net.containsAll(ours.seats()) || ours.seats().containsAll(net);
    (agree ? networkAgree : networkDisagree).incrementAndGet();
    LOG.log(
        agree ? System.Logger.Level.DEBUG : System.Logger.Level.WARNING,
        String.format(
            "🏅 cert-shadow: network cert for rb=%s %s: ours=%d bit(s) network=%d bit(s)"
                + " common=%d",
            shortHex(parentHash),
            agree ? "agrees" : "DISAGREES on seats",
            ours.seats().size(),
            net.size(),
            ours.seats().stream().filter(net::contains).count()));
  }

  public long evaluatedCount() {
    return evaluated.get();
  }

  public long fullVerifiedCount() {
    return fullVerified.get();
  }

  public long fullInvalidCount() {
    return fullInvalid.get();
  }

  public long belowTauCount() {
    return belowTau.get();
  }

  public long noCommitteeCount() {
    return noCommittee.get();
  }

  public long provenOkCount() {
    return provenOk.get();
  }

  public long networkAgreeCount() {
    return networkAgree.get();
  }

  public long networkDisagreeCount() {
    return networkDisagree.get();
  }

  /** Worst evaluation (build + verify), nanoseconds; runs off the forge thread. */
  public long evalMaxNanos() {
    return evalMaxNanos.get();
  }

  /** Worst time the forge thread spent enqueueing, nanoseconds. */
  public long submitMaxNanos() {
    return submitMaxNanos.get();
  }

  /** The periodic line. */
  public String summaryLine() {
    long n = evaluated.get();
    return "🏅 cert-shadow: evaluated="
        + n
        + " full-verified="
        + fullVerified.get()
        + " full-invalid="
        + fullInvalid.get()
        + " below-tau="
        + belowTau.get()
        + " proven-ok="
        + provenOk.get()
        + " network-agree="
        + networkAgree.get()
        + " network-disagree="
        + networkDisagree.get()
        + " no-committee="
        + noCommittee.get()
        + " errors="
        + errors.get()
        + " dropped="
        + dropped.get()
        + String.format(
            " eval-avg-ms=%.2f eval-max-ms=%.2f submit-max-us=%.1f",
            n == 0 ? 0.0 : evalNanos.get() / 1e6 / n,
            evalMaxNanos.get() / 1e6,
            submitMaxNanos.get() / 1e3);
  }

  /** The Prometheus lines. */
  public String prometheus() {
    StringBuilder b = new StringBuilder();
    counter(b, "evaluated", "Certify decisions the shadow evaluated.", evaluated.get());
    counter(b, "full_verified", "Full-vote certificates that verified.", fullVerified.get());
    counter(b, "full_invalid", "Full-vote certificates that did not verify.", fullInvalid.get());
    counter(b, "below_tau", "Evaluations whose collected votes miss tau.", belowTau.get());
    counter(b, "no_committee", "Evaluations with no committee to verify.", noCommittee.get());
    counter(b, "proven_ok", "Evaluations where the proven-bit path had a cert.", provenOk.get());
    counter(b, "network_agree", "Network certs whose seats agree with ours.", networkAgree.get());
    counter(
        b, "network_disagree", "Network certs whose seats cross ours.", networkDisagree.get());
    return b.toString();
  }

  private static void counter(StringBuilder b, String name, String help, long v) {
    String metric = "bean_leios_cert_shadow_" + name + "_total";
    b.append("# HELP ").append(metric).append(' ').append(help).append('\n');
    b.append("# TYPE ").append(metric).append(" counter\n");
    b.append(metric).append(' ').append(v).append('\n');
  }

  /** Export on {@code /metrics}, replacing a previous registration. */
  public void register() {
    synchronized (LeiosCertShadow.class) {
      if (registration != null) {
        registration.close();
      }
      registration = MetricsSections.shared().register("leios-cert-shadow", this::prometheus);
    }
  }

  private static String shortHex(byte[] h) {
    String s = HexFormat.of().formatHex(h);
    return s.length() > 8 ? s.substring(0, 8) : s;
  }
}
