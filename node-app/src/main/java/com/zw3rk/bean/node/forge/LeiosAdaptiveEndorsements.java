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
 * rc-2026w45 adaptive endorsements, ported from upstream: endorse less after an announcement whose
 * certification was possible missed its quorum, and creep back to the full capacity while quorums
 * are made (an AIMD rule: multiplicative decrease, additive increase).
 *
 * <p>Source: ouroboros-consensus {@code 1f2984cc}, {@code
 * ouroboros-consensus/src/ouroboros-consensus/LeiosAdaptiveEndorsements.hs} (commits {@code
 * 0d14c786} and {@code 2de74d59}; "hs:N" below cites that file). It replaces the w44 margin-share
 * P-controller ({@code 2416493b}); bean's w44 port is removed, as no version switch needs it. The
 * pieces map one to one:
 *
 * <ul>
 *   <li>{@link Config} is {@code LeiosAdaptiveEbConfig} (hs:84-92), {@link Config#DEFAULT} is
 *       {@code defaultLeiosAdaptiveEbConfig} (hs:94-99: decrease 0.8, increase 0.02, min scale
 *       0.1);
 *   <li>{@link #step} is {@code stepAdaptiveEb} (hs:104-107): on a miss {@code max minScale (scale
 *       * decrease)}, otherwise {@code min 1 (scale + increase)}. The floor applies to a cut only
 *       and the ceiling to a rise only, as there;
 *   <li>{@link Sampler} is {@code runAdaptiveEndorsements} (hs:140-217): on each new tip that
 *       directly extends the previous tip (hs:187-190, {@code prevHash == BlockHash ltHash}), only
 *       while caught up (hs:189), an announcement by the previous tip is sampled (hs:179-185: the
 *       announcement counts only when its slot is the tip's own). The scale starts at 1 (hs:127,
 *       hs:149);
 *   <li>the sample (hs:205-217): {@code participation = Σ voters} (a share of total stake); {@code
 *       reachedQuorum = Σ >= τ}; {@code missedQuorum = Σ < τ}; both are false when the committee
 *       gives no threshold ({@code any} over {@code Nothing}); {@code certifiable} is {@code
 *       slot(next) - slot(announcer) >= minCertificationGap} and needs both the gap and τ known
 *       (hs:198-201). The branches are ordered: {@code reachedQuorum} always adds {@code increase},
 *       <b>even when the announcement was not certifiable</b>; else a certifiable announcement
 *       steps with {@code missedQuorum}; else the scale holds. So only a certifiable announcement
 *       below τ cuts. There is no alive window and no filtered error.
 * </ul>
 *
 * <p>The forge applies the scale to every component of the EB capacity ({@link
 * ForgeEbCapacityScale}, upstream {@code scaleDijkstraEbMeasure}).
 *
 * <p><b>Where bean differs</b> (the votes it sees, not the rule): upstream reads its own {@code
 * LeiosVoteState.queryVoters}, which on a well-connected Haskell node holds nearly every vote. bean
 * hears votes from about 13 peers, so its own tally under-counts. {@link VoterBook} therefore
 * holds, per announcing RB and per pool, the union of bean's own accepted votes and the signers of
 * any valid certificate for it seen on the chain. A valid certificate's signers reach τ by
 * construction, so every certified announcement reads as reached; a reached-but-uncertified one can
 * still read as a miss on bean's tally. Seats are keyed by pool id (stable across epochs) rather
 * than by seat index; within an epoch the two are one to one. Weights are doubles, where upstream
 * compares exact rationals: a sum within rounding of τ may read differently.
 */
public final class LeiosAdaptiveEndorsements {

  private LeiosAdaptiveEndorsements() {}

  /** The w44 node-config fields w45 no longer reads (aeson ignores them upstream). */
  public static final List<String> IGNORED_W44_KEYS =
      List.of("GainP", "Attack", "Release", "AliveWindow");

  /** The w44 {@code -D} override names (under {@link Config#OVERRIDE_PREFIX}) now ignored. */
  public static final List<String> IGNORED_W44_OVERRIDES =
      List.of("gainP", "attack", "release", "aliveWindow");

  /**
   * How the endorser-block capacity follows missed quorums ({@code LeiosAdaptiveEbConfig},
   * hs:84-92).
   *
   * @param decrease the factor a missed quorum scales the capacity by, in {@code (0, 1)}
   * @param increase the share of the protocol's capacity a quorum made adds back
   * @param minScale the capacity never shrinks below this share of what the protocol allows
   */
  public record Config(double decrease, double increase, double minScale) {

    /** {@code defaultLeiosAdaptiveEbConfig}. */
    public static final Config DEFAULT = new Config(0.8, 0.02, 0.1);

    /** The prefix of the {@code -D} overrides: {@code <prefix>decrease}, {@code increase}, … */
    public static final String OVERRIDE_PREFIX = "cardano.bean.forge.ebAdaptive.upstream.";

    /**
     * The node-config section's fields over the defaults, as cardano-node's {@code FromJSON
     * LeiosAdaptiveEndorsements} reads them ({@code cardano-node 7b8ca5a1}, {@code
     * cardano-node/src/Cardano/Node/Configuration/Leios.hs:83-99}): {@code Decrease}, {@code
     * Increase} and {@code MinScale} are optional ({@code .:?}: an absent or {@code null} field
     * takes the default) and must be numbers when present. The w44 fields ({@link
     * #IGNORED_W44_KEYS}) are not read, so even a malformed one no longer refuses the boot (aeson
     * ignores unknown keys).
     *
     * @throws IllegalArgumentException for a field of the wrong type
     */
    public static Config fromSection(Map<?, ?> section) {
      Config d = DEFAULT;
      if (section == null) {
        return d;
      }
      return new Config(
          number(section, "Decrease", d.decrease()),
          number(section, "Increase", d.increase()),
          number(section, "MinScale", d.minScale()));
    }

    /** The w44 fields present (non-null) in {@code section}, in {@link #IGNORED_W44_KEYS} order. */
    public static List<String> ignoredKeys(Map<?, ?> section) {
      if (section == null) {
        return List.of();
      }
      return IGNORED_W44_KEYS.stream().filter(k -> section.get(k) != null).toList();
    }

    /** The w44 {@code -D} overrides set, as full property names. */
    public static List<String> ignoredOverrides(Function<String, String> props) {
      return IGNORED_W44_OVERRIDES.stream()
          .map(n -> OVERRIDE_PREFIX + n)
          .filter(p -> props.apply(p) != null)
          .toList();
    }

    /** This config with any {@code -D} override applied (a malformed value is ignored). */
    public Config withOverrides(Function<String, String> props) {
      return new Config(
          dbl(props, "decrease", decrease),
          dbl(props, "increase", increase),
          dbl(props, "minScale", minScale));
    }

    /** The boot-line spelling. */
    public String text() {
      return "decrease=" + decrease + " increase=" + increase + " minScale=" + minScale;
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
   * {@code stepAdaptiveEb} (hs:104-107): take whether an announcement missed its quorum and move
   * the share of the protocol's endorser-block capacity to forge with.
   */
  public static double step(Config cfg, boolean missed, double scale) {
    if (missed) {
      return Math.max(cfg.minScale(), scale * cfg.decrease());
    }
    return Math.min(1.0, scale + cfg.increase());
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
    /** RBs remembered; far above the few announcements in flight. */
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

  /**
   * What one sample saw ({@code TraceLeiosAdaptiveEb}: participation, missedQuorum, certifiable,
   * scale; plus the RB, the slots, τ and reachedQuorum).
   *
   * @param threshold τ, or NaN when the committee gave none
   * @param reached {@code Σ voters >= τ}
   * @param missed {@code Σ voters < τ}
   * @param certifiable the next block came at least {@code minCertificationGap} slots later
   * @param scale the capacity scale after this sample
   */
  public record Sample(
      String rb,
      long announceSlot,
      long nextSlot,
      double participation,
      double threshold,
      boolean reached,
      boolean missed,
      boolean certifiable,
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
    private byte[] lastHash;
    private long lastSlot;
    private double scale = 1.0;

    public Sampler(Config cfg) {
      this.cfg = cfg;
    }

    public Config config() {
      return cfg;
    }

    /** The share of the protocol's EB capacity to forge with now. */
    public double scale() {
      return scale;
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

    /** {@code sample} (hs:192-217). */
    private Sample sample(String rb, long announcerSlot, long slot, Inputs in) {
      OptionalLong gap = in.minCertificationGap(slot);
      OptionalDouble mThreshold = in.threshold(slot);
      boolean certifiable =
          gap.isPresent() && mThreshold.isPresent() && slot - announcerSlot >= gap.getAsLong();
      double participation = weight(in.voters(rb));
      boolean missed = mThreshold.isPresent() && participation < mThreshold.getAsDouble();
      boolean reached = mThreshold.isPresent() && participation >= mThreshold.getAsDouble();
      if (reached) {
        scale = step(cfg, false, scale);
      } else if (certifiable) {
        scale = step(cfg, missed, scale);
      }
      return new Sample(
          rb,
          announcerSlot,
          slot,
          participation,
          mThreshold.orElse(Double.NaN),
          reached,
          missed,
          certifiable,
          scale);
    }
  }
}
