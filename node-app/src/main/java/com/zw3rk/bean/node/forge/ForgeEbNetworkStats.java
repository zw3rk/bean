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
package com.zw3rk.bean.node.forge;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * E35 (extended): what ALL endorser blocks the node sees, ours and other pools', teach about how
 * large an EB the network certifies in time. Statistics only: it observes, never forges.
 *
 * <p>The tracker ({@code LeiosEbAdaptiveTracker}) decides each EB from facts it already has (its
 * size, bean's tally at the deadline, the vote arrival offsets, and the direct child of the
 * announcing RB) and calls {@link #record}. This class keeps, per size bucket (transactions, and
 * closure bytes), a bounded ring of decayed samples and derives from them:
 *
 * <ul>
 *   <li><b>certified rate</b> = certified / (certified + tally-below-tau). A not-embedded outcome
 *       (the votes sufficed but the next forger did not include the certificate: bean's own
 *       proven-rule decline, or another implementation) is a forger's choice, not the EB's size,
 *       so it is NOT a miss and stays out of this rate;
 *   <li><b>embed rate</b> = certified / (certified + not-embedded);
 *   <li><b>p90 arrival</b>: the decayed median, over the bucket's EBs, of each EB's own p90 vote
 *       arrival (milliseconds after the slot onset);
 *   <li><b>calibration</b>: bean hears from few peers, so its tally under-counts the network (median
 *       0.749 against 0.870 at the Haskell node). The decayed median of {@code tally / tau} over
 *       the EBs the network DID certify is what bean sees of a quorum; a non-certified EB with at
 *       least that much is "votes sufficed" (not-embedded), one with less is "tally below tau".
 *       With too few certified samples the split is not known and the outcome is only counted
 *       ({@link Kind#UNCALIBRATED}); bean's raw tally is never a verdict on its own.
 * </ul>
 *
 * <p><b>Target.</b> Per dimension, scanning the buckets by ascending size: the first bucket with
 * enough decayed samples ({@link Config#minSamples}) that is under {@link Config#minCertRate} or
 * whose p90 arrival is over {@link Config#maxP90Ms} caps the target; the target is the upper edge of
 * the largest bucket before that one that has enough samples and passes. No such bucket, no
 * target (0). The top bucket has no upper edge ({@link Long#MAX_VALUE}); the controller clamps it.
 *
 * <p>Memory is bounded ({@link #MAX_SAMPLES} per bucket, {@link #MAX_CALIB} calibration samples).
 * All methods are thread safe and none runs on the forge thread. State is written to a small
 * properties file at most once per review (a private daemon thread), and read at construction.
 */
public final class ForgeEbNetworkStats {

  private static final System.Logger LOG = System.getLogger(ForgeEbNetworkStats.class.getName());

  public static final String MODE_PROPERTY = "cardano.bean.forge.ebNetwork";
  private static final String PREFIX = MODE_PROPERTY + ".";

  /** Samples kept per bucket (the oldest go first). */
  static final int MAX_SAMPLES = 256;

  /** Calibration samples kept. */
  static final int MAX_CALIB = 256;

  /** Buckets per dimension: sixteen of fixed width plus the open top one. */
  public static final int BUCKETS = 17;

  /** Transaction bucket width. */
  public static final long TX_WIDTH = 500;

  /** Closure-byte bucket width (256 KiB). */
  public static final long BYTE_WIDTH = 256L * 1024;

  /** Samples older than this many half-lives weigh under 0.1 % and are dropped. */
  private static final int PRUNE_HALF_LIVES = 10;

  /** What happened to one EB. */
  public enum Kind {
    /** A valid certificate for the announcing RB was in its direct child. */
    CERTIFIED('C'),
    /** No certificate, the child could certify, and the calibrated tally was below tau. */
    TALLY_BELOW_TAU('T'),
    /** No certificate although the votes sufficed: the forger did not embed. Not a size signal. */
    NOT_EMBEDDED('E'),
    /** No certificate and no calibration yet to say why. Counted, not sampled. */
    UNCALIBRATED('U');

    final char code;

    Kind(char code) {
      this.code = code;
    }

    static Kind of(char c) {
      for (Kind k : values()) {
        if (k.code == c && k != UNCALIBRATED) {
          return k;
        }
      }
      return null;
    }
  }

  /** The constants; each overridable by {@code -Dcardano.bean.forge.ebNetwork.<name>}. */
  public record Config(
      boolean enabled,
      long halfLifeMs,
      double minSamples,
      double minCertRate,
      long maxP90Ms,
      int calibMin,
      long reviewMs,
      long freshMs,
      ForgeEbAdaptive.NetSteer steer) {

    /** Read the constants; {@code ebNetwork=off} disables, anything else is on (shadow). */
    public static Config fromProperties(Function<String, String> props) {
      String mode = props.apply(MODE_PROPERTY);
      boolean enabled =
          mode == null
              || !(mode.trim().equalsIgnoreCase("off")
                  || mode.trim().equalsIgnoreCase("false")
                  || mode.trim().equals("0"));
      return new Config(
          enabled,
          Math.max(1, num(props, "halfLifeMs", 6L * 3_600_000)),
          dbl(props, "minSamples", 20),
          dbl(props, "minCertRate", 0.90),
          num(props, "maxP90Ms", 6000),
          (int) Math.max(1, num(props, "calibMin", 5)),
          Math.max(1, num(props, "reviewMs", 300_000)),
          Math.max(1, num(props, "freshMs", 600_000)),
          new ForgeEbAdaptive.NetSteer(
              !"false".equalsIgnoreCase(String.valueOf(props.apply(PREFIX + "steer"))),
              Math.max(1, num(props, "stepTxs", 500)),
              Math.max(1, num(props, "stepBytes", 512L * 1024)),
              Math.max(0, num(props, "cooldownMs", 3_600_000))));
    }

    private static long num(Function<String, String> props, String name, long dflt) {
      try {
        String v = props.apply(PREFIX + name);
        return v == null ? dflt : Long.parseLong(v.trim());
      } catch (NumberFormatException e) {
        return dflt;
      }
    }

    private static double dbl(Function<String, String> props, String name, double dflt) {
      try {
        String v = props.apply(PREFIX + name);
        return v == null ? dflt : Double.parseDouble(v.trim());
      } catch (NumberFormatException e) {
        return dflt;
      }
    }
  }

  private record Sample(long ts, Kind kind, long p50Ms, long p90Ms) {}

  private record Calib(long ts, double ratio) {}

  /** Decayed statistics of one bucket. {@code NaN} where undefined. */
  public record BucketStat(
      int index,
      String label,
      double count,
      double certified,
      double tallyBelowTau,
      double notEmbedded,
      double certRate,
      double embedRate,
      long p90Ms) {

    /** Samples behind the certified rate. */
    public double rateSamples() {
      return certified + tallyBelowTau;
    }
  }

  private final Config config;
  private final Path stateFile;
  private final LongSupplier clock;

  private final List<Deque<Sample>> txBuckets = new ArrayList<>();
  private final List<Deque<Sample>> byteBuckets = new ArrayList<>();
  private final Deque<Calib> calib = new ArrayDeque<>();
  private boolean dirty;
  private long lastReviewMillis;
  private long lastSummaryMillis;

  private volatile ForgeEbAdaptive.NetTarget target = ForgeEbAdaptive.NetTarget.NONE;
  private volatile double calibration = Double.NaN;
  private volatile boolean persistFailureLogged;
  private volatile java.util.concurrent.ExecutorService writer;

  private final AtomicLong observed = new AtomicLong();
  private final AtomicLong unsized = new AtomicLong();
  private final AtomicLong[] byKind = {
    new AtomicLong(), new AtomicLong(), new AtomicLong(), new AtomicLong()
  };

  private static volatile ForgeEbNetworkStats installed;

  public ForgeEbNetworkStats(Config config, Path stateFile) {
    this(config, stateFile, System::currentTimeMillis);
  }

  public ForgeEbNetworkStats(Config config, Path stateFile, LongSupplier clock) {
    this.config = config;
    this.stateFile = stateFile;
    this.clock = clock;
    for (int i = 0; i < BUCKETS; i++) {
      txBuckets.add(new ArrayDeque<>());
      byteBuckets.add(new ArrayDeque<>());
    }
    restore();
  }

  public Config config() {
    return config;
  }

  /** The installed process instance, or null. */
  public static ForgeEbNetworkStats installed() {
    return installed;
  }

  /** Install the process instance (null removes it). */
  public static void install(ForgeEbNetworkStats stats) {
    installed = stats;
  }

  // ---- buckets --------------------------------------------------------------------------

  /** Bucket index of {@code value} for buckets {@code width} wide: the last one is open. */
  static int bucketOf(long value, long width) {
    return (int) Math.min(BUCKETS - 1, Math.max(0, value) / width);
  }

  /** The upper edge of bucket {@code i}; {@link Long#MAX_VALUE} for the open top bucket. */
  static long upperEdge(int i, long width) {
    return i >= BUCKETS - 1 ? Long.MAX_VALUE : (i + 1) * width;
  }

  static String label(int i, long width, boolean bytes) {
    long unit = bytes ? 1024 : 1;
    String suffix = bytes ? "K" : "";
    long lo = i * width / unit;
    return i >= BUCKETS - 1
        ? lo + suffix + "+"
        : lo + suffix + "-" + (i + 1) * width / unit + suffix;
  }

  // ---- intake ---------------------------------------------------------------------------

  /**
   * Record one decided EB.
   *
   * @param kind what happened
   * @param txs transactions in the EB, or &lt;= 0 when unknown (calibration only)
   * @param bytes summed closure bytes, or &lt;= 0 when unknown
   * @param tallyOverTau bean's tally fraction divided by tau, NaN when unknown
   * @param p50Ms median vote arrival after the slot onset, -1 when none
   * @param p90Ms p90 vote arrival after the slot onset, -1 when none
   */
  public void record(
      Kind kind, long txs, long bytes, double tallyOverTau, long p50Ms, long p90Ms) {
    long now = clock.getAsLong();
    observed.incrementAndGet();
    byKind[kind.ordinal()].incrementAndGet();
    if (kind == Kind.UNCALIBRATED) {
      return;
    }
    if (txs <= 0 && bytes <= 0) {
      unsized.incrementAndGet();
    }
    synchronized (this) {
      Sample s = new Sample(now, kind, p50Ms, p90Ms);
      if (txs > 0) {
        add(txBuckets.get(bucketOf(txs, TX_WIDTH)), s, now);
      }
      if (bytes > 0) {
        add(byteBuckets.get(bucketOf(bytes, BYTE_WIDTH)), s, now);
      }
      if (kind == Kind.CERTIFIED && !Double.isNaN(tallyOverTau) && tallyOverTau > 0) {
        calib.addLast(new Calib(now, tallyOverTau));
        while (calib.size() > MAX_CALIB) {
          calib.removeFirst();
        }
        calibration = calibrationAt(now);
      }
      dirty = true;
    }
  }

  private void add(Deque<Sample> ring, Sample s, long now) {
    ring.addLast(s);
    while (ring.size() > MAX_SAMPLES) {
      ring.removeFirst();
    }
    long horizon = now - PRUNE_HALF_LIVES * config.halfLifeMs();
    while (!ring.isEmpty() && ring.peekFirst().ts() < horizon) {
      ring.removeFirst();
    }
  }

  private double weight(long ts, long now) {
    return ts >= now ? 1.0 : Math.pow(0.5, (now - ts) / (double) config.halfLifeMs());
  }

  // ---- calibration ----------------------------------------------------------------------

  /** The decayed median of {@code tally / tau} over certified EBs; NaN while under calibMin. */
  public double calibration() {
    return calibration;
  }

  private synchronized double calibrationAt(long now) {
    double total = 0;
    List<double[]> pairs = new ArrayList<>(calib.size());
    for (Calib c : calib) {
      double w = weight(c.ts(), now);
      total += w;
      pairs.add(new double[] {c.ratio(), w});
    }
    if (total < config.calibMin()) {
      return Double.NaN;
    }
    pairs.sort(Comparator.comparingDouble(a -> a[0]));
    return weightedMedian(pairs, total);
  }

  private static double weightedMedian(List<double[]> sortedPairs, double total) {
    double acc = 0;
    for (double[] p : sortedPairs) {
      acc += p[1];
      if (acc >= total / 2) {
        return p[0];
      }
    }
    return sortedPairs.get(sortedPairs.size() - 1)[0];
  }

  /**
   * Split a non-certified outcome (the child could certify and carried no certificate; bean's own
   * tally did not reach tau and the child is not ours): at least a typical certified EB's share
   * of tau means the votes sufficed, so the forger did not embed; less is a real shortfall.
   * {@link Kind#UNCALIBRATED} while there are too few certified samples to know.
   */
  public Kind classifyMiss(double tallyOverTau) {
    double c = calibrationAt(clock.getAsLong());
    calibration = c;
    if (Double.isNaN(c) || Double.isNaN(tallyOverTau)) {
      return Kind.UNCALIBRATED;
    }
    return tallyOverTau >= c ? Kind.NOT_EMBEDDED : Kind.TALLY_BELOW_TAU;
  }

  // ---- derived statistics ---------------------------------------------------------------

  private BucketStat stat(int i, long width, boolean bytes, Deque<Sample> ring, long now) {
    double c = 0;
    double t = 0;
    double e = 0;
    List<double[]> p90s = new ArrayList<>();
    double p90Total = 0;
    for (Sample s : ring) {
      double w = weight(s.ts(), now);
      switch (s.kind()) {
        case CERTIFIED -> c += w;
        case TALLY_BELOW_TAU -> t += w;
        default -> e += w;
      }
      if (s.p90Ms() >= 0) {
        p90s.add(new double[] {s.p90Ms(), w});
        p90Total += w;
      }
    }
    p90s.sort(Comparator.comparingDouble(a -> a[0]));
    long p90 = p90s.isEmpty() ? -1 : Math.round(weightedMedian(p90s, p90Total));
    return new BucketStat(
        i,
        label(i, width, bytes),
        c + t + e,
        c,
        t,
        e,
        c + t > 0 ? c / (c + t) : Double.NaN,
        c + e > 0 ? c / (c + e) : Double.NaN,
        p90);
  }

  /** Decayed statistics of every transaction bucket now. */
  public synchronized List<BucketStat> txStats() {
    return stats(txBuckets, TX_WIDTH, false, clock.getAsLong());
  }

  /** Decayed statistics of every byte bucket now. */
  public synchronized List<BucketStat> byteStats() {
    return stats(byteBuckets, BYTE_WIDTH, true, clock.getAsLong());
  }

  private List<BucketStat> stats(List<Deque<Sample>> rings, long width, boolean bytes, long now) {
    List<BucketStat> out = new ArrayList<>(BUCKETS);
    for (int i = 0; i < BUCKETS; i++) {
      out.add(stat(i, width, bytes, rings.get(i), now));
    }
    return out;
  }

  /** The target upper edge for one dimension; 0 for none. See the class comment. */
  long targetOf(List<BucketStat> stats, long width) {
    int best = -1;
    for (BucketStat s : stats) {
      if (s.rateSamples() < config.minSamples()) {
        continue; // not enough evidence either way
      }
      boolean fast = s.p90Ms() >= 0 && s.p90Ms() <= config.maxP90Ms();
      if (s.certRate() >= config.minCertRate() && fast) {
        best = s.index();
      } else {
        break; // the first failing bucket caps the target
      }
    }
    return best < 0 ? 0 : upperEdge(best, width);
  }

  /** The target now (and remembered for the metrics). */
  public synchronized ForgeEbAdaptive.NetTarget computeTarget() {
    long now = clock.getAsLong();
    ForgeEbAdaptive.NetTarget t =
        new ForgeEbAdaptive.NetTarget(
            targetOf(stats(txBuckets, TX_WIDTH, false, now), TX_WIDTH),
            targetOf(stats(byteBuckets, BYTE_WIDTH, true, now), BYTE_WIDTH));
    target = t;
    calibration = calibrationAt(now);
    return t;
  }

  /** The last computed target. */
  public ForgeEbAdaptive.NetTarget target() {
    return target;
  }

  /**
   * Whether a review is due at {@code nowMillis}; marks it taken. The caller then computes the
   * target, steers the controller and calls {@link #persistIfDirty}.
   */
  public synchronized boolean reviewDue(long nowMillis) {
    if (nowMillis - lastReviewMillis < config.reviewMs()) {
      return false;
    }
    lastReviewMillis = nowMillis;
    return true;
  }

  /** The summary line when due at {@code nowMillis} (every review period); empty otherwise. */
  public synchronized Optional<String> summaryDue(long nowMillis) {
    if (nowMillis - lastSummaryMillis < config.reviewMs()) {
      return Optional.empty();
    }
    lastSummaryMillis = nowMillis;
    return Optional.of(summaryLine());
  }

  /** {@code 📐 eb-network: buckets=[0-500:n/cert%/p90s/embed% ...] bytes=[...] calib= target=}. */
  public synchronized String summaryLine() {
    ForgeEbAdaptive.NetTarget t = computeTarget();
    long now = clock.getAsLong();
    return "📐 eb-network: buckets=["
        + render(stats(txBuckets, TX_WIDTH, false, now))
        + "] bytes=["
        + render(stats(byteBuckets, BYTE_WIDTH, true, now))
        + "] calib="
        + (Double.isNaN(calibration) ? "none" : String.format(Locale.ROOT, "%.3f", calibration))
        + " target="
        + t.text()
        + " observed="
        + observed.get()
        + " certified="
        + byKind[Kind.CERTIFIED.ordinal()].get()
        + " below-tau="
        + byKind[Kind.TALLY_BELOW_TAU.ordinal()].get()
        + " not-embedded="
        + byKind[Kind.NOT_EMBEDDED.ordinal()].get()
        + " uncalibrated="
        + byKind[Kind.UNCALIBRATED.ordinal()].get()
        + " unsized="
        + unsized.get();
  }

  private static String render(List<BucketStat> stats) {
    StringBuilder sb = new StringBuilder();
    for (BucketStat s : stats) {
      if (s.count() < 0.5) {
        continue;
      }
      if (sb.length() > 0) {
        sb.append(' ');
      }
      sb.append(s.label())
          .append(String.format(Locale.ROOT, ":%.0f/", s.count()))
          .append(pct(s.certRate()))
          .append('/')
          .append(s.p90Ms() < 0 ? "--" : String.format(Locale.ROOT, "%.1fs", s.p90Ms() / 1000.0))
          .append('/')
          .append(pct(s.embedRate()));
    }
    return sb.toString();
  }

  private static String pct(double rate) {
    return Double.isNaN(rate) ? "--" : String.format(Locale.ROOT, "%.0f%%", 100 * rate);
  }

  /** Prometheus text: the network target (0 = none, -1 = unbounded), calibration, counters. */
  public String prometheus() {
    ForgeEbAdaptive.NetTarget t = target;
    double c = calibration;
    return "# HELP bean_forge_eb_network_target_txs EB tx count the network certifies in time"
        + " (0 = no target yet, -1 = unbounded)\n"
        + "# TYPE bean_forge_eb_network_target_txs gauge\n"
        + "bean_forge_eb_network_target_txs "
        + gauge(t.txs())
        + "\n# HELP bean_forge_eb_network_target_bytes EB closure bytes the network certifies in"
        + " time (0 = no target yet, -1 = unbounded)\n"
        + "# TYPE bean_forge_eb_network_target_bytes gauge\n"
        + "bean_forge_eb_network_target_bytes "
        + gauge(t.bytes())
        + "\n# HELP bean_forge_eb_network_calibration Median bean tally over tau of certified EBs"
        + " (0 = not calibrated)\n# TYPE bean_forge_eb_network_calibration gauge\n"
        + "bean_forge_eb_network_calibration "
        + (Double.isNaN(c) ? "0" : String.format(Locale.ROOT, "%.4f", c))
        + "\n# HELP bean_forge_eb_network_ebs_total EBs seen by outcome\n"
        + "# TYPE bean_forge_eb_network_ebs_total counter\n"
        + "bean_forge_eb_network_ebs_total{outcome=\"certified\"} "
        + byKind[Kind.CERTIFIED.ordinal()].get()
        + "\nbean_forge_eb_network_ebs_total{outcome=\"below_tau\"} "
        + byKind[Kind.TALLY_BELOW_TAU.ordinal()].get()
        + "\nbean_forge_eb_network_ebs_total{outcome=\"not_embedded\"} "
        + byKind[Kind.NOT_EMBEDDED.ordinal()].get()
        + "\nbean_forge_eb_network_ebs_total{outcome=\"uncalibrated\"} "
        + byKind[Kind.UNCALIBRATED.ordinal()].get()
        + "\n";
  }

  private static long gauge(long v) {
    return v == Long.MAX_VALUE ? -1 : v;
  }

  /** Nearest-rank percentile {@code q} (0..1) of {@code values} (ms); -1 for none. */
  public static long percentile(long[] values, double q) {
    if (values.length == 0) {
      return -1;
    }
    long[] sorted = values.clone();
    Arrays.sort(sorted);
    int rank = (int) Math.ceil(q * sorted.length);
    return sorted[Math.max(0, rank - 1)];
  }

  // ---- persistence ----------------------------------------------------------------------

  private void restore() {
    if (stateFile == null || !Files.isRegularFile(stateFile)) {
      return;
    }
    Properties p = new Properties();
    try (InputStream in = Files.newInputStream(stateFile)) {
      p.load(in);
      long now = clock.getAsLong();
      for (int i = 0; i < BUCKETS; i++) {
        load(p.getProperty("tx." + i), txBuckets.get(i), now);
        load(p.getProperty("bytes." + i), byteBuckets.get(i), now);
      }
      for (String item : p.getProperty("calib", "").split(";")) {
        String[] f = item.split(":");
        if (f.length == 2) {
          try {
            calib.addLast(new Calib(Long.parseLong(f[0]), Double.parseDouble(f[1])));
          } catch (NumberFormatException ignored) {
            // a damaged entry is dropped
          }
        }
      }
      while (calib.size() > MAX_CALIB) {
        calib.removeFirst();
      }
      calibration = calibrationAt(now);
      LOG.log(System.Logger.Level.INFO, "📐 eb-network: restored from " + stateFile);
    } catch (IOException | RuntimeException e) {
      LOG.log(
          System.Logger.Level.WARNING,
          "📐 eb-network: state " + stateFile + " unreadable (" + e + "); starting empty");
      txBuckets.forEach(Deque::clear);
      byteBuckets.forEach(Deque::clear);
      calib.clear();
    }
  }

  private void load(String text, Deque<Sample> ring, long now) {
    if (text == null || text.isBlank()) {
      return;
    }
    long horizon = now - PRUNE_HALF_LIVES * config.halfLifeMs();
    for (String item : text.split(";")) {
      String[] f = item.split(":");
      if (f.length != 4 || f[1].length() != 1) {
        continue;
      }
      try {
        Kind k = Kind.of(f[1].charAt(0));
        long ts = Long.parseLong(f[0]);
        if (k != null && ts >= horizon) {
          ring.addLast(new Sample(ts, k, Long.parseLong(f[2]), Long.parseLong(f[3])));
        }
      } catch (NumberFormatException ignored) {
        // a damaged entry is dropped
      }
    }
    while (ring.size() > MAX_SAMPLES) {
      ring.removeFirst();
    }
  }

  private static String dump(Deque<Sample> ring) {
    StringBuilder sb = new StringBuilder();
    for (Sample s : ring) {
      if (sb.length() > 0) {
        sb.append(';');
      }
      sb.append(s.ts()).append(':').append(s.kind().code).append(':').append(s.p50Ms());
      sb.append(':').append(s.p90Ms());
    }
    return sb.toString();
  }

  /** Write the state when something changed since the last write (off the caller's thread). */
  public void persistIfDirty() {
    if (stateFile == null) {
      return;
    }
    Properties p = new Properties();
    synchronized (this) {
      if (!dirty) {
        return;
      }
      dirty = false;
      for (int i = 0; i < BUCKETS; i++) {
        p.setProperty("tx." + i, dump(txBuckets.get(i)));
        p.setProperty("bytes." + i, dump(byteBuckets.get(i)));
      }
      StringBuilder sb = new StringBuilder();
      for (Calib c : calib) {
        if (sb.length() > 0) {
          sb.append(';');
        }
        sb.append(c.ts()).append(':').append(c.ratio());
      }
      p.setProperty("calib", sb.toString());
    }
    java.util.concurrent.ExecutorService w = writer;
    if (w == null) {
      w =
          java.util.concurrent.Executors.newSingleThreadExecutor(
              r -> {
                Thread t = new Thread(r, "eb-network-state");
                // WS78: node-wide. The writer catches its own I/O errors; this is a backstop.
                t.setUncaughtExceptionHandler(com.zw3rk.bean.network.mux.NodeFatal.HANDLER);
                t.setDaemon(true);
                return t;
              });
      writer = w;
    }
    try {
      w.execute(() -> write(p));
    } catch (java.util.concurrent.RejectedExecutionException ignored) {
      // shutting down
    }
  }

  /** Persist if changed and wait for the queued writes (tests, shutdown). */
  public void flush() {
    persistIfDirty();
    java.util.concurrent.ExecutorService w = writer;
    if (w == null) {
      return;
    }
    try {
      w.submit(() -> {}).get(10, java.util.concurrent.TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
      LOG.log(System.Logger.Level.WARNING, "📐 eb-network: state flush failed: " + e);
    }
  }

  private void write(Properties p) {
    try {
      Path parent = stateFile.toAbsolutePath().getParent();
      if (parent != null) {
        Files.createDirectories(parent);
      }
      Path tmp = stateFile.resolveSibling(stateFile.getFileName() + ".tmp");
      try (OutputStream out = Files.newOutputStream(tmp)) {
        p.store(out, "eb-network estimator state");
      }
      Files.move(
          tmp, stateFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    } catch (IOException | RuntimeException e) {
      if (!persistFailureLogged) {
        persistFailureLogged = true;
        LOG.log(
            System.Logger.Level.WARNING,
            "📐 eb-network: cannot persist state to " + stateFile + ": " + e);
      }
    }
  }
}
