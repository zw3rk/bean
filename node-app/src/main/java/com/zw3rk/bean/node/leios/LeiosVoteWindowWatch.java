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

import com.zw3rk.bean.consensus.leios.LeiosVoteTiming;
import com.zw3rk.bean.node.perf.MetricsSections;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/**
 * The vote-window override, and the report of when it makes bean vote by another window than the
 * governed one.
 *
 * <p>By default bean votes by the window the governed keys 40 and 41 set ({@link
 * com.zw3rk.bean.consensus.leios.LeiosParams#voteTiming}), as upstream does from rc-2026w44.
 * Two system properties pin it instead, each on its own:
 *
 * <ul>
 *   <li>{@value #OPENS_PROPERTY}{@code =<ms>} — the opening, in milliseconds after the announcing
 *       slot's onset. It can only DELAY the opening: a value below the governed {@code 3·key40}
 *       would vote inside the equivocation wait, so the governed opening is used then and the
 *       report says so.
 *   <li>{@value #WINDOW_PROPERTY}{@code =<ms>} — how long the window stays open after it opens.
 * </ul>
 *
 * A malformed, negative or oversized value (above {@value #MAX_OVERRIDE_MS} ms, the range of the
 * governed {@code Milliseconds32} keys) refuses the boot: {@code BootConfigStage} parses the
 * properties under {@code --leios}, before and outside the producer build (whose failures only
 * disable Leios production). While the effective window differs from the governed one, or a pinned
 * opening is not used because it is before {@code 3·key40}, one WARNING is logged per epoch, the
 * gauge {@code bean_leios_vote_window_param_differs} is 1 and {@code
 * bean_leios_vote_window_param_differs_epochs_total} counts the epochs. With no override both stay
 * 0. (Until rc-2026w44 this class reported the opposite: the governed window differing from a fixed
 * one bean voted by.)
 */
public final class LeiosVoteWindowWatch {

  private static final System.Logger LOG = System.getLogger(LeiosVoteWindowWatch.class.getName());

  /** Pins the vote-window opening, in ms after the announcing slot's onset (only delays). */
  public static final String OPENS_PROPERTY = "cardano.bean.leios.vote.opensMs";

  /** Pins the vote-window length, in ms after it opens. */
  public static final String WINDOW_PROPERTY = "cardano.bean.leios.vote.windowMs";

  /**
   * The largest value either property may take: {@code 2^32 - 1} ms, the range of the governed
   * {@code Milliseconds32} keys 40 and 41 (about 49.7 days). Anything above it is no vote window,
   * and an onset plus such a value could overflow on every vote tick.
   */
  public static final long MAX_OVERRIDE_MS = 0xFFFF_FFFFL;

  private final OptionalLong opensMs;
  private final OptionalLong windowMs;

  private final AtomicLong loggedEpoch = new AtomicLong(-1);
  private final AtomicLong earlyLoggedEpoch = new AtomicLong(-1);
  private final AtomicLong earlyRefusedEpochs = new AtomicLong();
  private final AtomicLong differsGauge = new AtomicLong();
  private final AtomicLong differingEpochs = new AtomicLong();

  /** The previous registration, so a second boot in one JVM (a test) does not double the lines. */
  private static MetricsSections.Registration registration;

  /** No override: the governed window is voted by. */
  public LeiosVoteWindowWatch() {
    this(OptionalLong.empty(), OptionalLong.empty());
  }

  /**
   * An override of either end ({@code empty} = follow the governed value).
   *
   * @throws IllegalArgumentException for a negative value or one above {@link #MAX_OVERRIDE_MS}
   */
  public LeiosVoteWindowWatch(OptionalLong opensMs, OptionalLong windowMs) {
    requireInRange(opensMs, OPENS_PROPERTY);
    requireInRange(windowMs, WINDOW_PROPERTY);
    this.opensMs = opensMs;
    this.windowMs = windowMs;
  }

  /**
   * The override the JVM's system properties set.
   *
   * @throws IllegalArgumentException for a malformed, negative or oversized value
   */
  public static LeiosVoteWindowWatch fromSystemProperties() {
    return fromProperties(System::getProperty);
  }

  /**
   * The override {@code properties} set.
   *
   * @throws IllegalArgumentException for a value that is not an integer in {@code [0, }{@link
   *     #MAX_OVERRIDE_MS}{@code ]}
   */
  public static LeiosVoteWindowWatch fromProperties(Function<String, String> properties) {
    return new LeiosVoteWindowWatch(
        parse(properties.apply(OPENS_PROPERTY), OPENS_PROPERTY),
        parse(properties.apply(WINDOW_PROPERTY), WINDOW_PROPERTY));
  }

  private static OptionalLong parse(String raw, String name) {
    if (raw == null || raw.isBlank()) {
      return OptionalLong.empty();
    }
    try {
      return OptionalLong.of(Long.parseLong(raw.trim()));
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException(
          "-D" + name + " must be a whole number of milliseconds, got '" + raw + "'", e);
    }
  }

  private static void requireInRange(OptionalLong v, String name) {
    if (v.isPresent() && (v.getAsLong() < 0 || v.getAsLong() > MAX_OVERRIDE_MS)) {
      throw new IllegalArgumentException(
          "-D"
              + name
              + " must be between 0 and "
              + MAX_OVERRIDE_MS
              + " ms (the range of the governed keys 40/41), got "
              + v.getAsLong());
    }
  }

  /** Whether either end is pinned. */
  public boolean overridden() {
    return opensMs.isPresent() || windowMs.isPresent();
  }

  /**
   * The timing bean votes by when the parameters set {@code governed}: {@code governed} itself
   * unless pinned. A pinned opening earlier than the governed one is not used.
   */
  public LeiosVoteTiming effective(LeiosVoteTiming governed) {
    if (!overridden()) {
      return governed;
    }
    long opens = Math.max(governed.voteOpensMs(), opensMs.orElse(governed.voteOpensMs()));
    long window = windowMs.orElse(governed.voteWindowMs());
    if (opens == governed.voteOpensMs() && window == governed.voteWindowMs()) {
      return governed;
    }
    return new LeiosVoteTiming(opens, window);
  }

  /** The boot line: what is pinned, or that the governed window is followed. */
  public String describe() {
    if (!overridden()) {
      return "🌿 [leios] vote window: governed (opens 3·key40, closes key41 later; no override)";
    }
    return String.format(
        "🌿 [leios] vote window OVERRIDE: opens=%s window=%s (-D%s / -D%s); the governed value"
            + " is used for an unset end, and an opening before 3·key40 is not used",
        opensMs.isPresent() ? opensMs.getAsLong() + " ms" : "governed",
        windowMs.isPresent() ? windowMs.getAsLong() + " ms" : "governed",
        OPENS_PROPERTY,
        WINDOW_PROPERTY);
  }

  /**
   * Note the governed timing in force for an EB of {@code epoch}. Cheap enough for a per-slot call:
   * the epoch is logged at most once, and a repeat of an already-seen epoch only refreshes the
   * gauge.
   */
  public void observe(long epoch, LeiosVoteTiming governed) {
    LeiosVoteTiming used = effective(governed);
    boolean differs = !used.equals(governed);
    differsGauge.set(differs ? 1 : 0);
    boolean earlyRefused = opensMs.isPresent() && opensMs.getAsLong() < governed.voteOpensMs();
    if (!differs) {
      // The pinned opening is not used, and nothing else is pinned: the governed window is voted
      // by. Say so once per epoch too, or the boot line would be the only trace of it.
      long early = earlyLoggedEpoch.get();
      if (earlyRefused && epoch > early && earlyLoggedEpoch.compareAndSet(early, epoch)) {
        earlyRefusedEpochs.incrementAndGet();
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "🌿 [leios] epoch %d: the pinned vote-window opening -D%s=%d ms is before the"
                    + " governed 3·key40 = %d ms and is not used; bean votes by the governed"
                    + " window (opens onset+%d ms, deadline onset+%d ms).",
                epoch,
                OPENS_PROPERTY,
                opensMs.getAsLong(),
                governed.voteOpensMs(),
                governed.voteOpensMs(),
                governed.deadlineOffsetMs()));
      }
      return;
    }
    long seen = loggedEpoch.get();
    if (epoch > seen && loggedEpoch.compareAndSet(seen, epoch)) {
      differingEpochs.incrementAndGet();
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "🌿 [leios] epoch %d: bean votes by the OVERRIDE window (opens onset+%d ms, deadline"
                  + " onset+%d ms), not the governed one (opens onset+%d ms = 3·key40, deadline"
                  + " onset+%d ms = +key41)%s. Unset -D%s / -D%s to follow the parameters.",
              epoch,
              used.voteOpensMs(),
              used.deadlineOffsetMs(),
              governed.voteOpensMs(),
              governed.deadlineOffsetMs(),
              earlyRefused
                  ? "; the pinned opening "
                      + opensMs.getAsLong()
                      + " ms is before 3·key40 and"
                      + " is not used"
                  : "",
              OPENS_PROPERTY,
              WINDOW_PROPERTY));
    }
  }

  /** Whether the epoch last observed votes by another window than the governed one. */
  public boolean differs() {
    return differsGauge.get() == 1;
  }

  /** The number of epochs logged as differing. */
  public long differingEpochs() {
    return differingEpochs.get();
  }

  /**
   * The number of epochs logged because the pinned opening was before {@code 3·key40} and the
   * governed window was voted by (nothing else differed).
   */
  public long earlyOpeningRefusedEpochs() {
    return earlyRefusedEpochs.get();
  }

  /** The Prometheus lines. */
  public String prometheus() {
    return "# HELP bean_leios_vote_window_param_differs 1 when the vote-window override makes bean"
        + " vote by another window than the governed one (keys 40/41).\n"
        + "# TYPE bean_leios_vote_window_param_differs gauge\n"
        + "bean_leios_vote_window_param_differs "
        + differsGauge.get()
        + "\n"
        + "# HELP bean_leios_vote_window_param_differs_epochs_total Epochs in which the override"
        + " window differed from the governed one.\n"
        + "# TYPE bean_leios_vote_window_param_differs_epochs_total counter\n"
        + "bean_leios_vote_window_param_differs_epochs_total "
        + differingEpochs.get()
        + "\n";
  }

  /** Export this watch on {@code /metrics}, replacing a previous one. */
  public void register() {
    synchronized (LeiosVoteWindowWatch.class) { // the registration is static: the class lock
      if (registration != null) {
        registration.close();
      }
      registration = MetricsSections.shared().register("leios-vote-window", this::prometheus);
    }
  }
}
