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

import java.time.Duration;
import java.util.OptionalLong;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.LongUnaryOperator;

/**
 * Background history pruner (ADR-0013). On its own virtual thread it periodically reads our settled
 * {@code frontierSlot}, derives a prune {@link RetentionPolicy#horizonSlot horizon}, and asks the
 * store to drop everything older — so the on-disk block store stays bounded.
 *
 * <p>The horizon is taken from <em>our settled frontier</em>, not the network tip, so the same loop
 * prunes during initial catch-up / from-genesis bootstrap (the frontier advances, old chunks fall
 * off behind it) — near-constant space throughout, not only once caught up.
 *
 * <p>Decoupled from storage for testability: the frontier is a {@link LongSupplier} and the prune
 * action a {@link LongUnaryOperator} (horizon → number removed). In production these are {@code ()
 * -> chainDb.tip().slot} and {@code chainDb::pruneBelow}. The loop is single-threaded, so {@link
 * #lastHorizon} needs no synchronisation; it only ever advances (older blocks become prunable
 * monotonically), and a tick whose horizon has not advanced is a no-op — idempotent, cheap.
 */
public final class Pruner {

  private static final System.Logger LOG = System.getLogger(Pruner.class.getName());

  private final RetentionPolicy policy;
  private final LongSupplier frontierSlot;
  private final LongUnaryOperator pruneBelow;
  private final LongSupplier safeCheckpointSlot;
  private final Duration interval;

  /**
   * The highest horizon pruned so far; starts at 0 so a non-positive horizon (an over-wide window,
   * or an empty/young chain) prunes nothing. Confined to the single pruner thread.
   */
  private long lastHorizon;

  /** Without a checkpoint floor — pruning is bounded only by the retention window. */
  public Pruner(
      RetentionPolicy policy,
      LongSupplier frontierSlot,
      LongUnaryOperator pruneBelow,
      Duration interval) {
    this(policy, frontierSlot, pruneBelow, () -> Long.MAX_VALUE, interval);
  }

  /**
   * @param safeCheckpointSlot the slot of the latest durable ledger checkpoint — pruning never goes
   *     at or above it, so a restart's resume point (and everything after) is always retained. On
   *     the snapshot path the checkpoint is recent so this rarely bites; it makes pruning safe for
   *     any checkpoint cadence, including the infrequent ones a from-genesis sync may take. Use
   *     {@code () -> Long.MAX_VALUE} when there is no ledger checkpoint to protect (follow-only).
   */
  public Pruner(
      RetentionPolicy policy,
      LongSupplier frontierSlot,
      LongUnaryOperator pruneBelow,
      LongSupplier safeCheckpointSlot,
      Duration interval) {
    this.policy = policy;
    this.frontierSlot = frontierSlot;
    this.pruneBelow = pruneBelow;
    this.safeCheckpointSlot = safeCheckpointSlot;
    this.interval = interval;
  }

  /**
   * Run one prune step. Returns the horizon pruned at this tick, or empty when there is nothing to
   * do (archival policy, or the horizon has not advanced past {@link #lastHorizon}). Visible for
   * testing the decision logic without threads.
   */
  OptionalLong tick() {
    if (policy.archival()) {
      return OptionalLong.empty();
    }
    OptionalLong horizon = policy.horizonSlot(frontierSlot.getAsLong());
    if (horizon.isEmpty()) {
      return OptionalLong.empty();
    }
    // Cap the horizon at the latest durable checkpoint so a restart's resume point is never pruned.
    long h = Math.min(horizon.getAsLong(), safeCheckpointSlot.getAsLong());
    if (h <= lastHorizon) {
      return OptionalLong.empty(); // nothing newly prunable
    }
    long removed = pruneBelow.applyAsLong(h);
    lastHorizon = h;
    if (removed > 0) {
      LOG.log(
          System.Logger.Level.INFO,
          String.format("🧹 pruned %d settled block(s) below slot %d", removed, h));
    }
    return OptionalLong.of(h);
  }

  /**
   * Start the prune loop on a named virtual thread and return it (so the caller can join it on
   * shutdown). The loop ticks, then sleeps {@code interval}, until {@code running} goes false or
   * the thread is interrupted. Archival policies still spawn the thread but every tick is a no-op,
   * so the caller need not special-case the default. A failing tick is logged and the loop
   * continues — pruning is best-effort and must never take the node down.
   */
  public Thread start(BooleanSupplier running) {
    return start(running, null);
  }

  /**
   * As {@link #start(BooleanSupplier)}, with the thread's uncaught-exception handler. The loop logs
   * a failing tick's {@link RuntimeException} and continues; anything else ends the thread and
   * reaches {@code onFailure}. The node passes its halt-the-node handler (WS78); {@code null} keeps
   * the JVM default handler.
   */
  public Thread start(BooleanSupplier running, Thread.UncaughtExceptionHandler onFailure) {
    Thread t = Thread.ofVirtual().name("history-pruner").unstarted(() -> loop(running));
    if (onFailure != null) {
      t.setUncaughtExceptionHandler(onFailure);
    }
    t.start();
    return t;
  }

  private void loop(BooleanSupplier running) {
    while (running.getAsBoolean()) {
      try {
        tick();
      } catch (RuntimeException e) {
        LOG.log(System.Logger.Level.WARNING, "history-pruner tick failed (continuing): " + e);
      }
      try {
        Thread.sleep(interval);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return; // interrupted ⇒ stop promptly
      }
    }
  }
}
