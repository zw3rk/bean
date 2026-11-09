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

import com.zw3rk.bean.node.forge.ForgeEbSizing;
import com.zw3rk.bean.node.forge.LeiosAdaptiveEndorsements;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * Runs the rc-2026w45 adaptive-endorsements {@link LeiosAdaptiveEndorsements.Sampler} on bean's
 * chain, as upstream's {@code forkAdaptiveEndorsements} thread follows the ChainDB selection.
 *
 * <p>One virtual thread waits on the ChainDb tip version and feeds every tip change to the sampler.
 * The inputs are bean's: whether a block announced an EB and the per-RB voters come from {@link
 * LeiosProducerService} ({@code byRbHash}, its tallies), widened by the signers of valid network
 * certificates ({@link #onCertSigners}) in a {@link LeiosAdaptiveEndorsements.VoterBook}. The
 * certification gap and τ are read at the new tip's slot, as upstream reads them from the tip's
 * ledger.
 *
 * <p><b>Caught up.</b> Upstream samples only while its GSM is {@code CaughtUp}. bean has no GSM;
 * the stand-in is "the new tip is at most {@code caughtUpSlots} behind the wall-clock slot" ({@code
 * -Dcardano.bean.forge.ebAdaptive.upstream.caughtUpSlots}, default 1200), so a catch-up replay past
 * old announcements samples nothing.
 *
 * <p><b>The certificate wait.</b> A certifying block's certificate is verified when the block is
 * folded, which may land just after the tip moves. Before a sample that could be certified, the
 * driver waits up to {@code certWaitMs} (default 1500) for that RB's certificate signers, so a
 * certificate in the very block that triggers the sample still counts toward participation, as the
 * votes in it would already sit in a Haskell node's vote state.
 *
 * <p><b>Instrumentation.</b> {@code -Dcardano.bean.forge.ebAdaptive.upstream.trace=true} logs every
 * sample (participation, τ, reached, missed, certifiable, scale). Always: a summary line every 5
 * minutes and the {@code forge-eb-upstream} metrics section, with counters of reached and missed
 * quorums so an operator can count before flipping the shadow to live.
 */
public final class LeiosAdaptiveEndorsementsDriver {

  private static final System.Logger LOG =
      System.getLogger(LeiosAdaptiveEndorsementsDriver.class.getName());

  static final String PREFIX = LeiosAdaptiveEndorsements.Config.OVERRIDE_PREFIX;

  /** What the driver reads of the chain. */
  public interface Chain {
    /** Monotone tip version ({@code ChainDb.tipVersion}). */
    long tipVersion();

    /** Block until the version moves or {@code timeout} passes ({@code ChainDb.awaitTipChange}). */
    void awaitTipChange(long lastSeenVersion, Duration timeout);

    /** The current tip. */
    Optional<Tip> tip();

    /** Whether {@code child} is the direct successor of {@code parent} on the current chain. */
    boolean isChild(byte[] parent, byte[] child);
  }

  /** A chain tip. */
  public record Tip(byte[] hash, long slot) {}

  /** What the driver reads of the producer (production: {@link LeiosProducerService}). */
  public interface Producer {
    boolean announcesEb(byte[] rbHash);

    long minCertificationGapAt(long slot);

    OptionalDouble quorumThresholdAt(long slot);

    Map<String, Double> ebVoterWeights(byte[] rbHash);
  }

  private final LeiosAdaptiveEndorsements.Sampler sampler;

  /** bean's own accepted votes, per RB (kept past the producer's context retention). */
  private final LeiosAdaptiveEndorsements.VoterBook ownBook =
      new LeiosAdaptiveEndorsements.VoterBook();

  /** The signers of valid network certificates, per RB. */
  private final LeiosAdaptiveEndorsements.VoterBook certBook =
      new LeiosAdaptiveEndorsements.VoterBook();

  private final Chain chain;
  private volatile Producer producer;
  private final LongSupplier wallSlot;
  private final ForgeEbSizing.Upstream mode;
  private final long caughtUpSlots;
  private final long certWaitMs;
  private final boolean trace;
  private final LongSupplier nowMillis;

  /** RB keys a valid network certificate was seen for (bounded, oldest evicted). */
  private final Map<String, Boolean> certified =
      java.util.Collections.synchronizedMap(
          new LinkedHashMap<>() {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
              return size() > 512;
            }
          });

  private volatile double scale = 1.0;
  private volatile LeiosAdaptiveEndorsements.Sample last;
  private volatile double minScaleSeen = 1.0;
  private final AtomicLong samples = new AtomicLong();
  private final AtomicLong certifiableSamples = new AtomicLong();
  private final AtomicLong reachedQuorums = new AtomicLong();
  private final AtomicLong missedQuorums = new AtomicLong();
  private final AtomicLong missedCertifiable = new AtomicLong();
  private final AtomicLong missedYetCertified = new AtomicLong();
  private final AtomicLong tips = new AtomicLong();
  private final AtomicLong notCaughtUp = new AtomicLong();
  private final AtomicLong certWaits = new AtomicLong();
  private final AtomicLong certWaitTimeouts = new AtomicLong();
  private long lastSummaryMillis;

  /**
   * What one sample's participation was made of.
   *
   * @param own weight of bean's own accepted voters
   * @param cert weight of the signers of a valid certificate for the RB (0 when none was seen)
   * @param union the participation the controller used (own and cert voters together)
   * @param certified whether a valid network certificate for the RB had been seen
   */
  public record Detail(double own, double cert, double union, boolean certified) {}

  private volatile Detail lastDetail;

  public LeiosAdaptiveEndorsementsDriver(
      LeiosAdaptiveEndorsements.Config config,
      ForgeEbSizing.Upstream mode,
      Chain chain,
      Producer producer,
      LongSupplier wallSlot,
      java.util.function.Function<String, String> props,
      LongSupplier nowMillis) {
    this.sampler = new LeiosAdaptiveEndorsements.Sampler(config);
    this.mode = mode;
    this.chain = chain;
    this.producer = producer;
    this.wallSlot = wallSlot;
    this.caughtUpSlots = longProp(props, "caughtUpSlots", 1200);
    this.certWaitMs = longProp(props, "certWaitMs", 1500);
    this.trace = Boolean.parseBoolean(props.apply(PREFIX + "trace"));
    this.nowMillis = nowMillis;
    this.lastSummaryMillis = nowMillis.getAsLong();
  }

  private static long longProp(
      java.util.function.Function<String, String> props, String name, long dflt) {
    String v = props.apply(PREFIX + name);
    if (v == null || v.isBlank()) {
      return dflt;
    }
    try {
      return Math.max(0L, Long.parseLong(v.trim()));
    } catch (NumberFormatException e) {
      return dflt;
    }
  }

  public ForgeEbSizing.Upstream mode() {
    return mode;
  }

  /** The factor the forge applies: the controller's scale in apply mode, else exactly 1. */
  public double appliedScale() {
    return mode == ForgeEbSizing.Upstream.APPLY ? scale : 1.0;
  }

  /** The controller's scale, applied or not. */
  public double wouldScale() {
    return scale;
  }

  /** The last sample, or null. */
  public LeiosAdaptiveEndorsements.Sample lastSample() {
    return last;
  }

  public long samples() {
    return samples.get();
  }

  public long certifiableSamples() {
    return certifiableSamples.get();
  }

  /** Samples whose participation reached τ ({@code reachedQuorum}). */
  public long reachedQuorums() {
    return reachedQuorums.get();
  }

  /** Samples whose participation fell short of τ ({@code missedQuorum}), certifiable or not. */
  public long missedQuorums() {
    return missedQuorums.get();
  }

  /** Misses of a certifiable announcement: the ones that cut the scale. */
  public long missedCertifiable() {
    return missedCertifiable.get();
  }

  /** Misses on bean's tally for an RB a valid certificate was seen for: false misses. */
  public long missedYetCertified() {
    return missedYetCertified.get();
  }

  /** A VALID network certificate for {@code announcerHash} named these signers. */
  public void onCertSigners(byte[] announcerHash, Map<String, Double> signers) {
    String key = HexFormat.of().formatHex(announcerHash);
    certBook.merge(key, signers);
    certified.put(key, Boolean.TRUE);
  }

  /**
   * Read announcements, votes and parameters from {@code next} from now on: a later producer start
   * in the same process takes over the controller (its state carries on).
   */
  public void repoint(Producer next) {
    this.producer = java.util.Objects.requireNonNull(next, "next");
  }

  /** The last sample's breakdown, or null. */
  public Detail lastDetail() {
    return lastDetail;
  }

  /**
   * Start the follow on a virtual thread; it ends when {@code running} turns false (or the thread
   * is interrupted), and then runs {@code onStop} (the wiring uninstalls the forge scale there).
   */
  public void start(BooleanSupplier running, Runnable onStop) {
    Thread.ofVirtual()
        .name("leios-adaptive-endorsements")
        .uncaughtExceptionHandler(com.zw3rk.bean.network.mux.NodeFatal.HANDLER)
        .start(
            () -> {
              long lastWarn = Long.MIN_VALUE / 2;
              try {
                while (running.getAsBoolean() && !Thread.currentThread().isInterrupted()) {
                  long version = chain.tipVersion();
                  try {
                    poll();
                  } catch (RuntimeException e) {
                    // Observation of the chain must never stop: the scale holds where it is. A
                    // failure that repeats on every wake is logged once a minute.
                    long now = nowMillis.getAsLong();
                    if (now - lastWarn >= 60_000L) {
                      lastWarn = now;
                      LOG.log(System.Logger.Level.WARNING, "📐 eb-upstream: sample failed: " + e);
                    }
                  }
                  chain.awaitTipChange(version, Duration.ofSeconds(1));
                }
              } finally {
                onStop.run();
              }
            });
  }

  /** One step: feed the current tip to the sampler when it moved. Returns the sample, if any. */
  public Optional<LeiosAdaptiveEndorsements.Sample> poll() {
    maybeSummary();
    Optional<Tip> t = chain.tip();
    if (t.isEmpty()) {
      return Optional.empty();
    }
    Tip tip = t.get();
    byte[] prev = sampler.lastHash();
    if (prev != null && java.util.Arrays.equals(prev, tip.hash())) {
      return Optional.empty();
    }
    tips.incrementAndGet();
    boolean extendsLast = prev != null && chain.isChild(prev, tip.hash());
    boolean caughtUp = wallSlot.getAsLong() - tip.slot() <= caughtUpSlots;
    if (extendsLast && !caughtUp) {
      notCaughtUp.incrementAndGet();
    }
    if (extendsLast && caughtUp && producer.announcesEb(prev)) {
      awaitCertificate(prev, sampler.lastSlot(), tip.slot());
    }
    Optional<LeiosAdaptiveEndorsements.Sample> s =
        sampler.onTip(tip.hash(), tip.slot(), extendsLast, caughtUp, inputs);
    s.ifPresent(this::record);
    return s;
  }

  /** Wait (bounded) for the certificate signers of a sample that could be certified. */
  private void awaitCertificate(byte[] announcer, long announceSlot, long tipSlot) {
    try {
      if (certWaitMs <= 0 || tipSlot - announceSlot < producer.minCertificationGapAt(tipSlot)) {
        return;
      }
    } catch (RuntimeException paramsUnavailable) {
      return; // the sample reads the gap as unknown: not certifiable, nothing to wait for
    }
    String key = HexFormat.of().formatHex(announcer);
    if (certified.containsKey(key)) {
      return;
    }
    certWaits.incrementAndGet();
    long deadline = nowMillis.getAsLong() + certWaitMs;
    while (!certified.containsKey(key)) {
      long left = deadline - nowMillis.getAsLong();
      if (left <= 0) {
        certWaitTimeouts.incrementAndGet();
        return;
      }
      try {
        Thread.sleep(Math.min(50L, left));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  private final LeiosAdaptiveEndorsements.Inputs inputs =
      new LeiosAdaptiveEndorsements.Inputs() {
        @Override
        public boolean announced(byte[] rbHash) {
          return producer.announcesEb(rbHash);
        }

        @Override
        public OptionalLong minCertificationGap(long tipSlot) {
          try {
            return OptionalLong.of(producer.minCertificationGapAt(tipSlot));
          } catch (RuntimeException e) {
            return OptionalLong.empty();
          }
        }

        @Override
        public OptionalDouble threshold(long tipSlot) {
          try {
            return producer.quorumThresholdAt(tipSlot);
          } catch (RuntimeException e) {
            return OptionalDouble.empty();
          }
        }

        @Override
        public Map<String, Double> voters(String rbKey) {
          ownBook.merge(rbKey, producer.ebVoterWeights(HexFormat.of().parseHex(rbKey)));
          // A mutable copy: the book hands out an immutable empty map for an RB bean heard no
          // vote on, and the certificate signers are merged into it below.
          Map<String, Double> union = new java.util.HashMap<>(ownBook.voters(rbKey));
          for (Map.Entry<String, Double> e : certBook.voters(rbKey).entrySet()) {
            union.putIfAbsent(e.getKey(), e.getValue());
          }
          return union;
        }
      };

  /** Break one sample's participation down (driver thread only). */
  private Detail detail(LeiosAdaptiveEndorsements.Sample s) {
    double ownW = LeiosAdaptiveEndorsements.weight(ownBook.voters(s.rb()));
    double certW = LeiosAdaptiveEndorsements.weight(certBook.voters(s.rb()));
    return new Detail(ownW, certW, s.participation(), certified.containsKey(s.rb()));
  }

  private void record(LeiosAdaptiveEndorsements.Sample s) {
    last = s;
    samples.incrementAndGet();
    if (s.certifiable()) {
      certifiableSamples.incrementAndGet();
    }
    Detail d = detail(s);
    lastDetail = d;
    if (s.reached()) {
      reachedQuorums.incrementAndGet();
    }
    if (s.missed()) {
      missedQuorums.incrementAndGet();
      if (s.certifiable()) {
        missedCertifiable.incrementAndGet();
      }
      if (d.certified()) {
        missedYetCertified.incrementAndGet();
      }
    }
    scale = s.scale();
    minScaleSeen = Math.min(minScaleSeen, s.scale());
    if (trace) {
      LOG.log(System.Logger.Level.INFO, sampleLine(s, d));
    }
  }

  /**
   * The per-sample line: {@code TraceLeiosAdaptiveEb}'s fields plus tau, reachedQuorum and the
   * participation's parts (own, cert, union).
   */
  String sampleLine(LeiosAdaptiveEndorsements.Sample s, Detail d) {
    return String.format(
        Locale.ROOT,
        "📐 eb-upstream: mode=%s rb=%s slot=%d->%d participation=%.4f own=%.4f cert=%.4f"
            + " tau=%.4f reached=%b missed=%b certifiable=%b certified=%b scale=%.4f",
        mode.label(),
        s.rb().substring(0, Math.min(8, s.rb().length())),
        s.announceSlot(),
        s.nextSlot(),
        d.union(),
        d.own(),
        d.cert(),
        s.threshold(),
        s.reached(),
        s.missed(),
        s.certifiable(),
        d.certified(),
        s.scale());
  }

  private void maybeSummary() {
    long now = nowMillis.getAsLong();
    if (now - lastSummaryMillis < 300_000L) {
      return;
    }
    lastSummaryMillis = now;
    LOG.log(System.Logger.Level.INFO, summaryLine());
  }

  /** The 5-minute summary line. */
  public String summaryLine() {
    LeiosAdaptiveEndorsements.Sample s = last;
    return String.format(
        Locale.ROOT,
        "📐 eb-upstream summary: mode=%s scale=%.4f applied=%.4f minScaleSeen=%.4f samples=%d"
            + " certifiable=%d reached=%d missed=%d missedCertifiable=%d missedYetCertified=%d"
            + " tips=%d notCaughtUp=%d certWaits=%d certWaitTimeouts=%d last=[%s]",
        mode.label(),
        scale,
        appliedScale(),
        minScaleSeen,
        samples.get(),
        certifiableSamples.get(),
        reachedQuorums.get(),
        missedQuorums.get(),
        missedCertifiable.get(),
        missedYetCertified.get(),
        tips.get(),
        notCaughtUp.get(),
        certWaits.get(),
        certWaitTimeouts.get(),
        s == null
            ? "none"
            : String.format(
                Locale.ROOT,
                "participation=%.4f own=%.4f cert=%.4f tau=%.4f reached=%b missed=%b",
                s.participation(),
                lastDetail == null ? 0 : lastDetail.own(),
                lastDetail == null ? 0 : lastDetail.cert(),
                s.threshold(),
                s.reached(),
                s.missed()));
  }

  /** Prometheus text for the {@code forge-eb-upstream} section. */
  public String prometheus() {
    LeiosAdaptiveEndorsements.Sample s = last;
    StringBuilder b = new StringBuilder();
    gauge(
        b, "bean_forge_eb_upstream_scale", "EB capacity factor the forge applies", appliedScale());
    gauge(b, "bean_forge_eb_upstream_would_scale", "The upstream controller's scale", scale);
    gauge(
        b,
        "bean_forge_eb_upstream_participation",
        "Last sample's participation (share of stake)",
        s == null ? 0 : s.participation());
    Detail d = lastDetail;
    gauge(
        b,
        "bean_forge_eb_upstream_participation_own",
        "Last sample: weight of bean's own accepted voters",
        d == null ? 0 : d.own());
    gauge(
        b,
        "bean_forge_eb_upstream_participation_cert",
        "Last sample: weight of the signers of a valid certificate (0 = none seen)",
        d == null ? 0 : d.cert());
    gauge(
        b,
        "bean_forge_eb_upstream_participation_union",
        "Last sample: own and certificate voters, the participation the controller used",
        d == null ? 0 : d.union());
    counter(
        b,
        "bean_forge_eb_upstream_reached_total",
        "Samples whose participation reached the quorum threshold",
        reachedQuorums.get());
    counter(
        b,
        "bean_forge_eb_upstream_missed_total",
        "Samples whose participation fell short of the quorum threshold",
        missedQuorums.get());
    counter(
        b,
        "bean_forge_eb_upstream_missed_certifiable_total",
        "Missed quorums of a certifiable announcement (the ones that cut the scale)",
        missedCertifiable.get());
    counter(
        b,
        "bean_forge_eb_upstream_missed_yet_certified_total",
        "Missed quorums on bean's tally for an RB a valid certificate was seen for",
        missedYetCertified.get());
    counter(
        b,
        "bean_forge_eb_upstream_cert_waits_total",
        "Samples that waited for a certificate",
        certWaits.get());
    counter(
        b,
        "bean_forge_eb_upstream_cert_wait_timeouts_total",
        "Certificate waits that timed out",
        certWaitTimeouts.get());
    b.append("# HELP bean_forge_eb_upstream_samples_total Adaptive-endorsement samples\n")
        .append("# TYPE bean_forge_eb_upstream_samples_total counter\n")
        .append("bean_forge_eb_upstream_samples_total{certifiable=\"true\"} ")
        .append(certifiableSamples.get())
        .append("\nbean_forge_eb_upstream_samples_total{certifiable=\"false\"} ")
        .append(samples.get() - certifiableSamples.get())
        .append('\n');
    return b.toString();
  }

  private static void counter(StringBuilder b, String name, String help, long v) {
    b.append("# HELP ")
        .append(name)
        .append(' ')
        .append(help)
        .append("\n# TYPE ")
        .append(name)
        .append(" counter\n")
        .append(name)
        .append(' ')
        .append(v)
        .append('\n');
  }

  private static void gauge(StringBuilder b, String name, String help, double v) {
    b.append("# HELP ")
        .append(name)
        .append(' ')
        .append(help)
        .append("\n# TYPE ")
        .append(name)
        .append(" gauge\n")
        .append(name)
        .append(' ')
        .append(Double.isNaN(v) ? "NaN" : String.format(Locale.ROOT, "%.6f", v))
        .append('\n');
  }
}
