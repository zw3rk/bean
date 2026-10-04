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

import com.zw3rk.bean.diagnostics.mithril.ProtocolMessage;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.storage.ChainDb;
import java.io.IOException;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;

/**
 * The CardanoTransactions event-driven arm (plan §5 MW3, REVIEW H3): wakes a listener on every
 * volatile-tip change, or at least every {@link #cadence()}, whichever comes first — never a plain
 * {@code sleep}-based poll. H3 measured CTx's open→seal window at 48–114 s against bean's existing
 * 30 s tick, with a 410 ("already certified") looking identical to "late"; this closes that latency
 * gap by arming the instant a new block lands rather than waiting for the next tick boundary.
 *
 * <p>Also caches each epoch's <b>seed parts</b> ({@code next_aggregate_verification_key}, {@code
 * next_protocol_parameters}, {@code current_epoch} — {@link
 * SignerAggregatorClient#latestCertificateMessage}): H3 calls out that bean's {@code openSeedParts}
 * today refetches a certificate on every attempt even though upstream's own signer "never polls"
 * and these parts are constant within an epoch; {@link #cachedSeedParts} answers from memory once
 * the first fetch for an epoch succeeds.
 *
 * <p><b>Integration hazard, not an MW3 bug (round-2 findings, Low) — flagged for S2.</b> {@link
 * #cachedSeedParts} is a SECOND seed-parts source, parallel to MW6's {@code SeedPartsProvider},
 * which does not share MW6's M2 fix (sourcing {@code next_protocol_parameters} from {@code
 * protocol-configuration(E)} rather than the stale {@code /epoch-settings} reading). If S2 wires
 * this cache into the signer loop instead of {@code SeedPartsProvider}, the M2 regression it fixed
 * could silently return for CTx specifically. S2 must pick exactly one seed-parts source for the
 * whole signer (very likely {@code SeedPartsProvider}) and either have this class delegate to it or
 * drop {@link #cachedSeedParts} entirely — this class does not decide that here, since doing so
 * would mean constructing this class against a concrete {@code SeedPartsProvider} dependency S2 has
 * not yet wired (out of MW3's scope: this class is self-contained and unwired by design, see
 * below).
 *
 * <p><b>Self-contained, not wired into the signer loop.</b> This is a standalone, independently
 * testable component (plan §5 MW3's own description) that owns its lifecycle ({@link #start()} /
 * {@link #close()}) and a single daemon thread; S2 is the one that constructs it with a real {@link
 * ChainDb} and {@link SignerAggregatorClient} and connects {@link TipArmedListener#onArm} to the
 * signer loop's tick. It never touches {@link MithrilSignerLoop}, {@link LiveSignerContext}, {@link
 * MithrilSignerService} or {@code BootServices} (out of MW3's scope — those change only in S2).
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

  /**
   * One epoch's cached seed parts, published as a single immutable value (REVIEW round 3, low) so a
   * concurrent reader can never pair one epoch's key with a different epoch's parts — which two
   * separate {@code volatile} fields cannot guarantee under concurrent {@link #cachedSeedParts}
   * calls.
   */
  private record SeedPartsCache(long epoch, ProtocolMessage parts) {}

  // Per-epoch seed-parts cache (H3). A single-slot cache is enough: only the current epoch's seed
  // parts are ever asked for in normal operation (certificates are per-epoch and monotonic).
  private volatile SeedPartsCache cachedSeedParts;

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
    running = false;
    thread.interrupt();
    if (thread != Thread.currentThread()) {
      try {
        thread.join(Duration.ofSeconds(5).toMillis());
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

  /**
   * This epoch's seed parts, from cache if already fetched this epoch, else fetched once via {@link
   * SignerAggregatorClient#latestCertificateMessage} and cached (H3). Empty if the aggregator has
   * no certificate for {@code epoch} yet, or is unreachable right now — not an error, just "not
   * cached yet."
   */
  Optional<ProtocolMessage> cachedSeedParts(long epoch) {
    SeedPartsCache cached = cachedSeedParts; // one read of the volatile — atomic snapshot
    if (cached != null && cached.epoch() == epoch) {
      return Optional.of(cached.parts());
    }
    try {
      Optional<ProtocolMessage> fresh = aggregator.latestCertificateMessage(epoch);
      if (fresh.isPresent()) {
        cachedSeedParts = new SeedPartsCache(epoch, fresh.get()); // one atomic publish
      }
      return fresh;
    } catch (IOException e) {
      return Optional.empty();
    }
  }
}
