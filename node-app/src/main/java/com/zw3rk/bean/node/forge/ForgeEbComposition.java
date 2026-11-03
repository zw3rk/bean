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

import com.zw3rk.bean.consensus.leios.EbForge;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.LongUnaryOperator;
import java.util.function.Predicate;
import java.util.function.ToLongFunction;

/**
 * Smears the COMPOSITION of the endorser blocks we forge (experiment), next to {@link
 * ForgeEbSizeRange}'s size: from few large transactions to very many small ones inside the same
 * closure byte window. Both knobs are opt-in; with neither set {@link #shared()} is null and the
 * forge is unchanged.
 *
 * <ul>
 *   <li>{@code -Dcardano.bean.forge.ebTxCountRange=<min>-<max>}: per EB, a TARGET TX COUNT drawn
 *       log-uniformly in {@code [min, max]}. It replaces the fixed/adaptive {@code ebMaxTxs} cap
 *       for that EB, so it may exceed that cap (up to {@code max}). The draw range is clamped to
 *       {@code LeiosResourceLimits.MAX_TXS_PER_EB} and to {@link #maxTxsFor the most minimum-size
 *       references} the live {@code maxEndorserBlockReferencesSize} can hold; the exact bytes and
 *       references limits are enforced when the EB is filled, and the EB log says which one bound.
 *   <li>{@code -Dcardano.bean.forge.ebSelection=mixed|fifo} (default fifo = today's mempool order):
 *       with {@code mixed} each EB draws a policy uniformly from {fifo, largest-first,
 *       smallest-first}. The two size policies reorder the candidates by size but keep every
 *       transaction's in-list UTxO ancestors before it, and a transaction whose parent was not
 *       taken is never taken. Transactions that touch non-UTxO pass state (certificates,
 *       withdrawals, direct deposits, proposals, votes) are chained in mempool order: their
 *       validity depends on the order the admission pass folded them, so their relative order is
 *       kept and skipping one drops every later one. The EB is NOT re-validated in its new order;
 *       these two rules are what make the reorder safe.
 *   <li>{@code -Dcardano.bean.forge.ebComposition=joint} (default off; {@code ebSelection} is then
 *       ignored): each EB draws a TARGET POINT (tx count N, closure bytes B) over the region the
 *       protocol allows, and one selection aims at both ({@link Policy#JOINT}). See {@link
 *       #drawJointFor} for the region and the distribution and {@link #select} for the walk. The
 *       point owns the byte limit for that EB: {@code ebClosureBytesRange} is not drawn. {@code
 *       -Dcardano.bean.forge.ebJointTxBytes=<min>-<max>} (default {@value #DEFAULT_JOINT_MIN_TX}-
 *       {@value #DEFAULT_JOINT_MAX_TX}) bounds the per-tx served size the region assumes; the count
 *       range (when set) bounds N.
 * </ul>
 *
 * <p>The draws are keyed by slot (one per slot, shared by the prebuild, the forge and any
 * re-forge), exactly as in {@link ForgeEbSizeRange}. {@code
 * -Dcardano.bean.forge.ebCompositionSeed=<long>} seeds the RNG (tests); absent, {@link
 * SecureRandom}.
 */
public final class ForgeEbComposition {

  public static final String COUNT_PROPERTY = "cardano.bean.forge.ebTxCountRange";
  public static final String SELECTION_PROPERTY = "cardano.bean.forge.ebSelection";
  public static final String SEED_PROPERTY = "cardano.bean.forge.ebCompositionSeed";
  public static final String COMPOSITION_PROPERTY = "cardano.bean.forge.ebComposition";
  public static final String JOINT_TX_BYTES_PROPERTY = "cardano.bean.forge.ebJointTxBytes";

  /** The smallest served tx the joint region assumes: a minimal one-input, one-output payment. */
  public static final long DEFAULT_JOINT_MIN_TX = 220;

  /** The largest served tx the joint region assumes: the protocol maxTxSize (16 KiB). */
  public static final long DEFAULT_JOINT_MAX_TX = 16_384;

  /** How an EB's candidates are ordered before it is filled. */
  public enum Policy {
    FIFO("fifo"),
    LARGEST_FIRST("largest-first"),
    SMALLEST_FIRST("smallest-first"),
    /** Aim at a drawn (count, bytes) point: take the ready tx nearest the remaining mean size. */
    JOINT("joint");

    private final String label;

    Policy(String label) {
      this.label = label;
    }

    public String label() {
      return label;
    }
  }

  /** The policies {@code ebSelection=mixed} draws from, uniformly. */
  private static final Policy[] MIXED_POLICIES = {
    Policy.FIFO, Policy.LARGEST_FIRST, Policy.SMALLEST_FIRST
  };

  /** Which limit ended the fill. */
  public enum Bound {
    BYTES("bytes"),
    TXS("txs"),
    REFS("refs"),
    MEMPOOL("mempool"),
    /** After the cap: the notifier's select/forge skipped or cut more (reservations, ex-units). */
    SELECT("select");

    private final String label;

    Bound(String label) {
      this.label = label;
    }

    public String label() {
      return label;
    }
  }

  /** What one slot drew: a tx target (0 = none drawn), a policy and a byte target (0 = none). */
  public record Draw(long targetTxs, Policy policy, long targetBytes) {
    public Draw(long targetTxs, Policy policy) {
      this(targetTxs, policy, 0L);
    }
  }

  /** What the cap applied to one slot's EB. */
  public record Applied(long targetTxs, int keptTxs, long keptBytes, Bound bound) {}

  private static final int MEMO = 64;

  private final long min;
  private final long max;
  private final boolean mixed;
  private final boolean joint;
  private final long jointMinTx;
  private final long jointMaxTx;
  private final Random rng;

  /** Guarded by {@code this}. */
  private final Map<Long, Draw> drawBySlot = memo();

  private final Map<Long, Applied> appliedBySlot = memo();

  private volatile long lastTarget;
  private volatile long lastTargetBytes;
  private volatile long countDraws;
  private volatile long jointDraws;
  private final long[] policyDraws = new long[Policy.values().length];
  private final long[] boundCounts = new long[Bound.values().length];

  private static <V> Map<Long, V> memo() {
    return new LinkedHashMap<>() {
      @Override
      protected boolean removeEldestEntry(Map.Entry<Long, V> eldest) {
        return size() > MEMO;
      }
    };
  }

  /** slot to the live references capacity in bytes (0 = none, W36); null until installed. */
  private static volatile LongUnaryOperator referencesCapacitySource;

  /** Install the live source of the EB references capacity per slot (null removes it). */
  public static void setReferencesCapacitySource(LongUnaryOperator source) {
    referencesCapacitySource = source;
  }

  /** The references capacity (bytes of the reference list) at {@code slot}; 0 = unbounded. */
  public static long referencesCapacityAt(long slot) {
    LongUnaryOperator src = referencesCapacitySource;
    if (src != null) {
      try {
        return Math.max(0L, src.applyAsLong(slot));
      } catch (RuntimeException e) {
        // params unavailable: no references bound beyond the tx-count ceiling
      }
    }
    return 0L;
  }

  /** The EB transaction-bytes ceiling (live sizeEbTx, else the fallback) at {@code slot}. */
  public static long bytesCeilingAt(long slot) {
    return ForgeEbSizeRange.protocolMaxAt(slot);
  }

  /** The smallest reference an EB can hold: a 32-byte hash (34) plus a one-byte size. */
  static final long MIN_REFERENCE_BYTES = 35;

  /** The tx-count ceiling for a draw: {@code hardMax}, lowered to what {@code refsCapacity} holds. */
  public static long maxTxsFor(long hardMax, long refsCapacity) {
    return refsCapacity > 0
        ? Math.max(1L, Math.min(hardMax, refsCapacity / MIN_REFERENCE_BYTES))
        : hardMax;
  }

  ForgeEbComposition(long min, long max, boolean mixed, Random rng) {
    this(min, max, mixed, false, DEFAULT_JOINT_MIN_TX, DEFAULT_JOINT_MAX_TX, rng);
  }

  ForgeEbComposition(
      long min,
      long max,
      boolean mixed,
      boolean joint,
      long jointMinTx,
      long jointMaxTx,
      Random rng) {
    this.min = min;
    this.max = max;
    this.mixed = mixed;
    this.joint = joint;
    this.jointMinTx = jointMinTx;
    this.jointMaxTx = jointMaxTx;
    this.rng = rng;
  }

  /**
   * Parse the two properties; null (off) when neither asks for anything. A malformed count range is
   * ignored (that axis stays off); {@code selection} is on only for {@code mixed}.
   */
  public static ForgeEbComposition parse(String countRange, String selection, String seed) {
    return parse(countRange, selection, null, null, seed);
  }

  /**
   * As {@link #parse(String, String, String)}, with {@code composition} ({@code joint} turns the
   * joint draw on; anything else leaves it off) and {@code jointTxBytes} ({@code <min>-<max>}
   * served bytes per tx; absent or malformed = the defaults).
   */
  public static ForgeEbComposition parse(
      String countRange, String selection, String composition, String jointTxBytes, String seed) {
    long[] count = range(countRange);
    long lo = count == null ? 0 : count[0];
    long hi = count == null ? 0 : count[1];
    boolean mixed = selection != null && selection.trim().equalsIgnoreCase("mixed");
    boolean joint = composition != null && composition.trim().equalsIgnoreCase("joint");
    if (lo == 0 && !mixed && !joint) {
      return null;
    }
    long[] txBytes = range(jointTxBytes);
    long minTx = txBytes == null ? DEFAULT_JOINT_MIN_TX : txBytes[0];
    long maxTx = txBytes == null ? DEFAULT_JOINT_MAX_TX : txBytes[1];
    Random r;
    try {
      r =
          seed != null && !seed.isBlank()
              ? new Random(Long.parseLong(seed.trim()))
              : new SecureRandom();
    } catch (NumberFormatException e) {
      r = new SecureRandom();
    }
    return new ForgeEbComposition(lo, hi, mixed && !joint, joint, minTx, maxTx, r);
  }

  /** {@code <a>-<b>} with {@code 1 <= a <= b}, or null when absent or malformed. */
  private static long[] range(String text) {
    if (text == null || text.isBlank()) {
      return null;
    }
    String[] parts = text.trim().split("-", -1);
    if (parts.length != 2) {
      return null;
    }
    try {
      long a = Long.parseLong(parts[0].trim());
      long b = Long.parseLong(parts[1].trim());
      return a >= 1 && b >= a ? new long[] {a, b} : null;
    } catch (NumberFormatException e) {
      return null;
    }
  }

  // The process instance is rebuilt whenever the properties change (tests), so no reset hook.
  private static String cachedCount;
  private static String cachedSelection;
  private static String cachedSeed;
  private static String cachedComposition;
  private static String cachedJointTxBytes;
  private static ForgeEbComposition cached;

  /** The process composition from the system properties, or null (off). */
  public static synchronized ForgeEbComposition shared() {
    return shared(System::getProperty);
  }

  static synchronized ForgeEbComposition shared(Function<String, String> props) {
    String count = props.apply(COUNT_PROPERTY);
    String selection = props.apply(SELECTION_PROPERTY);
    String seed = props.apply(SEED_PROPERTY);
    String composition = props.apply(COMPOSITION_PROPERTY);
    String jointTxBytes = props.apply(JOINT_TX_BYTES_PROPERTY);
    if (!Objects.equals(count, cachedCount)
        || !Objects.equals(selection, cachedSelection)
        || !Objects.equals(seed, cachedSeed)
        || !Objects.equals(composition, cachedComposition)
        || !Objects.equals(jointTxBytes, cachedJointTxBytes)) {
      cached = parse(count, selection, composition, jointTxBytes, seed);
      cachedCount = count;
      cachedSelection = selection;
      cachedSeed = seed;
      cachedComposition = composition;
      cachedJointTxBytes = jointTxBytes;
    }
    return cached;
  }

  /** The boot-line fragment: empty when off (the line is then unchanged), else the settings. */
  public static String describeConfigured() {
    ForgeEbComposition c = shared();
    if (c == null) {
      return "";
    }
    return " ebTxCountRange="
        + (c.min == 0 ? "off" : c.min + "-" + c.max)
        + (c.joint
            ? " ebComposition=joint ebJointTxBytes=" + c.jointMinTx + "-" + c.jointMaxTx
            : " ebSelection=" + (c.mixed ? "mixed" : "fifo"));
  }

  /**
   * The log fields shared by the {@code 📏 eb-size} and {@code 📏 eb-announced} lines: {@code
   * targetTxs=} (0 = no count range), {@code policy=}, {@code meanTx=} (closure bytes per tx) and
   * {@code bound=} (bytes|txs|refs|mempool|select).
   */
  public static String logFields(
      long targetTxs, String policy, int txs, long closureBytes, String bound) {
    return logFields(targetTxs, 0L, policy, txs, closureBytes, bound);
  }

  /**
   * As {@link #logFields(long, String, int, long, String)}, adding {@code targetBytes=} after
   * {@code targetTxs=} when a joint point drew one ({@code targetBytes > 0}); otherwise the same
   * fields.
   */
  public static String logFields(
      long targetTxs, long targetBytes, String policy, int txs, long closureBytes, String bound) {
    return " targetTxs="
        + targetTxs
        + (targetBytes > 0 ? " targetBytes=" + targetBytes : "")
        + " policy="
        + policy
        + " meanTx="
        + (txs <= 0 ? 0L : closureBytes / txs)
        + " bound="
        + bound;
  }

  /** True when a tx-count range is configured. */
  public boolean hasCountRange() {
    return min > 0;
  }

  public boolean mixed() {
    return mixed;
  }

  /** True when the joint (count, bytes) draw is on. */
  public boolean joint() {
    return joint;
  }

  public long jointMinTx() {
    return jointMinTx;
  }

  public long jointMaxTx() {
    return jointMaxTx;
  }

  /**
   * The tx-count ceiling of the joint region: {@code hardMaxTxs}, the count range's max (when set),
   * the most {@link #jointMinTx}-byte references {@code refsCapacity} holds (0 = unbounded), and
   * the most {@link #jointMinTx}-byte transactions {@code byteCeiling} holds.
   */
  public long jointMaxTxs(long hardMaxTxs, long refsCapacity, long byteCeiling) {
    long hi = Math.max(1L, hardMaxTxs);
    if (max > 0) {
      hi = Math.min(hi, max);
    }
    if (refsCapacity > 0) {
      hi = Math.min(hi, refsCapacity / EbForge.referenceBytes(jointMinTx));
    }
    if (byteCeiling > 0) {
      hi = Math.min(hi, byteCeiling / jointMinTx);
    }
    return Math.max(1L, hi);
  }

  /**
   * The joint draw for {@code slot}: on first use a point (N, B), the same value afterwards.
   *
   * <p>Region: N in {@code [lo, nMax]} with {@code lo} the count range's min (1 when unset) and
   * {@code nMax} = {@link #jointMaxTxs}; for that N, B in {@code [N * minTx, min(byteCeiling, N *
   * maxTx)]} ({@code byteCeiling} = sizeEbTx, lowered by any fixed byte cap). So the region is
   * everything an EB of {@code minTx..maxTx}-byte transactions can be under the live
   * maxEndorserBlockTxsSize and maxEndorserBlockReferencesSize.
   *
   * <p>Distribution: N log-uniform, then B uniform over that N's byte interval. Every factor of ten
   * in count gets the same share of EBs, and inside each count column the bytes spread evenly from
   * its smallest to its largest feasible closure, so the narrow high-count columns (around 2 MB)
   * are sampled as densely as the wide low-count ones.
   */
  public synchronized Draw drawJointFor(
      long slot, long hardMaxTxs, long refsCapacity, long byteCeiling) {
    Draw d = drawBySlot.get(slot);
    if (d == null) {
      long nHi = jointMaxTxs(hardMaxTxs, refsCapacity, byteCeiling);
      long nLo = Math.min(min > 0 ? min : 1L, nHi);
      long n = logUniform(rng, nLo, nHi);
      long ceiling = byteCeiling > 0 ? byteCeiling : Long.MAX_VALUE;
      long bHi = Math.min(ceiling, saturatingMul(n, jointMaxTx));
      long bLo = Math.min(saturatingMul(n, jointMinTx), bHi);
      long b = bHi <= bLo ? bLo : rng.nextLong(bLo, bHi + 1);
      lastTarget = n;
      lastTargetBytes = b;
      countDraws++;
      jointDraws++;
      policyDraws[Policy.JOINT.ordinal()]++;
      d = new Draw(n, Policy.JOINT, b);
      drawBySlot.put(slot, d);
    }
    return d;
  }

  private static long saturatingMul(long a, long b) {
    long hi = Math.multiplyHigh(a, b);
    long lo = a * b;
    return hi != 0 || lo < 0 ? Long.MAX_VALUE : lo;
  }

  /** The byte target the joint draw set for {@code slot} (0 = none). */
  public synchronized long targetBytesAt(long slot) {
    Draw d = drawBySlot.get(slot);
    return d == null ? 0L : d.targetBytes();
  }

  public long jointDraws() {
    return jointDraws;
  }

  /**
   * The draw for {@code slot}: on first use a log-uniform tx target in {@code [min, min(max,
   * hardMaxTxs)]} (when a count range is set) and a uniform policy (when mixed), the same value
   * afterwards.
   */
  public synchronized Draw drawFor(long slot, long hardMaxTxs) {
    Draw d = drawBySlot.get(slot);
    if (d == null) {
      long target = 0;
      if (min > 0) {
        long hi = Math.max(1L, Math.min(max, hardMaxTxs));
        long lo = Math.min(min, hi);
        target = logUniform(rng, lo, hi);
        lastTarget = target;
        countDraws++;
      }
      Policy policy = Policy.FIFO;
      if (mixed) {
        policy = MIXED_POLICIES[rng.nextInt(MIXED_POLICIES.length)];
      }
      policyDraws[policy.ordinal()]++;
      d = new Draw(target, policy);
      drawBySlot.put(slot, d);
    }
    return d;
  }

  /** True when {@code slot} already has a draw. */
  public synchronized boolean hasDraw(long slot) {
    return drawBySlot.containsKey(slot);
  }

  /** A log-uniform integer in {@code [lo, hi]}. */
  static long logUniform(Random rng, long lo, long hi) {
    if (hi <= lo) {
      return lo;
    }
    double a = Math.log(lo);
    double b = Math.log(hi);
    long v = Math.round(Math.exp(a + rng.nextDouble() * (b - a)));
    return Math.max(lo, Math.min(hi, v));
  }

  /** Record what the cap applied to {@code slot}'s EB. */
  public synchronized void noteApplied(long slot, Applied applied) {
    // Once per slot: a re-forge of the slot replaces the record but is not another EB drawn.
    if (appliedBySlot.put(slot, applied) == null) {
      boundCounts[applied.bound().ordinal()]++;
    }
  }

  /** What the cap applied to {@code slot}'s EB, or null when unknown. */
  public synchronized Applied appliedAt(long slot) {
    return appliedBySlot.get(slot);
  }

  /** The tx target drawn for {@code slot} (0 = none drawn or no draw yet). */
  public synchronized long targetAt(long slot) {
    Draw d = drawBySlot.get(slot);
    return d == null ? 0L : d.targetTxs();
  }

  /** The policy drawn for {@code slot}, or null when it has no draw. */
  public synchronized Policy policyAt(long slot) {
    Draw d = drawBySlot.get(slot);
    return d == null ? null : d.policy();
  }

  /** The tx cap in force for {@code slot}'s EB when a count range drew it, else 0. */
  public synchronized long appliedTxsAt(long slot) {
    Draw d = drawBySlot.get(slot);
    Applied a = appliedBySlot.get(slot);
    return d == null || d.targetTxs() <= 0 || a == null ? 0L : a.targetTxs();
  }

  public long countDraws() {
    return countDraws;
  }

  public synchronized long policyDraws(Policy policy) {
    return policyDraws[policy.ordinal()];
  }

  public synchronized long boundCount(Bound bound) {
    return boundCounts[bound.ordinal()];
  }

  /** Prometheus text. */
  public synchronized String prometheus() {
    StringBuilder sb = new StringBuilder();
    sb.append("# HELP bean_forge_eb_target_txs The last drawn EB tx-count target\n")
        .append("# TYPE bean_forge_eb_target_txs gauge\n")
        .append("bean_forge_eb_target_txs ")
        .append(lastTarget)
        .append("\n# HELP bean_forge_eb_target_draws_total EB tx-count targets drawn\n")
        .append("# TYPE bean_forge_eb_target_draws_total counter\n")
        .append("bean_forge_eb_target_draws_total ")
        .append(countDraws)
        .append('\n');
    if (joint) {
      sb.append(
              "# HELP bean_forge_eb_target_bytes The last drawn joint EB closure-bytes target"
                  + " (under joint it replaces bean_forge_eb_drawn_limit_bytes, which is not"
                  + " drawn)\n")
          .append("# TYPE bean_forge_eb_target_bytes gauge\n")
          .append("bean_forge_eb_target_bytes ")
          .append(lastTargetBytes)
          .append(
              "\n# HELP bean_forge_eb_joint_draws_total Joint (count, bytes) EB targets drawn\n")
          .append("# TYPE bean_forge_eb_joint_draws_total counter\n")
          .append("bean_forge_eb_joint_draws_total ")
          .append(jointDraws)
          .append('\n');
    }
    sb.append("# HELP bean_forge_eb_policy_draws_total EB selection policies drawn\n")
        .append("# TYPE bean_forge_eb_policy_draws_total counter\n");
    for (Policy p : Policy.values()) {
      if (p == Policy.JOINT && !joint) {
        continue; // mixed/fifo: the metric lines are exactly the pre-joint ones
      }
      sb.append("bean_forge_eb_policy_draws_total{policy=\"")
          .append(p.label())
          .append("\"} ")
          .append(policyDraws[p.ordinal()])
          .append('\n');
    }
    sb.append("# HELP bean_forge_eb_bound_total EBs by the limit that ended the fill\n")
        .append("# TYPE bean_forge_eb_bound_total counter\n");
    for (Bound b : Bound.values()) {
      sb.append("bean_forge_eb_bound_total{bound=\"")
          .append(b.label())
          .append("\"} ")
          .append(boundCounts[b.ordinal()])
          .append('\n');
    }
    return sb.toString();
  }

  // ── selection ───────────────────────────────────────────────────────────────────────────────

  /** The outcome of {@link #select}: the chosen items in EB order and the limit that ended it. */
  public record Selection<T>(List<T> items, long bytes, Bound bound) {}

  /**
   * Fill an EB from {@code candidates} (mempool order, parents before children) under {@code
   * policy}, stopping at {@code maxTxs} transactions (0 = none), {@code maxBytes} summed sizes (0 =
   * none) or {@code refsCapacity} bytes of reference list (0 = none; {@link EbForge#referenceBytes}
   * per transaction, as the forge charges).
   *
   * <p>{@link Policy#FIFO} is the longest prefix within every limit (the forge's own rule; with no
   * refs limit it equals {@link ForgeEbCap#prefix}). The size policies take the ready transaction
   * (every in-list parent already taken) that is largest/smallest, ties in mempool order; one that
   * does not fit the bytes or references left is skipped, taking with it everything that spends it,
   * and others are still tried, so the byte window fills. A parent outside {@code candidates} is on
   * chain or in the block body and imposes no order.
   *
   * <p>{@link Policy#JOINT} reads {@code maxTxs} and {@code maxBytes} as a target point (N, B) and
   * walks the same ready set: each step wants the remaining mean, {@code (B - bytes) / (N - txs)},
   * and takes the ready transaction whose size is nearest it (the smaller on a tie, mempool order
   * within a size) that still fits the bytes left. Taking a small one raises the next wanted size
   * and taking a large one lowers it, so the walk tracks both coordinates and ends at N
   * transactions within one transaction's size of B when the mempool has the sizes. It stops at N
   * ({@code txs}), when no ready transaction fits the bytes left ({@code bytes}), at the references
   * capacity ({@code refs}) or when nothing is ready ({@code mempool}). An untaken transaction
   * simply stays out, so its descendants never become ready: the result is ancestor-closed and
   * keeps the pass-state chain, exactly as the size policies.
   *
   * @param produces the keys a candidate creates (its tx id and its sub-level ids)
   * @param consumes the keys of the transactions a candidate spends from, references or pledges
   *     collateral from
   * @param spends the exact inputs (tx id and index, at every level) a candidate spends
   * @param reads the exact inputs a candidate only reads (reference inputs, collateral): each must
   *     precede a later candidate that spends the same input
   * @param passState whether a candidate touches non-UTxO pass state; those are chained in mempool
   *     order (each needs the previous one taken)
   */
  public static <T> Selection<T> select(
      List<T> candidates,
      Policy policy,
      long maxTxs,
      long maxBytes,
      long refsCapacity,
      ToLongFunction<T> size,
      Function<T, ? extends Collection<?>> produces,
      Function<T, ? extends Collection<?>> consumes,
      Function<T, ? extends Collection<?>> spends,
      Function<T, ? extends Collection<?>> reads,
      Predicate<T> passState) {
    final int n = candidates.size();
    if (policy == Policy.FIFO) {
      return fifo(candidates, maxTxs, maxBytes, refsCapacity, size);
    }
    // Index the producers, then each candidate's in-list parents.
    Map<Object, Integer> producer = new HashMap<>(n * 2);
    for (int i = 0; i < n; i++) {
      for (Object k : produces.apply(candidates.get(i))) {
        producer.putIfAbsent(k, i);
      }
    }
    // Who spends each exact input: a reader of it (reference input, collateral) must precede the
    // spender, or it would read an input already consumed (BadInputs / collateral failure).
    Map<Object, Integer> spender = new HashMap<>(n * 2);
    for (int i = 0; i < n; i++) {
      for (Object k : spends.apply(candidates.get(i))) {
        spender.putIfAbsent(k, i);
      }
    }
    List<Set<Integer>> parentSets = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      parentSets.add(new HashSet<>());
    }
    int previousPassState = -1;
    for (int i = 0; i < n; i++) {
      Set<Integer> parents = parentSets.get(i);
      if (passState.test(candidates.get(i))) {
        if (previousPassState >= 0) {
          parents.add(previousPassState);
        }
        previousPassState = i;
      }
      for (Object k : consumes.apply(candidates.get(i))) {
        Integer p = producer.get(k);
        if (p != null && p != i) {
          parents.add(p);
        }
      }
      for (Object k : reads.apply(candidates.get(i))) {
        Integer j = spender.get(k);
        if (j != null && j > i) {
          parentSets.get(j).add(i); // reader first; skipping it drops the spender (conservative)
        }
      }
    }
    int[] pending = new int[n];
    List<List<Integer>> children = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      children.add(null);
    }
    for (int i = 0; i < n; i++) {
      Set<Integer> parents = parentSets.get(i);
      pending[i] = parents.size();
      for (int p : parents) {
        if (children.get(p) == null) {
          children.set(p, new ArrayList<>());
        }
        children.get(p).add(i);
      }
    }
    long[] sizes = new long[n];
    long smallest = Long.MAX_VALUE;
    for (int i = 0; i < n; i++) {
      sizes[i] = size.applyAsLong(candidates.get(i));
      smallest = Math.min(smallest, sizes[i]);
    }
    if (policy == Policy.JOINT) {
      return joint(candidates, maxTxs, maxBytes, refsCapacity, sizes, pending, children);
    }
    Comparator<Integer> order =
        policy == Policy.LARGEST_FIRST
            ? Comparator.<Integer>comparingLong(i -> -sizes[i]).thenComparingInt(i -> i)
            : Comparator.<Integer>comparingLong(i -> sizes[i]).thenComparingInt(i -> i);
    PriorityQueue<Integer> ready = new PriorityQueue<>(order);
    for (int i = 0; i < n; i++) {
      if (pending[i] == 0) {
        ready.add(i);
      }
    }
    List<T> chosen = new ArrayList<>();
    long bytes = 0;
    long refs = 0;
    Bound firstSkip = null;
    Bound bound = null;
    while (!ready.isEmpty()) {
      if (maxTxs > 0 && chosen.size() >= maxTxs) {
        bound = Bound.TXS;
        break;
      }
      // Nothing left can fit: stop rather than drain the queue.
      if (maxBytes > 0 && maxBytes - bytes < smallest) {
        bound = Bound.BYTES;
        break;
      }
      if (refsCapacity > 0 && refsCapacity - refs < MIN_REFERENCE_BYTES) {
        bound = Bound.REFS;
        break;
      }
      int i = ready.poll();
      long s = sizes[i];
      if (maxBytes > 0 && bytes + s > maxBytes) {
        if (firstSkip == null) {
          firstSkip = Bound.BYTES;
        }
        continue; // skipped: its descendants never become ready
      }
      long r = EbForge.referenceBytes(s);
      if (refsCapacity > 0 && refs + r > refsCapacity) {
        if (firstSkip == null) {
          firstSkip = Bound.REFS;
        }
        continue;
      }
      chosen.add(candidates.get(i));
      bytes += s;
      refs += r;
      List<Integer> kids = children.get(i);
      if (kids != null) {
        for (int c : kids) {
          if (--pending[c] == 0) {
            ready.add(c);
          }
        }
      }
    }
    if (bound == null) {
      if (maxTxs > 0 && chosen.size() >= maxTxs) {
        bound = Bound.TXS;
      } else {
        bound = firstSkip != null ? firstSkip : Bound.MEMPOOL;
      }
    }
    return new Selection<>(chosen, bytes, bound);
  }

  /** A ready-set key: the size in the high word, the mempool index in the low word. */
  private static long readyKey(long size, int index) {
    return (Math.min(size, Integer.MAX_VALUE) << 32) | index;
  }

  private static long keySize(long key) {
    return key >>> 32;
  }

  /**
   * The {@link Policy#JOINT} walk over the dependency graph {@link #select} built: aim at {@code
   * targetTxs} transactions summing to at most {@code targetBytes} (0 = no limit on that axis).
   */
  private static <T> Selection<T> joint(
      List<T> candidates,
      long targetTxs,
      long targetBytes,
      long refsCapacity,
      long[] sizes,
      int[] pending,
      List<List<Integer>> children) {
    final int n = candidates.size();
    final long maxTxs = targetTxs > 0 ? targetTxs : Long.MAX_VALUE;
    final long maxBytes = targetBytes > 0 ? targetBytes : Long.MAX_VALUE;
    TreeSet<Long> ready = new TreeSet<>();
    for (int i = 0; i < n; i++) {
      if (pending[i] == 0) {
        ready.add(readyKey(sizes[i], i));
      }
    }
    List<T> chosen = new ArrayList<>();
    long bytes = 0;
    long refs = 0;
    Bound bound;
    while (true) {
      if (chosen.size() >= maxTxs) {
        bound = Bound.TXS;
        break;
      }
      if (ready.isEmpty()) {
        bound = Bound.MEMPOOL;
        break;
      }
      long left = maxBytes - bytes;
      long want = maxBytes == Long.MAX_VALUE ? 0L : left / (maxTxs - chosen.size());
      long wantKey = readyKey(want, -1 >>> 1); // the last index at size `want`
      // below: the largest size <= want (always fits, as want <= left), first in mempool order
      Long below = ready.floor(wantKey);
      if (below != null) {
        below = ready.ceiling(readyKey(keySize(below), 0));
      }
      // above: the smallest size > want, first in mempool order; it may not fit
      Long above = ready.higher(wantKey);
      if (above != null && keySize(above) > left) {
        above = null;
      }
      Long pick;
      if (below == null) {
        pick = above;
      } else if (above == null) {
        pick = below;
      } else {
        pick = keySize(above) - want < want - keySize(below) ? above : below;
      }
      if (pick == null) {
        bound = Bound.BYTES; // every ready transaction is larger than the bytes left
        break;
      }
      int i = (int) (pick & 0xFFFFFFFFL);
      long r = EbForge.referenceBytes(sizes[i]);
      if (refsCapacity > 0 && refs + r > refsCapacity) {
        // A reference costs less for a smaller tx (its size has a shorter CBOR head): fall back to
        // the smallest ready one, which fits the bytes left whenever the pick did.
        long smallest = ready.first();
        int j = (int) (smallest & 0xFFFFFFFFL);
        long rj = EbForge.referenceBytes(sizes[j]);
        if (refs + rj > refsCapacity) {
          bound = Bound.REFS;
          break;
        }
        pick = smallest;
        i = j;
        r = rj;
      }
      ready.remove(pick);
      chosen.add(candidates.get(i));
      bytes += sizes[i];
      refs += r;
      List<Integer> kids = children.get(i);
      if (kids != null) {
        for (int c : kids) {
          if (--pending[c] == 0) {
            ready.add(readyKey(sizes[c], c));
          }
        }
      }
    }
    return new Selection<>(chosen, bytes, bound);
  }

  private static <T> Selection<T> fifo(
      List<T> candidates, long maxTxs, long maxBytes, long refsCapacity, ToLongFunction<T> size) {
    long bytes = 0;
    long refs = 0;
    int keep = 0;
    Bound bound = null;
    for (T t : candidates) {
      long s = size.applyAsLong(t);
      if (maxTxs > 0 && keep >= maxTxs) {
        bound = Bound.TXS;
        break;
      }
      if (maxBytes > 0 && bytes + s > maxBytes) {
        bound = Bound.BYTES;
        break;
      }
      long r = EbForge.referenceBytes(s);
      if (refsCapacity > 0 && refs + r > refsCapacity) {
        bound = Bound.REFS;
        break;
      }
      bytes += s;
      refs += r;
      keep++;
    }
    if (bound == null) {
      bound = maxTxs > 0 && keep >= maxTxs ? Bound.TXS : Bound.MEMPOOL;
    }
    List<T> items =
        keep == candidates.size() ? candidates : List.copyOf(candidates.subList(0, keep));
    return new Selection<>(items, bytes, bound);
  }
}
