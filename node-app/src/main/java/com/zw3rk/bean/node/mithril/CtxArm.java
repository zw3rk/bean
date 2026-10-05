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
package com.zw3rk.bean.node.mithril;

import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.storage.ChainDb;
import java.time.Duration;
import java.util.Objects;

/**
 * The CardanoTransactions event-driven arm (plan §5 MW3, REVIEW H3): wakes a listener on every
 * volatile-tip change, or at least every {@link #cadence()}, whichever comes first — never a plain
 * {@code sleep}-based poll. H3 measured CTx's open→seal window at 48–114 s against bean's existing
 * 30 s tick, with a 410 ("already certified") looking identical to "late"; this closes that latency
 * gap by arming the instant a new block lands rather than waiting for the next tick boundary.
 *
 * <p><b>Seed parts.</b> This class holds none: {@code MithrilEntityRuntime} takes every entity's
 * seed parts from {@code LiveSignerContext}, the only source (certificate first, then the local
 * computation whose {@code next_protocol_parameters} comes from {@code SeedPartsProvider}).
 *
 * <p><b>Self-contained.</b> A standalone, independently testable component (plan §5 MW3) that owns
 * its lifecycle ({@link #start()} / {@link #close()}) and a single daemon thread. {@code
 * MithrilEntityRuntime} constructs it with the node's {@link ChainDb} and connects {@link
 * TipArmedListener#onArm} to a non-blocking request for a CTx run, so the arm thread never does
 * signing work itself.
 */
final class CtxArm implements AutoCloseable {

  /** The upper bound H3 asks for: arm at least this often even with no tip change. */
  static final Duration MAX_CADENCE = Duration.ofSeconds(5);

  private static final System.Logger LOG = System.getLogger(CtxArm.class.getName());

  /** Invoked every time this arm wakes, with the {@link ChainDb#tipVersion()} it woke on. */
  @FunctionalInterface
  interface TipArmedListener {
    void onArm(long tipVersion);
  }

  private final ChainDb chainDb;
  private final SignerAggregatorClient aggregator;
  private final TipArmedListener listener;
  private final Duration cadence;
  private final Thread thread;
  private volatile boolean running;

  CtxArm(ChainDb chainDb, SignerAggregatorClient aggregator, TipArmedListener listener) {
    this(chainDb, aggregator, listener, MAX_CADENCE);
  }

  /** As the public constructor, with an explicit cadence — tests use a shorter one. */
  CtxArm(
      ChainDb chainDb,
      SignerAggregatorClient aggregator,
      TipArmedListener listener,
      Duration cadence) {
    this.chainDb = Objects.requireNonNull(chainDb, "chainDb");
    this.aggregator = Objects.requireNonNull(aggregator, "aggregator");
    this.listener = Objects.requireNonNull(listener, "listener");
    if (cadence == null
        || cadence.isNegative()
        || cadence.isZero()
        || cadence.compareTo(MAX_CADENCE) > 0) {
      throw new IllegalArgumentException(
          "cadence must be > 0 and <= " + MAX_CADENCE + " (H3's latency budget), got " + cadence);
    }
    this.cadence = cadence;
    this.thread = new Thread(this::runLoop, "ctx-arm");
    this.thread.setDaemon(true);
    // WS78: node-wide thread — an uncaught failure here (not a listener exception, already
    // isolated in runLoop) means the arm stopped watching the tip forever with no signal; that is
    // exactly the silent-failure case NodeFatal.HANDLER exists to turn loud.
    this.thread.setUncaughtExceptionHandler(NodeFatal.HANDLER);
  }

  Duration cadence() {
    return cadence;
  }

  /** Start the background arm thread. Idempotent only the first time; not restartable. */
  void start() {
    running = true;
    thread.start();
  }

  /** Stop the arm thread and wait for it to exit. Safe to call more than once. */
  @Override
  public void close() {
    close(Duration.ofSeconds(5));
  }

  /**
   * Stop the arm thread and wait up to {@code timeout} for it (the shutdown path's shared bound).
   */
  void close(Duration timeout) {
    running = false;
    thread.interrupt();
    if (thread != Thread.currentThread()) {
      try {
        thread.join(timeout);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
  }

  private void runLoop() {
    long lastSeen = chainDb.tipVersion();
    while (running && !chainDb.isClosed()) {
      chainDb.awaitTipChange(lastSeen, cadence);
      if (!running || chainDb.isClosed()) {
        return;
      }
      lastSeen = chainDb.tipVersion();
      try {
        listener.onArm(lastSeen);
      } catch (RuntimeException e) {
        // One listener failure must never kill the arm thread (draft §7.5 "never ERROR loops");
        // the next wake (tip change or the cadence ceiling) tries again.
        LOG.log(
            System.Logger.Level.WARNING, "CtxArm listener failed; will retry on the next arm", e);
      }
    }
  }
}
