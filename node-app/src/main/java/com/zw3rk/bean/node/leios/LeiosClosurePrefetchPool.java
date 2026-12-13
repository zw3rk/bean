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

import com.zw3rk.bean.crypto.BytesKey;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * WS85 — <b>bounded parallel EB closure prefetch</b> for the follow path.
 *
 * <p><b>Why.</b> WS72 measured the targeted on-demand closure fetch ({@code
 * LeiosEbFollower.fetchClosureOutcome}, wired as {@code EbFoldingBlockSink.ClosureFetcher}) at
 * 2.5–13 s per EB on a from-genesis follow of the public Leios testnet, each one a brand-new
 * connection, dialled <b>serially</b> at the certifying RB — collapsing throughput from ~100
 * blocks/s (plain RB apply) to 4–35 slots/s. The announcing RB that names an EB's hash always
 * precedes its certifying RB (the announce→certify gap), so during a fast catch-up the identity of
 * a closure that will be needed soon is known many blocks — often seconds of wall-clock fetch time
 * — before it is actually needed. This class spends that head start: the instant an announcement is
 * registered ({@link EbFoldingBlockSink.ClosurePrefetcher#schedule}), it kicks off a fetch on a
 * background virtual thread, bounded so a slow or unreachable peer cannot pile up unbounded
 * connections.
 *
 * <p><b>Purely additive, never on the fold's critical path.</b> A prefetch task calls the SAME
 * {@link EbFoldingBlockSink.ClosureFetcher#fetch(long, byte[])} two-argument form the fold sink's
 * {@code obtainClosure} already falls back to when there is no certifying point to scope a shared
 * budget to ({@code LeiosSharedClosureBudget.fetch(long, byte[])} forwards straight through,
 * un-scoped) — so a prefetch never consumes a certified EB's {@code LeiosSharedClosureBudget} round
 * and never touches park/repair/reuse bookkeeping. It only ever deposits bytes into the store
 * {@code ClosureResolver} already reads. If the certifying RB arrives before a prefetch finishes,
 * {@code obtainClosure} dials exactly as it did before WS85 — a redundant dial, not a fault, and
 * never a wedge. <b>Ordering of application is unchanged</b>: this class decides nothing about what
 * gets folded or when; it only makes bytes arrive earlier, sometimes.
 *
 * <p><b>Bounded two ways.</b> {@code parallelism} (global) caps how many fetches run at once across
 * every announced EB; {@code perPeer} further caps how many of those may be contending for the SAME
 * peer at once (approximated by the primary configured closure source, since {@code
 * LeiosClosureSources.sweep} always dials it first — see the class-level note below). Both default
 * small. <b>Failure of one fetch never blocks the others</b>: each prefetch is an independent
 * virtual thread; a throw, a miss, or a slow peer affects only its own EB.
 *
 * <p><b>Count + log.</b> Every completed attempt logs one line naming the EB, the outcome and the
 * elapsed time, plus the running totals ({@link #scheduled()}, {@link #started()}, {@link
 * #succeeded()}, {@link #failed()}, {@link #alreadyHeld()}, {@link #skippedAtBound()}) so an
 * operator can see prefetching work without grepping the per-dial journal.
 *
 * <p><b>Simplification, flagged for the owner.</b> The per-peer bound is applied to the PRIMARY
 * closure source only, not to whichever source a multi-source sweep eventually answers from — exact
 * for the common single-{@code --target} deployment (WS72's replay used exactly one source), an
 * approximation when {@code --peers} names more than one. Making it exact would mean threading a
 * per-source semaphore into {@code LeiosClosureSources.sweep} itself, touched by every
 * closure-fetch caller (the in-window ladder included); left out of this change to keep WS85 scoped
 * to the follow-path targeted fetch WS72 actually measured.
 */
public final class LeiosClosurePrefetchPool
    implements EbFoldingBlockSink.ClosurePrefetcher, AutoCloseable {

  private static final System.Logger LOG =
      System.getLogger(LeiosClosurePrefetchPool.class.getName());

  /** Global concurrent-fetch bound. 0 disables prefetching (every schedule() is a no-op miss). */
  public static final String PARALLELISM_PROPERTY =
      "cardano.bean.leios.closure.prefetch.parallelism";

  /** Small by design (brief: "configurable bound, default small") — a head start, not a flood. */
  public static final int PARALLELISM_DEFAULT = 4;

  /** Bound on concurrent prefetches contending for the primary peer (see the class doc). */
  public static final String PER_PEER_PROPERTY = "cardano.bean.leios.closure.prefetch.perPeer";

  public static final int PER_PEER_DEFAULT = 2;

  /** Never block a background prefetch thread on the peer bound longer than this. */
  private static final long PEER_ACQUIRE_WAIT_MILLIS = 2_000;

  /** Dials one EB's closure — the production {@code ClosureFetcher}'s unscoped two-arg form. */
  @FunctionalInterface
  public interface Dial {
    boolean fetch(long announceSlot, byte[] ebHash);
  }

  private final Dial dial;
  // The dial for an EB a chain block certifies (scheduleCertified). Defaults to `dial`.
  private final Dial certifiedDial;
  private final EbFoldingBlockSink.ClosureResolver held;
  private final Semaphore globalSlots;
  private final Semaphore peerSlots; // null ⇒ no primary-peer key configured, no peer bound
  private final Map<BytesKey, Boolean> inFlightOrDone = new ConcurrentHashMap<>();
  private final AtomicLong scheduled = new AtomicLong();
  private final AtomicLong alreadyHeld = new AtomicLong();
  private final AtomicLong skippedAtBound = new AtomicLong();
  private final AtomicLong started = new AtomicLong();
  private final AtomicLong succeeded = new AtomicLong();
  private final AtomicLong failed = new AtomicLong();
  // WS97: how many times the certifying fetch found a live prefetch and joined it instead of
  // dialling a second connection for the same EB.
  private final AtomicLong joined = new AtomicLong();
  private volatile boolean closed;

  public LeiosClosurePrefetchPool(
      Dial dial, EbFoldingBlockSink.ClosureResolver held, String primaryPeerKey) {
    this(dial, dial, held, primaryPeerKey, resolveParallelism(), resolvePerPeer());
  }

  /**
   * As above, with a separate {@code certifiedDial} for {@link #scheduleCertified}: the dial for
   * an EB a chain block certifies, which must not wait for an offer that will never come.
   */
  public LeiosClosurePrefetchPool(
      Dial dial,
      Dial certifiedDial,
      EbFoldingBlockSink.ClosureResolver held,
      String primaryPeerKey) {
    this(dial, certifiedDial, held, primaryPeerKey, resolveParallelism(), resolvePerPeer());
  }

  LeiosClosurePrefetchPool(
      Dial dial,
      EbFoldingBlockSink.ClosureResolver held,
      String primaryPeerKey,
      int parallelism,
      int perPeer) {
    this(dial, dial, held, primaryPeerKey, parallelism, perPeer);
  }

  LeiosClosurePrefetchPool(
      Dial dial,
      Dial certifiedDial,
      EbFoldingBlockSink.ClosureResolver held,
      String primaryPeerKey,
      int parallelism,
      int perPeer) {
    this.dial = dial == null ? (announceSlot, ebHash) -> false : dial;
    this.certifiedDial = certifiedDial == null ? this.dial : certifiedDial;
    this.held = held == null ? EbFoldingBlockSink.ClosureResolver.NONE : held;
    this.globalSlots = new Semaphore(Math.max(0, parallelism));
    this.peerSlots =
        primaryPeerKey == null || primaryPeerKey.isEmpty()
            ? null
            : new Semaphore(Math.max(1, perPeer));
  }

  public static int resolveParallelism() {
    return clampNonNegative(
        Integer.getInteger(PARALLELISM_PROPERTY, PARALLELISM_DEFAULT), PARALLELISM_DEFAULT);
  }

  public static int resolvePerPeer() {
    int v =
        clampNonNegative(Integer.getInteger(PER_PEER_PROPERTY, PER_PEER_DEFAULT), PER_PEER_DEFAULT);
    return Math.max(1, v);
  }

  private static int clampNonNegative(Integer value, int fallback) {
    return value == null || value < 0 ? fallback : value;
  }

  /**
   * Schedule a best-effort background fetch for the EB just announced at {@code announceSlot}.
   * Idempotent per EB hash (three fold sinks — UTxO, σ, governance — each register the same
   * announcement and would otherwise triple-schedule); a no-op once {@link #close()} has run, once
   * the closure is already held, or once the global bound is spent. Never throws, never blocks the
   * caller (the fold's announce path).
   */
  @Override
  public void schedule(long announceSlot, byte[] ebHash) {
    schedule(announceSlot, ebHash, dial);
  }

  /**
   * As {@link #schedule}, through the certified dial: a chain block certifies this EB (the forward
   * judge's CN55 hold), so the dial asks the configured ring even when nobody offered it. Same
   * idempotence, bounds and logging.
   */
  @Override
  public void scheduleCertified(long announceSlot, byte[] ebHash) {
    schedule(announceSlot, ebHash, certifiedDial);
  }

  private void schedule(long announceSlot, byte[] ebHash, Dial via) {
    if (closed || ebHash == null) {
      return;
    }
    BytesKey key = BytesKey.of(ebHash);
    if (inFlightOrDone.putIfAbsent(key, Boolean.TRUE) != null) {
      return; // already scheduled, in flight, or just completed
    }
    scheduled.incrementAndGet();
    boolean isHeld;
    try {
      isHeld = held.resolve(announceSlot, ebHash).filter(c -> !c.isEmpty()).isPresent();
    } catch (RuntimeException resolverBug) {
      isHeld = false; // treat a broken resolver as "not held yet" — the dial below will find out
    }
    if (isHeld) {
      alreadyHeld.incrementAndGet();
      inFlightOrDone.remove(key);
      return;
    }
    if (!globalSlots.tryAcquire()) {
      skippedAtBound.incrementAndGet();
      inFlightOrDone.remove(key); // free to retry on a later announcement of the same EB
      return;
    }
    Thread.ofVirtual()
        .name("leios-closure-prefetch")
        // WS78: node-wide. runPrefetch never lets an exception escape; this is a backstop only.
        .uncaughtExceptionHandler(NodeFatal.HANDLER)
        .start(() -> runPrefetch(announceSlot, ebHash, key, via));
  }

  private void runPrefetch(long announceSlot, byte[] ebHash, BytesKey key, Dial via) {
    long startNanos = System.nanoTime();
    boolean peerAcquired = tryAcquirePeerSlot();
    boolean ok;
    try {
      if (peerSlots != null && !peerAcquired) {
        skippedAtBound.incrementAndGet();
        return; // finally releases the global permit and makes this EB retryable
      }
      started.incrementAndGet();
      ok = via.fetch(announceSlot, ebHash);
    } catch (RuntimeException dialBug) {
      LOG.log(
          System.Logger.Level.WARNING,
          "⚠️ Leios closure prefetch dial threw (treated as a miss): " + dialBug);
      ok = false;
    } finally {
      if (peerAcquired) {
        peerSlots.release();
      }
      globalSlots.release();
      inFlightOrDone.remove(key);
    }
    long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000L;
    (ok ? succeeded : failed).incrementAndGet();
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "🌿 Leios closure PREFETCH %s eb=%s announceSlot=%d elapsedMs=%d | %s",
            ok ? "OK" : "MISS", shortHex(ebHash), announceSlot, elapsedMillis, statusLine()));
  }

  /**
   * WS97 — <b>join an in-flight prefetch instead of dialling a second connection for it.</b>
   *
   * <p>WS93 measured the certifying fetch re-dialling an EB whose WS85 prefetch was still running
   * ("both attempt #1 and attempt #2 SERVED for the same EB" — the same closure fetched twice, on
   * two independent connections, for one certified block). The certifying path ({@code
   * EbFoldingBlockSink#obtainClosure}) calls this before it dials: a {@code true} here means a
   * prefetch for this EXACT EB hash is already running, so the caller must return a miss for THIS
   * round <b>without dialling</b> — {@code obtainClosure}'s own bounded poll ({@code awaitClosure})
   * already runs after every fetch round regardless of its result, and picks up the deposit once
   * the prefetch lands, exactly as it already does after any other missed round. No new blocking
   * wait is introduced: the existing poll loop IS the join.
   *
   * <p>If the prefetch is NOT in flight (never scheduled, already finished — landed or missed — and
   * removed, or skipped at the global bound), this returns {@code false} and the caller dials
   * exactly as it did before WS97: a spent or absent prefetch must not cost the certifying fetch a
   * dial it would otherwise have made.
   *
   * <p>Side-effecting: a {@code true} answer is counted ({@link #joined()}), so the status line can
   * report how many certifying-time dials this avoided.
   */
  public boolean joinInFlight(byte[] ebHash) {
    if (ebHash == null) {
      return false;
    }
    boolean inFlight = inFlightOrDone.containsKey(BytesKey.of(ebHash));
    if (inFlight) {
      joined.incrementAndGet();
    }
    return inFlight;
  }

  private boolean tryAcquirePeerSlot() {
    if (peerSlots == null) {
      return false;
    }
    try {
      return peerSlots.tryAcquire(PEER_ACQUIRE_WAIT_MILLIS, TimeUnit.MILLISECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  /** Announcements seen (deduplicated per EB hash). */
  public long scheduled() {
    return scheduled.get();
  }

  /** Skipped because the closure was already held at schedule time. */
  public long alreadyHeld() {
    return alreadyHeld.get();
  }

  /** Skipped because the global or per-peer bound was spent. */
  public long skippedAtBound() {
    return skippedAtBound.get();
  }

  /** Prefetch dials actually started. */
  public long started() {
    return started.get();
  }

  /** Prefetch dials that obtained the closure. */
  public long succeeded() {
    return succeeded.get();
  }

  /** Prefetch dials that missed. */
  public long failed() {
    return failed.get();
  }

  /** WS97: certifying-time dials avoided by joining an in-flight prefetch instead. */
  public long joined() {
    return joined.get();
  }

  /** A fragment for a periodic status line. */
  public String statusLine() {
    return "closure-prefetch: scheduled="
        + scheduled.get()
        + " started="
        + started.get()
        + " ok="
        + succeeded.get()
        + " miss="
        + failed.get()
        + " alreadyHeld="
        + alreadyHeld.get()
        + " atBound="
        + skippedAtBound.get()
        + " joined="
        + joined.get();
  }

  /**
   * Stop scheduling new prefetches. In-flight tasks run to completion (each is independent and
   * self-bounded by the production fetch's own timeouts); this only stops new ones starting.
   */
  @Override
  public void close() {
    closed = true;
  }

  private static String shortHex(byte[] bytes) {
    if (bytes == null) {
      return "?";
    }
    String hex = HexFormat.of().formatHex(bytes);
    return hex.length() <= 12 ? hex : hex.substring(0, 12);
  }
}
