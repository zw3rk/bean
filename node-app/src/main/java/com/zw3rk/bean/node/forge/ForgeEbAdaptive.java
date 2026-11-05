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
 *   <li>the NETWORK's verdict is primary: bean receives votes from only ~13 peers, so its own tally
 *       under-counts (median 0.749 of stake against 0.870 at the Haskell reference), and "tally
 *       >= 0.80 in bean's view" would call most good EBs near misses. An outcome therefore arrives
 *       only when the tracker could decide it: <em>certified</em> (a certificate for the
 *       announcing RB was observed in a later RB) or <em>not certified</em> (the next RB that
 *       could certify it was adopted without one and bean's own tally never reached tau).
 *       Anything else is unknown and is not counted either way. Bean's tally is only a lower
 *       bound: a certified EB is good even at 0.70, and {@code tally >= goodTally} merely marks it
 *       comfortable in the log;
 *   <li>an outcome is <em>good</em> when it is certified and the p90 of the vote arrival bean saw is
 *       at most {@link Config#goodP90Ms} after the slot onset (6 s). After {@link Config#goodRun}
 *       (5) consecutive good outcomes the cap rises by {@link Config#raiseTxs} (250);
 *   <li>an outcome that is not certified, or whose votes later than {@link Config#lateAfterMs}
 *       (7 s) exceed {@link Config#lateFraction} (10 %) of the signers bean received, cuts the
 *       cap to {@code max(floor, cap / 2)};
 *   <li>any other outcome (a slow p90, or no vote timing) resets the run and changes nothing;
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
      if (configuredTxs > 0) {
        floor = Math.min(floor, configuredTxs); // the floor never lies above the fixed cap
      }
      long protocolMax = Math.max(floor, num(props, "protocolMaxTxs", PROTOCOL_MAX_TXS));
      long ceiling = Math.max(floor, Math.min(num(props, "ceilingTxs", 8000), protocolMax));
      long start = configuredTxs > 0 ? configuredTxs : num(props, "startTxs", 2000);
      start = Math.max(floor, Math.min(ceiling, start));
      long bytesFloor = Math.max(1, num(props, "bytesFloor", 256L * 1024));
      if (configuredBytes > 0) {
        bytesFloor = Math.min(bytesFloor, configuredBytes);
      }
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
   * @param capBytesAtForge the closure byte cap in force for it (the drawn ebClosureBytesRange
   *     limit combined with any fixed/apply cap; 0 when no range is set)
   * @param certified the network's verdict: a certificate for the announcing RB was observed
   * @param tally bean's own signed-weight fraction of the announcing RB: a LOWER BOUND on the
   *     network's (bean hears from few peers)
   * @param tau the certification threshold in force
   * @param signers votes bean counted
   * @param p90Ms p90 of vote arrival after the slot onset, -1 when no vote arrived
   * @param lateVotes votes that arrived later than {@link Config#lateAfterMs}
   */
  public record Outcome(
      String rb,
      int txs,
      long bytes,
      long capAtForge,
      long capBytesAtForge,
      boolean certified,
      double tally,
      double tau,
      int signers,
      long p90Ms,
      int lateVotes) {
    /** No byte cap: the form used before the size range existed. */
    public Outcome(
        String rb,
        int txs,
        long bytes,
        long capAtForge,
        boolean certified,
        double tally,
        double tau,
        int signers,
        long p90Ms,
        int lateVotes) {
      this(rb, txs, bytes, capAtForge, 0L, certified, tally, tau, signers, p90Ms, lateVotes);
    }
  }

  /** The verdict on one outcome. */
  public record Decision(String action, String reason, long wouldBefore, long wouldAfter) {}

  /**
   * What the network estimator ({@link ForgeEbNetworkStats}) says, per dimension, in two parts:
   *
   * <ul>
   *   <li>the RAISE GOAL: the upper edge of the largest bucket that passes (0 = none; {@link
   *       Long#MAX_VALUE} = the open top bucket, the controller clamps it): the most the would-cap
   *       may be raised toward;
   *   <li>the CEILING: the lower edge of the first bucket that fails ({@link Long#MAX_VALUE} =
   *       none; 0 = even the smallest bucket fails, which the controller floors). Only a bucket that
   *       failed with enough samples is a ceiling: sizes nobody has produced are untested, not
   *       unsafe.
   * </ul>
   */
  public record NetTarget(long raiseTxs, long ceilTxs, long raiseBytes, long ceilBytes) {
    public static final NetTarget NONE =
        new NetTarget(0, Long.MAX_VALUE, 0, Long.MAX_VALUE);

    /** A raise goal with no ceiling (tests, and the common no-failure case). */
    public static NetTarget goal(long txs, long bytes) {
      return new NetTarget(txs, Long.MAX_VALUE, bytes, Long.MAX_VALUE);
    }

    /** {@code goal/ceiling} per dimension for the log. */
    public String text() {
      return edge(raiseTxs)
          + "/"
          + edge(ceilTxs)
          + "txs "
          + edge(raiseBytes)
          + "/"
          + edge(ceilBytes)
          + "B";
    }

    private static String edge(long v) {
      return v == 0 ? "-" : v == Long.MAX_VALUE ? "max" : Long.toString(v);
    }
  }

  /** Whether the network target moves the would-cap: {@code off}, {@code shadow}, {@code apply}. */
  public enum Steer {
    OFF,
    SHADOW,
    APPLY;

    /** Absent or unknown is the safe default off (count first, then flip). */
    public static Steer parse(String text) {
      if (text == null) {
        return OFF;
      }
      return switch (text.trim().toLowerCase(Locale.ROOT)) {
        case "shadow" -> SHADOW;
        case "apply" -> APPLY;
        default -> OFF;
      };
    }
  }

  /** How the would-cap follows the network target. */
  public record NetSteer(Steer mode, long stepTxs, long stepBytes, long cooldownMs) {}

  private final Config config;
  private final Path stateFile;
  private final java.util.function.LongSupplier configuredTxs;
  private final Deque<String> lastN = new ArrayDeque<>();
  private volatile long wouldTxs;
  private volatile long wouldBytes;
  private int run;
  private volatile NetTarget netTarget = NetTarget.NONE;
  private volatile NetSteer netSteer = new NetSteer(Steer.OFF, 500, 512L * 1024, 3_600_000);
  private java.util.function.LongSupplier clock = System::currentTimeMillis;
  /** Guarded by {@code this}: when our own EB last cut the cap (network raises wait after it). */
  private long lastCutMillis = Long.MIN_VALUE / 2;
  private final AtomicLong netSteps = new AtomicLong();
  private volatile boolean persistFailureLogged;
  private volatile java.util.concurrent.ExecutorService writer;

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
    boolean miss = !o.certified();
    boolean late = o.signers() > 0 && o.lateVotes() > config.lateFraction() * o.signers();
    // The cap an EB actually tested. In shadow the forge runs the FIXED cap, so a would-cap above
    // it is never tested: judge the fill against the lower of the two, and let a raise pass the
    // fixed cap by one step at most.
    boolean shadowCapped = config.mode() == Mode.SHADOW && o.capAtForge() > 0;
    long forgedUnder = o.capAtForge() > 0 ? o.capAtForge() : before;
    if (shadowCapped) {
      forgedUnder = Math.min(forgedUnder, before);
    }
    long raiseCeiling =
        shadowCapped
            ? Math.min(config.ceilingTxs(), o.capAtForge() + config.raiseTxs())
            : config.ceilingTxs();
    // An EB that filled its (drawn) byte cap tested that size even when the tx cap was far off.
    boolean informative =
        o.txs() >= config.fill() * forgedUnder
            || (o.capBytesAtForge() > 0 && o.bytes() >= config.fill() * o.capBytesAtForge());
    if (miss || late) {
      wouldTxs = Math.max(config.floorTxs(), before / 2);
      if (wouldBytes > 0) {
        wouldBytes = Math.max(config.bytesFloor(), wouldBytes / 2);
      }
      run = 0;
      lastCutMillis = clock.getAsLong();
      action = "cut";
      reason =
          miss ? "not-certified" : "late-votes(" + o.lateVotes() + "/" + o.signers() + ")";
      cuts.incrementAndGet();
    } else if (!informative) {
      uninformative.incrementAndGet();
      action = "hold";
      reason = "small-eb(" + o.txs() + " txs under cap " + forgedUnder + ")";
    } else if (o.p90Ms() >= 0 && o.p90Ms() <= config.goodP90Ms()) {
      run++;
      if (run >= config.goodRun()) {
        long raised = Math.min(raiseCeiling, before + config.raiseTxs());
        if (raised > before) {
          wouldTxs = raised;
          if (wouldBytes > 0) {
            long perTx = Math.max(1, o.bytes() / Math.max(1, o.txs()));
            wouldBytes = Math.min(config.bytesCeiling(), wouldBytes + config.raiseTxs() * perTx);
          }
          raises.incrementAndGet();
          action = "raise";
          reason = "good-run(" + run + ")" + comfort(o);
        } else {
          holds.incrementAndGet();
          action = "hold";
          reason = shadowCapped ? "shadow-untested-above-fixed-cap" : "at-ceiling";
        }
        run = 0;
      } else {
        holds.incrementAndGet();
        action = "hold";
        reason = "good(" + run + "/" + config.goodRun() + ")" + comfort(o);
      }
    } else {
      run = 0;
      holds.incrementAndGet();
      action = "hold";
      reason = o.p90Ms() < 0 ? "no-vote-timing" : "slow-p90";
    }
    lastN.addLast(
        String.format(
            Locale.ROOT, "%s%.3f/%s", o.certified() ? "C" : "N", o.tally(), seconds(o.p90Ms())));
    while (lastN.size() > config.goodRun()) {
      lastN.removeFirst();
    }
    reason += clampToNetwork();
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
            + " netTarget="
            + netTarget.text()
            + " rb="
            + o.rb()
            + " txs="
            + o.txs()
            + " lastN=["
            + String.join(" ", lastN)
            + "]");
    return d;
  }

  /** Install the network steering constants (the estimator's config). */
  public void setNetSteer(NetSteer steer) {
    this.netSteer = steer;
  }

  /** The clock the cut cooldown reads (tests). */
  public void setClock(java.util.function.LongSupplier clock) {
    this.clock = clock;
  }

  /** The last network target the estimator gave. */
  public NetTarget netTarget() {
    return netTarget;
  }

  public long netSteps() {
    return netSteps.get();
  }

  /**
   * Whether the network target may move the would-cap: never when steering is off; with steering
   * {@code shadow} only while this controller is itself shadow (nothing reaches the forge);
   * {@code apply} is the explicit opt-in that lets it move an applied cap.
   */
  private boolean steerActive() {
    return switch (netSteer.mode()) {
      case OFF -> false;
      case SHADOW -> config.mode() != Mode.APPLY;
      case APPLY -> true;
    };
  }

  /** The highest tx would-cap a network raise may reach: shadow mode never learns past fixed+step. */
  private long raiseLimitTxs() {
    long fixed = configuredTxs.getAsLong();
    return config.mode() == Mode.SHADOW && fixed > 0
        ? Math.min(config.ceilingTxs(), fixed + config.raiseTxs())
        : config.ceilingTxs();
  }

  /** As {@link #raiseLimitTxs} for the byte cap. */
  private long raiseLimitBytes() {
    return config.mode() == Mode.SHADOW && config.startBytes() > 0
        ? Math.min(config.bytesCeiling(), config.startBytes() + netSteer.stepBytes())
        : config.bytesCeiling();
  }

  /**
   * The network's CEILING: the lower edge of the first bucket that fails, so a would-cap above it
   * comes down to it (at most to the floor). Absence of data above a size is no ceiling. Applied
   * after every own decision; an own raise is held at the ceiling, not at the raise goal. Returns
   * the reason suffix. Called with the monitor held.
   */
  private String clampToNetwork() {
    NetTarget t = netTarget;
    if (!steerActive()) {
      return "";
    }
    String note = "";
    if (wouldTxs > Math.max(config.floorTxs(), t.ceilTxs())) {
      wouldTxs = Math.max(config.floorTxs(), t.ceilTxs());
      note = ":net-capped";
    }
    if (wouldBytes > 0 && wouldBytes > Math.max(config.bytesFloor(), t.ceilBytes())) {
      wouldBytes = Math.max(config.bytesFloor(), t.ceilBytes());
      note = ":net-capped";
    }
    return note;
  }

  /**
   * The network estimator's periodic review: remember the target and, when steering is active, move
   * the would-cap. Down to the ceiling is immediate. Up toward the raise goal (the upper edge of
   * the largest passing bucket) is bounded to one step per review, never past the raise goal, the
   * ceiling or (in shadow) the fixed cap plus one own step, and waits out {@link
   * NetSteer#cooldownMs} after one of OUR EBs cut the cap, so a network that looks roomy cannot
   * undo what our own miss just taught. Our own AIMD is untouched: it still cuts at once on any
   * own miss. Returns the would-cap after.
   */
  public synchronized long onNetworkReview(NetTarget target, long nowMillis) {
    netTarget = target;
    if (!steerActive()) {
      return wouldTxs;
    }
    NetSteer steer = netSteer;
    long beforeTxs = wouldTxs;
    long beforeBytes = wouldBytes;
    boolean cooled = nowMillis - lastCutMillis >= steer.cooldownMs();
    long ceilTxs = Math.max(config.floorTxs(), target.ceilTxs());
    if (wouldTxs > ceilTxs) {
      wouldTxs = ceilTxs;
    } else if (target.raiseTxs() > 0 && cooled) {
      long goal = Math.min(Math.min(target.raiseTxs(), ceilTxs), raiseLimitTxs());
      if (wouldTxs < goal) {
        wouldTxs = Math.min(goal, wouldTxs + steer.stepTxs());
      }
    }
    if (wouldBytes > 0) {
      long ceilBytes = Math.max(config.bytesFloor(), target.ceilBytes());
      if (wouldBytes > ceilBytes) {
        wouldBytes = ceilBytes;
      } else if (target.raiseBytes() > 0 && cooled) {
        long goal = Math.min(Math.min(target.raiseBytes(), ceilBytes), raiseLimitBytes());
        if (wouldBytes < goal) {
          wouldBytes = Math.min(goal, wouldBytes + steer.stepBytes());
        }
      }
    }
    if (wouldTxs != beforeTxs || wouldBytes != beforeBytes) {
      netSteps.incrementAndGet();
      persist();
      LOG.log(
          System.Logger.Level.INFO,
          "📐 eb-adaptive: mode="
              + config.mode().label()
              + " cap="
              + capText()
              + " would="
              + wouldTxs
              + " reason=net-step:"
              + beforeTxs
              + "->"
              + wouldTxs
              + " netTarget="
              + target.text());
    }
    return wouldTxs;
  }

  /** How far bean's own tally agrees with a certified EB: a lower bound, never a reason to cut. */
  private String comfort(Outcome o) {
    return o.tally() >= config.goodTally() ? ":comfortable" : ":bean-undercount";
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
      startCooldownIfApply();
      return;
    }
    Properties p = new Properties();
    try (InputStream in = Files.newInputStream(stateFile)) {
      p.load(in);
      if (config.mode() == Mode.APPLY && !"apply".equals(p.getProperty("mode"))) {
        // A cap learned in shadow was never applied, so it never governed a real forge: apply
        // starts at the fixed cap instead.
        LOG.log(
            System.Logger.Level.INFO,
            "📐 eb-adaptive: state in "
                + stateFile
                + " came from shadow; apply starts at the fixed cap "
                + config.startTxs());
        // A fresh apply start must not let the network raise at once: the cooldown starts now.
        lastCutMillis = clock.getAsLong();
        return;
      }
      long w = Long.parseLong(p.getProperty("would", "").trim());
      long upper = config.ceilingTxs();
      long fixed = configuredTxs.getAsLong();
      if (config.mode() == Mode.SHADOW && fixed > 0) {
        upper = Math.min(upper, fixed + config.raiseTxs()); // shadow never learns past this
      }
      wouldTxs = Math.max(config.floorTxs(), Math.min(upper, w));
      if (config.startBytes() > 0) {
        long b = Long.parseLong(p.getProperty("wouldBytes", "0").trim());
        if (b > 0) {
          wouldBytes = Math.max(config.bytesFloor(), Math.min(config.bytesCeiling(), b));
        }
      }
      run =
          Math.max(0, Math.min(config.goodRun() - 1, Integer.parseInt(p.getProperty("run", "0"))));
      lastCutMillis = Long.parseLong(p.getProperty("lastCut", Long.toString(lastCutMillis)).trim());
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
      startCooldownIfApply();
    }
  }

  /** A fresh apply start (no, or unusable, state) must not let the network raise at once. */
  private void startCooldownIfApply() {
    if (config.mode() == Mode.APPLY) {
      lastCutMillis = clock.getAsLong();
    }
  }

  /** Wait for queued state writes (tests, shutdown). */
  public void flush() {
    java.util.concurrent.ExecutorService w = writer;
    if (w == null) {
      return;
    }
    try {
      w.submit(() -> {}).get(10, java.util.concurrent.TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
      LOG.log(System.Logger.Level.WARNING, "📐 eb-adaptive: state flush failed: " + e);
    }
  }

  /** Snapshot the state under the caller's lock; write it on a private thread (off the pulse). */
  private void persist() {
    if (stateFile == null) {
      return;
    }
    Properties p = new Properties();
    p.setProperty("mode", config.mode().label());
    p.setProperty("would", Long.toString(wouldTxs));
    p.setProperty("wouldBytes", Long.toString(wouldBytes));
    p.setProperty("run", Integer.toString(run));
    p.setProperty("lastCut", Long.toString(lastCutMillis));
    p.setProperty("lastN", String.join(" ", lastN));
    java.util.concurrent.ExecutorService w = writer;
    if (w == null) {
      w =
          java.util.concurrent.Executors.newSingleThreadExecutor(
              r -> {
                Thread t = new Thread(r, "eb-adaptive-state");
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

  private void write(Properties p) {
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
