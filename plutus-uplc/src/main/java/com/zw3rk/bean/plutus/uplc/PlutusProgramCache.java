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
package com.zw3rk.bean.plutus.uplc;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Level 1 of the Plutus script compilation cache: a bounded, cross-transaction memo of flat-decode
 * plus scope-check verdicts.
 *
 * <p>Decoding a flat program and running the upstream scope check ({@code UPLC.checkScope}) is pure
 * work in the script bytes, the evaluator language, the plutus protocol version and the plutus
 * release — identical across transactions and redeemers — so it is memoized here under {@link
 * ProgramKey}. A hit skips both the flat decode and the scope walk; the caller still builds the
 * per-redeemer {@code ScriptContext}, still applies it, still selects the cost model, and still
 * evaluates under the redeemer's budget. Cached failure verdicts ({link-failure} decode, scope) are
 * rethrown by the caller at the exact point the fresh check would have thrown, so {@code
 * NoCostModel} / {@code ContextError} precedence is unchanged.
 *
 * <p>Scope caching rests on one lemma: {@code checkScope(Apply^k(V,Consts)) == checkScope(V)} — an
 * {@code Apply} pushes its function and argument at the <em>same</em> level, and a {@code Constant}
 * argument is the upstream wildcard (nothing to check). Applying the validator to its datum /
 * redeemer / context arguments therefore cannot change the scope verdict of the bare program, so a
 * cached pass lets the caller skip the check and a cached failure reproduces it.
 *
 * <p>Eviction is weighted CLOCK: each entry carries a weight ({@code flat.length * WEIGHT_PER_BYTE}
 * for retained programs, plus {@link #FAILURE_WEIGHT} overhead for failures; decode failures
 * retain only the flat bytes and overhead), the total is bounded by {@code
 * -Dcardano.bean.plutus.programCache.bytes} (default 4 MiB), and a lookup hit sets the second
 * chance bit without moving the entry. Installs take the eviction lock with {@code tryLock} only —
 * decode work is never done under the lock (decode outside, {@code putIfAbsent}, the loser adopts
 * the winner's identity) — so a contended install leaves its entry cached-but-untracked rather than
 * blocking validation; the next successful install amortizes the eviction.
 *
 * <p>Sharing: decoded ASTs are safely published across threads (nodes are never mutated
 * post-decode), and the cached flat bytes are defensively copied on the way in and out.
 *
 * <p>L2/L3 extension: a decoded entry is the anchor for the validator prefix template (L2a) and the
 * compiled IR / JIT region (L2b/L3); those attach beside the program without changing this eviction
 * or lookup contract.
 */
public final class PlutusProgramCache {

  private PlutusProgramCache() {}

  /** A cached L1 verdict for one {@link ProgramKey} plus flat bytes. */
  public sealed interface Entry permits Decoded, DecodeFailed, ScopeFailed {
    /**
     * The flat program bytes this verdict was computed from (defensive copy — the caller-owned
     * array must never be retained or mutated).
     */
    byte[] flat();
  }

  /** Flat-decode plus scope check both passed; {@link #program} is ready to apply and evaluate. */
  public static final class Decoded implements Entry {
    private final byte[] flat;
    private final UplcAst.Program program;

    /**
     * Redeemer evaluations served from this entry (the L2a/L2b heat counter: the prefix builds on
     * the second use, the compiled IR at {@link CompiledProgram#COMPILE_AFTER_USES}).
     */
    private final java.util.concurrent.atomic.AtomicInteger uses =
        new java.util.concurrent.atomic.AtomicInteger();

    /**
     * Per-variant prefix templates (L2a), built lazily on second use. Keyed by the
     * builtin-semantics variant the trace was recorded under; tiers never mix.
     */
    private final java.util.concurrent.ConcurrentHashMap<
            CostModelFromFlat.CostModelTemplate, PrefixTemplate>
        prefixes = new java.util.concurrent.ConcurrentHashMap<>();

    /** The compiled validator IR (L2b), installed once the entry is hot. */
    private volatile CompiledProgram ir;

    /** Set once the compiled IR is known not to build (HC38); the tier then always declines. */
    private volatile boolean irRefused;

    public Decoded(byte[] flat, UplcAst.Program program) {
      this.flat = Objects.requireNonNull(flat, "flat").clone();
      this.program = Objects.requireNonNull(program, "program");
    }

    @Override
    public byte[] flat() {
      return flat.clone();
    }

    public UplcAst.Program program() {
      return program;
    }

    /** The stored bytes without a copy — for the in-package hit verification only. */
    byte[] rawFlat() {
      return flat;
    }

    /** Record one more evaluation served; returns the post-increment use count. */
    public int noteUse() {
      return uses.incrementAndGet();
    }

    /** Evaluations served so far. */
    public int uses() {
      return uses.get();
    }

    /** The per-variant L2a prefix table. */
    java.util.concurrent.ConcurrentHashMap<CostModelFromFlat.CostModelTemplate, PrefixTemplate>
        prefixes() {
      return prefixes;
    }

    /** The installed L2b IR, or {@code null} when not yet compiled. */
    public CompiledProgram ir() {
      return ir;
    }

    /** Install the compiled IR unless a racing build already won (equivalent programs). */
    void installIr(CompiledProgram program) {
      if (ir == null) {
        ir = program;
      }
    }

    /** Whether the compiled tier declined this program (HC38: beyond its group-id range). */
    boolean irRefused() {
      return irRefused;
    }

    /** Record that the compiled tier declined this program, so it is not recompiled per use. */
    void refuseIr() {
      irRefused = true;
    }
  }

  /**
   * Flat-decode (or the single-wrapper peel) failed for these bytes. Carries the decoder's inner
   * message; the caller rebuilds its per-redeemer {@code ValidationTagMismatch} prefix around it.
   */
  public static final class DecodeFailed implements Entry {
    private final byte[] flat;
    private final String message;

    public DecodeFailed(byte[] flat, String message) {
      this.flat = Objects.requireNonNull(flat, "flat").clone();
      this.message = message;
    }

    @Override
    public byte[] flat() {
      return flat.clone();
    }

    public String message() {
      return message;
    }

    byte[] rawFlat() {
      return flat;
    }
  }

  /**
   * Flat-decode passed but the scope check failed. Carries the program (so the caller can still
   * build and apply the per-redeemer context before reproducing the failure, preserving {@code
   * ContextError} precedence) and the scope error's message.
   */
  public static final class ScopeFailed implements Entry {
    private final byte[] flat;
    private final UplcAst.Program program;
    private final String message;

    public ScopeFailed(byte[] flat, UplcAst.Program program, String message) {
      this.flat = Objects.requireNonNull(flat, "flat").clone();
      this.program = Objects.requireNonNull(program, "program");
      this.message = message;
    }

    @Override
    public byte[] flat() {
      return flat.clone();
    }

    public UplcAst.Program program() {
      return program;
    }

    public String message() {
      return message;
    }

    byte[] rawFlat() {
      return flat;
    }
  }

  // ── weighted CLOCK store ──────────────────────────────────────────────────

  /** Heap-bytes-per-flat-byte weight for decoded programs (pending Step0 measurement; see L1). */
  static final int WEIGHT_PER_BYTE = 32;

  /** Fixed failure-entry overhead, in addition to retained bytes and any estimated AST weight. */
  static final long FAILURE_WEIGHT = 64;

  /** Total weight budget; {@code -Dcardano.bean.plutus.programCache.bytes}, default 4 MiB. */
  private static final long BUDGET_BYTES =
      Math.max(0L, Long.getLong("cardano.bean.plutus.programCache.bytes", 4L * 1024L * 1024L));

  /** One cached key: its verdict, its CLOCK weight, its second-chance bit. */
  private static final class Slot {
    final ProgramKey key;
    final Entry entry;
    final long weight;
    volatile boolean ref;

    Slot(ProgramKey key, Entry entry, long weight) {
      this.key = key;
      this.entry = entry;
      this.weight = weight;
    }
  }

  private static final ConcurrentHashMap<ProgramKey, Slot> MAP = new ConcurrentHashMap<>();
  private static final ArrayDeque<ProgramKey> RING = new ArrayDeque<>();
  /** Winners not yet tracked (their install missed the eviction lock); drained by lock holders. */
  private static final ConcurrentLinkedQueue<Slot> PENDING = new ConcurrentLinkedQueue<>();

  private static final ReentrantLock EVICT = new ReentrantLock();
  private static final AtomicLong WEIGHT = new AtomicLong();

  /**
   * Look up the cached verdict for {@code key}.
   *
   * @return the entry on a hit, {@code null} on a miss <em>or</em> when the stored flat bytes
   *     differ from {@code flat} (a hash collision serves nothing). A hit sets the CLOCK
   *     second-chance bit without moving the entry.
   */
  public static Entry lookup(ProgramKey key, byte[] flat) {
    Objects.requireNonNull(key, "key");
    Objects.requireNonNull(flat, "flat");
    Slot slot = MAP.get(key);
    if (slot == null) {
      return null;
    }
    if (!Arrays.equals(rawFlat(slot.entry), flat)) {
      return null;
    }
    slot.ref = true;
    return slot.entry;
  }

  /**
   * Publish a freshly computed verdict: decode (and scope-check) happen <em>outside</em> any lock,
   * then the entry is installed with {@code putIfAbsent}. Entries whose individual weight exceeds
   * the budget are returned without caching or disturbing resident entries.
   *
   * @return the entry to use: the winner's on a race with identical bytes (the loser adopts the
   *     winner's identity), or {@code fresh} itself when this install won or when the resident
   *     entry covers different bytes (hash collision — the caller's own verdict is used and the
   *     winner stays cached).
   */
  public static Entry install(ProgramKey key, Entry fresh) {
    Objects.requireNonNull(key, "key");
    Objects.requireNonNull(fresh, "fresh");
    long weight = weightOf(fresh);
    if (weight > BUDGET_BYTES) {
      return fresh;
    }
    Slot slot = new Slot(key, fresh, weight);
    Slot prev = MAP.putIfAbsent(key, slot);
    if (prev == null) {
      // Always enqueue first, then drain if the lock is free: a winner that misses the lock is
      // tracked by the next lock holder (or the re-check below), never left untracked (ZD108).
      // Validation never blocks on the cache.
      PENDING.add(slot);
      drainAndEvict();
      return fresh;
    }
    if (Arrays.equals(rawFlat(prev.entry), rawFlat(fresh))) {
      return prev.entry;
    }
    return fresh;
  }

  /** Track every pending winner and evict to budget, whenever the eviction lock is free. */
  private static void drainAndEvict() {
    // The re-check after unlock closes the window where a producer enqueues just after the
    // holder's final drain and then misses the lock.
    while (!PENDING.isEmpty() && EVICT.tryLock()) {
      try {
        for (Slot s; (s = PENDING.poll()) != null; ) {
          RING.addLast(s.key);
          WEIGHT.addAndGet(s.weight);
        }
        evictLocked();
      } finally {
        EVICT.unlock();
      }
    }
  }

  /** Evict second-chance losers until the tracked weight fits the budget (eviction lock held). */
  private static void evictLocked() {
    int pops = 2 * RING.size();
    while (WEIGHT.get() > BUDGET_BYTES && pops-- > 0 && !RING.isEmpty()) {
      ProgramKey key = RING.removeFirst();
      Slot slot = MAP.get(key);
      if (slot == null) {
        continue;
      }
      if (slot.ref) {
        slot.ref = false;
        RING.addLast(key);
      } else if (MAP.remove(key, slot)) {
        WEIGHT.addAndGet(-slot.weight);
      }
    }
  }

  private static long weightOf(Entry entry) {
    long bytes = rawFlat(entry).length;
    if (entry instanceof DecodeFailed) {
      return bytes + FAILURE_WEIGHT;
    }
    // Scope failures retain the same program tree as successful decodes.
    return bytes * WEIGHT_PER_BYTE + (entry instanceof ScopeFailed ? FAILURE_WEIGHT : 0);
  }

  private static byte[] rawFlat(Entry entry) {
    if (entry instanceof Decoded d) {
      return d.rawFlat();
    }
    if (entry instanceof DecodeFailed f) {
      return f.rawFlat();
    }
    return ((ScopeFailed) entry).rawFlat();
  }

  // ── observability / tests ─────────────────────────────────────────────────

  /** The weight budget in bytes. */
  public static long budgetBytes() {
    return BUDGET_BYTES;
  }

  /** The number of cached keys (tracked, plus winners momentarily awaiting tracking). */
  public static int size() {
    return MAP.size();
  }

  /** The currently tracked CLOCK weight in bytes. */
  public static long weightBytes() {
    return WEIGHT.get();
  }

  /** Drop every entry (test hook — never on a consensus path). */
  public static void clear() {
    EVICT.lock();
    try {
      MAP.clear();
      PENDING.clear();
      RING.clear();
      WEIGHT.set(0);
    } finally {
      EVICT.unlock();
    }
  }
}
