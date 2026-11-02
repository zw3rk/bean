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

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.function.Function;

/**
 * rc-2026w44 adaptive endorsements, ported from upstream: endorse less while recent announcements
 * lose their quorum margin, and more again as it recovers.
 *
 * <p>Source: ouroboros-consensus {@code 2416493b}, {@code
 * ouroboros-consensus/src/ouroboros-consensus/LeiosAdaptiveEndorsements.hs} (commits {@code
 * 904a8bd9} and {@code 9ce091a5}). The pieces map one to one:
 *
 * <ul>
 *   <li>{@link Config} is {@code LeiosAdaptiveEbConfig}, {@link Config#DEFAULT} is {@code
 *       defaultLeiosAdaptiveEbConfig} (gain 2, attack 0.1, release 0.03, min scale 0.1, alive
 *       window 20);
 *   <li>{@link State} is {@code AdaptiveEbState}, {@link State#INITIAL} is {@code
 *       initialAdaptiveEbState} (filtered error 0, scale 1);
 *   <li>{@link #lostMarginShare} is {@code lostMarginShare}: {@code max(-1, (participation − alive)
 *       / (alive − τ))}, and {@code -1} when {@code alive <= τ};
 *   <li>{@link #step} is {@code stepAdaptiveEb}: the error filtered with the attack gain while it
 *       falls and the release gain while it rises, then {@code scale = clamp(minScale, 1, exp(gainP
 *       · min(0, filtered)))};
 *   <li>{@link Sampler} is {@code runAdaptiveEndorsements}: on each new tip that directly extends
 *       the previous tip, and only while caught up, an announcement by the previous tip is sampled.
 *       Participation is the weight of its voters at that moment; alive is the weight of the union
 *       of the voters of the last {@code aliveWindow} certifiable samples, read at sample time so
 *       late votes count; only an announcement whose next block is at least {@code
 *       minCertificationGap} slots later (certifiable) enters the window and moves the state.
 * </ul>
 *
 * <p>The forge applies the scale to every component of the EB capacity ({@link
 * ForgeEbCapacityScale}, upstream {@code scaleDijkstraEbMeasure}).
 *
 * <p><b>Where bean differs</b> (the votes it sees, not the rule): upstream reads its own {@code
 * LeiosVoteState.queryVoters}, which on a well-connected Haskell node holds nearly every vote. bean
 * hears votes from about 13 peers, so its own tally under-counts. {@link VoterBook} therefore
 * holds, per announcing RB and per pool, the union of bean's own accepted votes and the signers of
 * any valid certificate for it seen on the chain. Both are lower bounds on what the network saw, so
 * their union is the tightest lower bound bean has. Seats are keyed by pool id (stable across
 * epochs) rather than by seat index; within an epoch the two are one to one.
 */
public final class LeiosAdaptiveEndorsements {

  private LeiosAdaptiveEndorsements() {}

  /**
   * How the endorser-block capacity follows the quorum margin ({@code LeiosAdaptiveEbConfig}).
   *
   * @param gainP how hard a lost margin cuts: a sustained loss {@code e} scales by {@code
   *     exp(-gainP · e)}
   * @param attack filter gain while the margin shrinks, in {@code (0, 1]}
   * @param release filter gain while the margin recovers, in {@code (0, 1]}
   * @param minScale the capacity never shrinks below this share of what the protocol allows
   * @param aliveWindow stake that voted on any of this many recent samples counts as alive
   */
  public record Config(
      double gainP, double attack, double release, double minScale, int aliveWindow) {

    /** {@code defaultLeiosAdaptiveEbConfig}. */
    public static final Config DEFAULT = new Config(2, 0.1, 0.03, 0.1, 20);

    /** The prefix of the {@code -D} overrides: {@code <prefix>gainP}, {@code <prefix>attack}, … */
    public static final String OVERRIDE_PREFIX = "cardano.bean.forge.ebAdaptive.upstream.";

    /**
     * The node-config section's fields over the defaults, as cardano-node's {@code FromJSON
     * LeiosAdaptiveEndorsements} reads them ({@code cardano-node b004fe0c}, {@code
     * cardano-node/src/Cardano/Node/Configuration/Leios.hs}): every field optional ({@code .:?}, so
     * an absent or {@code null} field takes the default). As there, a field of the wrong type
     * refuses: {@code GainP}/{@code Attack}/{@code Release}/{@code MinScale} must be numbers and
     * {@code AliveWindow} an integral number (aeson's {@code Int} refuses {@code 2.5}). Any integer
     * {@code AliveWindow} is accepted, as there: at or below 0 the window stays empty, so alive
     * reads 0 and every certifiable sample reads the whole margin lost.
     *
     * @throws IllegalArgumentException for a field of the wrong type
     */
    public static Config fromSection(Map<?, ?> section) {
      Config d = DEFAULT;
      if (section == null) {
        return d;
      }
      return new Config(
          number(section, "GainP", d.gainP()),
          number(section, "Attack", d.attack()),
          number(section, "Release", d.release()),
          number(section, "MinScale", d.minScale()),
          integer(section, "AliveWindow", d.aliveWindow()));
    }

    /** This config with any {@code -D} override applied (a malformed value is ignored). */
    public Config withOverrides(Function<String, String> props) {
      return new Config(
          dbl(props, "gainP", gainP),
          dbl(props, "attack", attack),
          dbl(props, "release", release),
          dbl(props, "minScale", minScale),
          intProp(props, "aliveWindow", aliveWindow));
    }

    /** The boot-line spelling. */
    public String text() {
      return "gainP="
          + gainP
          + " attack="
          + attack
          + " release="
          + release
          + " minScale="
          + minScale
          + " aliveWindow="
          + aliveWindow;
    }

    private static double number(Map<?, ?> section, String key, double dflt) {
      Object v = section.get(key);
      if (v == null) {
        return dflt;
      }
      if (v instanceof Number n) {
        return n.doubleValue();
      }
      throw new IllegalArgumentException(key + " must be a number, not " + v);
    }

    private static int integer(Map<?, ?> section, String key, int dflt) {
      Object v = section.get(key);
      if (v == null) {
        return dflt;
      }
      if (v instanceof Number n) {
        try {
          return new java.math.BigDecimal(n.toString()).intValueExact();
        } catch (ArithmeticException | NumberFormatException e) {
          throw new IllegalArgumentException(key + " must be an integer, not " + v);
        }
      }
      throw new IllegalArgumentException(key + " must be an integer, not " + v);
    }

    private static int intProp(Function<String, String> props, String name, int dflt) {
      String v = props.apply(OVERRIDE_PREFIX + name);
      if (v == null || v.isBlank()) {
        return dflt;
      }
      try {
        return Integer.parseInt(v.trim());
      } catch (NumberFormatException e) {
        return dflt;
      }
    }

    private static double dbl(Function<String, String> props, String name, double dflt) {
      String v = props.apply(OVERRIDE_PREFIX + name);
      if (v == null || v.isBlank()) {
        return dflt;
      }
      try {
        return Double.parseDouble(v.trim());
      } catch (NumberFormatException e) {
        return dflt;
      }
    }
  }

  /**
   * {@code AdaptiveEbState}.
   *
   * @param filteredError the margin share, filtered
   * @param scale the share of the protocol's endorser-block capacity to forge with
   */
  public record State(double filteredError, double scale) {
    /** {@code initialAdaptiveEbState}. */
    public static final State INITIAL = new State(0, 1);
  }

  /**
   * {@code lostMarginShare}: the share of the alive stake's quorum margin an announcement lost, in
   * {@code [-1, 0]} when the participation is at most the alive stake. With no margin left nobody
   * can certify, which reads as the whole margin lost.
   */
  public static double lostMarginShare(double threshold, double alive, double participation) {
    if (alive > threshold) {
      return Math.max(-1.0, (participation - alive) / (alive - threshold));
    }
    return -1.0;
  }

  /**
   * {@code stepAdaptiveEb}: take the margin share of one announcement whose certification was
   * possible.
   */
  public static State step(Config cfg, double err, State st) {
    double prev = st.filteredError();
    double gain = err < prev ? cfg.attack() : cfg.release();
    double filtered = prev + gain * (err - prev);
    double scale =
        Math.max(cfg.minScale(), Math.min(1.0, Math.exp(cfg.gainP() * Math.min(0.0, filtered))));
    return new State(filtered, scale);
  }

  /** The sum of the weights in a voter map (a share of total stake). */
  public static double weight(Map<String, Double> voters) {
    double sum = 0;
    for (double w : voters.values()) {
      sum += w;
    }
    return sum;
  }

  /**
   * The voters of every announcing RB bean has heard of, as the union of all it learned: its own
   * accepted votes and the signers of valid certificates. A voter, once seen, is never forgotten
   * for that RB (votes only accumulate, as in {@code LeiosVoteState}), so this also outlives the
   * producer's own context retention. Bounded by count, oldest first-seen evicted. Thread-safe.
   */
  public static final class VoterBook {
    /** RBs remembered; far above the alive window's 20 samples. */
    static final int MAX_RBS = 512;

    private final Map<String, Map<String, Double>> byRb =
        new LinkedHashMap<>() {
          @Override
          protected boolean removeEldestEntry(Map.Entry<String, Map<String, Double>> eldest) {
            return size() > MAX_RBS;
          }
        };

    /** Merge {@code voters} (pool id hex to weight) into what is known for {@code rbKey}. */
    public synchronized void merge(String rbKey, Map<String, Double> voters) {
      if (voters == null || voters.isEmpty()) {
        return;
      }
      Map<String, Double> known = byRb.computeIfAbsent(rbKey, k -> new HashMap<>());
      for (Map.Entry<String, Double> e : voters.entrySet()) {
        known.putIfAbsent(e.getKey(), e.getValue());
      }
    }

    /** What is known for {@code rbKey}; empty for an RB without votes. A copy. */
    public synchronized Map<String, Double> voters(String rbKey) {
      Map<String, Double> known = byRb.get(rbKey);
      return known == null ? Map.of() : new HashMap<>(known);
    }

    /** Whether any voter is known for {@code rbKey}. */
    public synchronized boolean has(String rbKey) {
      Map<String, Double> known = byRb.get(rbKey);
      return known != null && !known.isEmpty();
    }
  }

  /** What one sample saw ({@code TraceLeiosAdaptiveEb}, plus the filtered error and τ). */
  public record Sample(
      String rb,
      long announceSlot,
      long nextSlot,
      double participation,
      double alive,
      double threshold,
      double marginShare,
      boolean certifiable,
      double filteredError,
      double scale) {}

  /**
   * What the sampler reads at each sample; bean's equivalents of the ChainDB and vote state reads.
   */
  public interface Inputs {
    /** Whether the block {@code rbHash} announced an EB. */
    boolean announced(byte[] rbHash);

    /** {@code getMinCertificationGap} from the parameters at the new tip; empty when unknown. */
    OptionalLong minCertificationGap(long tipSlot);

    /** The quorum threshold τ from the committee at the new tip; empty when there is none. */
    OptionalDouble threshold(long tipSlot);

    /** {@code queryVoters}: pool id hex to weight (share of total stake) for an announcing RB. */
    Map<String, Double> voters(String rbKey);
  }

  /**
   * {@code runAdaptiveEndorsements}, minus the thread: the caller feeds every tip change. Not
   * thread-safe; one driver thread owns it.
   */
  public static final class Sampler {
    private final Config cfg;

    /** The most recent certifiable samples, oldest first: their voters are alive. */
    private final ArrayDeque<String> window = new ArrayDeque<>();

    private byte[] lastHash;
    private long lastSlot;
    private State state = State.INITIAL;

    public Sampler(Config cfg) {
      this.cfg = cfg;
    }

    public Config config() {
      return cfg;
    }

    public State state() {
      return state;
    }

    /** The share of the protocol's EB capacity to forge with now. */
    public double scale() {
      return state.scale();
    }

    /** The window's RB keys, oldest first (tests). */
    public List<String> window() {
      return new ArrayList<>(window);
    }

    /** The tip this sampler last saw, or null. */
    public byte[] lastHash() {
      return lastHash == null ? null : lastHash.clone();
    }

    /**
     * A new tip. When it directly extends the previous tip ({@code extendsLast}), the node is
     * caught up and the previous tip announced an EB, that announcement is sampled. The tip is
     * remembered either way. A tip equal to the last one is ignored (upstream retries until the tip
     * moves).
     */
    public Optional<Sample> onTip(
        byte[] hash, long slot, boolean extendsLast, boolean caughtUp, Inputs in) {
      if (lastHash != null && java.util.Arrays.equals(lastHash, hash)) {
        return Optional.empty();
      }
      Optional<Sample> out = Optional.empty();
      if (lastHash != null && extendsLast && caughtUp && in.announced(lastHash)) {
        out = Optional.of(sample(HexFormat.of().formatHex(lastHash), lastSlot, slot, in));
      }
      lastHash = hash.clone();
      lastSlot = slot;
      return out;
    }

    /** Whether a tip has been seen. */
    public boolean started() {
      return lastHash != null;
    }

    /** The slot of the tip this sampler last saw (meaningless before {@link #started}). */
    public long lastSlot() {
      return lastSlot;
    }

    private Sample sample(String rb, long announcerSlot, long slot, Inputs in) {
      OptionalLong gap = in.minCertificationGap(slot);
      OptionalDouble mThreshold = in.threshold(slot);
      boolean certifiable =
          gap.isPresent() && mThreshold.isPresent() && slot - announcerSlot >= gap.getAsLong();
      if (certifiable) {
        // Seq.drop (length window + 1 - aliveWindow) (window |> rbHash); empty for aliveWindow <= 0
        window.addLast(rb);
        while (!window.isEmpty() && window.size() > cfg.aliveWindow()) {
          window.removeFirst();
        }
      }
      Map<String, Double> voters = in.voters(rb);
      // Read now rather than kept from each sample, so late votes count too. Map.unions is
      // left-biased: the oldest sample's weight for a voter wins.
      Map<String, Double> alive = new HashMap<>();
      for (String w : window) {
        for (Map.Entry<String, Double> e : in.voters(w).entrySet()) {
          alive.putIfAbsent(e.getKey(), e.getValue());
        }
      }
      double participation = weight(voters);
      double aliveStake = weight(alive);
      double threshold = mThreshold.orElse(1.0);
      double err = lostMarginShare(threshold, aliveStake, participation);
      if (certifiable) {
        state = step(cfg, err, state);
      }
      return new Sample(
          rb,
          announcerSlot,
          slot,
          participation,
          aliveStake,
          threshold,
          err,
          certifiable,
          state.filteredError(),
          state.scale());
    }
  }
}
