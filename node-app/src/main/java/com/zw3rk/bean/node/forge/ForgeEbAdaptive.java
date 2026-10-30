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
import java.util.Arrays;
import java.util.Deque;
import java.util.Locale;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/**
 * E35: an AIMD controller for the size of the endorser blocks (EBs) this node announces.
 *
 * <p>Why: Haskell voters must fully validate an EB's closure inside the vote window ({@code
 * [onset+3 s, onset+7 s]}), so an EB that is too large draws no votes (TooLate). A fixed cap
 * ({@link ForgeEbCap}, {@code -Dcardano.bean.forge.ebMaxTxs}) fixes that but leaves capacity
 * unused when the voters keep up. This controller learns the cap from the outcomes of our OWN EBs.
 *
 * <p><b>Modes</b> ({@code -Dcardano.bean.forge.ebAdaptive}): {@code shadow} (the default) computes
 * and logs the cap it WOULD use and never applies it, so the forged EB is exactly what the fixed
 * cap produces; {@code apply} makes {@link #effectiveMaxTxs} return the learned cap; {@code off}
 * installs nothing. Per the owner rule, default-off gates flip only after a count of zero
 * disagreements on real data, so {@code apply} is never the default.
 *
 * <p><b>Rule</b> (constants below, every one overridable by {@code
 * -Dcardano.bean.forge.ebAdaptive.<name>}):
 *
 * <ul>
 *   <li>start at the current fixed cap ({@code ebMaxTxs}, else {@code startTxs});
 *   <li>an outcome is <em>good</em> when its final tally is at least {@link Config#goodTally}
 *       (0.80, a margin over tau 0.75) and the p90 of its vote arrival is at most {@link
 *       Config#goodP90Ms} after the slot onset (6 s). After {@link Config#goodRun} (5) consecutive
 *       good outcomes the cap rises by {@link Config#raiseTxs} (250);
 *   <li>an outcome that misses tau, ends below {@link Config#nearMissTally} (0.78), or whose votes
 *       later than {@link Config#lateAfterMs} (7 s) exceed {@link Config#lateFraction} (10 %) of the
 *       signers cuts the cap to {@code max(floor, cap / 2)};
 *   <li>any other outcome (between the near-miss and the good bar, or a slow p90) resets the run
 *       and changes nothing;
 *   <li>the cap stays within {@code [floorTxs, min(ceilingTxs, protocolMaxTxs)]} (1000, 8000);
 *   <li>an outcome whose EB filled less than {@link Config#fill} of the cap it was forged under says
 *       nothing about a larger EB: it can cut but neither counts toward a raise nor resets the run.
 * </ul>
 *
 * <p>The byte cap ({@code ebMaxClosureBytes}) follows when it is configured: halved on a cut,
 * raised by {@code raiseTxs} average transactions' worth of bytes, within {@code [bytesFloor,
 * bytesCeiling]}. A byte cap that is off stays off.
 *
 * <p>The state (cap, byte cap, run, last outcomes) is written to a small properties file after
 * every outcome and read back at construction, so a restart does not reset the cap to the start.
 */
public final class ForgeEbAdaptive {

  private static final System.Logger LOG = System.getLogger(ForgeEbAdaptive.class.getName());

  public static final String MODE_PROPERTY = "cardano.bean.forge.ebAdaptive";
  private static final String PREFIX = MODE_PROPERTY + ".";

  /** The controller mode. */
  public enum Mode {
    OFF,
    SHADOW,
    APPLY;

    /** {@code off|shadow|apply}, case-insensitive; absent or unknown is the safe default shadow. */
    public static Mode parse(String text) {
      if (text == null) {
        return SHADOW;
      }
      return switch (text.trim().toLowerCase(Locale.ROOT)) {
        case "off", "false", "0" -> OFF;
        case "apply" -> APPLY;
        default -> SHADOW;
      };
    }

    String label() {
      return name().toLowerCase(Locale.ROOT);
    }
  }

  /** The documented constants. */
  public record Config(
      Mode mode,
      long startTxs,
      long floorTxs,
      long ceilingTxs,
      int goodRun,
      long raiseTxs,
      double goodTally,
      double nearMissTally,
      long goodP90Ms,
      long lateAfterMs,
      double lateFraction,
      double fill,
      long startBytes,
      long bytesFloor,
      long bytesCeiling,
      long summaryMillis) {

    /** Default protocol bound: 600,000 B reference capacity at 37 B per reference. */
    public static final long PROTOCOL_MAX_TXS = 16_000;

    /**
     * Read the constants. {@code configuredTxs} and {@code configuredBytes} are the fixed caps in
     * force (0 = off); they are the controller's start.
     */
    public static Config fromProperties(
        Function<String, String> props, long configuredTxs, long configuredBytes) {
      Mode mode = Mode.parse(props.apply(MODE_PROPERTY));
      long floor = Math.max(1, num(props, "floorTxs", 1000));
      long protocolMax = Math.max(floor, num(props, "protocolMaxTxs", PROTOCOL_MAX_TXS));
      long ceiling = Math.max(floor, Math.min(num(props, "ceilingTxs", 8000), protocolMax));
      long start = configuredTxs > 0 ? configuredTxs : num(props, "startTxs", 2000);
      start = Math.max(floor, Math.min(ceiling, start));
      long bytesFloor = Math.max(1, num(props, "bytesFloor", 256L * 1024));
      long bytesCeiling = Math.max(bytesFloor, num(props, "bytesCeiling", 4L * 1024 * 1024));
      long startBytes =
          configuredBytes > 0 ? Math.max(bytesFloor, Math.min(bytesCeiling, configuredBytes)) : 0;
      return new Config(
          mode,
          start,
          floor,
          ceiling,
          (int) Math.max(1, num(props, "goodRun", 5)),
          Math.max(1, num(props, "raiseTxs", 250)),
          dbl(props, "goodTally", 0.80),
          dbl(props, "nearMiss", 0.78),
          num(props, "goodP90Ms", 6000),
          num(props, "lateAfterMs", 7000),
          dbl(props, "lateFraction", 0.10),
          dbl(props, "fill", 0.90),
          startBytes,
          bytesFloor,
          bytesCeiling,
          num(props, "summaryMs", 300_000));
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

  /**
   * What happened to one of our EBs.
   *
   * @param rb short announcing-RB hash for the log
   * @param txs transactions in the EB
   * @param bytes summed transaction bytes of the EB
   * @param capAtForge the tx cap in force when it was forged (0 = none)
   * @param tally final signed-weight fraction of the announcing RB
   * @param tau the certification threshold in force
   * @param signers votes counted
   * @param p90Ms p90 of vote arrival after the slot onset, -1 when no vote arrived
   * @param lateVotes votes that arrived later than {@link Config#lateAfterMs}
   */
  public record Outcome(
      String rb,
      int txs,
      long bytes,
      long capAtForge,
      double tally,
      double tau,
      int signers,
      long p90Ms,
      int lateVotes) {}

  /** The verdict on one outcome. */
  public record Decision(String action, String reason, long wouldBefore, long wouldAfter) {}

  private final Config config;
  private final Path stateFile;
  private final java.util.function.LongSupplier configuredTxs;
  private final Deque<String> lastN = new ArrayDeque<>();
  private volatile long wouldTxs;
  private volatile long wouldBytes;
  private int run;
  private boolean persistFailureLogged;

  private final AtomicLong evaluated = new AtomicLong();
  private final AtomicLong raises = new AtomicLong();
  private final AtomicLong cuts = new AtomicLong();
  private final AtomicLong holds = new AtomicLong();
  private final AtomicLong uninformative = new AtomicLong();

  private static volatile ForgeEbAdaptive installed;

  /**
   * @param stateFile where the state persists, or null for none
   * @param configuredTxs the fixed tx cap now in force (0 = off): what the forge uses unless the
   *     mode is apply
   */
  public ForgeEbAdaptive(
      Config config, Path stateFile, java.util.function.LongSupplier configuredTxs) {
    this.config = config;
    this.stateFile = stateFile;
    this.configuredTxs = configuredTxs;
    this.wouldTxs = config.startTxs();
    this.wouldBytes = config.startBytes();
    restore();
  }

  public Config config() {
    return config;
  }

  public Mode mode() {
    return config.mode();
  }

  /** The cap the controller would use (the learned state). */
  public long wouldTxs() {
    return wouldTxs;
  }

  /** The byte cap the controller would use; 0 when no byte cap is configured. */
  public long wouldBytes() {
    return wouldBytes;
  }

  /** The consecutive good outcomes so far. */
  public synchronized int run() {
    return run;
  }

  /** The cap the forge uses: the fixed cap, or the learned one in apply mode. */
  public long appliedTxs() {
    return config.mode() == Mode.APPLY ? wouldTxs : configuredTxs.getAsLong();
  }

  public long raises() {
    return raises.get();
  }

  public long cuts() {
    return cuts.get();
  }

  public long evaluated() {
    return evaluated.get();
  }

  /** The last outcomes as {@code tally/p90} strings, oldest first. */
  public synchronized java.util.List<String> lastOutcomes() {
    return java.util.List.copyOf(lastN);
  }

  /** The tx cap the forge applies: {@code fixed} unless a controller is installed in apply mode. */
  public static long effectiveMaxTxs(long fixed) {
    ForgeEbAdaptive c = installed;
    return c != null && c.config.mode() == Mode.APPLY ? c.wouldTxs : fixed;
  }

  /** The byte cap the forge applies; a byte cap that is off ({@code fixed} 0) stays off. */
  public static long effectiveMaxBytes(long fixed) {
    ForgeEbAdaptive c = installed;
    return c != null && c.config.mode() == Mode.APPLY && fixed > 0 && c.wouldBytes > 0
        ? c.wouldBytes
        : fixed;
  }

  /** The installed controller, or null. */
  public static ForgeEbAdaptive installed() {
    return installed;
  }

  /** Install the process controller (null removes it). */
  public static void install(ForgeEbAdaptive controller) {
    installed = controller;
  }

  /** Judge one outcome, move the state, persist it and log the decision. */
  public synchronized Decision onOutcome(Outcome o) {
    evaluated.incrementAndGet();
    long before = wouldTxs;
    String action;
    String reason;
    boolean miss = o.tally() < o.tau();
    boolean near = o.tally() < config.nearMissTally();
    boolean late = o.signers() > 0 && o.lateVotes() > config.lateFraction() * o.signers();
    long forgedUnder = o.capAtForge() > 0 ? o.capAtForge() : before;
    boolean informative = o.txs() >= config.fill() * forgedUnder;
    if (miss || near || late) {
      wouldTxs = Math.max(config.floorTxs(), before / 2);
      if (wouldBytes > 0) {
        wouldBytes = Math.max(config.bytesFloor(), wouldBytes / 2);
      }
      run = 0;
      action = "cut";
      reason =
          miss
              ? "miss-tau"
              : near ? "near-miss" : "late-votes(" + o.lateVotes() + "/" + o.signers() + ")";
      cuts.incrementAndGet();
    } else if (!informative) {
      uninformative.incrementAndGet();
      action = "hold";
      reason = "small-eb(" + o.txs() + " txs under cap " + forgedUnder + ")";
    } else if (o.tally() >= config.goodTally()
        && o.p90Ms() >= 0
        && o.p90Ms() <= config.goodP90Ms()) {
      run++;
      if (run >= config.goodRun()) {
        long raised = Math.min(config.ceilingTxs(), before + config.raiseTxs());
        if (raised > before) {
          wouldTxs = raised;
          if (wouldBytes > 0) {
            long perTx = Math.max(1, o.bytes() / Math.max(1, o.txs()));
            wouldBytes = Math.min(config.bytesCeiling(), wouldBytes + config.raiseTxs() * perTx);
          }
          raises.incrementAndGet();
          action = "raise";
          reason = "good-run(" + run + ")";
        } else {
          holds.incrementAndGet();
          action = "hold";
          reason = "at-ceiling";
        }
        run = 0;
      } else {
        holds.incrementAndGet();
        action = "hold";
        reason = "good(" + run + "/" + config.goodRun() + ")";
      }
    } else {
      run = 0;
      holds.incrementAndGet();
      action = "hold";
      reason = o.tally() < config.goodTally() ? "tally-below-good" : "slow-p90";
    }
    lastN.addLast(String.format(Locale.ROOT, "%.3f/%s", o.tally(), seconds(o.p90Ms())));
    while (lastN.size() > config.goodRun()) {
      lastN.removeFirst();
    }
    Decision d = new Decision(action, reason, before, wouldTxs);
    persist();
    LOG.log(
        System.Logger.Level.INFO,
        "📐 eb-adaptive: mode="
            + config.mode().label()
            + " cap="
            + capText()
            + " would="
            + wouldTxs
            + " reason="
            + action
            + ":"
            + reason
            + " rb="
            + o.rb()
            + " txs="
            + o.txs()
            + " lastN=["
            + String.join(" ", lastN)
            + "]");
    return d;
  }

  private String capText() {
    long cap = appliedTxs();
    return cap > 0 ? Long.toString(cap) : "off";
  }

  private static String seconds(long ms) {
    return ms < 0 ? "none" : String.format(Locale.ROOT, "%.1fs", ms / 1000.0);
  }

  /** The 5-minute summary line. */
  public synchronized String summaryLine() {
    return "📐 eb-adaptive summary: mode="
        + config.mode().label()
        + " cap="
        + capText()
        + " would="
        + wouldTxs
        + " run="
        + run
        + "/"
        + config.goodRun()
        + " evaluated="
        + evaluated.get()
        + " raises="
        + raises.get()
        + " cuts="
        + cuts.get()
        + " holds="
        + holds.get()
        + " small-eb="
        + uninformative.get()
        + " lastN=["
        + String.join(" ", lastN)
        + "]";
  }

  /** Prometheus text: the applied and the would-be cap, and the decision counters. */
  public String prometheus() {
    return "# HELP bean_forge_eb_adaptive_cap The EB tx cap the forge uses (0 = none)\n"
        + "# TYPE bean_forge_eb_adaptive_cap gauge\n"
        + "bean_forge_eb_adaptive_cap "
        + appliedTxs()
        + "\n# HELP bean_forge_eb_adaptive_would_cap The EB tx cap the adaptive controller would"
        + " use\n# TYPE bean_forge_eb_adaptive_would_cap gauge\n"
        + "bean_forge_eb_adaptive_would_cap "
        + wouldTxs
        + "\n# HELP bean_forge_eb_adaptive_decisions_total Adaptive EB cap decisions by action\n"
        + "# TYPE bean_forge_eb_adaptive_decisions_total counter\n"
        + "bean_forge_eb_adaptive_decisions_total{action=\"raise\"} "
        + raises.get()
        + "\nbean_forge_eb_adaptive_decisions_total{action=\"cut\"} "
        + cuts.get()
        + "\nbean_forge_eb_adaptive_decisions_total{action=\"hold\"} "
        + (holds.get() + uninformative.get())
        + "\n";
  }

  /** Nearest-rank p90 of {@code values} (milliseconds); -1 for none. */
  public static long p90(long[] values) {
    if (values.length == 0) {
      return -1;
    }
    long[] sorted = values.clone();
    Arrays.sort(sorted);
    int rank = (int) Math.ceil(0.9 * sorted.length);
    return sorted[Math.max(0, rank - 1)];
  }

  // ---- persistence -----------------------------------------------------------------------

  private void restore() {
    if (stateFile == null || !Files.isRegularFile(stateFile)) {
      return;
    }
    Properties p = new Properties();
    try (InputStream in = Files.newInputStream(stateFile)) {
      p.load(in);
      long w = Long.parseLong(p.getProperty("would", "").trim());
      wouldTxs = Math.max(config.floorTxs(), Math.min(config.ceilingTxs(), w));
      if (config.startBytes() > 0) {
        long b = Long.parseLong(p.getProperty("wouldBytes", "0").trim());
        if (b > 0) {
          wouldBytes = Math.max(config.bytesFloor(), Math.min(config.bytesCeiling(), b));
        }
      }
      run =
          Math.max(0, Math.min(config.goodRun() - 1, Integer.parseInt(p.getProperty("run", "0"))));
      for (String s : p.getProperty("lastN", "").split(" ")) {
        if (!s.isBlank()) {
          lastN.addLast(s);
        }
      }
      LOG.log(
          System.Logger.Level.INFO,
          "📐 eb-adaptive: restored would=" + wouldTxs + " run=" + run + " from " + stateFile);
    } catch (IOException | RuntimeException e) {
      LOG.log(
          System.Logger.Level.WARNING,
          "📐 eb-adaptive: state "
              + stateFile
              + " unreadable ("
              + e
              + "); starting at the start cap");
      wouldTxs = config.startTxs();
      wouldBytes = config.startBytes();
      run = 0;
      lastN.clear();
    }
  }

  private void persist() {
    if (stateFile == null) {
      return;
    }
    Properties p = new Properties();
    p.setProperty("would", Long.toString(wouldTxs));
    p.setProperty("wouldBytes", Long.toString(wouldBytes));
    p.setProperty("run", Integer.toString(run));
    p.setProperty("lastN", String.join(" ", lastN));
    try {
      Path parent = stateFile.toAbsolutePath().getParent();
      if (parent != null) {
        Files.createDirectories(parent);
      }
      Path tmp = stateFile.resolveSibling(stateFile.getFileName() + ".tmp");
      try (OutputStream out = Files.newOutputStream(tmp)) {
        p.store(out, "eb-adaptive controller state");
      }
      Files.move(
          tmp, stateFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    } catch (IOException | RuntimeException e) {
      if (!persistFailureLogged) {
        persistFailureLogged = true;
        LOG.log(
            System.Logger.Level.WARNING,
            "📐 eb-adaptive: cannot persist state to " + stateFile + ": " + e);
      }
    }
  }
}
