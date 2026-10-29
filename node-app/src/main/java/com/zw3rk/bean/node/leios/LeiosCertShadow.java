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

import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.protocols.leios.LeiosCert;
import com.zw3rk.bean.node.EbFoldingBlockSink.CertVerdict;
import com.zw3rk.bean.node.EbFoldingBlockSink.CertVerifier;
import com.zw3rk.bean.node.perf.MetricsSections;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.stream.Collectors;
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
 * for an RB we evaluated, its signer seats are compared with ours ({@link #onNetworkCert}), once,
 * into five classes: <em>equal</em>; <em>ours-subset</em> (the network saw more votes: innocent);
 * <em>net-subset</em> (the network omitted votes we hold; <em>net-subset-local</em> when an
 * omitted seat is one of OUR local pools, the number that answers whether the full certificate
 * is safe to embed); and <em>cross</em> (each side holds a seat the other lacks). {@code
 * network-agree} is equal + ours-subset + net-subset without a local seat. The decisive evidence
 * stays {@code full-invalid=0}, and {@code full-verified-unproven} counts the cases where the
 * proven-bit path had nothing to embed but the full certificate verified.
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
    OWN_DROP_DECLINED,
    NO_COMMITTEE
  }

  private record Evaluated(Set<Integer> seats, Set<Integer> localSeats, boolean[] compared) {}

  /**
   * One evaluation's inputs.
   *
   * @param epoch epoch of the announcing parent (the committee's epoch)
   * @param localSeats seats held by OUR local pools in the committee
   * @param holdNanos how long the tally monitor was held to take the snapshot
   */
  public record Eval(
      byte[] rbHash,
      long parentSlot,
      long epoch,
      int collected,
      boolean quorum,
      Optional<LeiosCert> full,
      int committeeSize,
      boolean provenOk,
      Set<Integer> localSeats,
      long holdNanos,
      boolean ownDropDeclined) {}

  private static final String CSV_HEADER =
      "utc,parentSlot,parentHash,epoch,result,signerSeats,localSeats,certCborHex\n";

  /** Rotate the CSV at about this size; one previous file is kept. */
  static final long CSV_MAX_BYTES = 50L * 1024 * 1024;

  private static MetricsSections.Registration registration;

  private final CertVerifier verifier;
  private final Path csv;
  private final long csvMaxBytes;
  private boolean csvFailed;
  private final Set<Long> ownSlots = new LinkedHashSet<>();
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
  private final AtomicLong ownDropDeclined = new AtomicLong();
  private final AtomicLong netEqual = new AtomicLong();
  private final AtomicLong netOursSubset = new AtomicLong();
  private final AtomicLong netNetSubset = new AtomicLong();
  private final AtomicLong netNetSubsetLocal = new AtomicLong();
  private final AtomicLong fullVerifiedUnproven = new AtomicLong();
  private final AtomicLong holdMaxNanos = new AtomicLong();
  private final AtomicLong dropped = new AtomicLong();
  private final AtomicLong evalNanos = new AtomicLong();
  private final AtomicLong evalMaxNanos = new AtomicLong();
  private final AtomicLong submitMaxNanos = new AtomicLong();

  /**
   * @param verifier judges a certificate against the ledger committee of the parent's epoch; the
   *     same object that judges network certificates
   */
  public LeiosCertShadow(CertVerifier verifier) {
    this(verifier, null, CSV_MAX_BYTES);
  }

  /**
   * @param csv where every evaluated certificate is appended for offline verification, or null
   * @param csvMaxBytes rotation size
   */
  public LeiosCertShadow(CertVerifier verifier, Path csv, long csvMaxBytes) {
    this.verifier = java.util.Objects.requireNonNull(verifier, "verifier");
    this.csv = csv;
    this.csvMaxBytes = csvMaxBytes;
    this.executor =
        new ThreadPoolExecutor(
            1,
            1,
            0L,
            TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(32),
            r -> {
              Thread t = new Thread(r, "leios-cert-shadow");
              // WS78: node-wide. evaluate never lets a RuntimeException escape; this is a backstop.
              t.setUncaughtExceptionHandler(NodeFatal.HANDLER);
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

  /** Remember a slot this node led: a certificate in the block at that slot is our own. */
  public void noteOwnSlot(long slot) {
    synchronized (ownSlots) {
      ownSlots.add(slot);
      if (ownSlots.size() > REMEMBERED) {
        ownSlots.remove(ownSlots.iterator().next());
      }
    }
  }

  /**
   * Judge the certificate over all collected votes of {@code e.rbHash()}. Runs on the shadow
   * thread, never the forge's.
   */
  public Outcome evaluate(Eval e) {
    byte[] rbHash = e.rbHash();
    long parentSlot = e.parentSlot();
    int collected = e.collected();
    boolean quorum = e.quorum();
    Optional<LeiosCert> full = e.full();
    int committeeSize = e.committeeSize();
    boolean provenOk = e.provenOk();
    holdMaxNanos.accumulateAndGet(e.holdNanos(), Math::max);
    long t0 = System.nanoTime();
    Outcome outcome;
    Set<Integer> seats = Set.of();
    try {
      if (!quorum) {
        outcome = Outcome.BELOW_TAU;
      } else if (e.ownDropDeclined()) {
        outcome = Outcome.OWN_DROP_DECLINED; // recovery dropped our seat; the peers miss tau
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
    } catch (RuntimeException ex) {
      errors.incrementAndGet();
      LOG.log(System.Logger.Level.WARNING, "🏅 cert-shadow: evaluation failed: " + ex);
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
      case OWN_DROP_DECLINED -> ownDropDeclined.incrementAndGet();
      case NO_COMMITTEE -> noCommittee.incrementAndGet();
    }
    if (provenOk) {
      this.provenOk.incrementAndGet();
    }
    if (outcome == Outcome.FULL_VERIFIED && !provenOk) {
      fullVerifiedUnproven.incrementAndGet();
    }
    if (!seats.isEmpty()) {
      synchronized (byRb) {
        byRb.put(
            HexFormat.of().formatHex(rbHash),
            new Evaluated(seats, Set.copyOf(e.localSeats()), new boolean[1]));
      }
      appendCsv(e, outcome, seats, full.get());
    }
    LOG.log(
        System.Logger.Level.DEBUG,
        String.format(
            "🏅 cert-shadow: rb=%s outcome=%s collected=%d full-bits=%d proven-ok=%s eval=%.2fms"
                + " hold=%.3fms",
            shortHex(rbHash),
            outcome,
            collected,
            seats.size(),
            provenOk,
            dt / 1e6,
            e.holdNanos() / 1e6));
    return outcome;
  }

  /**
   * A network block at {@code certifyingSlot} carries a VERIFIED certificate for {@code
   * parentHash}: compare its signer seats with the ones we would have embedded. Counted once per
   * evaluated RB; unknown RBs and blocks at a slot this node led are ignored.
   */
  public void onNetworkCert(
      byte[] parentHash, Collection<Integer> networkSeats, long certifyingSlot) {
    synchronized (ownSlots) {
      if (ownSlots.contains(certifyingSlot)) {
        return;
      }
    }
    Evaluated ours;
    synchronized (byRb) {
      ours = byRb.get(HexFormat.of().formatHex(parentHash));
      if (ours == null || ours.compared()[0]) {
        return;
      }
      ours.compared()[0] = true;
    }
    Set<Integer> net = new TreeSet<>(networkSeats);
    Set<Integer> mine = ours.seats();
    boolean netHasAll = net.containsAll(mine);
    boolean mineHasAll = mine.containsAll(net);
    String kind;
    Set<Integer> extras = new TreeSet<>();
    boolean local = false;
    if (netHasAll && mineHasAll) {
      kind = "equal";
      netEqual.incrementAndGet();
      networkAgree.incrementAndGet();
    } else if (netHasAll) {
      kind = "ours-subset";
      netOursSubset.incrementAndGet();
      networkAgree.incrementAndGet();
    } else if (mineHasAll) {
      kind = "net-subset";
      netNetSubset.incrementAndGet();
      for (int seat : mine) {
        if (!net.contains(seat)) {
          extras.add(seat);
        }
      }
      local = extras.stream().anyMatch(ours.localSeats()::contains);
      if (local) {
        netNetSubsetLocal.incrementAndGet();
        kind = "net-subset-LOCAL";
      } else {
        networkAgree.incrementAndGet();
      }
    } else {
      kind = "cross";
      networkDisagree.incrementAndGet();
    }
    LOG.log(
        local
            ? System.Logger.Level.INFO
            : "cross".equals(kind) ? System.Logger.Level.WARNING : System.Logger.Level.DEBUG,
        String.format(
            "🏅 cert-shadow: network cert for rb=%s %s: ours=%d bit(s) network=%d bit(s)"
                + " common=%d%s",
            shortHex(parentHash),
            kind,
            mine.size(),
            net.size(),
            mine.stream().filter(net::contains).count(),
            extras.isEmpty()
                ? ""
                : " network-omits-seats=" + extras + " local=" + ours.localSeats()));
  }

  /** Append one evaluated certificate to the offline-verification CSV; never throws. */
  private void appendCsv(Eval e, Outcome outcome, Set<Integer> seats, LeiosCert cert) {
    if (csv == null || csvFailed) {
      return;
    }
    try {
      synchronized (this) {
        if (Files.exists(csv) && Files.size(csv) >= csvMaxBytes) {
          Files.move(
              csv,
              csv.resolveSibling(csv.getFileName() + ".1"),
              StandardCopyOption.REPLACE_EXISTING);
        }
        boolean fresh = !Files.exists(csv) || Files.size(csv) == 0;
        Path parent = csv.toAbsolutePath().getParent();
        if (parent != null) {
          Files.createDirectories(parent);
        }
        StringBuilder row = new StringBuilder();
        if (fresh) {
          row.append(CSV_HEADER);
        }
        row.append(Instant.now())
            .append(',')
            .append(e.parentSlot())
            .append(',')
            .append(HexFormat.of().formatHex(e.rbHash()))
            .append(',')
            .append(e.epoch())
            .append(',')
            .append(outcome)
            .append(',')
            .append(join(seats))
            .append(',')
            .append(join(e.localSeats()))
            .append(',')
            .append(HexFormat.of().formatHex(cert.encode()))
            .append('\n');
        Files.writeString(csv, row, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
      }
    } catch (IOException | RuntimeException ex) {
      csvFailed = true;
      LOG.log(System.Logger.Level.WARNING, "🏅 cert-shadow: CSV " + csv + " disabled: " + ex);
    }
  }

  private static String join(Collection<Integer> seats) {
    return new TreeSet<>(seats).stream().map(String::valueOf).collect(Collectors.joining(" "));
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

  public long netNetSubsetLocalCount() {
    return netNetSubsetLocal.get();
  }

  public long fullVerifiedUnprovenCount() {
    return fullVerifiedUnproven.get();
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
        + " net-equal="
        + netEqual.get()
        + " net-ours-subset="
        + netOursSubset.get()
        + " net-net-subset="
        + netNetSubset.get()
        + " net-net-subset-local="
        + netNetSubsetLocal.get()
        + " full-verified-unproven="
        + fullVerifiedUnproven.get()
        + " own-drop-declined="
        + ownDropDeclined.get()
        + " no-committee="
        + noCommittee.get()
        + " errors="
        + errors.get()
        + " dropped="
        + dropped.get()
        + String.format(
            " eval-avg-ms=%.2f eval-max-ms=%.2f submit-max-us=%.1f hold-max-ms=%.3f",
            n == 0 ? 0.0 : evalNanos.get() / 1e6 / n,
            evalMaxNanos.get() / 1e6,
            submitMaxNanos.get() / 1e3,
            holdMaxNanos.get() / 1e6);
  }

  /** The Prometheus lines. */
  public String prometheus() {
    StringBuilder b = new StringBuilder();
    counter(b, "evaluated", "Certify decisions the shadow evaluated.", evaluated.get());
    counter(b, "full_verified", "Full-vote certificates that verified.", fullVerified.get());
    counter(b, "full_invalid", "Full-vote certificates that did not verify.", fullInvalid.get());
    counter(b, "below_tau", "Evaluations whose collected votes miss tau.", belowTau.get());
    counter(b, "own_drop_declined", "Own-seat drop left the peers below tau.", ownDropDeclined.get());
    counter(b, "no_committee", "Evaluations with no committee to verify.", noCommittee.get());
    counter(b, "proven_ok", "Evaluations where the proven-bit path had a cert.", provenOk.get());
    counter(b, "network_agree", "Network certs whose seats agree with ours.", networkAgree.get());
    counter(
        b, "network_disagree", "Network certs whose seats cross ours.", networkDisagree.get());
    counter(b, "net_equal", "Network certs with exactly our seats.", netEqual.get());
    counter(b, "net_ours_subset", "Network certs holding more seats than ours.", netOursSubset.get());
    counter(b, "net_net_subset", "Network certs omitting seats we hold.", netNetSubset.get());
    counter(
        b,
        "net_net_subset_local",
        "Network certs omitting a seat of OUR local pool.",
        netNetSubsetLocal.get());
    counter(
        b,
        "full_verified_unproven",
        "Full certs that verified where the proven-bit path had none.",
        fullVerifiedUnproven.get());
    counter(b, "errors", "Shadow evaluations that threw.", errors.get());
    counter(b, "dropped", "Shadow evaluations dropped on a full queue.", dropped.get());
    gauge(b, "eval_max_ms", "Worst build+verify time.", evalMaxNanos.get() / 1e6);
    gauge(b, "submit_max_ms", "Worst forge-thread enqueue time.", submitMaxNanos.get() / 1e6);
    gauge(b, "hold_max_ms", "Worst tally-monitor hold for the snapshot.", holdMaxNanos.get() / 1e6);
    return b.toString();
  }

  private static void gauge(StringBuilder b, String name, String help, double v) {
    String metric = "bean_leios_cert_shadow_" + name;
    b.append("# HELP ").append(metric).append(' ').append(help).append('\n');
    b.append("# TYPE ").append(metric).append(" gauge\n");
    b.append(metric).append(' ').append(v).append('\n');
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
