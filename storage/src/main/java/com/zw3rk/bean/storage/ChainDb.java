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
package com.zw3rk.bean.storage;

import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The chain database: the most recent {@code k} blocks live in an in-memory, rollback-able
 * <em>volatile</em> fragment; once a block is more than {@code k} deep it can no longer be rolled
 * back, so it <em>settles</em> into the {@link ImmutableDb}. A unified read API (tip / get / next /
 * findIntersect) spans both stores, so callers — the ChainSync/BlockFetch relay servers — see a
 * single chain.
 *
 * <p>Blocks extend the chain only if they link to the current tip (their {@code prevHash} matches
 * it); a rollback may rewind within the volatile fragment but never into the settled chain. The
 * volatile fragment is a {@link VolatileFragment}, which owns its three backing structures so they
 * can only move together, and publishes its shape as an atomically-swapped immutable {@link
 * VolatileFragment.View}. {@link #tip()} reads that view with no lock; every other fragment read
 * still runs under this instance's monitor, as does every mutation. The settled bulk is served from
 * the {@link ImmutableDb}'s own concurrent indices.
 *
 * <p><b>Asynchronous settling (announce ⊥ settle).</b> {@link #addBlock} links the new block into
 * the volatile fragment, bumps {@link #tipVersion}, signals waiters and <em>returns</em> — it does
 * <em>not</em> perform the settling disk write. A single daemon <em>settler</em> thread drains the
 * beyond-{@code k} backlog into the {@link ImmutableDb} <em>off</em> the instance monitor, in
 * parallel with adoption and serving. So a freshly forged/adopted block is announced to parked
 * ChainSync peers immediately, never waiting on the ~ms append of the block it pushed past {@code
 * k}. Settling is therefore <em>eventually consistent</em>: just after a burst the volatile
 * fragment may transiently hold more than {@code k} blocks until the settler catches up (it runs at
 * disk speed and outpaces the block rate; a high-watermark valve, {@link #MAX_SETTLE_BACKLOG},
 * bounds the heap should a sustained catch-up ever outrun it — it never gates a normal
 * forge/follow).
 *
 * <p><b>The consistency hinge — APPEND-THEN-REMOVE.</b> A settling block leaves the volatile maps
 * <em>only after</em> it is durable in the {@link ImmutableDb}. So every on-chain block is always
 * findable: in the {@link VolatileFragment} until durable, then in {@code immutable} (briefly in
 * <em>both</em>). The unified reads place the durability frontier at {@link
 * ImmutableDb#tipNumber()} — a block at or below it is served from the settled store, strictly
 * above it from the volatile fragment — so the overlap block is served from exactly one side and
 * the cross-store walk never gaps nor duplicates (see {@link #atNumber} and {@link #size}).
 *
 * <p><b>Settling is invisible to consensus.</b> The beyond-{@code k} backlog (blocks not yet on
 * disk) is treated as already-immutable: rollback/reorg refusal is purely <em>depth</em>-based
 * ({@link #rollbackDepthExceedsK}), not fragment-membership-based, so a roll deeper than {@code k}
 * is refused whether or not the settler has physically written those blocks (Ouroboros common
 * prefix). The accepted set of rollback targets is identical to the synchronous version where the
 * fragment was always exactly {@code k}; the async backlog never widens it. Depth is measured from
 * the maximum observed tip, so chained {@code <= k} rollbacks cannot walk back through the backlog
 * either (SECURITY CON-22). A rollback or fork-switch that would clear the whole volatile fragment
 * additionally pauses the settler and drains any in-flight settle first (SECURITY CON-1); an
 * in-fragment rollback truncates only the tail and needs no fence.
 */
public final class ChainDb implements AutoCloseable {

  /**
   * Test seam for the settling disk write. Production is {@code immutable::append} without
   * per-append forcing; durability is supplied separately by the coalesced syncer and the
   * close/flush paths. A test may inject a slow/latched appender to widen the settle window and
   * prove announce-before-settle.
   */
  @FunctionalInterface
  interface SettleAppender {
    void append(long blockNo, long slotNo, byte[] hash, byte[] header, byte[] body);
  }

  /** Test seam for the coalesced durability action. Production is {@code immutable::sync}. */
  @FunctionalInterface
  interface DurabilitySync {
    void sync();
  }

  /**
   * Test seam for {@link #next}'s from-origin cross-store read: invoked between the (empty) settled
   * read and the volatile-front read, so a test can land a whole first-ever settle in exactly the
   * window that used to return the chain's SECOND block as its first. Null in production, and only
   * ever consulted on the from-origin path with an empty settled store.
   */
  private volatile Runnable firstBlockOverlapHookForTest;

  /**
   * Era-aware integrity check for one persisted volatile block. Implementations must bind the
   * claimed block/hash/slot identity to the decoded header and body, and require the decoded
   * previous hash to equal {@code expectedParentHash}. Returning {@code false} (or throwing) drops
   * the entire recovered fragment before it becomes visible. Implementations are trusted node
   * wiring and must not mutate the supplied arrays.
   */
  @FunctionalInterface
  public interface VolatileRecoveryValidator {
    boolean isValid(StoredBlock block, byte[] expectedParentHash);
  }

  /**
   * The adoption seam: told once per block that became part of the current chain, in chain order.
   * Every way a block is adopted reaches it, because every way ends in this store: a forward append
   * ({@link #addBlock} / {@link #addBlockTimed} — the single-peer follower, the settled catch-up
   * stage, the forge) and each new block of a committed fork switch ({@link #switchToFork} / {@link
   * #switchToForkGuarded} — the multi-peer follower, single-peer reorgs, re-anchors). Nothing else
   * calls it: not opening the store or recovering its volatile suffix (the resumed tip is not an
   * adoption — cardano-node's initial chain selection sets no tip metric either), not a refused
   * append, not a refused or failed switch, not a bare rollback, and not the restore of a displaced
   * suffix.
   *
   * <p>"Adopted" means linked into this store, which is store-first: the ledger sinks apply after
   * the store accepted the block. So two error paths count blocks the sinks then reject, where
   * cardano-node (whose chain selection validates first) never reports an invalid block. A block
   * the single-peer follower appends and then fails to apply is counted, then rolled off. A
   * multi-peer candidate whose block the sinks reject is counted when the switch commits, and the
   * restore that puts our own displaced blocks back (ChainDbReorgExecutor.restoreDisplaced, an
   * ordinary guarded switch) counts those displaced blocks again. Both are bounded by the peer
   * disconnect that follows, and the last reported block is our tip again afterwards. Telemetry
   * only; the chain is unaffected.
   *
   * <p>It runs under this store's monitor, so calls arrive in adoption order. On a fork switch it
   * runs after the switched tip is published, so {@link #tip()} already reads the new chain. It
   * must be cheap, must not block, and must not take a lock that is ever held while entering this
   * store. A {@link RuntimeException} it throws is dropped (the first one per installed observer is
   * logged, the rest counted in {@link #adoptionObserverFailures()}): telemetry never changes the
   * chain.
   */
  @FunctionalInterface
  public interface AdoptionObserver {
    void adopted(long blockNo, long slotNo, byte[] hash);
  }

  private static final AdoptionObserver NO_ADOPTION_OBSERVER = (blockNo, slotNo, hash) -> {};

  /**
   * A block extending the chain: its position, hashes, the verbatim ns8 header, and the whole-block
   * bytes (the relay re-serves header and body byte-for-byte).
   */
  public record Block(
      long blockNo, long slotNo, byte[] hash, byte[] prevHash, byte[] header, byte[] body) {
    public Block {
      hash = hash.clone();
      prevHash = prevHash.clone();
      header = header.clone();
      body = body.clone();
    }
  }

  private static final System.Logger LOG = System.getLogger(ChainDb.class.getName());

  /**
   * Upper bound on how far the volatile backlog may outgrow {@code k} before {@link #addBlock}
   * parks the producer to let the settler catch up. A safety valve only: the settler drains at disk
   * speed and outpaces block arrival on the validation-bound follow path, so in normal operation
   * the backlog hovers at ~{@code k} and this never engages. Set far above any single reorg's
   * suffix (which is &lt; {@code k}), so {@code switchToFork}'s bulk re-append never trips it.
   */
  static final int MAX_SETTLE_BACKLOG = 4096;

  /** Cadence of the coalescing durability syncer (ADR-0034): one immutable.sync() per interval. */
  static final long SYNC_INTERVAL_MS = 1000;

  /**
   * Bounded backoff (min/max, doubling) the settler parks for after a settle append throws, before
   * retrying the SAME (still-volatile) front block — LOWLVL-3 (E5). A settle failure must never
   * kill the daemon (that wedges the node); a transient I/O error clears on retry, and a persistent
   * one stays surfaced (a log line ≤ once per {@code MAX} ms) while the node keeps serving rather
   * than silently wedging.
   */
  static final long SETTLE_RETRY_BACKOFF_MIN_MS = 50;

  static final long SETTLE_RETRY_BACKOFF_MAX_MS = 1000;

  /**
   * Close-drain settle retries after the first failure before the drain gives up and records the
   * terminal failure for {@link #close} ({@link #settleLoop}).
   */
  private static final int CLOSE_DRAIN_MAX_RETRIES = 10;

  /**
   * T122: how long the close drain waits for a re-anchor fence straddling {@link #close} to clear
   * before giving up with {@code > k} blocks still volatile. A trusted re-anchor ({@code
   * reanchorPauses > 0}) pauses the settler, so the drain's {@code settleOldestBeyondK} {@code
   * false} then means "paused", not "drained" — the drain waits (bounded by this deadline) instead
   * of breaking early.
   */
  static final long CLOSE_DRAIN_FENCE_WAIT_MS = 10_000;

  /** T122: re-check cadence while the close drain waits on a straddling re-anchor fence. */
  private static final long CLOSE_DRAIN_FENCE_POLL_MS = 20;

  private final ImmutableDb immutable;
  private final int k;

  // The on-disk sidecar for the ≤k volatile fragment (fast-restart RCA part 2). Null ⇒ no
  // persistence: the fragment lives in memory only and is discarded on close (the legacy behaviour;
  // a restart then network-re-follows the last-k window). When set, close() persists the fragment
  // and the constructor reloads it, so a restarted producer resumes at the VOLATILE tip and the
  // follow re-fetches only blocks minted during downtime. Reload is fail-safe: a stale/corrupt/
  // non-anchoring sidecar is discarded (degrading to the network re-follow), never grafted onto a
  // different chain. See VolatileFragmentStore + lode/research/consensus/fast-restart-rca.md.
  private final Path volatileFragmentFile;
  private final VolatileRecoveryValidator volatileRecoveryValidator;

  /**
   * The parent the owner-gated exact chain-extension ADMISSION rule checks the first block against
   * ({@link #addBlockLocked}, {@link #acceptsExtension}, CON-7). Null on the production default
   * posture, where that rule is off (9d98df8a1, e7b06131e). It is admission context only; the
   * position of the store's anchor is {@link #verifiedAnchorParent}.
   */
  private final ChainExtension.Parent bootstrapParent;

  /**
   * The verified snapshot AnnTip (or the origin placeholder) this store's first block extends,
   * whatever the admission posture: the volatile-sidecar recovery anchor and the authoritative
   * position {@link #extensionParent} reports for the anchor of an empty store. Mithril boot stall
   * (2026-11-18): {@code extensionParent} used to read {@link #bootstrapParent}, which the default
   * posture leaves null, so an empty store could not position the snapshot point and the follower's
   * M3 gate (7ef7ec99a) refused every peer. Upstream anchors the chain at the snapshot's annotated
   * tip on every posture (ouroboros-consensus 0ce94ef21: HeaderValidation.hs:186 {@code
   * headerStateTip}; :368-380 {@code validateEnvelope} checks the first header against it).
   */
  private final ChainExtension.Parent verifiedAnchorParent;

  private final boolean enforceExactChainExtensions;

  // The ≤k volatile fragment: the ordered chain plus its by-hash / by-number indices, owned by one
  // type (VolatileFragment) so they can only ever move together, and publishing its shape as an
  // immutable View swapped atomically — the LsmUtxoStore run-list pattern. Every mutation below
  // still happens under `this`, and every fragment read but tip() still takes it; what the type
  // removes is the three-structures-by-hand invariant, and the tip read's dependence on the
  // monitor for a whole-chain (never mid-reorg) answer.
  private final VolatileFragment fragment = new VolatileFragment();

  /**
   * STO14-1: rollback anchors for volatile blocks a {@link #rollbackTo} / {@link #switchToFork}
   * evicted from the fragment. When a follower sat on an evicted block {@code H} at eviction time,
   * the mapped anchor is the chain point the follower must roll back to (the rollback target, or
   * empty when the rollback went back to the origin) — instead of the settled tip, which may sit on
   * a branch the follower never followed once the new branch settles past the fork point. A
   * re-appended block is back on chain, so re-appends drop their entry. Bounded (eldest evicted
   * first); guarded by {@code this} like every other fragment-side mutation.
   */
  private static final int MAX_EVICTED_ROLLBACK_ANCHORS = 4096;

  private final Map<ByteBuffer, Optional<ChainExtension.Parent>> evictedRollbackAnchors =
      new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(
            Map.Entry<ByteBuffer, Optional<ChainExtension.Parent>> eldest) {
          return size() > MAX_EVICTED_ROLLBACK_ANCHORS;
        }
      };

  // How a settled block reaches the immutable store. Production: immutable::append. Guarded only by
  // being final; invoked off the instance monitor by the settler thread.
  private final SettleAppender settleAppender;

  // The single daemon thread that drains the beyond-k backlog into the ImmutableDb off the monitor.
  private final Thread settler;

  // Coalescing durability syncer (ADR-0034): the settler appends fsync=false and flags pendingSync;
  // this daemon issues one immutable.sync() per SYNC_INTERVAL_MS when a settlement is owed, so a
  // burst of settle-appends shares a single force — off the settler/forge threads. Volatile: read
  // and written across the settler, syncer and close() threads.
  private volatile boolean pendingSync;
  private final Object durabilitySyncMonitor = new Object();
  private volatile boolean syncerStop;
  private final Object syncerSleepMonitor = new Object();
  private final DurabilitySync durabilitySync;
  private final long syncIntervalMillis;
  private final Thread syncer;

  // Tip-change event source. A monotone counter, bumped under the instance monitor on every forward
  // append/rollback, lets a reader BLOCK until the chain grows instead of polling: ChainSync serves
  // a forged/followed block to every parked peer the instant it changes, with no poll latency.
  // Written only under `this` (so ++ is a safe single-writer read-modify-write); volatile so the
  // dedicated tip-change waiters below can read it WITHOUT the `this` monitor. `closed` is likewise
  // written once under `this` and read volatile off it.
  private volatile long tipVersion;

  // Successful public appends (addBlock / addBlockTimed), never a fork switch, rollback or
  // re-append. Written only under `this`; volatile so appendCount() reads it lock-free.
  private volatile long appends;
  private volatile boolean closed;
  private volatile RuntimeException storeFailure;

  // The adoption seam (see AdoptionObserver). Set once by node wiring right after construction;
  // volatile so lock-free readers see it.
  private volatile AdoptionObserver adoptionObserver = NO_ADOPTION_OBSERVER;

  // Throws from the installed observer. Written only under `this`; volatile so
  // adoptionObserverFailures() reads it lock-free. The first throw per installed observer is
  // logged, later ones only counted, so a persistently failing observer cannot flood the log
  // during catch-up (thousands of adoptions per second).
  private volatile long adoptionObserverFailures;

  // PERF-15 — a DEDICATED tip-change condition, separate from the `this` monitor. Parked ChainSync
  // responders wait here (awaitTipChange); a forward append/rollback signals it (signalTipChanged),
  // published after the volatile tipVersion bump. This decouples the responder wake herd from the
  // block-adoption/settle monitor: waking responders no longer contends on `this`, and settle /
  // backpressure activity on `this` (whose notifyAll used to wake the whole herd) never touches
  // this
  // condition, so it can no longer spuriously wake a parked responder. Lock order is always
  // this → tipLock (the signalers hold `this`); awaitTipChange takes ONLY tipLock, so no cycle.
  private final ReentrantLock tipLock = new ReentrantLock();
  private final Condition tipChanged = tipLock.newCondition();
  // Monotonic counter bumped under tipLock on every signalTipChanged() — both canonical tip
  // changes and tentative-header pokes — so awaitTipOrPoke wakes reliably with no missed wakeups
  // while leaving canonical tipVersion untouched for drought watchdogs.
  private volatile long tipWakeVersion;

  // #197 (same-class sweep; RCA lode/reports/2026-07-18-197-wedge-birth-rca.md): the settle-
  // progress signal for the two vthread-reachable waits that used to Object.wait on `this` — the
  // addBlock backlog valve (awaitBacklogRoom, on the follow/adoption virtual threads) and the
  // trusted deep re-anchor's settle fence (awaitSettleQuiescent, #183). A virtual thread's
  // Object.wait unmounts only if the JEP 491 preempt-freeze succeeds; the failure fallback parks
  // the CARRIER inside the VM with no ForkJoinPool compensation, so enough simultaneous waiters
  // can capture the whole scheduler (proven live via Mempool.awaitChange). Both waits therefore
  // park on this dedicated lock/condition (LockSupport — the designed virtual-thread yield point),
  // NEVER on the `this` monitor. `settleProgressVersion` is bumped (and the condition signalled)
  // under `settleLock` whenever settle progress could satisfy a waiter's predicate: a settle
  // removal, a rollback that shrinks the fragment, and close(). Waiters capture the version BEFORE
  // re-checking their predicate under `this`, then re-check the version under `settleLock` before
  // parking — the standard missed-wakeup-free pairing (mirrors Mempool.bumpChangeVersion).
  // Lock order: `this` → settleLock (signalers hold `this`); waiters take settleLock only, never
  // while holding `this`, so there is no inversion. The settler's OWN park in settleLoop stays a
  // monitor wait by design: it runs exclusively on the dedicated `chaindb-settler` PLATFORM
  // thread, which JEP 491 pinning cannot affect.
  private final ReentrantLock settleLock = new ReentrantLock();
  private final Condition settleProgressed = settleLock.newCondition();
  private volatile long settleProgressVersion;

  // LOWLVL-3 (E5): true while the settler is mid-settle of the fragment front — set under the
  // monitor at the peek BEFORE the off-monitor append, cleared under the monitor after the
  // (durable)
  // removal. A TRUSTED DEEP re-anchor (rollbackTo/switchToFork with allowDeepRollback) can clear
  // the
  // whole volatile fragment back to the settled tip; doing so WHILE this settle is in flight would
  // durably settle the abandoned fork's front (the #52 hazard) and later throw `out-of-order
  // append`
  // out of the settler, killing it (a silent node wedge). So every fenced re-anchor first waits
  // for this to clear (awaitSettleQuiescent), making the whole peek→append→remove atomic
  // against it. (An in-fragment structural rollback truncates only the tail and needs no
  // fence — SECURITY CON-1.) Written under `this`; volatile so the off-monitor settle fence
  // (#197) reads it without the monitor.
  private volatile boolean settleInFlight;

  /**
   * A close-drain settle failure that survived the bounded close-drain retries ({@link
   * #settleLoop}): the drain stopped with the fragment still past {@code k}. Rethrown by {@link
   * #close} after the stores are shut, so the caller learns the close was not clean.
   */
  private volatile RuntimeException closeDrainFailure;

  /**
   * T122: the close drain stopped while a re-anchor fence still held the settler paused (the fence
   * outlived {@link #CLOSE_DRAIN_FENCE_WAIT_MS}), leaving {@code > k} blocks volatile. Distinct
   * from {@link #closeDrainFailure} (a settle threw): no settle failed, the drain was fenced out.
   * Read by {@link #persistVolatileFragment} so its warning names the fence instead of
   * misattributing the {@code > k} fragment to a settle failure.
   */
  private volatile boolean closeDrainFenced;

  // Count of fenced re-anchors currently PAUSING the settler (rollbackTo / switchToFork past
  // the volatile fragment, between beginReanchor and endReanchor). While > 0 the settler will
  // not START a new settle — it parks in settleLoop. Waiting for the in-flight settle to clear
  // (awaitSettleQuiescent) releases the monitor, and WITHOUT this pause the settler would keep
  // draining the fragment to k, settling the very block the re-anchor is rolling back to out from
  // under it (the re-anchor then finds its target neither in the fragment nor the settled tip and
  // fails — Regression_183). The pause freezes the fragment/settled boundary for the whole
  // re-anchor. A COUNTER, not a flag, so a switchToFork re-anchor's nested rollbackTo re-anchor
  // (and
  // its restore) keep the settler paused across the whole outer switch. Guarded by `this`.
  //
  // <p>SECURITY CON-1: a settled-tip clear takes this fence too, not only trusted-deep
  // re-anchors. An in-fragment structural rollback truncates only the tail and bypasses it.
  private int reanchorPauses;

  // The highest block number ever adopted by this store (SECURITY CON-22). Rollback depth is
  // measured from here rather than from the current mutable tip, so a sequence of back-to-back
  // structural rollbacks — each within k of the momentary tip — cannot walk back through the
  // whole unsettled backlog to the settled tip (an effective depth of k + backlog). Forward
  // progress re-pays the budget: every new tip raises the mark. Guarded by `this`;
  // Long.MIN_VALUE while no block has ever been adopted (depth checks then allow).
  private long maxTipBlockNo = Long.MIN_VALUE;

  public ChainDb(ImmutableDb immutable, int k) {
    this(immutable, k, (SettleAppender) null, (Path) null, null);
  }

  /**
   * Construct a chain store with an authoritative parent for its first block and an owner-gated
   * exact contextual-extension posture. Existing constructors remain default-OFF.
   */
  public ChainDb(
      ImmutableDb immutable,
      int k,
      ChainExtension.Parent bootstrapParent,
      boolean enforceExactChainExtensions) {
    this(
        immutable,
        k,
        null,
        null,
        null,
        immutable::sync,
        SYNC_INTERVAL_MS,
        bootstrapParent,
        enforceExactChainExtensions);
  }

  /**
   * As {@link #ChainDb(ImmutableDb, int)} but persists the ≤{@code k} volatile fragment to {@code
   * volatileFragmentFile}. Recovery deliberately fails closed without the era-aware validator
   * accepted by the four-argument constructor: the sidecar remains available for later integrated
   * recovery, while this constructor discards it and network-refollows the last-k window.
   */
  public ChainDb(ImmutableDb immutable, int k, Path volatileFragmentFile) {
    this(immutable, k, (SettleAppender) null, volatileFragmentFile, null);
  }

  /**
   * As {@link #ChainDb(ImmutableDb, int, Path)}, with the validator required to expose a recovered
   * volatile suffix. The sidecar is still persisted when no validator is supplied to the
   * three-argument constructor, but recovery then fails closed to network re-follow.
   */
  public ChainDb(
      ImmutableDb immutable,
      int k,
      Path volatileFragmentFile,
      VolatileRecoveryValidator volatileRecoveryValidator) {
    this(
        immutable,
        k,
        (SettleAppender) null,
        volatileFragmentFile,
        java.util.Objects.requireNonNull(volatileRecoveryValidator, "volatileRecoveryValidator"));
  }

  /**
   * Production sidecar constructor with the verified snapshot/origin parent available before the
   * sidecar reload. The parent also supplies the owner-gated exact chain-extension context only
   * when {@code enforceExactChainExtensions} is true.
   */
  public ChainDb(
      ImmutableDb immutable,
      int k,
      Path volatileFragmentFile,
      VolatileRecoveryValidator volatileRecoveryValidator,
      ChainExtension.Parent verifiedRecoveryParent,
      boolean enforceExactChainExtensions) {
    this(
        immutable,
        k,
        volatileFragmentFile,
        volatileRecoveryValidator,
        verifiedRecoveryParent,
        enforceExactChainExtensions,
        null);
  }

  /**
   * As above, with the uncaught-exception handler of the two background threads ({@code
   * chaindb-settler}, {@code chaindb-syncer}). Each loop retries a {@link RuntimeException} itself
   * (LOWLVL-3, ADR-0034); anything else ends the thread and reaches {@code backgroundFailure}. The
   * node passes its halt-the-node handler (WS78): without the settler the volatile fragment grows
   * until every {@code addBlock} parks, and without the syncer nothing forces the settled appends.
   * {@code null} keeps the JVM default handler.
   */
  public ChainDb(
      ImmutableDb immutable,
      int k,
      Path volatileFragmentFile,
      VolatileRecoveryValidator volatileRecoveryValidator,
      ChainExtension.Parent verifiedRecoveryParent,
      boolean enforceExactChainExtensions,
      Thread.UncaughtExceptionHandler backgroundFailure) {
    this(
        immutable,
        k,
        null,
        volatileFragmentFile,
        java.util.Objects.requireNonNull(volatileRecoveryValidator, "volatileRecoveryValidator"),
        immutable::sync,
        SYNC_INTERVAL_MS,
        enforceExactChainExtensions ? verifiedRecoveryParent : null,
        java.util.Objects.requireNonNull(verifiedRecoveryParent, "verifiedRecoveryParent"),
        enforceExactChainExtensions,
        backgroundFailure);
  }

  /**
   * Package-private constructor with an injectable {@link SettleAppender} (test seam). A {@code
   * null} appender selects the production {@code immutable::append}. No volatile-fragment sidecar.
   */
  ChainDb(ImmutableDb immutable, int k, SettleAppender settleAppender) {
    this(immutable, k, settleAppender, (Path) null, null);
  }

  /**
   * Package-private test seam: an injectable {@link SettleAppender} on a genesis-bootstrapped
   * store, for tests that need an unsettled fragment deeper than {@code k} (the production
   * settler would otherwise settle it out from under the test — see L1).
   */
  ChainDb(
      ImmutableDb immutable,
      int k,
      SettleAppender settleAppender,
      ChainExtension.Parent bootstrapParent) {
    this(
        immutable,
        k,
        settleAppender,
        null,
        null,
        immutable::sync,
        SYNC_INTERVAL_MS,
        bootstrapParent,
        bootstrapParent,
        false,
        null);
  }

  /** WS78 test seam: the settle and durability seams plus the background-failure handler. */
  ChainDb(
      ImmutableDb immutable,
      int k,
      SettleAppender settleAppender,
      DurabilitySync durabilitySync,
      long syncIntervalMillis,
      Thread.UncaughtExceptionHandler backgroundFailure) {
    this(
        immutable,
        k,
        settleAppender,
        null,
        null,
        durabilitySync,
        syncIntervalMillis,
        null,
        null,
        false,
        backgroundFailure);
  }

  /**
   * Master constructor. A {@code null} {@code settleAppender} selects the production {@code
   * immutable::append}; a {@code null} {@code volatileFragmentFile} disables volatile-fragment
   * persistence (legacy in-memory-only behaviour). The persisted fragment is reloaded FIRST —
   * before the settler/syncer threads start — so the ≤{@code k} fragment is in place,
   * single-threaded, with no concurrent settler or reader; the settler (which only drains blocks
   * beyond {@code k}) then idles over a freshly-reloaded ≤{@code k} fragment. Starting the daemons
   * is the final construction step, after every field is set (so {@code this} is fully built before
   * it is published to them).
   */
  ChainDb(ImmutableDb immutable, int k, SettleAppender settleAppender, Path volatileFragmentFile) {
    this(immutable, k, settleAppender, volatileFragmentFile, null);
  }

  private ChainDb(
      ImmutableDb immutable,
      int k,
      SettleAppender settleAppender,
      Path volatileFragmentFile,
      VolatileRecoveryValidator volatileRecoveryValidator) {
    this(
        immutable,
        k,
        settleAppender,
        volatileFragmentFile,
        volatileRecoveryValidator,
        immutable::sync,
        SYNC_INTERVAL_MS);
  }

  /** Package-private constructor with injectable durability-sync behavior and cadence for tests. */
  ChainDb(
      ImmutableDb immutable,
      int k,
      SettleAppender settleAppender,
      Path volatileFragmentFile,
      DurabilitySync durabilitySync,
      long syncIntervalMillis) {
    this(
        immutable,
        k,
        settleAppender,
        volatileFragmentFile,
        null,
        durabilitySync,
        syncIntervalMillis);
  }

  private ChainDb(
      ImmutableDb immutable,
      int k,
      SettleAppender settleAppender,
      Path volatileFragmentFile,
      VolatileRecoveryValidator volatileRecoveryValidator,
      DurabilitySync durabilitySync,
      long syncIntervalMillis) {
    this(
        immutable,
        k,
        settleAppender,
        volatileFragmentFile,
        volatileRecoveryValidator,
        durabilitySync,
        syncIntervalMillis,
        null,
        false);
  }

  private ChainDb(
      ImmutableDb immutable,
      int k,
      SettleAppender settleAppender,
      Path volatileFragmentFile,
      VolatileRecoveryValidator volatileRecoveryValidator,
      DurabilitySync durabilitySync,
      long syncIntervalMillis,
      ChainExtension.Parent bootstrapParent,
      boolean enforceExactChainExtensions) {
    this(
        immutable,
        k,
        settleAppender,
        volatileFragmentFile,
        volatileRecoveryValidator,
        durabilitySync,
        syncIntervalMillis,
        bootstrapParent,
        bootstrapParent,
        enforceExactChainExtensions,
        null);
  }

  private ChainDb(
      ImmutableDb immutable,
      int k,
      SettleAppender settleAppender,
      Path volatileFragmentFile,
      VolatileRecoveryValidator volatileRecoveryValidator,
      DurabilitySync durabilitySync,
      long syncIntervalMillis,
      ChainExtension.Parent bootstrapParent,
      ChainExtension.Parent verifiedAnchorParent,
      boolean enforceExactChainExtensions,
      Thread.UncaughtExceptionHandler backgroundFailure) {
    if (syncIntervalMillis <= 0) {
      throw new IllegalArgumentException("syncIntervalMillis must be positive");
    }
    if (bootstrapParent != null && bootstrapParent != verifiedAnchorParent) {
      throw new IllegalArgumentException(
          "bootstrapParent must be null or the verified anchor (admission context, not position)");
    }
    if (k < 0) {
      throw new IllegalArgumentException("k must not be negative, was " + k); // AD144
    }
    this.immutable = immutable;
    this.k = k;
    this.volatileFragmentFile = volatileFragmentFile;
    this.volatileRecoveryValidator = volatileRecoveryValidator;
    this.bootstrapParent = bootstrapParent;
    this.verifiedAnchorParent = verifiedAnchorParent;
    this.enforceExactChainExtensions = enforceExactChainExtensions;
    this.durabilitySync = durabilitySync;
    this.syncIntervalMillis = syncIntervalMillis;
    // Production: append the settling (k-deep, already-on-network) block WITHOUT fsync; the
    // coalescing syncer issues the durability force off this thread (ADR-0034). A test may inject a
    // latched appender to widen the settle window.
    this.settleAppender =
        settleAppender != null
            ? settleAppender
            : (bn, sn, h, hd, b) -> immutable.append(bn, sn, h, hd, b, false);
    // Restore the persisted ≤k volatile window (if any) before any thread can touch the fragment.
    reloadVolatileFragment();
    // SECURITY CON-22: seed the high-water mark from the recovered tip (single-threaded here).
    StoredBlock recoveredTip = fragment.liveTip();
    if (recoveredTip != null) {
      maxTipBlockNo = recoveredTip.blockNo();
    } else {
      immutable.tipNumber().ifPresent(n -> maxTipBlockNo = n);
    }
    this.settler =
        Thread.ofPlatform().name("chaindb-settler").daemon(true).unstarted(this::settleLoop);
    this.syncer = Thread.ofPlatform().name("chaindb-syncer").daemon(true).unstarted(this::syncLoop);
    if (backgroundFailure != null) { // WS78: both loops are node-wide
      this.settler.setUncaughtExceptionHandler(backgroundFailure);
      this.syncer.setUncaughtExceptionHandler(backgroundFailure);
    }
    this.settler.start();
    this.syncer.start();
  }

  /** The settled-chain store (exposed for inspection / promotion checks). */
  public ImmutableDb immutable() {
    return immutable;
  }

  /** Package-private observation seam for deterministic syncer shutdown tests. */
  Thread.State syncerStateForTest() {
    return syncer.getState();
  }

  /**
   * Extend the chain with {@code block}. Returns {@code false} (without changing anything) if the
   * block does not link to the current tip. The block is linked into the volatile fragment and the
   * new tip <em>announced</em> immediately; the settling disk write for whatever fell past {@code
   * k} is done asynchronously by the settler thread (announce ⊥ settle), so this never blocks on
   * disk.
   */
  public boolean addBlock(Block block) {
    return addBlockOutcome(block) == AddOutcome.ADDED;
  }

  /** CN193: why {@link #addBlockOutcome} did or did not extend the chain. */
  public enum AddOutcome {
    /** The block extended the chain; the tip advanced. */
    ADDED,
    /**
     * The block is already stored (volatile or settled): nothing changed. Upstream's {@code
     * ChainSel} resolves this as a successful add with the tip unchanged ({@code isMember}).
     */
    ALREADY_PRESENT,
    /** The block does not link to the tip (or fails the extension checks); nothing changed. */
    REJECTED
  }

  /**
   * As {@link #addBlock}, but distinguishes an already-stored block ({@link
   * AddOutcome#ALREADY_PRESENT}) from a genuinely unlinked one ({@link AddOutcome#REJECTED}); the
   * store itself is changed in exactly the same cases as {@code addBlock}.
   */
  public AddOutcome addBlockOutcome(Block block) {
    // Safety valve only; a no-op in normal operation (see MAX_SETTLE_BACKLOG). #197: the park
    // happens OFF the `this` monitor (so it is a plain LockSupport park on a virtual thread and
    // the settler is free to drain meanwhile); the check-then-insert is therefore no longer atomic
    // with the add, which is fine — the cap has always been soft (an interrupted waiter proceeds
    // regardless), and a rare concurrent-adder overshoot of a few blocks is noise against a
    // 4096-block watermark.
    awaitBacklogRoom(null);
    synchronized (this) {
      if (countAppend(addBlockLocked(block), block)) {
        return AddOutcome.ADDED;
      }
      return fragment.byHash(block.hash()) != null || immutable.contains(block.hash())
          ? AddOutcome.ALREADY_PRESENT
          : AddOutcome.REJECTED;
    }
  }

  /**
   * How many blocks the public {@link #addBlock} / {@link #addBlockTimed} appends have linked since
   * this store opened. A fork switch, a rollback or an internal re-append never counts. On the
   * multi-peer producer path network blocks arrive only through the fork-switch methods ({@link
   * #switchToFork}, {@link #switchToForkGuarded}), so this counts the producer's own forges (the
   * ahead-fork forge veto and the partition watch read it to tell "bean forged" from "the network
   * delivered"). Lock-free volatile read.
   */
  public long appendCount() {
    return appends;
  }

  /** Called under {@code this}: count a successful public append and report its adoption. */
  private boolean countAppend(boolean linked, Block block) {
    if (linked) {
      appends++;
      notifyAdopted(block);
    }
    return linked;
  }

  /**
   * Install the {@link AdoptionObserver} (replacing any earlier one); {@code null} removes it. Only
   * adoptions after this call are reported.
   */
  public void adoptionObserver(AdoptionObserver observer) {
    synchronized (this) {
      this.adoptionObserver = observer == null ? NO_ADOPTION_OBSERVER : observer;
      this.adoptionObserverFailures = 0;
    }
  }

  /** How many times the installed {@link AdoptionObserver} has thrown (lock-free read). */
  public long adoptionObserverFailures() {
    return adoptionObserverFailures;
  }

  /** Called under {@code this} once {@code block} is part of the current chain. */
  private void notifyAdopted(Block block) {
    AdoptionObserver observer = adoptionObserver;
    if (observer == NO_ADOPTION_OBSERVER) {
      return;
    }
    try {
      observer.adopted(block.blockNo(), block.slotNo(), block.hash());
    } catch (RuntimeException e) {
      if (adoptionObserverFailures++ == 0) {
        LOG.log(
            System.Logger.Level.WARNING,
            "adoption observer failed (ignored; later failures are only counted, see"
                + " adoptionObserverFailures()): "
                + e);
      }
    }
  }

  /** Index of the backlog-valve wait (ns) in the array filled by {@link #addBlockTimed}. */
  public static final int TIMED_BACKLOG = 0;

  /** Index of the wait to enter the ChainDb monitor (ns). */
  public static final int TIMED_MONITOR = 1;

  /** Index of the time spent inside {@code addBlockLocked} (ns). */
  public static final int TIMED_LOCKED = 2;

  /** Length of the array {@link #addBlockTimed} fills. */
  public static final int TIMED_LEN = 3;

  /**
   * {@link #addBlock} with a stage split for the forge's append telemetry: fills {@code out[}{@link
   * #TIMED_BACKLOG}{@code ]} (the {@code awaitBacklogRoom} valve), {@code out[}{@link
   * #TIMED_MONITOR}{@code ]} (waiting to enter {@code synchronized (this)}) and {@code out[}{@link
   * #TIMED_LOCKED}{@code ]} (inside {@code addBlockLocked}), all in nanoseconds. Same locking and
   * result as {@link #addBlock}; the valve's own monitor entry counts as monitor time. Costs three
   * {@code nanoTime} reads and no allocation. When the monitor wait is long, {@link
   * #monitorHolderDescription()} (read right after) names the slow path that held it.
   */
  public boolean addBlockTimed(Block block, long[] out) {
    long t0 = System.nanoTime();
    String seenEarly = monitorHolderLabel;
    // The valve's size check itself enters the monitor; that wait is booked as monitor time, not
    // backlog time (awaitBacklogRoom adds it into out[TIMED_MONITOR]).
    out[TIMED_MONITOR] = 0L;
    awaitBacklogRoom(out);
    long t1 = System.nanoTime();
    long valveMonitor = out[TIMED_MONITOR];
    // Sample the holder label while still outside, so a long wait is attributable even after the
    // holder has released: the label the waiter last saw is kept in lastContendedHolder.
    String seen = monitorHolderLabel != null ? monitorHolderLabel : seenEarly;
    synchronized (this) {
      long t2 = System.nanoTime();
      try {
        return countAppend(addBlockLocked(block), block);
      } finally {
        long t3 = System.nanoTime();
        out[TIMED_BACKLOG] = Math.max(0L, t1 - t0 - valveMonitor);
        out[TIMED_MONITOR] = valveMonitor + (t2 - t1);
        out[TIMED_LOCKED] = t3 - t2;
        lastContendedHolder = seen;
      }
    }
  }

  /**
   * Best-effort name of the slow path (reorg, rollback, settle) that held the monitor when the last
   * {@link #addBlockTimed} call began waiting for it; {@code null} when it saw none. Diagnostic
   * only.
   */
  public String monitorHolderDescription() {
    return lastContendedHolder;
  }

  /** Label ("method on thread") of the slow path currently holding {@code this}, or null. */
  private volatile String monitorHolderLabel;

  private volatile String lastContendedHolder;

  private void enterSlowPath(String method) {
    monitorHolderLabel = method + " on " + Thread.currentThread().getName();
  }

  private void exitSlowPath() {
    monitorHolderLabel = null;
  }

  /**
   * AD143: system property that turns the empty-store first-block linkage check from count-only
   * (default, admits) into a refusal. Count-first posture: the check is a new rejection of
   * block-carried data and has no clean history scan yet.
   */
  public static final String FIRST_BLOCK_LINKAGE_ENFORCE_PROPERTY =
      "cardano.bean.chaindb.firstBlockLinkage.enforce";

  private static final java.util.concurrent.atomic.LongAdder FIRST_BLOCK_LINKAGE_DISAGREEMENTS =
      new java.util.concurrent.atomic.LongAdder();

  /** AD143: how many first blocks of an empty store did not extend the verified anchor. */
  public static long firstBlockLinkageDisagreements() {
    return FIRST_BLOCK_LINKAGE_DISAGREEMENTS.sum();
  }

  /**
   * AD143: whether the first block of an empty store (no volatile tip, no immutable tip) extends
   * the verified anchor by hash — upstream {@code validateEnvelope} checks the first header against
   * the snapshot AnnTip. Hash only, never block number, so ADR-03's blockNo-succession posture is
   * untouched. A genesis-origin placeholder anchor (empty hash) has nothing to compare and an
   * absent anchor likewise passes. A disagreement is counted; the caller decides whether to refuse.
   * Caller holds {@code this}.
   */
  private boolean firstBlockLinksToAnchor(Block block) {
    if (immutable.tipParent().isPresent()
        || verifiedAnchorParent == null
        || isOriginPlaceholder(verifiedAnchorParent)) {
      return true;
    }
    if (java.util.Arrays.equals(block.prevHash(), verifiedAnchorParent.hash())) {
      return true;
    }
    FIRST_BLOCK_LINKAGE_DISAGREEMENTS.increment();
    return false;
  }

  /**
   * The append body proper; caller holds {@code this}. Split from {@link #addBlock} so the
   * fork-switch re-append ({@link #switchToForkLocked}) can bypass the backlog valve: the valve is
   * a producer-ingress guard, and parking mid-switch (while the settler is deliberately paused and
   * {@code this} is held) could never make progress — the re-append is bounded by the reorg suffix
   * (&lt; {@code k}), far below the watermark, exactly as documented on {@link
   * #MAX_SETTLE_BACKLOG}.
   */
  private boolean addBlockLocked(Block block) {
    requireMutable();
    StoredBlock currentTip = fragment.liveTip();
    ChainExtension.Parent parent =
        currentTip != null ? parentOf(currentTip) : immutable.tipParent().orElse(bootstrapParent);
    if (parent != null
        && !ChainExtension.isExtension(
            parent,
            block.blockNo(),
            block.slotNo(),
            block.prevHash(),
            true,
            enforceExactChainExtensions)) {
      return false;
    }
    if (parent == null && enforceExactChainExtensions) {
      return false; // strict mode never guesses the position of an unknown snapshot anchor
    }
    if (currentTip == null
        && parent == null
        && !firstBlockLinksToAnchor(block)
        && Boolean.getBoolean(FIRST_BLOCK_LINKAGE_ENFORCE_PROPERTY)) {
      return false; // AD143: upstream's always-on first-header envelope check
    }
    // Borrow the Block's arrays into the StoredBlock rather than re-cloning them (PERF-4/5): the
    // Block record already cloned hash/header/body at its own trust boundary (a public-API caller
    // may retain/mutate the originals it passed to `new Block(...)`), so these are private,
    // immutable
    // arrays for this block's lifetime — a second copy here, inside the synchronized announce path,
    // was pure young-gen waste. The StoredBlock never outlives the invariant that Block's arrays
    // are
    // never mutated after construction.
    StoredBlock stored =
        new StoredBlock(
            block.blockNo(), block.slotNo(), block.hash(), block.header(), block.body());
    fragment.append(stored);
    // STO14-1: a re-appended block is back on chain — its eviction anchor no longer applies.
    forgetEvictedRollbackAnchor(stored.hash());
    // SECURITY CON-22: forward progress raises the rollback-depth high-water mark.
    if (block.blockNo() > maxTipBlockNo) {
      maxTipBlockNo = block.blockNo();
    }
    tipVersion++;
    // Wake the settler (in case this push took the fragment past k) and any backpressure waiter on
    // the `this` monitor. NOT settling inline is the whole point: the announce does not wait on the
    // ~ms disk append.
    notifyAll();
    // Announce the new tip to parked ChainSync responders on the DEDICATED condition (PERF-15), not
    // the `this` herd — so responders wake without contending on the block-adoption/settle monitor.
    signalTipChanged();
    return true;
  }

  private static ChainExtension.Parent parentOf(StoredBlock block) {
    return new ChainExtension.Parent(block.blockNo(), block.slotNo(), block.hash());
  }

  /** Whether exact child block-number succession is owner-enabled for this store. */
  public boolean enforcesExactChainExtensions() {
    return enforceExactChainExtensions;
  }

  /** Resolve a stored or configured bootstrap point into authoritative extension context. */
  public Optional<ChainExtension.Parent> extensionParent(byte[] hash) {
    if (hash == null) {
      return Optional.empty();
    }
    StoredBlock v;
    synchronized (this) {
      v = fragment.byHash(hash);
    }
    if (v != null) {
      return Optional.of(parentOf(v));
    }
    Optional<ChainExtension.Parent> settled = immutable.extensionParent(hash);
    if (settled.isPresent()) {
      return settled;
    }
    // The verified anchor positions the snapshot point on every posture; it equals bootstrapParent
    // whenever that is set, and admission (addBlockLocked) still reads only bootstrapParent.
    return verifiedAnchorParent != null
            && java.util.Arrays.equals(verifiedAnchorParent.hash(), hash)
        ? Optional.of(verifiedAnchorParent)
        : Optional.empty();
  }

  /** Read-only preflight used before stateful header validation on the follow path. */
  public boolean acceptsExtension(long blockNo, long slotNo, byte[] prevHash) {
    if (!enforceExactChainExtensions) {
      return true;
    }
    ChainExtension.Parent parent = tipParent().orElse(bootstrapParent);
    return ChainExtension.isExtension(parent, blockNo, slotNo, prevHash, true, true);
  }

  /**
   * Park the producer while the volatile backlog sits above the high-watermark, so the settler can
   * drain. A pure safety valve: it never engages in normal operation (the settler outpaces
   * arrival). Caller must <b>not</b> hold {@code this}.
   *
   * <p>#197: parks on the dedicated {@link #settleProgressed} condition, never in a monitor wait —
   * the producer add runs on the follow/adoption <em>virtual</em> threads, and a virtual thread's
   * {@code Object.wait} pins its carrier whenever the JEP 491 preempt-freeze fails (the birth
   * mechanism of the all-peers ChainSync wedge). Missed-wakeup-free: the progress version is
   * captured before the size check under {@code this}, and re-checked under {@code settleLock}
   * before parking; every settle removal / rollback / close bumps the version under the same lock.
   */
  private void awaitBacklogRoom(long[] monitorWaitOut) {
    while (!closed && storeFailure == null) {
      long progressSeen = settleProgressVersion; // capture BEFORE the predicate check
      long tEnter = monitorWaitOut == null ? 0L : System.nanoTime();
      synchronized (this) {
        if (monitorWaitOut != null) {
          monitorWaitOut[TIMED_MONITOR] += System.nanoTime() - tEnter;
        }
        if (fragment.count() <= (long) k + MAX_SETTLE_BACKLOG) { // AD144: no int overflow
          return;
        }
      }
      settleLock.lock();
      try {
        if (settleProgressVersion == progressSeen && !closed && storeFailure == null) {
          try {
            settleProgressed.await(); // untimed, like the original monitor wait
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return; // proceed; the cap is soft
          }
        }
      } finally {
        settleLock.unlock();
      }
    }
  }

  /**
   * Record settle progress (a settle removal, a fragment-shrinking rollback, or close) and release
   * every waiter parked on {@link #settleProgressed} — the backlog valve and the deep re-anchor's
   * settle fence, which each re-check their own predicate. Callers hold {@code this} (lock order
   * {@code this} → {@code settleLock}, never reversed — the waiters take {@code settleLock} only).
   */
  private void bumpSettleProgress() {
    settleLock.lock();
    try {
      settleProgressVersion++; // volatile write under settleLock: waiters re-check under it
      settleProgressed.signalAll();
    } finally {
      settleLock.unlock();
    }
  }

  /**
   * Monotone version of the tip; changes on every forward append (see {@link #addBlock}). Read it
   * <em>before</em> the chain reader's next-header check, then pass it to {@link #awaitTipChange}
   * so a block that lands in between is not missed.
   */
  public long tipVersion() {
    return tipVersion; // volatile read — no monitor needed (PERF-15)
  }

  /**
   * True once {@link #close()} has run. A reader that holds a ChainSync reply open at the tip (see
   * {@code ChainDbChainReader.awaitNextHeader}) consults this so it bails the instant the store
   * closes instead of re-entering {@link #awaitTipChange} — which, being closed, returns at once,
   * turning the wait into a CPU-bound busy-spin that pins a virtual-thread carrier. Mirrors {@code
   * WindowedChainReader.isClosed()}.
   */
  public boolean isClosed() {
    return closed; // volatile read — no monitor needed (PERF-15)
  }

  /**
   * Block until {@link #tipVersion()} differs from {@code lastSeenVersion} (the chain grew), the db
   * is closed, or {@code timeout} elapses — event-driven, no polling. Makes no guarantee about
   * which of those woke it; the caller re-checks the chain reader's next header. This is the
   * low-latency replacement for a poll loop: the {@code notifyAll} in {@link #addBlock} releases
   * waiters the instant a block is adopted/forged.
   */
  public void awaitTipChange(long lastSeenVersion, java.time.Duration timeout) {
    long deadlineNanos = System.nanoTime() + timeout.toNanos();
    // Park on the DEDICATED tip-change condition, not the instance monitor (PERF-15): a
    // forged/followed block signals this condition alone, so the responder wake does not contend on
    // `this` and settle/backpressure activity on `this` never wakes us. tipVersion/closed are
    // volatile and published before the signal, so this is the textbook missed-wakeup-free
    // condition
    // pairing (the signaller can only run signalAll once we have released tipLock inside
    // awaitNanos).
    tipLock.lock();
    try {
      while (tipVersion == lastSeenVersion && !closed) {
        long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0) {
          return; // timed out
        }
        try {
          tipChanged.awaitNanos(remainingNanos);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          return;
        }
      }
    } finally {
      tipLock.unlock();
    }
  }

  /** Wake every ChainSync responder parked in {@link #awaitTipChange} or {@link #awaitTipOrPoke} (PERF-15). */
  private void signalTipChanged() {
    tipLock.lock();
    try {
      tipWakeVersion++;
      tipChanged.signalAll();
    } finally {
      tipLock.unlock();
    }
  }

  /**
   * Monotonic counter bumped on every canonical tip change <em>and</em> every {@link
   * #pokeTipWaiters()} call. Paired with {@link #awaitTipOrPoke} for missed-wakeup-free waiting
   * across both committed and tentative headers without perturbing canonical {@link #tipVersion()}.
   */
  public long tipWakeVersion() {
    return tipWakeVersion;
  }

  /**
   * Block until {@link #tipWakeVersion()} differs from {@code lastSeenWakeVersion} (a canonical
   * tip change or a {@link #pokeTipWaiters()} call), the db is closed, or {@code timeout} elapses.
   */
  public void awaitTipOrPoke(long lastSeenWakeVersion, java.time.Duration timeout) {
    long deadlineNanos = System.nanoTime() + timeout.toNanos();
    tipLock.lock();
    try {
      while (tipWakeVersion == lastSeenWakeVersion && !closed) {
        long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0) {
          return;
        }
        try {
          tipChanged.awaitNanos(remainingNanos);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          return;
        }
      }
    } finally {
      tipLock.unlock();
    }
  }

  /**
   * P0 tentative-header diffusion pipelining: wake every responder parked in {@link
   * #awaitTipOrPoke} <em>without</em> changing canonical {@link #tipVersion()} — a tentative
   * header was published (or retracted) on top of the current tip, so a parked peer must re-check
   * its reader at once instead of waiting out its liveness slice.
   */
  public void pokeTipWaiters() {
    signalTipChanged();
  }

  // ---- async settler ----------------------------------------------------------------------------

  /**
   * The settler's run loop: wait until the volatile fragment exceeds {@code k}, settle its oldest
   * block, repeat — draining a backlog at disk speed without waiting between blocks. On {@link
   * #close}, drain the whole beyond-{@code k} backlog so it is durable, then exit; the ≤{@code k}
   * fragment is intentionally left volatile (re-folded from the snapshot on restart).
   */
  private void settleLoop() {
    long backoffMs = 0; // grows (bounded) on consecutive settle failures; reset on progress
    while (true) {
      synchronized (this) {
        // Park while there is nothing beyond k to settle OR a trusted deep re-anchor holds the
        // settler paused (reanchorPauses > 0) — the latter keeps the settler from draining the
        // re-anchor's target block out of the fragment while the re-anchor runs (LOWLVL-3 / E5).
        while ((fragment.count() <= k || reanchorPauses > 0) && !closed && storeFailure == null) {
          try {
            wait();
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return;
          }
        }
        if (storeFailure != null) {
          return; // poisoned durability cannot be retried or drained at close
        }
        if (closed) {
          break; // fall through to the close drain below, off the monitor
        }
      }
      // LOWLVL-3 (E5) DEFENSE-IN-DEPTH: never let an appender exception escape and kill this
      // daemon.
      // A dead settler wedges the node — the fragment grows unbounded until every addBlock parks
      // on the backlog high-watermark. Log, back off (bounded), and retry the same front block.
      try {
        settleOldestBeyondK();
        backoffMs = 0; // made progress (or nothing to do) — clear the backoff
      } catch (RuntimeException settleFailed) {
        if (immutable.durabilityFailed()) {
          latchStoreFailure(settleFailed);
          throw settleFailed;
        }
        LOG.log(
            System.Logger.Level.WARNING,
            "chaindb-settler: settle failed (retrying, node stays alive): " + settleFailed);
        backoffMs =
            Math.min(
                backoffMs == 0 ? SETTLE_RETRY_BACKOFF_MIN_MS : backoffMs * 2,
                SETTLE_RETRY_BACKOFF_MAX_MS);
        parkQuietly(backoffMs);
      }
    }
    // Close drain: settle every block past k so it is durable on disk, then the thread exits. A
    // late settle failure here must NOT abort the JVM (this runs on the settler thread) — a
    // transient failure is retried with a bounded backoff, and only a terminal one stops the
    // drain: it is recorded in closeDrainFailure for close() to rethrow, with
    // immutable.close()'s force as the durability backstop.
    //
    // <p>T122: settleOldestBeyondK() returns false both when drained (fragment.count() <= k) AND
    // when paused by a re-anchor fence (reanchorPauses > 0). A fence straddling close() must not
    // end the drain early with > k blocks still volatile: the drain waits for the fence (bounded
    // by CLOSE_DRAIN_FENCE_WAIT_MS), and only warns truthfully if the deadline expires fenced.
    int drainFailures = 0; // consecutive close-drain settle failures; progress clears it
    long drainBackoffMs = 0;
    long fenceDeadlineNanos = System.nanoTime() + CLOSE_DRAIN_FENCE_WAIT_MS * 1_000_000L;
    while (true) {
      try {
        if (!settleOldestBeyondK()) {
          boolean drained;
          boolean fenced;
          synchronized (this) {
            drained = fragment.count() <= k;
            fenced = !drained && reanchorPauses > 0;
          }
          if (drained) {
            break; // drained back to <= k
          }
          if (!fenced) {
            // A tail-truncate (or a fence edge) landed between the settle peek and this check —
            // re-check rather than stop with work remaining.
            parkQuietly(CLOSE_DRAIN_FENCE_POLL_MS);
            continue;
          }
          if (System.nanoTime() >= fenceDeadlineNanos) {
            closeDrainFenced = true;
            LOG.log(
                System.Logger.Level.WARNING,
                "chaindb-settler: close drain stopped while a re-anchor fence still held the"
                    + " settler paused (fragment > k left volatile)");
            break;
          }
          // Paused by a straddling re-anchor fence with work remaining — wait for endReanchor
          // (bounded by the close deadline above), then retry the settle.
          parkQuietly(CLOSE_DRAIN_FENCE_POLL_MS);
          continue;
        }
        drainFailures = 0;
        drainBackoffMs = 0;
      } catch (RuntimeException settleFailed) {
        drainFailures++;
        if (drainFailures > CLOSE_DRAIN_MAX_RETRIES) {
          closeDrainFailure = settleFailed;
          LOG.log(
              System.Logger.Level.WARNING,
              "chaindb-settler: close-drain settle failed terminally (drain stopped): "
                  + settleFailed);
          break;
        }
        LOG.log(
            System.Logger.Level.WARNING,
            "chaindb-settler: close-drain settle failed (retrying): " + settleFailed);
        drainBackoffMs =
            Math.min(
                drainBackoffMs == 0 ? SETTLE_RETRY_BACKOFF_MIN_MS : drainBackoffMs * 2,
                SETTLE_RETRY_BACKOFF_MAX_MS);
        parkQuietly(drainBackoffMs);
      }
    }
  }

  /** Park the settler for {@code millis} on a retry backoff, restoring the interrupt on wakeup. */
  private static void parkQuietly(long millis) {
    if (millis <= 0) {
      return;
    }
    try {
      Thread.sleep(millis);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  /**
   * Settle the oldest volatile block into the immutable store — the APPEND-THEN-REMOVE step, with
   * the disk append done OFF the monitor so it runs in parallel with adoption and serving. Returns
   * {@code false} when there is nothing past {@code k} to settle.
   *
   * <p>Correctness: the append happens before the removal, so the block is readable from {@code
   * immutable} the instant it leaves the fragment — a reader never sees a gap (see {@link
   * #atNumber}). A later coalesced force publishes the separate durable frontier. The settler is
   * the <em>sole</em> remover of the fragment's front: an in-fragment rollback or fork-switch
   * truncates only the tail (it keeps everything at and below its target, including the front),
   * while any whole-fragment clear pauses the settler and drains the in-flight settle first ({@link
   * #beginReanchor}; SECURITY CON-1). So {@code front == oldest} below effectively always holds; it
   * is kept as defence-in-depth.
   *
   * <p><b>Deep re-anchor (LOWLVL-3 / E5).</b> The depth bound does NOT fence a <em>trusted
   * deep</em> re-anchor ({@code allowDeepRollback}), which can clear the whole volatile fragment
   * back to the settled tip. To keep that from clearing the front mid-append, this whole
   * peek→append→remove runs under the {@link #settleInFlight} flag (set here at the peek, cleared
   * in the {@code finally}); a deep re-anchor waits for it to clear ({@link
   * #awaitSettleQuiescent}). The flag is cleared even on an append failure — and the block is
   * removed <em>only</em> on success (APPEND-THEN-REMOVE), so a failed settle leaves the block
   * volatile for the settler to retry.
   */
  private boolean settleOldestBeyondK() {
    StoredBlock oldest;
    synchronized (this) {
      requireHealthy();
      // Nothing beyond k to settle, or a trusted deep re-anchor has the settler paused (do not
      // settle its target block out from under it — closes the race where the settler slips one
      // more
      // settle in between the settleLoop wait-check and here). Both re-checked under the monitor.
      if (fragment.count() <= k || reanchorPauses > 0) {
        return false;
      }
      oldest = fragment.liveFront();
      settleInFlight = true; // fence a trusted deep re-anchor for the whole peek→append→remove
    }
    boolean appended = false;
    try {
      // OFF the monitor: the disk write (fsync=false in production). addBlock, reads and rollbacks
      // proceed unblocked meanwhile.
      settleAppender.append(
          oldest.blockNo(), oldest.slotNo(), oldest.hash(), oldest.header(), oldest.body());
      synchronized (durabilitySyncMonitor) {
        pendingSync = true; // a force is owed; serialized with sync() so the signal cannot be lost
      }
      appended = true;
    } finally {
      synchronized (this) {
        enterSlowPath("settle(remove)");
        // APPEND-THEN-REMOVE: drop the block only after it is readable from immutable. A failed
        // append leaves it in the fragment for retry; the coalesced force advances durability.
        if (appended) {
          fragment.removeSettledFront(oldest);
        }
        // Clear the fence whether or not the append succeeded, then wake a deep re-anchor parked in
        // awaitSettleQuiescent and any backpressure producer — both on the dedicated
        // settle-progress
        // condition (#197), so this can never wake the `this`-monitor herd. A signal on an empty
        // condition is near-free, so no waiter-count gating is needed.
        settleInFlight = false;
        bumpSettleProgress();
        exitSlowPath();
      }
    }
    return true;
  }

  /**
   * Wait until no settle is in flight — the fence a fenced re-anchor takes so it cannot clear the
   * volatile fragment while the settler is mid-append of the front (LOWLVL-3 / E5, SECURITY CON-1
   * for the settled-tip clear). Caller must <b>not</b> hold {@code this} and must have the settler
   * paused ({@code reanchorPauses > 0}) first, so no NEW settle can start once this returns. Bails
   * on {@code close} (and on interrupt, flag restored) so a shutdown never hangs here.
   *
   * <p>#197: parks on the dedicated {@link #settleProgressed} condition — the re-anchor runs on the
   * follow engine's <em>virtual</em> thread (ReorgCoordinator), so it must never enter a monitor
   * wait. No missed wakeup: {@code settleInFlight} is volatile and re-checked under {@code
   * settleLock}, and the settler clears it before signalling under the same lock.
   */
  private boolean awaitSettleQuiescent() {
    settleLock.lock();
    try {
      while (settleInFlight && !closed) {
        settleProgressed.await();
      }
      return !settleInFlight && !closed;
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return false;
    } finally {
      settleLock.unlock();
    }
  }

  /**
   * Enter a fenced re-anchor (a trusted-deep {@code rollbackTo} / {@code switchToFork}, or a
   * structural rollback / switch past the volatile fragment): pause the settler so it cannot settle
   * the re-anchor's target block out of the volatile fragment, THEN wait for any already in-flight
   * settle to finish. On return no settle is in flight and none can start (the pause is visible to
   * the settler's under-{@code this} re-checks before it would set {@code settleInFlight}), so the
   * fragment / settled boundary stays frozen for the whole re-anchor. Balanced by {@link
   * #endReanchor} in a finally. Re-entrant via {@link #reanchorPauses} (a switchToFork re-anchor
   * nests rollbackTo + restore re-anchors) — LOWLVL-3 (E5); the pause is what stops the settler
   * draining PAST the target (Regression_183), and the quiescence wait is what stops a settled-tip
   * clear dropping the fragment's front mid-append (SECURITY CON-1). (An in-fragment structural
   * rollback truncates only the tail and bypasses this fence.) Caller must <b>not</b> hold {@code
   * this} (#197: the quiescence park below runs off the monitor).
   */
  private boolean beginReanchor() {
    synchronized (this) {
      if (closed) {
        return false;
      }
      reanchorPauses++; // stop the settler STARTING a new settle before we wait
    }
    // Drain only the ONE in-flight settle; the settler then parks on the pause
    // (reanchorPauses).
    if (!awaitSettleQuiescent()) {
      synchronized (this) {
        endReanchor();
      }
      return false;
    }
    return true;
  }

  /**
   * Leave a trusted deep re-anchor: un-pause the settler and wake it. Caller holds {@code this}.
   */
  private void endReanchor() {
    reanchorPauses--;
    if (reanchorPauses == 0) {
      notifyAll(); // wake the settler parked in settleLoop's pause wait
    }
  }

  /**
   * Block until the settler has drained the whole beyond-{@code k} backlog — i.e. the volatile
   * fragment is back to ≤{@code k} blocks and no settle is in flight, so everything past {@code k}
   * has been appended to the {@link ImmutableDb} — then force that appended prefix before
   * returning. This is the deterministic durable barrier for tests and graceful operations; it is
   * <em>not</em> on any hot path. Returns promptly once quiescent or the db is closed.
   */
  public void awaitSettled() {
    // fragment.count() <= k AND no settle in flight is the quiescence predicate: the settler
    // appends then removes the over-k block under the monitor (size drops to k) in one step, so
    // size == k with the fence clear means every past-k block is readable from immutable and its
    // pending-force signal is already published. #197: re-poll
    // via Thread.sleep OFF the monitor (same 1 ms cadence as the previous wait(1)) rather than a
    // timed Object.wait — sleep parks through LockSupport, the designed virtual-thread yield point,
    // so a vthread caller can never pin its carrier here.
    while (!closed) {
      boolean quiescent;
      synchronized (this) {
        requireHealthy();
        // The count alone is not the barrier: an in-flight settle has appended but not yet
        // removed its block, so size == k can still hide one unsettled block. Wait for the
        // fence too (SECURITY CON-1: the flag is cleared under this monitor after the removal).
        quiescent = fragment.count() <= k && !settleInFlight;
      }
      if (quiescent) {
        sync(); // force off the instance monitor so adoption never waits for storage latency
        return;
      }
      try {
        Thread.sleep(1); // re-poll: the settler does not signal quiescence (not a hot-path event)
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  /**
   * Issue the owed settlement fsync now, coalescing whatever the settler has appended since the
   * last sync into a single force. Off the forge path; the background {@link #syncLoop} calls this
   * on a cadence, and it is exposed for tests / graceful checkpoints that need a deterministic
   * flush. A no-op when nothing is owed.
   */
  public void sync() {
    try {
      synchronized (durabilitySyncMonitor) {
        requireHealthy();
        if (!pendingSync) {
          return;
        }
        durabilitySync.sync();
        pendingSync = false;
      }
    } catch (RuntimeException failure) {
      if (immutable.durabilityFailed()) {
        // Acquire the adoption monitor only AFTER releasing the durability monitor.
        latchStoreFailure(failure);
      }
      throw failure;
    }
  }

  private void requireHealthy() {
    RuntimeException failure = storeFailure;
    if (failure != null) {
      throw new StorageException("ChainDb durability failed; mutations are disabled", failure);
    }
    if (immutable.durabilityFailed()) {
      throw new StorageException("ChainDb has an unrecoverable fsync failure");
    }
  }

  /** Caller holds the same monitor as close and adoption, including timed and fork appends. */
  private void requireMutable() {
    if (closed) {
      throw new StorageException("ChainDb is closed; mutations are disabled");
    }
    requireHealthy();
  }

  private void latchStoreFailure(RuntimeException failure) {
    synchronized (this) {
      if (storeFailure == null) {
        storeFailure = failure;
      }
      notifyAll();
      bumpSettleProgress();
    }
  }

  /**
   * The coalescing durability daemon (ADR-0034): every {@link #SYNC_INTERVAL_MS} it issues one
   * {@code immutable.sync()} when a settlement is owed — so a burst of settle-appends shares a
   * single force, off the settler/forge threads. A poisoned segment stops the daemon and reaches
   * the node's background failure handler; only failures without lost durability may be retried.
   */
  private void syncLoop() {
    while (awaitSyncInterval()) {
      try {
        sync();
      } catch (RuntimeException forceFailed) {
        if (storeFailure != null || immutable.durabilityFailed()) {
          latchStoreFailure(forceFailed);
          throw forceFailed;
        }
        // A non-durability failure leaves the signal set for the next cycle.
      }
    }
  }

  /**
   * Park until the next durability cadence or until close requests a stop. The predicate and wait
   * share one monitor, so a close notification cannot be lost between checking {@link #syncerStop}
   * and parking. Close never interrupts this thread: an interrupt delivered while {@link
   * java.nio.channels.FileChannel#force(boolean)} is running can close the shared channel on Java
   * interruptible I/O.
   */
  private boolean awaitSyncInterval() {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(syncIntervalMillis);
    synchronized (syncerSleepMonitor) {
      while (!syncerStop) {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
          return true;
        }
        try {
          TimeUnit.NANOSECONDS.timedWait(syncerSleepMonitor, remaining);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          return false;
        }
      }
      return false;
    }
  }

  /**
   * Wake a sleeping syncer and prove it has stopped before its channel owner is closed. Returns
   * whether the caller was interrupted while waiting; the caller restores that flag only after the
   * final channel force. A durability force has no safe cancellation point or meaningful time
   * bound: close must wait for it rather than close the channel underneath it.
   */
  private boolean stopSyncer() {
    synchronized (syncerSleepMonitor) {
      syncerStop = true;
      syncerSleepMonitor.notifyAll();
    }
    return joinUninterruptibly(syncer);
  }

  /**
   * Join a shutdown thread to completion without exposing later channel I/O to caller interrupt.
   */
  private static boolean joinUninterruptibly(Thread thread) {
    boolean interrupted = false;
    while (thread.isAlive()) {
      try {
        thread.join();
      } catch (InterruptedException caught) {
        interrupted = true;
      }
    }
    return interrupted;
  }

  /**
   * Roll the chain back so {@code hash} becomes the tip, dropping every later block. Returns {@code
   * false} if {@code hash} is unknown, or if the roll would exceed {@code k} blocks deep — the
   * Ouroboros common-prefix bound, which is forbidden (rolling into immutable history).
   *
   * <p><b>Depth, not physical settling.</b> The refusal is purely depth-based, so async settling is
   * invisible to it: a block ≥{@code k} deep is logically immutable whether or not the settler has
   * yet written it to disk. With a settle backlog the volatile fragment can hold blocks deeper than
   * {@code k}; a roll to one of those is refused exactly as if it were already settled — the
   * backlog never widens the accepted-target set beyond the synchronous (always-exactly-{@code k})
   * behaviour. Depth is measured from the maximum observed tip (SECURITY CON-22), so chained {@code
   * <= k} steps cannot walk back through the backlog either.
   *
   * <p><b>Settle fence.</b> A rollback to the settled tip pauses the settler and drains any
   * in-flight settle first (SECURITY CON-1), so the whole-fragment clear can never drop the
   * fragment's front mid-append. A rollback to a block still in the volatile fragment truncates
   * only the tail — the settling front is untouched — so it never waits.
   */
  public boolean rollbackTo(byte[] hash) {
    return rollbackTo(hash, false);
  }

  /**
   * As {@link #rollbackTo(byte[])} but, when {@code allowDeepRollback}, bypass the {@code k}
   * depth-bound (#183 LF-2): roll back to a stored (volatile) target even when it is deeper than
   * {@code k} below the tip. This is <b>only</b> for a re-anchor onto an <em>operator-trusted</em>
   * bootstrap/seed peer's authoritative chain — the seed defines canonical, so a {@code >k}
   * divergence means bean is on the wrong fork and must roll back to converge. The target must
   * still be a real stored block (a volatile-fragment block or the settled tip); this never
   * truncates the <em>settled</em> store (an ancestor below the volatile fragment is still
   * unreachable — that needs a full re-sync, not a rollback). Untrusted peers pass {@code false}
   * and keep the long-range-attack defense.
   */
  public boolean rollbackTo(byte[] hash, boolean allowDeepRollback) {
    if (!allowDeepRollback) {
      // Structural fast path, one acquisition: a target still in the volatile fragment truncates
      // only the tail ({@code truncateAfter} keeps the target and everything below it), which can
      // never displace the settling front — so no settle fence is needed and none is taken (a
      // wedged disk must not stall tail-trim rollbacks). The check and the body share this
      // acquisition, so the target cannot settle out from under us in between. (A {@code null}
      // body result is impossible here — the target is in the fragment — but falls through to
      // the fenced path rather than unboxing to an NPE.)
      synchronized (this) {
        if (fragment.byHash(hash) != null) {
          enterSlowPath("rollbackTo(fast)");
          try {
            Boolean fast = rollbackToLocked(hash, false, false);
            if (fast != null) {
              return fast;
            }
          } finally {
            exitSlowPath();
          }
        }
      }
      // Not in the fragment: the settled-tip clear (or a refusal). The clear can displace an
      // in-flight settle (SECURITY CON-1) — take the re-anchor fence below. Pure refusals also
      // pass through the fence; the wait is a no-op when nothing is in flight.
    }
    // A trusted-deep re-anchor — and a structural rollback past the volatile fragment — pauses
    // the settler and waits for any in-flight settle, so its peek→append→remove is never torn
    // AND the settler cannot drain our target block out of the fragment while we run (the pause
    // is what makes the whole re-anchor see a frozen fragment/settled boundary — Regression_183).
    // Un-paused in the finally. #197: the quiescence wait inside beginReanchor parks OFF the
    // monitor (this runs on the follow engine's virtual thread); the pause taken under `this`
    // first keeps the settler from starting a new settle in the gap before the locked body below.
    if (!beginReanchor()) {
      return false;
    }
    try {
      synchronized (this) {
        if (closed) {
          return false;
        }
        enterSlowPath("rollbackTo(fenced)");
        try {
          boolean rolled = Boolean.TRUE.equals(rollbackToLocked(hash, allowDeepRollback, true));
          if (rolled && allowDeepRollback) {
            reseatHighWaterAfterTrustedReanchor();
          }
          return rolled;
        } finally {
          exitSlowPath();
        }
      }
    } finally {
      synchronized (this) {
        endReanchor();
      }
    }
  }

  /**
   * The rollback body proper; caller holds {@code this}. When {@code fenceHeld} is false the caller
   * runs without the re-anchor fence ({@link #beginReanchor}) and the body must not displace a
   * settling front: the settled-tip clear then defers (returns {@code null}) so the caller takes
   * the fence instead. A {@code null} return means "no mutation happened".
   */
  private Boolean rollbackToLocked(byte[] hash, boolean allowDeepRollback, boolean fenceHeld) {
    requireMutable();
    StoredBlock inFragment = fragment.byHash(hash);
    if (inFragment != null) {
      if (!allowDeepRollback && rollbackDepthExceedsK(inFragment.blockNo())) {
        return false; // a beyond-k (logically immutable) fragment block during a settle backlog
      }
      List<StoredBlock> evicted = fragment.suffixAfter(hash);
      Optional<ChainExtension.Parent> anchor = Optional.of(parentOf(inFragment));
      boolean changed = fragment.truncateAfter(hash);
      if (changed) {
        // STO14-1: remember where the evicted suffix intersects the chain before announcing.
        recordEvictedRollbackAnchors(evicted, anchor);
        signalTipRolledBack(); // FOLLOW-13: a pure rollback moved the tip — wake awaitTipChange
      }
      return true;
    }
    // Round 8 item 1: a rollback to Origin (the empty hash) clears the whole volatile fragment
    // back to genesis. Admitted only while nothing is settled — the settled store is never
    // truncated — and only on a genesis-booted store (a snapshot chain is never abandoned to
    // genesis). Like the settled-tip clear below, a clear that could displace an in-flight
    // settle defers to the fenced path (SECURITY CON-1).
    // L1: the k depth bound its fragment and settled-tip siblings apply (measured from block -1,
    // like the switchToFork origin branch below).
    if (hash.length == 0
        && immutable.tipParent().isEmpty()
        && isGenesisBootstrapped()
        && (allowDeepRollback || !rollbackDepthExceedsK(-1))) {
      if (!fenceHeld && settleInFlight) {
        return null; // the clear could drop the settling front — defer to the fenced path
      }
      List<StoredBlock> evicted = fragment.toList();
      boolean changed = fragment.clear();
      if (changed) {
        // STO14-1: the whole volatile fragment was evicted back to the origin.
        recordEvictedRollbackAnchors(evicted, Optional.empty());
        signalTipRolledBack(); // FOLLOW-13: a pure rollback moved the tip — wake awaitTipChange
      }
      return true;
    }
    // Not in the fragment: the only other valid target is the settled tip, and only when it is
    // within k of the maximum observed tip. During a settle backlog the settled tip is itself >k
    // deep, so the same depth bound refuses the whole-fragment clear. A trusted deep re-anchor
    // (allowDeepRollback) may clear the whole volatile fragment back to the settled tip regardless
    // of its depth.
    Optional<ChainExtension.Parent> settledTip = immutable.tipParent();
    if (settledTip.isPresent()
        && java.util.Arrays.equals(settledTip.get().hash(), hash)
        && (allowDeepRollback || !rollbackDepthExceedsK(settledTip.get().blockNo()))) {
      if (!fenceHeld && settleInFlight) {
        return null; // the clear could drop the settling front — defer to the fenced path
      }
      List<StoredBlock> evicted = fragment.toList();
      Optional<ChainExtension.Parent> anchor =
          settledTip.map(t -> new ChainExtension.Parent(t.blockNo(), t.slotNo(), t.hash()));
      boolean changed = fragment.clear();
      if (changed) {
        // STO14-1: the whole volatile fragment was evicted — anchor every block at the settled tip.
        recordEvictedRollbackAnchors(evicted, anchor);
        signalTipRolledBack(); // FOLLOW-13: cleared the volatile fragment back to the settled tip
      }
      return true;
    }
    return false;
  }

  /**
   * Round 8 item 1: whether this store was booted from genesis (its first block's parent is the
   * origin at block -1) — the only posture in which a rollback to Origin is meaningful. A
   * snapshot-booted store never rolls back to origin (that would abandon the snapshot chain).
   *
   * <p>wbfork (major-8 cross-adoption): the anchor position on every posture is {@code
   * verifiedAnchorParent} (the verified snapshot AnnTip, or the origin placeholder on a
   * snapshot-less genesis boot), so the genesis check reads it — not {@code bootstrapParent},
   * which the production constructor nulls whenever the owner-gated admission posture is off.
   * Reading only the admission parent would always answer false in the field even on
   * snapshot-less genesis boots, refusing every Origin-anchored rollback while the round-8
   * tests (whose harnesses set an explicit origin parent) stay green. Admission context
   * stays on {@code bootstrapParent} (deliberately null-gated by 9d98df8a1/e7b06131e, ADR-03).
   *
   * <p>Edge: the placeholder means "no snapshot was given on <i>this</i> boot", not "this store
   * is rooted at genesis" — a snapshot chain restarted without {@code --snapshot-state} before
   * anything settles would also read true. Four things contain it: the volatile-sidecar reload
   * drops a suffix that does not link to the origin, any real snapshot chain sits far above k
   * so the depth bound refuses, the executor's own settled-tip/fallback guard still applies,
   * and the Origin fork's first block must still satisfy exact succession against the anchor
   * (so only a genuine block 0 with an empty prev hash can open it).
   */
  private boolean isGenesisBootstrapped() {
    return isOriginPlaceholder(verifiedAnchorParent);
  }

  private static boolean isOriginPlaceholder(ChainExtension.Parent parent) {
    return parent != null && parent.blockNo() == -1 && parent.hash().length == 0;
  }

  /**
   * STO14-1: record where {@code evicted} blocks (just removed from the fragment by a rollback or
   * fork switch) intersect the chain, so a follower parked on one of them rolls back to the fork
   * point instead of the settled tip. {@code anchor} is the rollback target (empty when the
   * rollback went back to the origin). A deeper rollback also lowers every previously recorded
   * anchor still above it — a follower evicted earlier intersects no deeper than the new target.
   * Re-appends drop their entry via {@link #forgetEvictedRollbackAnchor}. Caller holds {@code
   * this}.
   */
  private void recordEvictedRollbackAnchors(
      List<StoredBlock> evicted, Optional<ChainExtension.Parent> anchor) {
    Optional<ChainExtension.Parent> stored =
        anchor.map(p -> new ChainExtension.Parent(p.blockNo(), p.slotNo(), p.hash()));
    for (Map.Entry<ByteBuffer, Optional<ChainExtension.Parent>> e :
        evictedRollbackAnchors.entrySet()) {
      Optional<ChainExtension.Parent> existing = e.getValue();
      if (existing.isPresent()
          && (anchor.isEmpty() || existing.get().blockNo() > anchor.get().blockNo())) {
        e.setValue(stored);
      }
    }
    for (StoredBlock b : evicted) {
      evictedRollbackAnchors.put(ByteBuffer.wrap(b.hash()), stored);
    }
  }

  /**
   * STO14-1: a re-appended block is back on chain — its eviction anchor, if any, no longer applies.
   * Caller holds {@code this}.
   */
  private void forgetEvictedRollbackAnchor(byte[] hash) {
    // The anchor map is empty on the overwhelmingly common path: skip the wrap (and the lookup)
    // when there is nothing to forget.
    if (!evictedRollbackAnchors.isEmpty()) {
      evictedRollbackAnchors.remove(ByteBuffer.wrap(hash));
    }
  }

  /**
   * STO14-1: the rollback anchor recorded for the evicted volatile block {@code evictedHash}, if
   * any: the outer empty means "no anchor recorded" (never evicted, or re-appended since), the
   * inner empty means "roll back to the origin". The returned parent's hash array is a private
   * copy.
   */
  public synchronized Optional<Optional<ChainExtension.Parent>> rollbackAnchorFor(
      byte[] evictedHash) {
    if (evictedHash == null) {
      return Optional.empty();
    }
    Optional<ChainExtension.Parent> anchor =
        evictedRollbackAnchors.get(ByteBuffer.wrap(evictedHash));
    if (anchor == null) {
      return Optional.empty();
    }
    return Optional.of(
        anchor.map(p -> new ChainExtension.Parent(p.blockNo(), p.slotNo(), p.hash())));
  }

  /**
   * FOLLOW-13: a rollback moved the tip <em>without a subsequent append</em> (e.g. the {@code
   * ReorgCoordinator} mid-apply-failure recovery, which rolls chain+sinks back and rethrows). Bump
   * {@link #tipVersion} and wake {@link #awaitTipChange} waiters so a parked ChainSync responder
   * emits the RollBackward at once, instead of stalling until the next append or its poll timeout.
   * Mirrors the {@code addBlock} tip-changed signal; caller holds {@code this}.
   */
  private void signalTipRolledBack() {
    tipVersion++;
    notifyAll(); // wake the settler parked in settleLoop, preserving prior behaviour
    bumpSettleProgress(); // #197: a rollback shrinks the fragment — re-check the backlog valve
    signalTipChanged(); // and the dedicated condition, so responders emit the RollBackward at once
  }

  /**
   * Whether rolling the chain back to {@code targetBlockNo} would drop more than {@code k} blocks —
   * i.e. exceed the Ouroboros common-prefix bound. Depth is measured from the MAXIMUM OBSERVED tip
   * ({@link #maxTipBlockNo}), not the current mutable tip (SECURITY CON-22): measuring from the
   * momentary tip lets back-to-back {@code <= k} rollbacks walk all the way back through the whole
   * unsettled backlog to the settled tip (an effective depth of {@code k + backlog}). The mark only
   * moves on forward progress, so a single reorg within {@code k} of the high-water mark is
   * unaffected — only chained walks that abandon more than {@code k} blocks of announced history
   * are refused. Caller holds {@code this}.
   */
  private boolean rollbackDepthExceedsK(long targetBlockNo) {
    if (maxTipBlockNo == Long.MIN_VALUE) {
      return false; // no block ever adopted: nothing to roll back past
    }
    return maxTipBlockNo - targetBlockNo > k;
  }

  /**
   * The Ouroboros common-prefix rollback capacity configured for this store. Fork buffers use this
   * read-only value to refuse an already-too-deep competing branch before retaining its bodies;
   * {@link #switchToFork} remains the authoritative, atomic check at commit time.
   */
  public int maxRollbackDepth() {
    return k;
  }

  /**
   * Round-2 C (SIGINT discriminator): the volatile fragment depth right now — the settler's backlog
   * source (blocks past {@code k} still awaiting settle). A lock-free atomic snapshot ({@link
   * VolatileFragment#view}), so the shutdown hook logs it without taking the instance monitor
   * (which a long fold may hold). Pair with {@link #tip}, {@link #monitorHolderDescription} and
   * the durable tip to tell the checkpoint phase from the close phase on a slow stop.
   */
  public int volatileDepth() {
    return fragment.view().size();
  }

  /**
   * HC62 follow-up: after a TRUSTED deep re-anchor ({@code allowDeepRollback}, #183/#184b) has
   * committed, re-seat the CON-22 high-water mark on the new tip when the re-anchor went more than
   * {@code k} below it. The old mark belonged to the chain the operator-trusted seed just told us
   * was the wrong fork; left in place, every later rollback was measured from it until the chain
   * grew back past it — the store refused honest {@code <= k} rollbacks on the adopted chain, and
   * the ChainSync guard (which shares this mark) banned the peers that sent them. A re-anchor that
   * stayed within {@code k} of the mark keeps it, so a trusted shallow switch cannot reopen the
   * chained-walk window CON-22 closes. Caller holds {@code this}.
   */
  private void reseatHighWaterAfterTrustedReanchor() {
    long tipNo = tip().map(StoredBlock::blockNo).orElse(Long.MIN_VALUE);
    if (tipNo != Long.MIN_VALUE && maxTipBlockNo != Long.MIN_VALUE && maxTipBlockNo - tipNo > k) {
      maxTipBlockNo = tipNo;
    }
  }

  /**
   * HC62: the highest block number this store has ever adopted ({@link #maxTipBlockNo}, the CON-22
   * high-water mark the authoritative rollback gate measures depth from), or {@code
   * Long.MIN_VALUE} if none. Callers that pre-screen a rollback (the ChainSync deep-rollback guard)
   * use it so their verdict matches this store's instead of measuring from the momentary tip.
   */
  public synchronized long highWaterBlockNo() {
    return maxTipBlockNo;
  }

  /**
   * Atomically replace the volatile suffix after {@code commonAncestorHash} with the alternative
   * branch {@code newBlocks} (the storage half of a reorg). The ChainDb stays a single linear chain
   * — competing branches live header-only outside it; a switch re-applies the chosen branch's
   * already-fetched bodies (Stage C). Returns {@code false} (changing nothing) when the switch is
   * refused.
   *
   * <p>Refused when:
   *
   * <ul>
   *   <li>the ancestor is not a valid rollback target — i.e. it is neither in the volatile fragment
   *       nor the settled tip. A settled-but-not-tip ancestor means a rollback deeper than {@code
   *       k} (a fork past the immutable chain), which honest Praos never requires — the caller
   *       should suspect the peer.
   *   <li>the branch does not link: {@code newBlocks[0]} must extend the ancestor and each
   *       subsequent block its predecessor. Linkage is validated <em>before</em> any mutation, so a
   *       malformed branch leaves the chain untouched (never truncated).
   * </ul>
   *
   * <p>As defence-in-depth against an unexpected failure mid-apply (e.g. an I/O error settling a
   * shared-prefix block), the displaced suffix is snapshotted and restored on any exception, so a
   * failed switch never leaves a truncated chain.
   */
  public boolean switchToFork(byte[] commonAncestorHash, List<Block> newBlocks) {
    return switchToFork(commonAncestorHash, newBlocks, false);
  }

  /**
   * As {@link #switchToFork(byte[], List)} but, when {@code allowDeepRollback}, bypass the {@code
   * k} depth-bound so a reorg may fork <em>deeper than k</em> below the tip (#183 LF-2). This is
   * <b>only</b> for re-anchoring onto an <em>operator-trusted</em> bootstrap/seed peer's
   * authoritative chain: the seed defines canonical, so a {@code >k} divergence means bean adopted
   * the wrong fork and must roll back to converge (banning the seed instead wedges the node). Every
   * other safety check is preserved — the common ancestor must still be a real stored block (this
   * never fabricates history or truncates the settled store below the volatile fragment) and the
   * branch must still link. Untrusted callers use the 2-arg form ({@code allowDeepRollback=false})
   * and keep the long-range-attack defense.
   */
  public boolean switchToFork(
      byte[] commonAncestorHash, List<Block> newBlocks, boolean allowDeepRollback) {
    return switchToForkReporting(commonAncestorHash, newBlocks, allowDeepRollback).switched();
  }

  /** Outcome of a fork switch, including whether an applied switch displaced any stored blocks. */
  public enum ForkSwitch {
    REFUSED,
    APPLIED,
    APPLIED_DISPLACING_BLOCKS;

    public boolean switched() {
      return this != REFUSED;
    }
  }

  /**
   * As {@link #switchToFork(byte[], List, boolean)}, with displacement reported from the suffix
   * saved for restoration under the same store monitor as the switch.
   */
  public ForkSwitch switchToForkReporting(
      byte[] commonAncestorHash, List<Block> newBlocks, boolean allowDeepRollback) {
    if (!allowDeepRollback) {
      // Structural fast path, one acquisition: an ancestor still in the volatile fragment rolls
      // back via a tail-trim ({@code truncateAfter}), which can never displace the settling
      // front — so no settle fence is needed and none is taken. The check and the body share this
      // acquisition, so the ancestor cannot settle out from under us in between. (A {@code null}
      // body result is impossible here — the ancestor is in the fragment — but falls through to
      // the fenced path.)
      synchronized (this) {
        if (fragment.byHash(commonAncestorHash) != null) {
          enterSlowPath("switchToFork(fast)");
          try {
            ForkSwitch fast = switchToForkLocked(commonAncestorHash, newBlocks, false, false);
            if (fast != null) {
              return fast;
            }
          } finally {
            exitSlowPath();
          }
        }
      }
      // Ancestor past the volatile fragment (the settled-tip switch, a refusal, or bootstrap):
      // the settled-tip clear can displace an in-flight settle (SECURITY CON-1) — take the
      // re-anchor fence below. Pure refusals also pass through the fence; the wait is a no-op
      // when nothing is in flight.
    }
    // A trusted-deep re-anchor — and a structural switch past the volatile fragment — pauses
    // the settler and drains the in-flight settle, so neither its decision inputs nor its mutation
    // (nor the nested rollbackTo / restore) can be torn by, or drained past, a concurrent settle
    // (LOWLVL-3 / E5, and SECURITY CON-1 for the unfenced settled-tip clear). The pause spans the
    // WHOLE switch (including the nested rollbackTo below), un-paused in the finally — a counter,
    // so those nested re-anchors keep it held. #197: the quiescence wait parks off the monitor
    // (see rollbackTo); the settler pause is taken under `this` first, so no new settle can slip
    // in before the locked switch body.
    if (!beginReanchor()) {
      return ForkSwitch.REFUSED;
    }
    try {
      synchronized (this) {
        if (closed) {
          return ForkSwitch.REFUSED;
        }
        enterSlowPath("switchToFork(fenced)");
        try {
          ForkSwitch result =
              switchToForkLocked(commonAncestorHash, newBlocks, allowDeepRollback, true);
          if (result == null) {
            return ForkSwitch.REFUSED;
          }
          if (result.switched() && allowDeepRollback) {
            reseatHighWaterAfterTrustedReanchor();
          }
          return result;
        } finally {
          exitSlowPath();
        }
      }
    } finally {
      synchronized (this) {
        endReanchor();
      }
    }
  }

  /**
   * What {@link #switchToForkGuarded} did: whether the guard aborted before anything mutated, the
   * displaced suffix snapshotted atomically with the switch, and whether the switch was applied. On
   * {@code guardAborted} {@code switched} is false and {@code displaced} is empty.
   */
  public record GuardedFork(boolean guardAborted, boolean switched, List<StoredBlock> displaced) {}

  /**
   * CON-17 / E21: {@link #switchToFork} with a commit guard and a displaced-suffix probe evaluated
   * atomically with the switch, in ONE {@code synchronized (this)} section. A racing local forge
   * appends under the same monitor, so it lands strictly before the guard (the guard sees the new
   * tip and aborts) or strictly after the switch, never between guard and switch.
   *
   * <p>The caller must NOT hold this monitor. On the fenced path (ancestor past the volatile
   * fragment, or {@code allowDeepRollback}) the settle fence is taken first and OFF the monitor,
   * exactly as in {@link #switchToFork}: {@code beginReanchor} parks on {@code settleLock} while
   * the settler clears {@code settleInFlight} only under {@code this}, so a caller that held the
   * monitor across the fence would deadlock with the settler. This is why the guard cannot be a
   * {@code synchronized (chainDb)} block around {@code switchToFork} in the caller.
   *
   * <p>{@code guard} and {@code probe} run while this monitor is held and must be short and must
   * not take locks ordered before it. The monitor holder is labelled {@code switchToForkGuarded} so
   * a long wait names this section.
   */
  public GuardedFork switchToForkGuarded(
      byte[] commonAncestorHash,
      List<Block> newBlocks,
      boolean allowDeepRollback,
      java.util.function.BooleanSupplier guard,
      java.util.function.Supplier<List<StoredBlock>> probe) {
    if (!allowDeepRollback) {
      synchronized (this) {
        if (fragment.byHash(commonAncestorHash) != null) {
          enterSlowPath("switchToForkGuarded");
          try {
            if (!guard.getAsBoolean()) {
              return new GuardedFork(true, false, List.of());
            }
            List<StoredBlock> displaced = probe.get();
            ForkSwitch fast = switchToForkLocked(commonAncestorHash, newBlocks, false, false);
            if (fast != null) {
              return new GuardedFork(false, fast.switched(), displaced);
            }
          } finally {
            exitSlowPath();
          }
        }
      }
    }
    // Fenced path: fence first, off the monitor (see the method doc), then guard + probe + switch
    // in one section.
    if (!beginReanchor()) {
      return new GuardedFork(false, false, List.of());
    }
    try {
      synchronized (this) {
        if (closed) {
          return new GuardedFork(false, false, List.of());
        }
        enterSlowPath("switchToForkGuarded");
        try {
          if (!guard.getAsBoolean()) {
            return new GuardedFork(true, false, List.of());
          }
          List<StoredBlock> displaced = probe.get();
          ForkSwitch result =
              switchToForkLocked(commonAncestorHash, newBlocks, allowDeepRollback, true);
          boolean switched = result != null && result.switched();
          if (switched && allowDeepRollback) {
            reseatHighWaterAfterTrustedReanchor();
          }
          return new GuardedFork(false, switched, displaced);
        } finally {
          exitSlowPath();
        }
      }
    } finally {
      synchronized (this) {
        endReanchor();
      }
    }
  }

  /**
   * The fork-switch body proper; caller holds {@code this} (and, when fenced, has the settler
   * paused for the whole switch via {@link #beginReanchor}). Nested rollbacks call {@link
   * #rollbackToLocked} directly rather than {@link #rollbackTo} so they run under the already-held
   * pause instead of re-entering it. A {@code null} return means "no mutation happened, take the
   * fenced path instead".
   */
  private ForkSwitch switchToForkLocked(
      byte[] commonAncestorHash,
      List<Block> newBlocks,
      boolean allowDeepRollback,
      boolean fenceHeld) {
    requireMutable();
    // One publication for the whole switch (rollback + N appends, and the restore on the failure
    // path): a lock-free tip reader must see the pre-switch chain or the post-switch chain, never
    // the chain part-way through a reorg. Balanced in the finally below.
    ForkSwitch result;
    fragment.beginBulk();
    try {
      result = switchToForkBody(commonAncestorHash, newBlocks, allowDeepRollback, fenceHeld);
    } finally {
      fragment.endBulk();
    }
    if (result != null && result.switched()) {
      // The switch is committed and its tip published (endBulk above): report each new block,
      // oldest first (the adoption seam), still under the monitor so reports stay in chain order.
      // A refused, deferred or failed switch reports nothing.
      for (Block b : newBlocks) {
        notifyAdopted(b);
      }
    }
    return result;
  }

  /**
   * The switch proper, run inside {@link VolatileFragment#beginBulk}'s single-publication scope.
   */
  private ForkSwitch switchToForkBody(
      byte[] commonAncestorHash,
      List<Block> newBlocks,
      boolean allowDeepRollback,
      boolean fenceHeld) {
    // Bootstrap: an empty chain store (a fresh start from a snapshot) has no stored block to anchor
    // to — the ancestor is the chain's anchor point (e.g. the snapshot point), and the branch is
    // the
    // initial chain extending it. There is nothing to roll back; addBlock accepts the first block
    // (no tip to link against) and the linkage pre-check below ties it to the named ancestor.
    boolean empty = fragment.count() == 0 && immutable.tipParent().isEmpty();

    // Otherwise the ancestor must be a valid rollback target: on our chain AND within k of the
    // maximum observed tip. A deeper ancestor is a >k reorg — refuse. The depth bound is purely
    // positional, so async settling is invisible to it: during a settle backlog the fragment can
    // hold blocks deeper than k, and an ancestor among those is refused exactly as if it were
    // settled (the backlog never widens the accepted-ancestor set — SECURITY CON-22). The
    // settled-tip edge is admitted only when the settled tip is itself within k of the high-water
    // mark. (A settled-tip switch runs under the re-anchor fence — SECURITY CON-1 — while an
    // in-fragment switch truncates only the tail and needs no fence.)
    StoredBlock ancestorInFragment = fragment.byHash(commonAncestorHash);
    boolean ancestorInVolatile =
        ancestorInFragment != null
            && (allowDeepRollback || !rollbackDepthExceedsK(ancestorInFragment.blockNo()));
    boolean ancestorIsSettledTip =
        ancestorInFragment == null
            && immutable
                .tipParent()
                .map(
                    t ->
                        java.util.Arrays.equals(t.hash(), commonAncestorHash)
                            && (allowDeepRollback || !rollbackDepthExceedsK(t.blockNo())))
                .orElse(false);
    // Round 8 item 1: the Origin anchor (the empty hash) is a valid rollback target while
    // nothing is settled and the store was genesis-booted — two 1-block forks from genesis
    // converge by rolling our own unsettled blocks back to origin. The depth bound above is
    // positional, so it still refuses an origin reorg past k; once anything settles (or on a
    // snapshot-booted store) the historical refusal stands.
    boolean ancestorIsOrigin =
        !empty
            && commonAncestorHash.length == 0
            && immutable.tipParent().isEmpty()
            && isGenesisBootstrapped()
            && (allowDeepRollback || !rollbackDepthExceedsK(-1));
    if (!empty && !ancestorInVolatile && !ancestorIsSettledTip && !ancestorIsOrigin) {
      return ForkSwitch.REFUSED;
    }

    // Validate the whole branch through the same contextual extension predicate used by normal
    // forward adoption BEFORE mutating, so a malformed branch is a pure no-op.
    ChainExtension.Parent expectedParent =
        ancestorInFragment != null
            ? parentOf(ancestorInFragment)
            : ancestorIsSettledTip
                ? immutable.tipParent().orElse(null)
                : ancestorIsOrigin ? verifiedAnchorParent : bootstrapParent;
    if (expectedParent == null && enforceExactChainExtensions) {
      return ForkSwitch.REFUSED;
    }
    if (empty
        && expectedParent != null
        && !java.util.Arrays.equals(expectedParent.hash(), commonAncestorHash)) {
      return ForkSwitch.REFUSED;
    }
    for (Block b : newBlocks) {
      // CON-7: exact succession wherever the parent is positioned (in particular the first
      // block off a positioned bootstrap/snapshot parent), so an inflated `blockNo` adopted from
      // a peer branch can neither win fork choice nor commit. Single-header appends
      // (`addBlockLocked`) deliberately keep the owner-gated legacy posture pinned by ADR-03
      // (`defaultOffPreservesLegacyHeightAcceptance`); the null-parent shape (no bootstrap
      // configured) keeps its prevHash-chaining check below, unchanged.
      boolean requireExact =
          enforceExactChainExtensions || (expectedParent != null && expectedParent.positioned());
      if (expectedParent != null
          && !ChainExtension.isExtension(
              expectedParent, b.blockNo(), b.slotNo(), b.prevHash(), true, requireExact)) {
        return ForkSwitch.REFUSED;
      }
      if (expectedParent == null && !java.util.Arrays.equals(b.prevHash(), commonAncestorHash)) {
        return ForkSwitch.REFUSED;
      }
      expectedParent = new ChainExtension.Parent(b.blockNo(), b.slotNo(), b.hash());
    }

    // Snapshot the displaced suffix (the volatile blocks after the ancestor, in order) for restore.
    // From Origin everything we hold is displaced.
    List<StoredBlock> displaced =
        empty
            ? List.of()
            : ancestorIsOrigin
                ? fragment.toList()
                : suffixAfter(commonAncestorHash, ancestorIsSettledTip);

    long originalMaxTipBlockNo = maxTipBlockNo;
    try {
      Boolean rolled =
          empty ? Boolean.TRUE : rollbackToLocked(commonAncestorHash, allowDeepRollback, fenceHeld);
      if (rolled == null) {
        // Unfenced and the clear would race an in-flight settle — no mutation happened; defer to
        // the fenced path (SECURITY CON-1).
        return null;
      }
      if (!rolled) {
        // The depth bound refused the roll (unreachable after the ancestor check above, but never
        // re-append onto a chain that was NOT rolled back). rollbackTo refusing means it mutated
        // nothing, so the chain is already intact — no restore needed.
        return ForkSwitch.REFUSED;
      }
      Runnable midSwitchHook = midSwitchHookForTest;
      if (midSwitchHook != null) {
        midSwitchHook.run(); // test seam: a throw here exercises the restore below
      }
      for (Block b : newBlocks) {
        // addBlockLocked, not addBlock: the re-append must never park on the backlog valve — the
        // suffix is < k (far below the watermark) and, on the deep path, the settler is paused, so
        // a valve park here could never drain (see addBlockLocked's javadoc).
        if (!addBlockLocked(b)) {
          // Unreachable after the linkage pre-check, but guard rather than corrupt the chain.
          throw new IllegalStateException("validated fork block unexpectedly failed to link");
        }
      }
      return displaced.isEmpty() ? ForkSwitch.APPLIED : ForkSwitch.APPLIED_DISPLACING_BLOCKS;
    } catch (RuntimeException failure) {
      restoreVolatileSuffix(commonAncestorHash, displaced);
      maxTipBlockNo = originalMaxTipBlockNo;
      // Recovery must finish even if the async syncer poisoned mutation admission mid-switch.
      if (storeFailure != null || immutable.durabilityFailed()) {
        throw failure;
      }
      return ForkSwitch.REFUSED;
    }
  }

  /** The volatile blocks strictly after {@code ancestorHash}, oldest-first. */
  private List<StoredBlock> suffixAfter(byte[] ancestorHash, boolean ancestorIsSettledTip) {
    // The whole volatile fragment is displaced when the ancestor is the settled tip.
    return ancestorIsSettledTip ? fragment.toList() : fragment.suffixAfter(ancestorHash);
  }

  /** Restore captured state under the switch lock, independently of mutation admission. */
  private void restoreVolatileSuffix(byte[] ancestorHash, List<StoredBlock> suffix) {
    // The ancestor was validated before the switch. Do not call rollbackToLocked here: an
    // asynchronous fsync failure must disable new mutations, not prevent undoing this one.
    StoredBlock ancestor = fragment.byHash(ancestorHash);
    List<StoredBlock> evicted =
        ancestor != null ? fragment.suffixAfter(ancestorHash) : fragment.toList();
    Optional<ChainExtension.Parent> anchor =
        ancestor != null ? Optional.of(parentOf(ancestor)) : immutable.tipParent();
    boolean changed =
        ancestor != null ? fragment.truncateAfter(ancestorHash) : fragment.clear();
    if (changed) {
      recordEvictedRollbackAnchors(evicted, anchor);
      signalTipRolledBack();
    }
    for (StoredBlock sb : suffix) {
      fragment.append(sb);
      // STO14-1: a restored block is back on chain — its eviction anchor no longer applies.
      forgetEvictedRollbackAnchor(sb.hash());
    }
    if (!suffix.isEmpty()) {
      // HIGH-09: the direct re-append above (not addBlockLocked) does not signal. Without this, a
      // ChainSync responder woken by this method's rollback would emit a RollBackward to
      // the ancestor and never learn the tip was restored until the next real block. Signal the
      // restored tip so responders re-advertise it (mirrors rollbackToLocked / addBlockLocked).
      tipVersion++;
      bumpSettleProgress();
      signalTipChanged();
    }
  }

  // STOR-6 + async settle: the read methods hold the instance monitor ONLY for the in-memory
  // volatile-fragment lookup, then do the settled-chain read on the lock-free ImmutableDb OUTSIDE
  // the monitor — so a query's disk I/O never blocks block adoption.
  //
  // tip() is the exception: it takes NO lock, reading the fragment's atomically-swapped immutable
  // View. It is the most-read method in the node (the forge path, the late-forge spin, every
  // fork-choice comparison, every HistoryRetention tick) and the monitor bought it nothing — the
  // tip moves again the moment the monitor is released, so blocking never yielded a fresher answer,
  // only contention with block adoption and the settler. What DOES matter is that the tip is never
  // observed part-way through a chain change, and that is now structural rather than incidental:
  // the View is one immutable triple, and a fork switch publishes exactly one of them (the
  // VolatileFragment bulk barrier) instead of one per re-appended block. The remaining fragment
  // reads keep the monitor precisely because a reorg must stay atomic to them too.
  //
  // Correctness across the (now ASYNC) settle boundary still rests on APPEND-THEN-REMOVE: the
  // settler appends a block to the ImmutableDb BEFORE removing it from the fragment, so a fragment
  // miss is always covered by an immutable hit, never a gap. During the brief window a settling
  // block lives in BOTH stores, the number-keyed reads place the live immutable frontier at
  // immutable.tipNumber(): at/below it the settled store is
  // authoritative, strictly above it the volatile fragment is — so the overlap block is served from
  // exactly one side (never double-counted, never skipped). The point lookups
  // (tip/get/findIntersect)
  // serve the same bytes from either side, so they stay fragment-first (memory before disk).
  //
  // The three COMPOSITE reads — size(), firstSlot(), holdsGenesis() — hold the monitor across BOTH
  // halves: each pairs a settled-store read with a fragment read and must not straddle a concurrent
  // settle (see their own javadoc). Every writer holds `this`, so the monitor freezes the pair.

  /**
   * The current chain tip across both stores. Lock-free: the volatile tip comes from one immutable
   * {@link VolatileFragment.View}, so the forge path, the late-forge spin and every parked
   * ChainSync responder read it without ever queueing behind block adoption or a settle.
   */
  public Optional<StoredBlock> tip() {
    StoredBlock t = fragment.view().tip();
    return t != null ? Optional.of(t) : immutable.tip();
  }

  /**
   * The current chain tip's position and hash across both stores, resolved from the volatile view
   * or the settled store's in-memory tip entry without reading any segment bytes (IF-BFPRE-3).
   */
  public Optional<ChainExtension.Parent> tipParent() {
    StoredBlock t = fragment.view().tip();
    return t != null ? Optional.of(parentOf(t)) : immutable.tipParent();
  }

  /**
   * The <b>durable settled</b> tip: the newest immutable block covered by a completed force, or
   * empty when no settled block is durable yet. Callers that must checkpoint a durable,
   * reorg-immune point (the #78 Praos nonce checkpoint) key off this rather than {@link #tip()} —
   * the volatile tip can still roll back.
   */
  public Optional<StoredBlock> settledTip() {
    return immutable.durableTip();
  }

  /** Look a block up by header hash in either store. */
  public Optional<StoredBlock> get(byte[] hash) {
    HashKey key = new HashKey(hash);
    StoredBlock v;
    synchronized (this) {
      v = fragment.byHash(key);
    }
    return v != null ? Optional.of(v) : immutable.get(key);
  }

  /**
   * Whether a block with header hash {@code hash} is present in either store, resolved from the
   * in-memory indices alone without reading any segment bytes (Z-BFPREBODY).
   */
  public boolean contains(byte[] hash) {
    if (hash == null) {
      return false;
    }
    HashKey key = new HashKey(hash);
    synchronized (this) {
      if (fragment.byHash(key) != null) {
        return true;
      }
    }
    return immutable.contains(key);
  }

  /**
   * Look a block header up by header hash in either store, reading only header bytes from disk when
   * settled (Z-BFPREBODY).
   */
  public Optional<ImmutableDb.StoredHeader> getHeader(byte[] hash) {
    if (hash == null) {
      return Optional.empty();
    }
    HashKey key = new HashKey(hash);
    StoredBlock v;
    synchronized (this) {
      v = fragment.byHash(key);
    }
    return v != null ? Optional.of(headerOf(v)) : immutable.getHeader(key);
  }

  private static ImmutableDb.StoredHeader headerOf(StoredBlock b) {
    return new ImmutableDb.StoredHeader(b.blockNo(), b.slotNo(), b.hash(), b.header());
  }

  /**
   * The stored body size of the block with header hash {@code hash}, resolved from the in-memory
   * indices alone — the volatile fragment (already resident) then the settled store's heap index
   * ({@link ImmutableDb#bodySize}) — <b>without reading any block body from disk</b> (N-BFPRE, the
   * same index-only discipline as {@link #blockNumberOf}).
   *
   * <p>Same recent-first membership as {@link #get}, so it agrees with {@code get(hash).map(b ->
   * b.body().length)} on which block a hash names, at zero I/O. This is what lets BlockFetch's
   * range preflight charge a batch against its byte budget without materialising every body an
   * unauthenticated peer named.
   */
  public java.util.OptionalLong bodySize(byte[] hash) {
    HashKey key = new HashKey(hash);
    StoredBlock v;
    synchronized (this) {
      v = fragment.byHash(key);
    }
    return v != null ? java.util.OptionalLong.of(v.body().length) : immutable.bodySize(key);
  }

  /**
   * The block after {@code afterHash} (or the first block when {@code afterHash} is {@code null}),
   * spanning the volatile/immutable boundary.
   */
  public Optional<StoredBlock> next(byte[] afterHash) {
    if (afterHash == null) {
      Optional<StoredBlock> first = immutable.next(null);
      if (first.isPresent()) {
        return first; // the settled store always holds the earliest retained block
      }
      firstBlockOverlapHookForTest();
      StoredBlock front;
      synchronized (this) {
        front = fragment.liveFront();
      }
      // The settled store was empty when we sampled it. During the FIRST-EVER settle a concurrent
      // settler can, in that gap, append the chain's first block AND remove it from the fragment —
      // leaving `front` pointing at the SECOND block. Returning that would hand a from-origin
      // ChainSync peer a block whose prevHash it cannot resolve. APPEND-THEN-REMOVE means the block
      // that left the fragment is already in the settled store, so re-consult it (the same overlap
      // handling as {@link #atNumber}); the extra index read costs nothing on the empty-store path
      // this branch is for, and the non-empty case above never reaches it.
      Optional<StoredBlock> settledFirst = immutable.next(null);
      return settledFirst.isPresent() ? settledFirst : Optional.ofNullable(front);
    }
    // STO14-2: resolve the volatile successor under a single acquisition. Resolving afterHash's
    // number and then reading the successor in two separate acquisitions lets a concurrent
    // switchToFork pair afterHash on the old branch with the new branch's block at fromNo + 1.
    // A settled afterHash (not in the fragment) keeps the old two-step path: settled blocks are
    // never displaced by a switch, so their successor is well-defined. Number resolution stays
    // index-only — never materialise a body just to learn a number (PERF-6).
    java.util.Objects.requireNonNull(afterHash, "afterHash");
    HashKey key = new HashKey(afterHash);
    long nextImmutableNo;
    synchronized (this) {
      StoredBlock v = fragment.byHash(key);
      if (v != null) {
        long nextNo = v.blockNo() + 1;
        long immutableTip = immutable.tipNumberOrElse(Long.MIN_VALUE);
        if (nextNo > immutableTip) {
          return Optional.ofNullable(fragment.byNumber(nextNo));
        }
        nextImmutableNo = nextNo;
      } else {
        nextImmutableNo = Long.MIN_VALUE;
      }
    }
    if (nextImmutableNo != Long.MIN_VALUE) {
      return atNumber(nextImmutableNo);
    }
    java.util.OptionalLong fromNo = immutable.blockNo(key);
    if (fromNo.isEmpty()) {
      return Optional.empty();
    }
    return atNumber(fromNo.getAsLong() + 1);
  }

  /**
   * The block header after {@code afterHash} (or the first block header when {@code afterHash} is
   * {@code null}), spanning the volatile/immutable boundary with the same first-block settle
   * overlap recheck as {@link #next} while reading only header bytes from disk (Z-BFPREBODY).
   */
  public Optional<ImmutableDb.StoredHeader> nextHeader(byte[] afterHash) {
    if (afterHash == null) {
      Optional<ImmutableDb.StoredHeader> first = immutable.nextHeader(null);
      if (first.isPresent()) {
        return first;
      }
      firstBlockOverlapHookForTest();
      StoredBlock front;
      synchronized (this) {
        front = fragment.liveFront();
      }
      Optional<ImmutableDb.StoredHeader> settledFirst = immutable.nextHeader(null);
      return settledFirst.isPresent()
          ? settledFirst
          : Optional.ofNullable(front).map(ChainDb::headerOf);
    }
    java.util.Objects.requireNonNull(afterHash, "afterHash");
    HashKey key = new HashKey(afterHash);
    long nextImmutableNo;
    synchronized (this) {
      StoredBlock v = fragment.byHash(key);
      if (v != null) {
        long nextNo = v.blockNo() + 1;
        long immutableTip = immutable.tipNumberOrElse(Long.MIN_VALUE);
        if (nextNo > immutableTip) {
          return Optional.ofNullable(fragment.byNumber(nextNo)).map(ChainDb::headerOf);
        }
        nextImmutableNo = nextNo;
      } else {
        nextImmutableNo = Long.MIN_VALUE;
      }
    }
    if (nextImmutableNo != Long.MIN_VALUE) {
      return atNumberHeader(nextImmutableNo);
    }
    java.util.OptionalLong fromNo = immutable.blockNo(key);
    if (fromNo.isEmpty()) {
      return Optional.empty();
    }
    return atNumberHeader(fromNo.getAsLong() + 1);
  }

  /**
   * Test seam: run between a fork switch's rollback and its re-append, so a throw exercises the
   * displaced-suffix restore. Null (no-op) in production.
   */
  private volatile Runnable midSwitchHookForTest;

  /** Install (or clear, with {@code null}) the {@link #midSwitchHookForTest} seam. */
  void setMidSwitchHookForTest(Runnable hook) {
    this.midSwitchHookForTest = hook;
  }

  /** Install (or clear, with {@code null}) the {@link #firstBlockOverlapHookForTest} seam. */
  void setFirstBlockOverlapHookForTest(Runnable hook) {
    this.firstBlockOverlapHookForTest = hook;
  }

  private void firstBlockOverlapHookForTest() {
    Runnable hook = firstBlockOverlapHookForTest;
    if (hook != null) {
      hook.run();
    }
  }

  /**
   * The chain number of the block with header hash {@code hash}, resolved from the in-memory
   * indices alone — the volatile fragment's by-hash index then the settled store's heap index
   * ({@link ImmutableDb#blockNo}) — <em>without</em> reading any block body from disk (PERF-6).
   * Same recent-first membership as {@link #get}, so it agrees with {@code get(hash).map(blockNo)}
   * on which block a hash names, at zero I/O.
   */
  private long blockNumberOf(byte[] hash) {
    HashKey key = new HashKey(hash);
    StoredBlock v;
    synchronized (this) {
      v = fragment.byHash(key);
    }
    return v != null ? v.blockNo() : immutable.blockNoOrElse(key, Long.MIN_VALUE);
  }

  /**
   * Up to {@code max} checkpoints for a ChainSync {@code MsgFindIntersect}, newest first: the tip
   * plus ancestors at exponentially growing offsets back from it (0, 1, 2, 4, 8, …), spanning the
   * volatile/immutable boundary. Offering this list — rather than the tip alone — lets a peer
   * locate the deepest <em>common</em> ancestor even when our tip is on a losing fork (e.g. a block
   * we forged that lost the height race): a single-point intersect returns {@code
   * IntersectNotFound} for an off-chain tip and the follow then wedges, re-offering the same dead
   * tip forever; the spaced list re-anchors on the shared block so the longer chain can be fetched
   * and adopted. The exponential spacing keeps the list short (~log₂ of the fork depth) while still
   * reaching the full {@code k}-deep volatile fragment. Empty when the chain is empty. (Read
   * pattern matches {@link #next}: not globally synchronised, so a concurrent {@code addBlock} may
   * make a deep checkpoint marginally stale — harmless for a best-effort intersect hint.)
   */
  public List<StoredBlock> recentCheckpoints(int max) {
    StoredBlock tip = tip().orElse(null);
    if (tip == null || max <= 0) {
      return List.of();
    }
    List<StoredBlock> checkpoints = new ArrayList<>(max);
    long tipNo = tip.blockNo();
    long offset = 0;
    while (checkpoints.size() < max && tipNo - offset >= 0) {
      Optional<StoredBlock> at = atNumber(tipNo - offset);
      if (at.isEmpty()) {
        break; // walked past the earliest retained block (snapshot-bootstrapped start / genesis)
      }
      checkpoints.add(at.get());
      offset = offset == 0 ? 1 : offset * 2; // 0,1,2,4,8,… exponentially-spaced ancestors
    }
    return checkpoints;
  }

  /**
   * Up to {@code max} checkpoint parents for a ChainSync {@code MsgFindIntersect}, newest first:
   * the tip plus ancestors at exponentially growing offsets back from it (0, 1, 2, 4, 8, …),
   * spanning the volatile/immutable boundary. The index-only counterpart of {@link
   * #recentCheckpoints}: positions and hashes are resolved from the in-memory indices alone — the
   * volatile fragment's by-number index then the settled store's heap index ({@link
   * ImmutableDb#atNumberParent}) — without materialising any block body, so building the intersect
   * offer costs zero disk body reads. Empty when the chain is empty.
   */
  public synchronized List<ChainExtension.Parent> recentCheckpointParents(int max) {
    Optional<ChainExtension.Parent> tip = tipParent();
    if (tip.isEmpty() || max <= 0) {
      return List.of();
    }
    List<ChainExtension.Parent> checkpoints = new ArrayList<>(max);
    long tipNo = tip.get().blockNo();
    long offset = 0;
    while (checkpoints.size() < max && tipNo - offset >= 0) {
      Optional<ChainExtension.Parent> at = atNumberParent(tipNo - offset);
      if (at.isEmpty()) {
        break; // walked past the earliest retained block (snapshot-bootstrapped start / genesis)
      }
      checkpoints.add(at.get());
      offset = offset == 0 ? 1 : offset * 2; // 0,1,2,4,8,… exponentially-spaced ancestors
    }
    return checkpoints;
  }

  /**
   * The header hashes of the newest {@code max} blocks of the current chain, newest first (fewer
   * when the chain holds fewer). Upstream's {@code take n . AF.toNewestFirst <$> getCurrentChain},
   * used for the rc-2026w47 Leios vote window. Unlike upstream's volatile-only fragment it walks
   * into the settled store, so with a short volatile fragment it can name up to {@code max} blocks
   * where upstream names fewer (wider, never narrower). Index-only, like {@link
   * #recentCheckpointParents}: no block body is read. Under the monitor, so the list is one chain,
   * never a mix of two sides of a concurrent switch.
   */
  public synchronized List<byte[]> newestHashes(int max) {
    Optional<ChainExtension.Parent> tip = tipParent();
    if (tip.isEmpty() || max <= 0) {
      return List.of();
    }
    List<byte[]> hashes = new ArrayList<>(max);
    long tipNo = tip.get().blockNo();
    for (long n = tipNo; hashes.size() < max && n >= 0; n--) {
      Optional<ChainExtension.Parent> at = atNumberParent(n);
      if (at.isEmpty()) {
        break; // walked past the earliest retained block (snapshot-bootstrapped start / genesis)
      }
      hashes.add(at.get().hash());
    }
    return hashes;
  }

  /**
   * The chain position and hash at chain number {@code blockNo} across both stores, resolved from
   * the in-memory indices alone with the same frontier rule as {@link #atNumber}. Caller holds the
   * monitor (like every other fragment-side read here).
   */
  private Optional<ChainExtension.Parent> atNumberParent(long blockNo) {
    long immutableTip = immutable.tipNumberOrElse(Long.MIN_VALUE);
    if (blockNo <= immutableTip) {
      return immutable.atNumberParent(blockNo);
    }
    StoredBlock v = fragment.byNumber(blockNo);
    return v != null ? Optional.of(parentOf(v)) : immutable.atNumberParent(blockNo);
  }

  /**
   * The latest of {@code candidates} present on our chain — the best intersection. Each candidate
   * is resolved from the index alone ({@link #blockNumberOf}); no block body is materialised
   * (PERF-6), so a peer (re)connect's find-intersect over up to ~16 checkpoints costs zero disk
   * body reads instead of one full block read per candidate. The returned bytes are the winning
   * candidate itself — byte-identical to the stored block's hash it matched.
   */
  public Optional<byte[]> findIntersect(List<byte[]> candidates) {
    byte[] bestHash = null;
    long bestNo = Long.MIN_VALUE;
    for (byte[] candidate : candidates) {
      long no = blockNumberOf(candidate);
      if (no != Long.MIN_VALUE && (bestHash == null || no > bestNo)) {
        bestNo = no;
        bestHash = candidate;
      }
    }
    return Optional.ofNullable(bestHash);
  }

  /**
   * Total blocks across both stores. Counts only volatile blocks strictly above the live immutable
   * tip, so a block transiently present in BOTH stores mid-settle (APPEND-THEN-REMOVE) is counted
   * once — exact at every point in a settle, not just at quiescence.
   *
   * <p>Exactness under a concurrent settle needs the settled count and the frontier to describe the
   * <em>same</em> immutable state, and the fragment scan the same instant: else the settler
   * (append-then-remove, off this monitor) can, between separate samples, land a block in the count
   * while it is still in the fragment above a stale frontier — a +1. So we hold {@code this}
   * (freezing the fragment and the settler's removal) and take a consistent {@code [count,
   * frontier]} snapshot via {@link ImmutableDb#countAndTip()} — a block the settler has appended is
   * then either at/below the frontier (deduped) or still purely volatile, never both. The two
   * fragment reads below stay inside the monitor for exactly that reason: every writer holds {@code
   * this}, so the overlap scan and the length describe one instant.
   */
  public long size() {
    synchronized (this) {
      long[] snap = immutable.countAndTip(); // consistent (count, frontier) — same immutable state
      long immSize = snap[0];
      long immutableTip = snap[1];
      long overlap = fragment.countAtOrBelow(immutableTip);
      return immSize + (fragment.count() - overlap);
    }
  }

  /** The slot of the oldest retained block across both stores, or empty when empty (ADR-0020). */
  public synchronized java.util.OptionalLong firstSlot() {
    if (immutable.size() > 0) {
      return immutable.firstSlot();
    }
    // Synchronized deliberately: the settled-size test and the fragment-front read must not
    // straddle a settle, or the first-ever settle would make this report the SECOND block's slot.
    StoredBlock first = fragment.liveFront();
    return first == null
        ? java.util.OptionalLong.empty()
        : java.util.OptionalLong.of(first.slotNo());
  }

  /**
   * The oldest retained block across both stores, or empty when empty. The chain-density trace
   * needs its number (the fragment's {@code firstBlock}). Mirrors {@link #firstSlot}: the
   * settled store first, the live fragment front otherwise, with the same non-straddling
   * guarantee. A pruned-away settled head resolves through the fragment front instead of
   * reporting empty — the oldest RETAINED block is what the density fragment starts at.
   */
  public synchronized java.util.Optional<StoredBlock> firstBlock() {
    if (immutable.size() > 0) {
      java.util.OptionalLong n = immutable.firstNumber();
      if (n.isPresent()) {
        java.util.Optional<StoredBlock> first = immutable.atNumber(n.getAsLong());
        if (first.isPresent()) {
          return first;
        }
      }
    }
    return java.util.Optional.ofNullable(fragment.liveFront());
  }

  /**
   * The store's chain anchor — the point the retained chain is anchored at (the snapshot or
   * recovery point on a bootstrapped store). Empty on a from-genesis store, whose anchor is the
   * origin. The chain-density trace reads the anchor slot from this (genesis ⇒ 0).
   */
  public java.util.Optional<ChainExtension.Parent> storeAnchor() {
    return java.util.Optional.ofNullable(verifiedAnchorParent);
  }

  /**
   * True when the oldest block we hold is block 0, so the origin is a valid intersection to serve
   * from. The chain's first block lives in the settled store once anything has settled, otherwise
   * in the volatile fragment (ADR-0020 §4 — the relay origin-intersect fix reads this).
   */
  public synchronized boolean holdsGenesis() {
    if (immutable.size() > 0) {
      return immutable.holdsGenesis();
    }
    // Synchronized for the same non-straddling reason as firstSlot().
    StoredBlock first = fragment.liveFront();
    return first != null && first.blockNo() == 0;
  }

  /**
   * Prune settled blocks older than {@code horizonSlot}, returning the number removed. Only the
   * settled store is touched; the volatile (rollback-able) fragment is always retained (ADR-0020).
   */
  public long pruneBelow(long horizonSlot) {
    // MEDIUM-10: hold the instance monitor across the settled-store prune so a concurrent reader's
    // cross-store view cannot observe a half-applied segment drop. The this->immutable lock order
    // is safe: readers release `this` before touching immutable, and the settler acquires
    // immutable off the monitor, so there is no cycle.
    synchronized (this) {
      return immutable.pruneBelow(horizonSlot);
    }
  }

  /**
   * Signal shutdown, drain the settler, then close the settled store. {@code closed} + {@code
   * notifyAll} release any ChainSync server parked in {@link #awaitTipChange}, any producer parked
   * on the backlog valve, and the settler. The settler then settles the whole beyond-{@code k}
   * backlog (so it is durable) and exits; we {@code join} it BEFORE closing the {@link ImmutableDb}
   * — it may be mid-append off the monitor, and closing the store under it would crash.
   *
   * <p>The remaining ≤{@code k} volatile fragment is then <b>persisted to the sidecar</b> (when one
   * was configured — fast-restart RCA part 2), so the next open resumes the chain store at the
   * VOLATILE (pre-restart) tip instead of re-following the last-{@code k} window from the network.
   * With no sidecar it stays in memory only and is discarded (the legacy behaviour). The persist
   * runs after the settler join — the fragment is then stable at ≤{@code k} and no thread mutates
   * it — and before {@code immutable.close()} (it reads the settled tip as the fragment's anchor).
   *
   * <p>Not {@code synchronized}: it sets the flag under the monitor, then joins the settler OUTSIDE
   * it — the settler needs the monitor to drain, so holding it across the join would deadlock.
   */
  @Override
  public void close() {
    // Clear a pre-existing caller interrupt before any force-capable file operation. Interrupts
    // observed while joining are remembered (not reasserted) until every channel is closed.
    boolean interrupted = Thread.interrupted();
    synchronized (this) {
      closed = true;
      notifyAll(); // release the settler parked on `this`
      bumpSettleProgress(); // #197: and the backlog / deep re-anchor waiters on their condition
    }
    signalTipChanged(); // and any ChainSync responder parked on the dedicated tip-change condition
    try {
      interrupted |= joinUninterruptibly(settler);
      interrupted |= Thread.interrupted();
      // Persist the settled-down ≤k volatile window for the next restart (no-op without a
      // sidecar). The settler is dead and the follow stopped, so the fragment is quiescent; the
      // immutable store is still open, so its tip (the fragment's anchor) is readable.
      persistVolatileFragment();
      // Stop the coalescing syncer before closing the store — it must not force a closing channel.
      // immutable.close() force-syncs, persisting any settle-appends not yet synced (the backstop).
      interrupted |= stopSyncer();
      interrupted |= Thread.interrupted();
      immutable.close();
      // The close drain gave up with the fragment still past k: the stores are shut, so surface
      // the terminal failure now rather than reporting a clean close.
      if (closeDrainFailure != null) {
        throw closeDrainFailure;
      }
    } finally {
      boolean interruptedDuringClose = Thread.interrupted();
      if (interrupted || interruptedDuringClose) {
        Thread.currentThread().interrupt();
      }
    }
  }

  /**
   * The block at chain number {@code blockNo} across both stores, gapless across the async-settle
   * overlap. The live immutable tip ({@link ImmutableDb#tipNumber()}) is the frontier: at or below
   * it the settled store holds the canonical copy (so an overlap block is served from immutable,
   * never double-served); strictly above it the volatile fragment is authoritative. A volatile miss
   * above the frontier means the block settled since we sampled the tip, in which case
   * APPEND-THEN-REMOVE guarantees the immutable read below finds it — no gap.
   *
   * <p>Public (#116): the contiguous-number counterpart of {@link #next}, for an in-order forward
   * scan of the whole local chain (e.g. the from-genesis CertState rebuild) at one read per block.
   */
  public Optional<StoredBlock> atNumber(long blockNo) {
    long immutableTip = immutable.tipNumberOrElse(Long.MIN_VALUE); // lock-free; no disk
    if (blockNo <= immutableTip) {
      return immutable.atNumber(blockNo);
    }
    StoredBlock v;
    synchronized (this) {
      v = fragment.byNumber(blockNo);
    }
    return v != null ? Optional.of(v) : immutable.atNumber(blockNo);
  }

  /**
   * The block header at chain number {@code blockNo} across both stores, gapless across the
   * async-settle overlap with the same frontier rule as {@link #atNumber} while reading only header
   * bytes from disk (Z-BFPREBODY).
   */
  public Optional<ImmutableDb.StoredHeader> atNumberHeader(long blockNo) {
    long immutableTip = immutable.tipNumberOrElse(Long.MIN_VALUE); // lock-free; no disk
    if (blockNo <= immutableTip) {
      return immutable.atNumberHeader(blockNo);
    }
    StoredBlock v;
    synchronized (this) {
      v = fragment.byNumber(blockNo);
    }
    return v != null ? Optional.of(headerOf(v)) : immutable.atNumberHeader(blockNo);
  }

  // ---- volatile-fragment persistence (fast-restart RCA part 2)
  // -----------------------------------

  /**
   * Reload the persisted ≤{@code k} volatile fragment into the {@link VolatileFragment} on open, so
   * a restart resumes at the VOLATILE (pre-restart) tip and the follow re-fetches only blocks
   * minted during downtime. Called once, single-threaded, from the constructor before the
   * settler/syncer start.
   *
   * <p><b>Fail-safe.</b> The fragment is grafted onto the settled chain <em>only</em> when it is
   * self-consistent AND anchors exactly onto the current settled tip, or onto the verified
   * snapshot/origin parent while the settled store is empty:
   *
   * <ul>
   *   <li>the sidecar's {@code anchorHash} must equal the live settled tip's hash, or the verified
   *       bootstrap parent's hash when the settled store is empty — a mismatch means a wiped,
   *       swapped, or advanced store, so the fragment belongs to a different chain and is
   *       discarded;
   *   <li>the fragment's first block number must be {@code anchor.blockNo + 1}, and each subsequent
   *       block must be contiguous — a gap means a truncated/misordered file;
   *   <li>the fragment must be ≤{@code k} (the settler never leaves more than {@code k} volatile).
   * </ul>
   *
   * On any failure the fragment is left empty — the node degrades to the prior network re-follow of
   * the last-{@code k} window (a slower restart, never a wrong chain). A reorg that happened during
   * downtime is NOT reconciled here; the follow's findIntersect + reorg reconciliation heals it
   * from the reloaded tip exactly as it would from any resumed tip (the settled tip stays the reorg
   * floor). The sidecar is intentionally left on disk: a bad read is idempotently ignored, and the
   * next clean close rewrites it.
   */
  private void reloadVolatileFragment() {
    if (volatileFragmentFile == null) {
      return;
    }
    Optional<VolatileFragmentStore.Loaded> loaded =
        VolatileFragmentStore.readSalvaging(volatileFragmentFile, k); // CN70: keeps a valid prefix
    if (loaded.isEmpty()) {
      return; // absent, wrong-format, or corrupt sidecar — nothing to resume (network re-follow)
    }
    List<StoredBlock> blocks = new ArrayList<>(loaded.get().blocks());
    if (blocks.isEmpty()) {
      return; // the fragment was empty at close (nothing volatile to resume)
    }
    ChainExtension.Parent recoveryParent = immutable.tipParent().orElse(verifiedAnchorParent);
    byte[] recoveryParentHash =
        recoveryParent == null ? new byte[0] : recoveryParent.hash().clone();
    if (!java.util.Arrays.equals(loaded.get().anchorHash(), recoveryParentHash)) {
      LOG.log(
          System.Logger.Level.WARNING,
          "↻ fast-restart: volatile-fragment sidecar does not anchor onto the settled or verified"
              + " bootstrap parent (stale/swapped store) — discarding it; the last-k window will"
              + " be re-followed from the network");
      return;
    }
    if (volatileRecoveryValidator == null) {
      LOG.log(
          System.Logger.Level.WARNING,
          "↻ fast-restart: volatile-fragment recovery has no era-aware integrity validator —"
              + " discarding it; the last-k window will be re-followed from the network");
      return;
    }
    if (recoveryParent != null && recoveryParent.blockNo() == Long.MAX_VALUE) {
      LOG.log(
          System.Logger.Level.WARNING,
          "↻ fast-restart: volatile-fragment parent block number cannot have a successor —"
              + " discarding it; the last-k window will be re-followed from the network");
      return;
    }
    long expectedNo = recoveryParent == null ? 0L : recoveryParent.blockNo() + 1;
    byte[] expectedParentHash = recoveryParentHash;
    // CN70: keep the blocks BEFORE the first bad one (upstream VolatileDB parser truncates at the
    // first invalid block and keeps the valid prefix). Each kept block was validated against its
    // parent and the settled anchor, so the prefix is itself a complete, linked suffix.
    int validPrefix = 0;
    for (StoredBlock b : blocks) {
      if (b.blockNo() != expectedNo) {
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "↻ fast-restart: volatile-fragment sidecar is non-contiguous at block %d (expected"
                    + " %d) — keeping the %d valid block(s) before it; the rest of the last-k"
                    + " window will be re-followed from the network",
                b.blockNo(), expectedNo, validPrefix));
        break;
      }
      boolean valid;
      String reason = "its header, hash or parent does not match the record";
      try {
        valid = volatileRecoveryValidator.isValid(b, expectedParentHash.clone());
      } catch (RuntimeException invalid) {
        valid = false;
        reason = ImmutableDb.reasonOf(invalid); // e.g. a block this build's decoder refuses
      }
      if (!valid) {
        // WS77 (WS75-REVIEW F6): name the block and the reason; an earlier build may have stored a
        // block this build refuses. The re-follow is the re-sync of the rest of the last-k window.
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "↻ fast-restart: volatile-fragment block %d (hash %s) at slot %d fails"
                    + " header/body/hash/parent integrity: %s — keeping the %d valid block(s)"
                    + " before it; the rest of the last-k window will be re-followed from the"
                    + " network",
                b.blockNo(),
                java.util.HexFormat.of().formatHex(b.hash()),
                b.slotNo(),
                reason,
                validPrefix));
        break;
      }
      expectedParentHash = b.hash();
      expectedNo++;
      validPrefix++;
    }
    if (validPrefix == 0) {
      return;
    }
    blocks = blocks.subList(0, validPrefix);
    // Publish only after the complete suffix has passed every structural and era-aware check.
    fragment.beginBulk(); // the recovered suffix becomes visible as one chain, not block by block
    try {
      for (StoredBlock b : blocks) {
        fragment.append(b);
      }
    } finally {
      fragment.endBulk();
    }
    VolatileFragment.View reloaded = fragment.view();
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "↻ fast-restart: reloaded %d volatile block(s) from disk [block %d → %d, slot %d →"
                + " %d] — the chain store resumes at the volatile tip; only blocks minted during"
                + " downtime are re-followed from the network",
            reloaded.size(),
            reloaded.front().blockNo(),
            reloaded.tip().blockNo(),
            reloaded.front().slotNo(),
            reloaded.tip().slotNo()));
  }

  /**
   * Persist the settled-down ≤{@code k} volatile fragment to the sidecar on close (no-op without
   * one). Snapshots the fragment and the settled-tip anchor under the monitor for a consistent
   * pair, then writes atomically off the monitor. With an empty settled store, the verified
   * snapshot/origin parent is the anchor. Best-effort: an I/O failure only costs the next fast
   * restart (the follow re-follows the window), never correctness — it is logged and swallowed.
   */
  private void persistVolatileFragment() {
    if (volatileFragmentFile == null) {
      return;
    }
    List<StoredBlock> snapshot;
    byte[] anchorHash;
    synchronized (this) {
      snapshot = fragment.toList();
      anchorHash =
          immutable
              .tipParent()
              .map(ChainExtension.Parent::hash)
              .orElseGet(
                  () ->
                      verifiedAnchorParent == null
                          ? new byte[0]
                          : verifiedAnchorParent.hash().clone());
    }
    if (snapshot.size() > k) {
      // The close drain did not finish (see closeDrainFailure / closeDrainFenced): a > k fragment
      // would write a sidecar reloadVolatileFragment rejects (it reads with maximumBlocks k),
      // i.e. a file that can never resume and would shadow nothing. Leave any earlier sidecar
      // alone — the reload validates its anchor, so a stale one is discarded safely — and let the
      // next restart re-follow the window.
      String drainCause =
          closeDrainFenced
              ? "a re-anchor fence that outlived the close drain"
              : "a failed close drain";
      LOG.log(
          System.Logger.Level.WARNING,
          "↻ fast-restart: skipping the volatile-fragment sidecar (fragment "
              + snapshot.size()
              + " > k "
              + k
              + " after "
              + drainCause
              + "): the next restart re-follows the window");
      return;
    }
    try {
      VolatileFragmentStore.write(volatileFragmentFile, anchorHash, snapshot);
    } catch (java.io.IOException | RuntimeException writeFailed) {
      LOG.log(
          System.Logger.Level.WARNING,
          "↻ fast-restart: persisting the volatile fragment failed (next restart re-follows the"
              + " last-k window): "
              + writeFailed);
    }
  }

  /**
   * Test-support: whether the daemon settler thread is still running (asserts no leak after close).
   */
  boolean isSettlerAlive() {
    return settler.isAlive();
  }
}
