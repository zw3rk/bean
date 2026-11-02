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
 * Runs the rc-2026w44 adaptive-endorsements {@link LeiosAdaptiveEndorsements.Sampler} on bean's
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
 * sample (participation, alive, τ, margin share, certifiable, filtered error, scale). Always: a
 * summary line every 5 minutes and the {@code forge-eb-upstream} metrics section.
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
  private final LeiosAdaptiveEndorsements.VoterBook book =
      new LeiosAdaptiveEndorsements.VoterBook();
  private final Chain chain;
  private final Producer producer;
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
  private volatile double filteredError;
  private volatile LeiosAdaptiveEndorsements.Sample last;
  private volatile double minScaleSeen = 1.0;
  private final AtomicLong samples = new AtomicLong();
  private final AtomicLong certifiableSamples = new AtomicLong();
  private final AtomicLong tips = new AtomicLong();
  private final AtomicLong notCaughtUp = new AtomicLong();
  private final AtomicLong certWaits = new AtomicLong();
  private final AtomicLong certWaitTimeouts = new AtomicLong();
  private long lastSummaryMillis;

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

  /** A VALID network certificate for {@code announcerHash} named these signers. */
  public void onCertSigners(byte[] announcerHash, Map<String, Double> signers) {
    String key = HexFormat.of().formatHex(announcerHash);
    book.merge(key, signers);
    certified.put(key, Boolean.TRUE);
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
          book.merge(rbKey, producer.ebVoterWeights(HexFormat.of().parseHex(rbKey)));
          return book.voters(rbKey);
        }
      };

  private void record(LeiosAdaptiveEndorsements.Sample s) {
    last = s;
    samples.incrementAndGet();
    if (s.certifiable()) {
      certifiableSamples.incrementAndGet();
    }
    scale = s.scale();
    filteredError = s.filteredError();
    minScaleSeen = Math.min(minScaleSeen, s.scale());
    if (trace) {
      LOG.log(System.Logger.Level.INFO, sampleLine(s));
    }
  }

  /** The per-sample line ({@code TraceLeiosAdaptiveEb}'s fields, plus τ and the filtered error). */
  String sampleLine(LeiosAdaptiveEndorsements.Sample s) {
    return String.format(
        Locale.ROOT,
        "📐 eb-upstream: mode=%s rb=%s slot=%d->%d participation=%.4f alive=%.4f tau=%.4f"
            + " margin=%.4f%s filtered=%.4f scale=%.4f",
        mode.label(),
        s.rb().substring(0, Math.min(8, s.rb().length())),
        s.announceSlot(),
        s.nextSlot(),
        s.participation(),
        s.alive(),
        s.threshold(),
        s.marginShare(),
        s.certifiable() ? "" : " (not certifiable)",
        s.filteredError(),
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
        "📐 eb-upstream summary: mode=%s scale=%.4f applied=%.4f filtered=%.4f minScaleSeen=%.4f"
            + " samples=%d certifiable=%d tips=%d notCaughtUp=%d certWaits=%d certWaitTimeouts=%d"
            + " last=[%s]",
        mode.label(),
        scale,
        appliedScale(),
        filteredError,
        minScaleSeen,
        samples.get(),
        certifiableSamples.get(),
        tips.get(),
        notCaughtUp.get(),
        certWaits.get(),
        certWaitTimeouts.get(),
        s == null
            ? "none"
            : String.format(
                Locale.ROOT,
                "participation=%.4f alive=%.4f tau=%.4f margin=%.4f",
                s.participation(),
                s.alive(),
                s.threshold(),
                s.marginShare()));
  }

  /** Prometheus text for the {@code forge-eb-upstream} section. */
  public String prometheus() {
    LeiosAdaptiveEndorsements.Sample s = last;
    StringBuilder b = new StringBuilder();
    gauge(
        b, "bean_forge_eb_upstream_scale", "EB capacity factor the forge applies", appliedScale());
    gauge(b, "bean_forge_eb_upstream_would_scale", "The upstream controller's scale", scale);
    gauge(b, "bean_forge_eb_upstream_filtered_error", "Filtered lost-margin share", filteredError);
    gauge(
        b,
        "bean_forge_eb_upstream_participation",
        "Last sample's participation (share of stake)",
        s == null ? 0 : s.participation());
    gauge(
        b,
        "bean_forge_eb_upstream_alive",
        "Last sample's alive stake (share of stake)",
        s == null ? 0 : s.alive());
    gauge(
        b,
        "bean_forge_eb_upstream_margin_share",
        "Last sample's lost-margin share",
        s == null ? 0 : s.marginShare());
    b.append("# HELP bean_forge_eb_upstream_samples_total Adaptive-endorsement samples\n")
        .append("# TYPE bean_forge_eb_upstream_samples_total counter\n")
        .append("bean_forge_eb_upstream_samples_total{certifiable=\"true\"} ")
        .append(certifiableSamples.get())
        .append("\nbean_forge_eb_upstream_samples_total{certifiable=\"false\"} ")
        .append(samples.get() - certifiableSamples.get())
        .append('\n');
    return b.toString();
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
        .append(String.format(Locale.ROOT, "%.6f", v))
        .append('\n');
  }
}
