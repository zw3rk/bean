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

import com.zw3rk.bean.consensus.BlockForge;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.mux.NodeFatal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A pool set's <b>precomputed per-epoch leadership schedule</b>: for one epoch, which of our pools
 * lead which slots. Built <em>off the forge path</em> once the epoch's η is frozen and its σ
 * settled, then consulted by the consolidated producer each slot with an O(1) lookup — replacing
 * the per-slot VRF batch that re-ran every pool's leader check on every slot (#75/#104).
 *
 * <p><b>Why this is safe.</b> {@link #compute} decides leadership with {@link
 * BlockForge#evaluateLeadership}, the exact {@code isLeader(evaluateVrf(...))} composition {@link
 * com.zw3rk.bean.consensus.ForgeLoop#forgeSlot} uses. The slot VRF is deterministic, and an
 * epoch's η and σ are frozen for the whole epoch, so the schedule's verdict is <b>bit-identical</b>
 * to what the live per-slot check would return for the same η/σ/slot.
 *
 * <p><b>Cert reuse.</b> The sweep already <em>proves</em> each leader slot's VRF cert to decide
 * leadership; the schedule keeps that cert ({@link #certFor}) so the elected pool's forge reuses it
 * verbatim instead of re-proving the identical VRF on the announce-critical path. The reuse is
 * guarded to be byte-safe: {@code certFor} returns a cert only when the forge's slot is covered and
 * its η matches the η the schedule was built with (the {@link LeadershipScheduleProvider} adds the
 * VRF-key guard), so the cached cert equals a fresh {@code evaluateVrf} by construction; any
 * mismatch is a miss and the forge recomputes.
 *
 * <p><b>Cost.</b> Building sweeps every slot of the epoch for every pool with non-zero σ (a VRF
 * prove per slot) — the same sweep {@link com.zw3rk.bean.node.LeadershipScheduleEmitter} does
 * for the {@code .ics} — but off the critical path, once per epoch. Absent pools are excluded;
 * zero-stake members are swept only at f=1. Storage is one entry per <em>leader</em> slot (≈
 * f·σ·epochLength, a few thousand at most), not per slot.
 *
 * <p>Immutable and thread-safe: built once, then only read (via a {@code volatile} publish in
 * {@link LeadershipScheduleProvider}).
 */
public final class LeadershipSchedule {

  private static final int[] NONE = new int[0];

  /**
   * The hard cap on the parallel-sweep worker pool (forge lever L5, #136). Kept deliberately
   * <b>small</b>: the build runs off the forge path, but a producer host may also run other
   * producer JVMs on 16 GB / 8 cores, so an unbounded sweep would starve the co-tenant producers'
   * live forge/follow threads. {@link #defaultParallelism()} never exceeds this (nor the core
   * count).
   */
  static final int MAX_SWEEP_THREADS = 4;

  /**
   * Ops override for the sweep worker count (bounded escape hatch): {@code
   * -Dcardano.bean.forge.scheduleBuildThreads=N}. Still clamped to {@code [1, availableProcessors]}
   * so it can tune, never oversubscribe, the shared box.
   */
  private static final String THREADS_PROP = "cardano.bean.forge.scheduleBuildThreads";

  private final long epoch;
  private final long fromSlot; // inclusive — the epoch's first slot
  private final long toSlot; // exclusive — the next epoch's first slot
  private final int poolCount;
  // The epoch nonce η the schedule was built with — the guard that lets the forge reuse a cached
  // cert only when its η is byte-identical (η is frozen for the epoch, so this always holds in
  // steady state; a mismatch just means recompute). Held for certFor's equality check.
  private final byte[] epochNonce;
  // slot → the pool indices (ascending) leading it. Only slots with ≥1 leader are present, so the
  // map holds one entry per leader slot rather than one per slot.
  private final Map<Long, int[]> leadersBySlot;
  // slot → the leader VRF certs, index-aligned with leadersBySlot[slot] (certsBySlot[slot][k] is
  // the
  // cert of pool leadersBySlot[slot][k]). The certs the sweep already proved — reused by the forge.
  private final Map<Long, BlockForge.VrfCert[]> certsBySlot;
  // ZD15: the σ each pool was swept with, index-aligned with the pools. The forge's cache HIT
  // skips isLeader, which is sound only for the σ the schedule decided with; sigmaMatches lets the
  // forge re-run isLeader live when the σ it holds differs.
  private final List<Ratio> sigmas;

  private LeadershipSchedule(
      long epoch,
      long fromSlot,
      long toSlot,
      int poolCount,
      byte[] epochNonce,
      Map<Long, int[]> leadersBySlot,
      Map<Long, BlockForge.VrfCert[]> certsBySlot,
      List<Ratio> sigmas) {
    this.epoch = epoch;
    this.fromSlot = fromSlot;
    this.toSlot = toSlot;
    this.poolCount = poolCount;
    this.epochNonce = epochNonce.clone(); // defensive: the guard compares against this
    this.leadersBySlot = leadersBySlot;
    this.certsBySlot = certsBySlot;
    this.sigmas = List.copyOf(sigmas);
  }

  /**
   * One pool's leadership inputs for the epoch: its VRF secret key and its relative active stake σ
   * for the epoch (the frozen value). The {@code vrfSecretKey} is defensively copied.
   */
  public record PoolLeadershipInputs(byte[] vrfSecretKey, Ratio sigma, boolean member) {
    public PoolLeadershipInputs(byte[] vrfSecretKey, Ratio sigma) {
      this(vrfSecretKey, sigma, true);
    }

    public PoolLeadershipInputs {
      vrfSecretKey = vrfSecretKey.clone();
    }

    /** The internal key array (a reference, not a copy) — read-only; never mutate it. */
    @Override
    public byte[] vrfSecretKey() {
      return vrfSecretKey;
    }
  }

  /**
   * Compute the schedule for {@code epoch} over slots {@code [fromSlot, toSlot)} with epoch nonce η
   * = {@code epochNonce}, active-slot coefficient {@code f} = {@code activeSlotCoeff}, and the
   * given per-pool inputs (index-aligned with the producer's pool list). Pure and deterministic:
   * uses {@link BlockForge#evaluateLeadership} verbatim, so it agrees with the live leadership
   * test. An absent pool is excluded; a member with σ=0 leads only at f=1. The VRF cert each leader
   * slot was proved from is retained ({@link #certFor}) so the forge can reuse it rather than
   * re-prove it.
   *
   * <p><b>Parallel (forge lever L5, #136).</b> The {@code pool × slot} VRF sweep is embarrassingly
   * parallel, so it is split across a <b>bounded</b> worker pool ({@link #defaultParallelism()}) —
   * preprod's ~24.6 min single-threaded build shrinks to ~3–4 min, cutting the per-epoch cold
   * window where forges fall back to the full live VRF-prove path. The result is
   * <b>byte-identical</b> to the single-threaded build: the range is partitioned into disjoint
   * contiguous slot chunks, so their leader-slot maps never share a key (a conflict-free merge),
   * and within each chunk the pool loop stays pool-ascending, so every slot's index list is
   * assembled in the same ascending order regardless of how chunks are scheduled.
   */
  public static LeadershipSchedule compute(
      long epoch,
      long fromSlot,
      long toSlot,
      byte[] epochNonce,
      Ratio activeSlotCoeff,
      List<PoolLeadershipInputs> pools) {
    return compute(
        epoch, fromSlot, toSlot, epochNonce, activeSlotCoeff, pools, defaultParallelism());
  }

  /**
   * As {@link #compute(long, long, long, byte[], Ratio, List)} but with an explicit worker count —
   * the seam that pins the single-threaded reference ({@code parallelism=1}) against the parallel
   * build. Production goes through {@link #defaultParallelism()}; this overload lets a caller (or
   * regression) fix the worker count for a deterministic build.
   */
  public static LeadershipSchedule compute(
      long epoch,
      long fromSlot,
      long toSlot,
      byte[] epochNonce,
      Ratio activeSlotCoeff,
      List<PoolLeadershipInputs> pools,
      int parallelism) {
    return compute(
        epoch,
        fromSlot,
        toSlot,
        epochNonce,
        activeSlotCoeff,
        pools,
        parallelism,
        sweepThreadFactory());
  }

  /**
   * As above but with an injectable {@link ThreadFactory} — the seam the bounded-pool regression
   * uses to assert the sweep never spawns more workers than the work allows.
   */
  static LeadershipSchedule compute(
      long epoch,
      long fromSlot,
      long toSlot,
      byte[] epochNonce,
      Ratio activeSlotCoeff,
      List<PoolLeadershipInputs> pools,
      int parallelism,
      ThreadFactory threadFactory) {
    Map<Long, int[]> leadersBySlot = new HashMap<>();
    Map<Long, BlockForge.VrfCert[]> certsBySlot = new HashMap<>();

    // Partition [fromSlot, toSlot) into at most `parallelism` contiguous chunks (never more than
    // there are slots). Disjoint slot ranges ⇒ disjoint leader-slot keys ⇒ the per-chunk maps merge
    // with no key conflict, and each chunk assembles its slots pool-ascending — so the merged
    // result
    // is bit-identical to the single-threaded build no matter how the chunks are scheduled.
    long[][] chunks = partitionSlots(fromSlot, toSlot, parallelism);
    if (chunks.length <= 1) {
      // 0 slots or a single chunk ⇒ sweep inline on the caller thread (no pool). This IS the
      // deterministic single-threaded reference and skips executor overhead for tiny epochs.
      if (chunks.length == 1) {
        sweepRange(
            chunks[0][0],
            chunks[0][1],
            epochNonce,
            activeSlotCoeff,
            pools,
            leadersBySlot,
            certsBySlot);
      }
      return new LeadershipSchedule(
          epoch,
          fromSlot,
          toSlot,
          pools.size(),
          epochNonce,
          leadersBySlot,
          certsBySlot,
          sigmasOf(pools));
    }

    // A fixed-size pool sized to the chunk count (≤ parallelism ≤ slot count): the sweep is a
    // CPU-bound platform-thread job, so it must never run on virtual threads (a multi-second sweep
    // would pin carriers) and never exceed the bound (co-tenant producers share the box).
    try (ExecutorService pool = Executors.newFixedThreadPool(chunks.length, threadFactory)) {
      List<Future<ChunkResult>> futures = new ArrayList<>(chunks.length);
      for (long[] chunk : chunks) {
        long lo = chunk[0];
        long hi = chunk[1];
        futures.add(
            pool.submit(
                () -> {
                  Map<Long, int[]> l = new HashMap<>();
                  Map<Long, BlockForge.VrfCert[]> c = new HashMap<>();
                  sweepRange(lo, hi, epochNonce, activeSlotCoeff, pools, l, c);
                  return new ChunkResult(l, c);
                }));
      }
      for (Future<ChunkResult> f : futures) {
        ChunkResult r = f.get(); // disjoint keys ⇒ putAll cannot clobber another chunk's entry
        leadersBySlot.putAll(r.leaders());
        certsBySlot.putAll(r.certs());
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(
          "leadership schedule sweep interrupted for epoch " + epoch, e);
    } catch (ExecutionException e) {
      Throwable cause = e.getCause();
      if (cause instanceof RuntimeException re) {
        throw re;
      }
      if (cause instanceof Error fatal) {
        throw fatal; // WS78: not a sweep failure to defer — the caller's thread halts the node
      }
      throw new IllegalStateException("leadership schedule sweep failed for epoch " + epoch, cause);
    }
    return new LeadershipSchedule(
        epoch,
        fromSlot,
        toSlot,
        pools.size(),
        epochNonce,
        leadersBySlot,
        certsBySlot,
        sigmasOf(pools));
  }

  private static List<Ratio> sigmasOf(List<PoolLeadershipInputs> pools) {
    List<Ratio> out = new ArrayList<>(pools.size());
    for (PoolLeadershipInputs in : pools) {
      out.add(in.sigma());
    }
    return out;
  }

  /**
   * ZD15: whether {@code sigma} equals the σ pool {@code poolIndex} was swept with. {@code false}
   * for an unknown pool or a different σ, so the caller re-checks leadership instead of trusting
   * the schedule's verdict.
   */
  public boolean sigmaMatches(int poolIndex, Ratio sigma) {
    if (poolIndex < 0 || poolIndex >= sigmas.size() || sigma == null) {
      return false;
    }
    Ratio swept = sigmas.get(poolIndex);
    return swept != null && swept.compareTo(sigma) == 0;
  }

  /** One chunk's finalized leader/cert maps for its (disjoint) slot sub-range. */
  private record ChunkResult(Map<Long, int[]> leaders, Map<Long, BlockForge.VrfCert[]> certs) {}

  /**
   * Sweep {@code [fromSlot, toSlot)} for every member eligible under {@code f} and write finalized
   * {@code slot → ascending pool indices} / {@code slot → certs} entries into {@code
   * outLeaders}/{@code outCerts}. The outer loop is pool-ascending so each slot's index list is
   * already sorted; {@code certAcc} mirrors {@code acc} (same slot key, same push order) so {@code
   * certs[slot][k]} is the cert of the pool at {@code leaders[slot][k]}. This is the exact
   * single-threaded body — a chunk of it.
   */
  private static void sweepRange(
      long fromSlot,
      long toSlot,
      byte[] epochNonce,
      Ratio activeSlotCoeff,
      List<PoolLeadershipInputs> pools,
      Map<Long, int[]> outLeaders,
      Map<Long, BlockForge.VrfCert[]> outCerts) {
    Map<Long, List<Integer>> acc = new HashMap<>();
    Map<Long, List<BlockForge.VrfCert>> certAcc = new HashMap<>();
    for (int p = 0; p < pools.size(); p++) {
      PoolLeadershipInputs in = pools.get(p);
      if (!in.member()
          || (in.sigma().numerator().signum() == 0 && activeSlotCoeff.compareTo(Ratio.ONE) < 0)) {
        continue; // Absent pools never lead; a member with σ=0 leads at f=1 only.
      }
      byte[] sk = in.vrfSecretKey();
      Ratio sigma = in.sigma();
      final int poolIndex = p;
      for (long slot = fromSlot; slot < toSlot; slot++) {
        // Prove once and keep the cert — deciding leadership already pays the VRF prove, so
        // discarding the cert (as the old leadsSlot did) is what forced the forge to re-prove.
        BlockForge.LeaderCheck lc =
            BlockForge.evaluateLeadership(slot, epochNonce, sk, sigma, activeSlotCoeff);
        if (lc.led()) {
          acc.computeIfAbsent(slot, s -> new ArrayList<>()).add(poolIndex);
          certAcc.computeIfAbsent(slot, s -> new ArrayList<>()).add(lc.cert());
        }
      }
    }
    for (Map.Entry<Long, List<Integer>> e : acc.entrySet()) {
      List<Integer> l = e.getValue();
      int[] a = new int[l.size()];
      for (int i = 0; i < a.length; i++) {
        a[i] = l.get(i);
      }
      outLeaders.put(e.getKey(), a);
      outCerts.put(e.getKey(), certAcc.get(e.getKey()).toArray(new BlockForge.VrfCert[0]));
    }
  }

  /**
   * Split {@code [fromSlot, toSlot)} into {@code min(max(1, parts), slotCount)} contiguous,
   * disjoint {@code [start, end)} ranges covering the whole span (the first {@code slotCount % n}
   * ranges get one extra slot). The chunk count is <b>bounded by both {@code parts} and the slot
   * count</b>, so a huge {@code parts} can never explode the task/thread count. Returns an empty
   * array for an empty range. Pure and deterministic.
   */
  static long[][] partitionSlots(long fromSlot, long toSlot, int parts) {
    long slotCount = toSlot - fromSlot;
    if (slotCount <= 0) {
      return new long[0][];
    }
    int n = (int) Math.min(Math.max(1, parts), slotCount);
    long base = slotCount / n;
    long rem = slotCount % n; // spread the remainder over the first `rem` chunks
    long[][] ranges = new long[n][2];
    long cur = fromSlot;
    for (int i = 0; i < n; i++) {
      long len = base + (i < rem ? 1 : 0);
      ranges[i][0] = cur;
      ranges[i][1] = cur + len;
      cur += len;
    }
    return ranges;
  }

  /**
   * The bounded default worker count for the off-forge-path sweep (forge lever L5, #136): an ops
   * override ({@code -Dcardano.bean.forge.scheduleBuildThreads}) clamped to {@code [1,
   * availableProcessors]}, else at most half the cores hard-capped at {@link #MAX_SWEEP_THREADS}.
   * Deliberately small — a producer host may run several producer JVMs on 8 cores, so a build must
   * never saturate the box and starve their live forge/follow threads.
   */
  static int defaultParallelism() {
    int cores = Runtime.getRuntime().availableProcessors();
    String override = System.getProperty(THREADS_PROP);
    if (override != null && !override.isBlank()) {
      try {
        int req = Integer.parseInt(override.trim());
        return Math.max(1, Math.min(req, cores)); // bounded escape hatch — never oversubscribe
      } catch (NumberFormatException ignored) {
        // fall through to the computed default
      }
    }
    return Math.max(1, Math.min(cores / 2, MAX_SWEEP_THREADS));
  }

  /** A bounded, daemon, named platform-thread factory for the sweep pool (never virtual). */
  private static ThreadFactory sweepThreadFactory() {
    AtomicInteger n = new AtomicInteger();
    return r -> {
      Thread t = new Thread(r, "leadership-sweep-" + n.incrementAndGet());
      t.setDaemon(true);
      // WS78: a sweep task's failure comes back through its Future (below); only a failure of the
      // pool machinery itself reaches this node-wide handler.
      t.setUncaughtExceptionHandler(NodeFatal.HANDLER);
      return t;
    };
  }

  /**
   * The pool indices (ascending) that lead {@code slot}, or an empty array if none do. O(1). The
   * returned array is the internal one (shared for speed) — <b>read-only</b>, never mutate it.
   */
  public int[] leadersAt(long slot) {
    int[] a = leadersBySlot.get(slot);
    return a == null ? NONE : a;
  }

  /** Whether any pool leads {@code slot} (a cheap "should we forge at all this slot?" probe). */
  public boolean anyLeadsAt(long slot) {
    return leadersBySlot.containsKey(slot);
  }

  /**
   * The leader VRF cert proved for pool {@code poolIndex} at {@code slot}, for reuse by the forge —
   * but <b>only</b> when it is byte-identical to a fresh {@code evaluateVrf(slot, epochNonce,
   * key)}: the slot must be covered by this schedule's epoch <em>and</em> {@code epochNonce} must
   * equal the η the schedule was built with (the {@link LeadershipScheduleProvider} adds the
   * VRF-key guard). Otherwise {@link Optional#empty()} so the forge recomputes — never a
   * stale-epoch or wrong-slot cert. Returns empty too when the pool did not lead {@code slot} per
   * this schedule. O(leaders at the slot), which is tiny (typically 0–2).
   */
  public Optional<BlockForge.VrfCert> certFor(int poolIndex, long slot, byte[] epochNonce) {
    // Guard: same slot-range and same η the cert was proved under. η is frozen for the epoch, so in
    // steady state this always holds; a mismatch (η rolled, wrong epoch's schedule) ⇒ recompute.
    if (!covers(slot) || !Arrays.equals(epochNonce, this.epochNonce)) {
      return Optional.empty();
    }
    int[] leaders = leadersBySlot.get(slot);
    if (leaders == null) {
      return Optional.empty(); // no pool leads this slot ⇒ nothing cached
    }
    for (int k = 0; k < leaders.length; k++) {
      if (leaders[k] == poolIndex) {
        return Optional.of(certsBySlot.get(slot)[k]);
      }
    }
    return Optional.empty(); // this pool did not lead this slot per the schedule
  }

  /** The epoch this schedule covers. */
  public long epoch() {
    return epoch;
  }

  /** Whether {@code slot} falls within this schedule's epoch {@code [fromSlot, toSlot)}. */
  public boolean covers(long slot) {
    return slot >= fromSlot && slot < toSlot;
  }

  /**
   * Whether {@code nonce} is byte-identical to the epoch nonce η this schedule was built with — the
   * guard {@link #certFor} enforces, exposed so the cache-status classifier can tell an η mismatch
   * (the cert would be recomputed) from other miss reasons without re-deriving the cert.
   */
  public boolean etaMatches(byte[] nonce) {
    return java.util.Arrays.equals(nonce, this.epochNonce);
  }

  /**
   * Whether pool {@code poolIndex} leads {@code slot} per this schedule (the cheap membership
   * test).
   */
  public boolean leads(long slot, int poolIndex) {
    int[] leaders = leadersBySlot.get(slot);
    if (leaders == null) {
      return false;
    }
    for (int p : leaders) {
      if (p == poolIndex) {
        return true;
      }
    }
    return false;
  }

  /** The number of pools the schedule was built for. */
  public int poolCount() {
    return poolCount;
  }

  /** The number of slots in the epoch that at least one pool leads (for logging/diagnostics). */
  public int leaderSlotCount() {
    return leadersBySlot.size();
  }
}
