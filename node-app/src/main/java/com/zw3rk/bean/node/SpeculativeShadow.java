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
package com.zw3rk.bean.node;

import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.node.forge.ForgeBodyKey;
import com.zw3rk.bean.node.forge.ForgeBodyPrebuild;
import com.zw3rk.bean.node.forge.OptimisticSet;
import com.zw3rk.bean.node.forge.PendingParent;
import com.zw3rk.bean.node.forge.PendingParentFeed;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.LongFunction;
import java.util.function.Supplier;

/**
 * Plan item 3 + 4b, SHADOW mode: a speculative, unsigned body (and prepared EB) built on the
 * pending parent H, whose commit gate is evaluated at the slot and whose result is only COMPARED
 * with what the real forge produced. The slot forges exactly as without it (the real body is the
 * one signed); nothing here reserves, signs, appends or publishes (I1, I4, I7). The comparison is
 * counted ({@link Stats}) so disagreements can be counted on real data before any flip (OWNER rule:
 * count first, then flip).
 *
 * <p>Memory is bounded (I6): one pending-parent record and one candidate per pool; the candidate is
 * taken (dropped) by the first consultation for its slot and replaced by the next build.
 *
 * <p>The commit gate, as evaluated here (plan item 3, gates 1-3 and 5's re-judge; gate 4, {@code
 * reservePrepared}, is not evaluated because it would reserve):
 *
 * <ol>
 *   <li>the tip is H and the mempool is reconciled at H;
 *   <li>the speculative key holds, field by field ({@link
 *       ForgeBodyKey#speculativeFirstDifference});
 *   <li>every candidate is still held, with the same phase-2 flag;
 *   <li>{@code retainForgeable(held(H), rbSelection, accounts, forgeValidationState(S))} drops
 *       nothing, the validity interval holds at S, and the EB selection is disjoint from the RB
 *       selection and gets the same re-judge.
 * </ol>
 */
final class SpeculativeShadow {

  private static final System.Logger LOG = System.getLogger(SpeculativeShadow.class.getName());

  /** System property: {@code off} (default), {@code shadow}, or {@code on}. */
  static final String PROPERTY = "cardano.bean.forge.speculativeParent";

  enum Mode {
    OFF,
    SHADOW,
    ON
  }

  /** The configured mode; anything but {@code shadow}/{@code on} is off. */
  static Mode configuredMode() {
    String v = System.getProperty(PROPERTY, "off");
    return switch (v == null ? "off" : v.trim().toLowerCase(java.util.Locale.ROOT)) {
      case "shadow" -> Mode.SHADOW;
      case "on" -> Mode.ON;
      default -> Mode.OFF;
    };
  }

  /**
   * Process-wide counters of the shadow comparison, by result. {@code eligible} counts slots whose
   * forge ran on a registered pending parent; every such slot ends in exactly one of {@code agree}
   * or {@code disagree:<reason>}. {@code gate_pass_invalid} must stay zero.
   */
  static final class Stats {
    private final Map<String, AtomicLong> counts = new ConcurrentHashMap<>();

    void inc(String result) {
      counts.computeIfAbsent(result, r -> new AtomicLong()).incrementAndGet();
    }

    long count(String result) {
      AtomicLong n = counts.get(result);
      return n == null ? 0L : n.get();
    }

    /** Sum of every result starting with {@code prefix}. */
    long countPrefix(String prefix) {
      long total = 0;
      for (Map.Entry<String, AtomicLong> e : counts.entrySet()) {
        if (e.getKey().startsWith(prefix)) {
          total += e.getValue().get();
        }
      }
      return total;
    }

    /** A point-in-time copy of every counter (tests take deltas of it). */
    Map<String, Long> snapshot() {
      Map<String, Long> out = new java.util.TreeMap<>();
      counts.forEach((k, v) -> out.put(k, v.get()));
      return out;
    }

    String prometheus() {
      StringBuilder sb =
          new StringBuilder(
              "# HELP bean_forge_speculative_total Shadow-mode speculative build on the pending"
                  + " parent, by result (agree/disagree:<reason>/ineligible:<reason>/built/...)\n"
                  + "# TYPE bean_forge_speculative_total counter\n");
      counts.entrySet().stream()
          .sorted(Map.Entry.comparingByKey())
          .forEach(
              e ->
                  sb.append("bean_forge_speculative_total{result=\"")
                      .append(e.getKey())
                      .append("\"} ")
                      .append(e.getValue().get())
                      .append('\n'));
      return sb.toString();
    }
  }

  /** The would-be block's validity oracle (the validator seam); null result means valid. */
  @FunctionalInterface
  interface Validity {
    String invalidReason(long slot, List<RawTx> speculativeTxs);
  }

  /**
   * The speculative result: the unsigned RB selection, the EB overflow, the key it was built on.
   */
  private record Candidate(
      long slot,
      String parentHex,
      ForgeBodyKey key,
      List<RawTx> txs,
      List<Mempool.Tx> selected,
      List<Mempool.Tx> ebOverflow,
      Object preparedEb,
      Seen offer) {}

  /** What the feed told us for one slot, and how far the build got. */
  private static final class Seen {
    final long slot;
    final PendingParent parent;
    volatile String status = "queued";
    // The first forge of this slot ran on another tip (T, before H was adopted).
    volatile boolean noted;

    Seen(long slot, PendingParent parent) {
      this.slot = slot;
      this.parent = parent;
    }
  }

  private static final long NONE = Long.MIN_VALUE;

  private final Mode mode;
  private final Mempool mempool;
  private final ProducerWiring.BodyBuilder builder;
  private final LongFunction<ForgeBodyKey> keyAt;
  private final Supplier<String> tipId;
  private final ForgeBodyPrebuild.EbPrebuilder ebPrebuilder;
  private final Stats stats;
  // Runs a task on the pool's shared pre-build executor (serialized with the plain pre-builds).
  private final Consumer<Runnable> executeOnShared;
  private final Validity validity; // null in production: the validator seam is not wired
  private final PendingParentFeed feed; // null: offers arrive only through onPendingParent
  private final Consumer<PendingParent> subscriber = this::onOffer;
  private final AtomicReference<Seen> seen = new AtomicReference<>();
  // Test seams (ZD166): run right after atSlot reads the offer; whether an offer is registered.
  volatile Runnable afterSeenRead;

  boolean offerRegistered() {
    return seen.get() != null;
  }

  // Test seam (AD33): runs right after atSlot claimed its offer, before it takes the candidate.
  volatile Runnable afterClaim;

  /** Test seam (AD33): publish a candidate for the CURRENT offer, as its build would. */
  void publishCandidateForCurrentOfferForTesting(String parentHex) {
    Seen cur = seen.get();
    candidate.set(
        new Candidate(cur.slot, parentHex, null, List.of(), List.of(), List.of(), null, cur));
  }

  /** Test seam (AD33): whether a candidate is currently held. */
  boolean candidateHeld() {
    return candidate.get() != null;
  }
  private final AtomicReference<Candidate> candidate = new AtomicReference<>();
  // At most one queued task: it always builds the LATEST offer (the queue is bounded to one).
  private final AtomicBoolean queued = new AtomicBoolean();
  private volatile long armedSlot = NONE;
  private volatile java.time.Instant armedStart;
  private volatile java.time.InstantSource armedClock;
  // The body build in flight, so another thread can make it stop at its next checkpoint.
  private volatile ProducerWiring.BodyCtx currentCtx;
  // How long the last speculative build took; a build that cannot finish before S is not started.
  private volatile long lastSpecNanos;
  private static final long MIN_BUILD_NANOS = 150_000_000L; // darwin-2 flood builds: 134-155 ms
  private static final long MARGIN_NANOS = 25_000_000L;

  SpeculativeShadow(
      Mode mode,
      Mempool mempool,
      ProducerWiring.BodyBuilder builder,
      LongFunction<ForgeBodyKey> keyAt,
      Supplier<String> tipId,
      ForgeBodyPrebuild.EbPrebuilder ebPrebuilder,
      Stats stats,
      Consumer<Runnable> executeOnShared,
      Validity validity,
      PendingParentFeed feed) {
    this.mode = mode;
    this.mempool = mempool;
    this.builder = builder;
    this.keyAt = keyAt;
    this.tipId = tipId;
    this.ebPrebuilder = ebPrebuilder;
    this.stats = stats;
    this.executeOnShared = executeOnShared;
    this.validity = validity;
    this.feed = feed;
    if (feed != null && mode != Mode.OFF) {
      feed.subscribe(subscriber);
    }
  }

  Mode mode() {
    return mode;
  }

  Stats stats() {
    return stats;
  }

  synchronized void close() {
    if (feed != null) {
      feed.unsubscribe(subscriber);
    }
    candidate.set(null);
    seen.set(null);
    armedSlot = NONE;
  }

  /** Run on the shared executor. Anything thrown, an OutOfMemoryError included, stays here. */
  private void submit(Runnable task) {
    Runnable guarded =
        () -> {
          try {
            task.run();
          } catch (Throwable e) {
            stats.inc("error");
            LOG.log(System.Logger.Level.WARNING, "speculative shadow task failed: " + e);
          }
        };
    try {
      executeOnShared.accept(guarded);
    } catch (RuntimeException e) {
      stats.inc("error");
    }
  }

  // ---- arming and offers -------------------------------------------------------------------

  /**
   * Our next led slot is {@code slot} and its plain pre-build was just requested (so speculation is
   * always queued BEHIND the plain build). An offer that arrived before the arm is picked up from
   * the feed's latest.
   */
  void arm(long slot, java.time.Instant slotStart, java.time.InstantSource clock) {
    if (mode == Mode.OFF) {
      return;
    }
    sweep(slot);
    armedStart = slotStart;
    armedClock = clock;
    armedSlot = slot;
    stats.inc("armed"); // silence is never ambiguous: every arm is counted, with what it found
    // Only a block that is STILL pending: in steady state the feed's latest is the last fetched
    // block, already adopted by now, and registering it would make almost every led slot look
    // eligible and disagree.
    PendingParent latest = feed == null ? null : feed.latest();
    if (latest == null) {
      stats.inc("arm:no-latest"); // the follow path has offered nothing since boot
    } else if (latest.slot() >= slot) {
      stats.inc("arm:latest-not-before-slot");
    } else if (!stillPending(latest)) {
      stats.inc("arm:latest-adopted"); // the steady state: the last offer is already our tip
    } else {
      stats.inc("arm:latest-pending");
      onOffer(latest);
    }
  }

  /** Test shape: arm without a slot clock (no too-late check). */
  void arm(long slot) {
    arm(slot, null, null);
  }

  /** Whether {@code h} still extends our current tip, i.e. is not adopted yet. */
  private boolean stillPending(PendingParent h) {
    String tip = tipId == null ? null : tipId.get();
    return tip != null && h.prevHashHex().equals(tip);
  }

  /**
   * Make a speculative build in flight stop at its next checkpoint: a plain build was requested or
   * the slot's forge began, and the plain work always wins.
   */
  void cancel() {
    ProducerWiring.BodyCtx ctx = currentCtx;
    if (ctx != null) {
      ctx.cancel();
    }
  }

  /** A feed subscriber: H is a candidate iff it is from before the armed slot. */
  private void onOffer(PendingParent h) {
    long armed = armedSlot;
    if (armed == NONE) {
      return; // this pool was never armed: not its offer (every pool subscribes)
    }
    stats.inc("offer:received-armed");
    if (h.slot() >= armed) {
      stats.inc("offer:not-before-armed-slot");
      return;
    }
    onPendingParent(armed, h);
  }

  /**
   * Drop what belongs to a slot that is over. A recorded slot older than {@code now} whose supplier
   * was never called, or never saw H adopted, is counted once and cleared.
   */
  void sweep(long now) {
    Seen s = seen.get();
    if (s != null && s.slot < now && seen.compareAndSet(s, null)) {
      stats.inc(s.noted ? "skipped:tip-not-h" : "skipped:stale");
    }
    Candidate c = candidate.get();
    if (c != null && c.slot() < now) {
      candidate.compareAndSet(c, null);
    }
  }

  // ---- the build ---------------------------------------------------------------------------

  /**
   * H's body was fetched and hash-verified, and H is the candidate for {@code slot} (our next led
   * slot). Records it and starts the speculative build off the forge thread. Idempotent for the
   * same (slot, H); replaces any earlier record (I6).
   */
  void onPendingParent(long slot, PendingParent h) {
    if (mode == Mode.OFF) {
      return;
    }
    Seen prior = seen.get();
    if (prior != null && prior.slot == slot && Arrays.equals(prior.parent.hash(), h.hash())) {
      return;
    }
    if (!stillPending(h)) {
      // Only a record that was pending when registered can be eligible at the slot.
      stats.inc("skipped:not-pending-at-offer");
      return;
    }
    seen.set(new Seen(slot, h));
    candidate.set(null);
    if (queued.compareAndSet(false, true)) {
      submit(this::drain);
    }
  }

  /** The one queued task: build whatever the latest offer is now. */
  private void drain() {
    queued.set(false);
    Seen cur = seen.get();
    if (cur != null && "queued".equals(cur.status)) {
      build(cur);
    }
  }

  private void ineligible(Seen s, String reason) {
    s.status = "ineligible:" + reason;
    stats.inc("ineligible:" + reason);
  }

  private void build(Seen s) {
    final long slot = s.slot;
    final PendingParent h = s.parent;
    if (seen.get() != s) {
      return; // superseded while queued
    }
    s.status = "building";
    List<Mempool.Tx> hTxs;
    try {
      hTxs = h.txs(); // decoded here, on the worker, never on the follow thread
    } catch (RuntimeException e) {
      ineligible(s, "undecodable");
      return;
    }
    if (hTxs == null) {
      ineligible(s, "body-not-fetched");
      return;
    }
    if (h.leiosCertified()) {
      ineligible(s, "leios-certified");
      return;
    }
    if (h.ownPool()) {
      ineligible(s, "own-pool");
      return;
    }
    if (h.slot() >= slot) {
      ineligible(s, "slot-not-before");
      return;
    }
    String contentReason = OptimisticSet.noSpeculateReason(hTxs);
    if (contentReason != null) {
      ineligible(s, contentReason);
      return;
    }
    if (mempool.reorgInFlight()) {
      ineligible(s, "reorg-in-flight");
      return;
    }
    ForgeBodyKey before = keyAt.apply(slot);
    if (before == null) {
      ineligible(s, "no-key");
      return;
    }
    if (!h.prevHashHex().equals(before.tip())) {
      ineligible(s, "parent-not-tip");
      return;
    }
    if (!before.reconciled().endsWith(":" + before.tip())) {
      ineligible(s, "not-reconciled");
      return;
    }
    Mempool.ForgeValidationState state = mempool.forgeValidationState(slot);
    if (state != null
        && (h.epoch() != state.forgeEpoch() // an unknown H epoch never equals a known one
            || Mempool.ledgerBoundaryAhead(state)
            || Mempool.epochUnknownOnWiredSource(state))) {
      ineligible(s, "epoch");
      return;
    }
    if (!mempool.isFullValidationEnabled() || mempool.forgeRebuildPending()) {
      ineligible(s, "mempool-not-armed");
      return;
    }
    java.time.Instant start = armedStart;
    java.time.InstantSource clock = armedClock;
    if (start != null && clock != null && armedSlot == slot) {
      long untilStart = java.time.Duration.between(clock.instant(), start).toNanos();
      if (untilStart < Math.max(lastSpecNanos, MIN_BUILD_NANOS) + MARGIN_NANOS) {
        ineligible(s, "too-late"); // it would run across S, against the plain work
        return;
      }
    }
    OptimisticSet.Result optimistic = OptimisticSet.compute(mempool.forgeSnapshot(), hTxs);
    ProducerWiring.BodyCtx ctx = ProducerWiring.BodyCtx.prebuildSpeculative(optimistic);
    currentCtx = ctx;
    long t0 = System.nanoTime();
    List<RawTx> txs;
    try {
      txs = builder.build(slot, ctx);
    } finally {
      currentCtx = null;
    }
    long specNanos = System.nanoTime() - t0;
    lastSpecNanos = specNanos;
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "spec-parent: slot=%d spec_build_ms=%.1f%s",
            slot, specNanos / 1e6, ctx.aborted() ? " (stopped at a checkpoint)" : ""));
    if (ctx.aborted() || ctx.selected() == null) {
      ineligible(s, "build-declined");
      return;
    }
    List<Mempool.Tx> ebOverflow = ctx.ebOut().get();
    // The EB, unreserved (item 2): built so the cost is exercised; compared by its selection.
    Object preparedEb =
        ebPrebuilder == null || ebOverflow == null || ebOverflow.isEmpty()
            ? null
            : ebPrebuilder.prepare(slot, ebOverflow);
    // Same stale-build rule as the plain pre-build: the world must not have moved while we packed.
    if (!before.equals(keyAt.apply(slot))) {
      ineligible(s, "build-stale");
      return;
    }
    if (seen.get() != s) {
      stats.inc("superseded"); // a newer offer owns the candidate slot: never overwrite it
      return;
    }
    candidate.set(
        new Candidate(
            slot,
            h.hashHex(),
            before,
            txs,
            ctx.selected(),
            ebOverflow == null ? List.of() : ebOverflow,
            preparedEb,
            s));
    s.status = "built";
    stats.inc("built");
  }

  // ---- the shadow comparison ---------------------------------------------------------------

  /**
   * The real forge at {@code slot} produced {@code realTxs} (and {@code realEbOverflow}) on tip
   * {@code tipHex}. Takes the candidate (so a second consultation for the slot sees none) and, when
   * the real forge ran on the registered pending parent, evaluates the commit gate and compares.
   * Cheap on the forge thread: a few volatile reads and a hand-off; the gate runs on the worker.
   * Never throws and never changes what the real forge signs.
   */
  void atSlot(long slot, String tipHex, List<RawTx> realTxs, List<Mempool.Tx> realEbOverflow) {
    if (mode == Mode.OFF) {
      return;
    }
    try {
      sweep(slot);
      Seen s = seen.get();
      Runnable afterRead = afterSeenRead;
      if (afterRead != null) {
        afterRead.run();
      }
      if (s == null || s.slot != slot) {
        return; // no pending parent was registered for this slot
      }
      if (!s.parent.hashHex().equals(tipHex)) {
        // The first forge ran on T (H not adopted yet). Keep the record: a TIP_MOVED re-forge on H
        // is the attempt to compare. The slot's end counts it (sweep).
        s.noted = true;
        return;
      }
      // ZD166: claim exactly the offer we compared against. An unconditional set(null) erased a
      // replacement offer onPendingParent registered since the read (and its candidate, which that
      // offer's build is about to publish). Lost the claim: a newer offer owns the slot now.
      if (!seen.compareAndSet(s, null)) {
        stats.inc("superseded");
        return;
      }
      Runnable afterClaimHook = afterClaim;
      if (afterClaimHook != null) {
        afterClaimHook.run();
      }
      // AD33: take only the candidate built for the offer just claimed. A replacement offer that
      // registered after the claim owns the candidate slot (and the candidate its build is about to
      // publish): taking that one judged it against this older parent, a spurious disagree:gate.
      Candidate seenCandidate = candidate.get();
      final Candidate c =
          seenCandidate != null
                  && seenCandidate.offer() == s
                  && candidate.compareAndSet(seenCandidate, null)
              ? seenCandidate
              : null;
      stats.inc("eligible");
      // Reads taken on the forge thread, judged on the worker: the post-H state at this slot.
      List<Mempool.Tx> held = mempool.forgeSnapshot();
      Mempool.ForgeValidationState state = mempool.forgeValidationState(slot);
      RewardAccountView accounts = mempool.rewardAccountsView();
      ForgeBodyKey nowKey = keyAt.apply(slot);
      final String status = s.status;
      submit(
          () ->
              compare(
                  slot,
                  s.parent,
                  c,
                  status,
                  nowKey,
                  held,
                  state,
                  accounts,
                  realTxs,
                  realEbOverflow));
    } catch (RuntimeException e) {
      stats.inc("error");
      LOG.log(System.Logger.Level.WARNING, "speculative shadow atSlot failed: " + e);
    }
  }

  private void compare(
      long slot,
      PendingParent h,
      Candidate c,
      String status,
      ForgeBodyKey nowKey,
      List<Mempool.Tx> held,
      Mempool.ForgeValidationState state,
      RewardAccountView accounts,
      List<RawTx> realTxs,
      List<Mempool.Tx> realEb) {
    if (c == null || c.slot() != slot) {
      String why = "built".equals(status) ? "taken" : status;
      stats.inc("disagree:no-candidate(" + why + ")");
      log(slot, h, "fail(no-candidate:" + why + ")", false, 0, 0);
      return;
    }
    String failure = gate(c, h, nowKey, held, state, accounts);
    if (failure != null) {
      stats.inc("gate_fail:" + failure);
      stats.inc("disagree:gate:" + failure);
      log(slot, h, "fail(" + failure + ")", false, c.txs().size(), realTxs.size());
      return;
    }
    stats.inc("gate_pass");
    if (validity != null) {
      String invalid = validity.invalidReason(slot, c.txs());
      if (invalid != null) {
        stats.inc("gate_pass_invalid");
        LOG.log(
            System.Logger.Level.ERROR,
            "spec-parent: slot="
                + slot
                + " gate passed but the would-be block is INVALID: "
                + invalid);
      }
    }
    boolean same = sameSelection(c.txs(), realTxs) && sameIds(c.ebOverflow(), realEb);
    if (same) {
      stats.inc("agree");
    } else {
      stats.inc("disagree:selection");
    }
    log(slot, h, "pass", same, c.txs().size(), realTxs.size());
  }

  private static void log(
      long slot, PendingParent h, String gate, boolean same, int specTxs, int realTxs) {
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "spec-parent: slot=%d parent=%s gate=%s sameSelection=%b rb=%d/%d",
            slot,
            h.hashHex().substring(0, Math.min(12, h.hashHex().length())),
            gate,
            same,
            specTxs,
            realTxs));
  }

  /** The first gate that refuses the candidate, or null when all of them hold. */
  private String gate(
      Candidate c,
      PendingParent h,
      ForgeBodyKey nowKey,
      List<Mempool.Tx> held,
      Mempool.ForgeValidationState state,
      RewardAccountView accounts) {
    // H2: the candidate was built on exactly this parent.
    if (!c.parentHex().equals(h.hashHex())) {
      return "candidate-parent";
    }
    // 1 and 3. Tip and reconciliation at H; every field of the speculative key.
    if (nowKey == null) {
      return "no-key";
    }
    String keyDiff = c.key().speculativeFirstDifference(nowKey, h.hashHex());
    if (keyDiff != null) {
      return "key:" + keyDiff;
    }
    if (state != null && Mempool.ledgerBoundaryAhead(state)) {
      return "epoch-boundary";
    }
    // Every candidate is still held with the same phase-2 verdict ((txId, valid)).
    Map<String, Boolean> heldValid = new HashMap<>(held.size() * 2);
    for (Mempool.Tx tx : held) {
      heldValid.put(hex(tx.transaction().txId()), tx.valid());
    }
    for (List<Mempool.Tx> part : List.of(c.selected(), c.ebOverflow())) {
      for (Mempool.Tx tx : part) {
        Boolean v = heldValid.get(hex(tx.transaction().txId()));
        if (v == null) {
          return "dropped-from-held";
        }
        if (v != tx.valid()) {
          return "valid-flag-changed";
        }
      }
    }
    // 2. The same lock-free pass the fresh path runs, on the post-H state, at S.
    List<Mempool.Tx> rb = Mempool.retainForgeable(held, c.selected(), accounts, state);
    if (!sameIds(rb, c.selected())) {
      return "retain-dropped";
    }
    if (ProducerWiring.retainValidAtForgeSlot(c.selected(), c.slot(), null).size()
        != c.selected().size()) {
      return "interval";
    }
    // H1: the reference-script budgets, re-run on the post-H state. A descendant of an H-included
    // transaction resolved its inputs at T, where a reference to H's outputs counted as unknown.
    if (state != null) {
      Map<com.zw3rk.bean.ledger.conway.LedgerValidator.BlockRefScriptTally.TxIdKey, Long>
          memo = new HashMap<>();
      List<Mempool.Tx> within =
          ProducerWiring.retainWithinRefScriptBudget(
              c.selected(), nowKey.major(), state, c.slot(), null, memo);
      if (within.size() != c.selected().size()) {
        return "refscript-budget";
      }
      if (!c.ebOverflow().isEmpty() && nowKey.ebRefScriptCap() >= 0) {
        List<Mempool.Tx> ebWithin =
            ProducerWiring.retainWithinEbRefScriptBudget(
                c.ebOverflow(),
                c.selected(),
                nowKey.major(),
                state,
                nowKey.ebRefScriptCap(),
                c.slot(),
                null,
                memo);
        if (ebWithin.size() != c.ebOverflow().size()) {
          return "eb-refscript-cap";
        }
      }
    }
    // The EB selection: disjoint from the RB selection, and the same re-judge.
    Set<String> rbIds = new HashSet<>();
    for (Mempool.Tx tx : c.selected()) {
      rbIds.add(hex(tx.transaction().txId()));
    }
    for (Mempool.Tx tx : c.ebOverflow()) {
      if (rbIds.contains(hex(tx.transaction().txId()))) {
        return "eb-rb-overlap";
      }
    }
    if (!c.ebOverflow().isEmpty()) {
      // The EB is judged AFTER the RB selection's effects: a chained EB transaction's producer sits
      // in the RB, so the EB is re-judged as the RB's continuation, not on its own.
      List<Mempool.Tx> both = new java.util.ArrayList<>(c.selected());
      both.addAll(c.ebOverflow());
      List<Mempool.Tx> kept = Mempool.retainForgeable(held, both, accounts, state);
      if (!sameIds(kept, both)) {
        return "eb-retain-dropped";
      }
      if (ProducerWiring.retainValidAtForgeSlot(c.ebOverflow(), c.slot(), null).size()
          != c.ebOverflow().size()) {
        return "eb-interval";
      }
    }
    // Gate 4 (reservePrepared) is not evaluated in shadow mode: it would reserve (I1).
    return null;
  }

  private static boolean sameIds(List<Mempool.Tx> a, List<Mempool.Tx> b) {
    if (a == null || b == null) {
      return a == b;
    }
    if (a.size() != b.size()) {
      return false;
    }
    for (int i = 0; i < a.size(); i++) {
      if (!Arrays.equals(a.get(i).transaction().txId(), b.get(i).transaction().txId())
          || a.get(i).valid() != b.get(i).valid()) {
        return false;
      }
    }
    return true;
  }

  private static boolean sameSelection(List<RawTx> a, List<RawTx> b) {
    if (a.size() != b.size()) {
      return false;
    }
    for (int i = 0; i < a.size(); i++) {
      if (!Arrays.equals(a.get(i).body(), b.get(i).body())
          || !Arrays.equals(a.get(i).witnessSet(), b.get(i).witnessSet())
          || a.get(i).valid() != b.get(i).valid()) {
        return false;
      }
    }
    return true;
  }

  private static String hex(byte[] b) {
    return HexFormat.of().formatHex(b);
  }
}
