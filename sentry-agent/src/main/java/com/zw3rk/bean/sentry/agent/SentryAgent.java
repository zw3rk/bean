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
package com.zw3rk.bean.sentry.agent;

import com.zw3rk.bean.sentry.protocol.BodyCaptureCoordinator;
import com.zw3rk.bean.sentry.protocol.CapturePolicy;
import com.zw3rk.bean.sentry.protocol.CaptureState;
import com.zw3rk.bean.sentry.protocol.CoordinatorClient;
import com.zw3rk.bean.sentry.protocol.HttpCoordinatorClient;
import com.zw3rk.bean.sentry.protocol.KnownSet;
import com.zw3rk.bean.sentry.protocol.PeerAddress;
import com.zw3rk.bean.sentry.protocol.PeerPool;
import com.zw3rk.bean.sentry.protocol.SensorIdentity;
import com.zw3rk.bean.sentry.protocol.SentryClock;
import com.zw3rk.bean.sentry.protocol.SentryConnector;
import com.zw3rk.bean.sentry.protocol.SentryFollower;
import com.zw3rk.bean.sentry.protocol.SpoolingEventSink;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The edge agent: it opens the durable spools, follows every configured peer on its own virtual
 * thread (all sharing one {@link CaptureState} and {@link SpoolingEventSink}), and drains the
 * spools to the {@link EventUploader} on a schedule. Capture and upload are fully decoupled — a
 * collector outage just lets the spool grow (bounded), never blocking capture (design §6.2).
 */
public final class SentryAgent implements AutoCloseable {

  /** The agent version stamped on every event. */
  public static final String VERSION = "bean-sentry/0.1";

  /** How often the governor tops up the follow set toward the target. */
  private static final long GOVERNOR_INTERVAL_MILLIS = 2_000;

  /** How often to print a one-line activity heartbeat to stderr (visible in `fly logs`). */
  private static final long HEARTBEAT_INTERVAL_MILLIS = 30_000;

  private final SentryConfig config;
  private final SpoolingEventSink sink;
  private final EventUploader uploader;
  private final SentryFollower follower;
  private final PeerPool pool;
  private final AtomicBoolean running = new AtomicBoolean(true);
  private final AtomicInteger activeFollowers = new AtomicInteger();

  // GLOBAL_DEDUP wiring (null unless the global-dedup profile + coordinator.url are configured).
  private final KnownSet knownSet;
  private final CoordinatorClient coordinatorClient;
  private final BodyCaptureCoordinator bodyCoordinator;

  public SentryAgent(SentryConfig config, EventUploader uploader) {
    this.config = config;
    this.uploader = uploader;
    SensorIdentity identity =
        SensorIdentity.boot(config.sensorId(), config.network(), config.profile(), VERSION);
    SentryClock clock = new SentryClock(config.clockErrorBoundMicros());
    this.sink =
        SpoolingEventSink.open(
            identity,
            clock,
            config.spoolDir(),
            config.eventSegmentBytes(),
            config.eventMaxBytes(),
            config.rawSegmentBytes(),
            config.rawMaxBytes());
    // The peer pool is both the discovery PeerSink (followers feed PeerSharing results into it) and
    // the governor's source of new peers. Seed it with the configured bootstrap peers.
    this.pool = new PeerPool(Math.max(1024, config.targetPeers() * 64));
    this.pool.seed(config.peers());

    // GLOBAL_DEDUP: stand up the bloom + body coordinator when the profile selects it and a
    // coordinator URL is configured; otherwise the follower uses the default spool-to-ingest path.
    boolean dedup =
        config.captureConfig().capturePolicy().mode() == CapturePolicy.Mode.GLOBAL_DEDUP
            && !config.coordinatorUrl().isEmpty();
    if (dedup) {
      this.knownSet = new KnownSet();
      this.coordinatorClient =
          new HttpCoordinatorClient(config.coordinatorUrl(), config.coordinatorToken());
      // R1: bound the body queue by BYTES (~25% of the heap, with an 8 MiB floor), not just count —
      // block bodies are large, so 8192 entries could OOM a small VM during a coordinator outage.
      long bodyQueueBytes = Math.max(8L << 20, Runtime.getRuntime().maxMemory() / 4);
      this.bodyCoordinator =
          new BodyCaptureCoordinator(coordinatorClient, 8192, 256, bodyQueueBytes);
    } else {
      this.knownSet = null;
      this.coordinatorClient = null;
      this.bodyCoordinator = null;
    }

    this.follower =
        new SentryFollower(
            config.network(),
            sink,
            config.hmacSecret(),
            config.hmacKeyId(),
            SentryConnector.tcp(config.connectTimeoutMillis()),
            CaptureState.createDefault(),
            config.captureConfig(),
            pool, // discovered peers flow back into the pool
            knownSet,
            bodyCoordinator);
  }

  /**
   * Start the governor (opens followers toward {@code targetPeers}, growing the set as PeerSharing
   * discovers peers) and the uploader. Returns immediately; everything runs on virtual threads.
   */
  public void start() {
    Thread.ofVirtual().name("sentry-governor").start(this::governorLoop);
    Thread.ofVirtual().name("sentry-uploader").start(this::uploadLoop);
    Thread.ofVirtual().name("sentry-heartbeat").start(this::heartbeatLoop);
    if (bodyCoordinator != null) {
      bodyCoordinator.start(500); // drain the claim+PUT queue
      Thread.ofVirtual().name("sentry-bloom-refresh").start(this::bloomRefreshLoop);
    }
    System.err.printf(
        "🛰  bean-sentry %s up: sensor=%s network=%s profile=%s seed-peers=%d target=%d"
            + " peer-sharing=%b spool=%s out=%s%n",
        VERSION,
        config.sensorId(),
        config.network().wireName(),
        config.profile(),
        config.peers().size(),
        config.targetPeers(),
        config.peerSharing(),
        config.spoolDir(),
        config.outDir());
  }

  /**
   * Maintain up to {@code targetPeers} concurrent followers, claiming the next discovered candidate
   * from the {@link PeerPool} whenever we are below target. Each follower then follows its peer
   * (reconnecting on drops) and feeds newly-shared addresses back into the pool — so a single seed
   * peer bootstraps a whole follow set over the P2P network.
   */
  private void governorLoop() {
    while (running.get()) {
      while (activeFollowers.get() < config.targetPeers()) {
        Optional<PeerAddress> next = pool.claim();
        if (next.isEmpty()) {
          break; // no untried candidate yet — wait for PeerSharing to discover more
        }
        PeerAddress peer = next.get();
        activeFollowers.incrementAndGet();
        Thread.ofVirtual()
            .name("sentry-follow-" + peer)
            .start(
                () -> {
                  try {
                    follower.follow(peer, running::get);
                  } finally {
                    // R3: free the slot when the follower returns (a peer it abandoned, or stop) so
                    // the governor can claim a fresh discovered peer in its place.
                    activeFollowers.decrementAndGet();
                  }
                });
      }
      try {
        Thread.sleep(GOVERNOR_INTERVAL_MILLIS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  private void uploadLoop() {
    while (running.get()) {
      try {
        Thread.sleep(config.uploadIntervalMillis());
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
      try {
        uploader.drainOnce(sink);
      } catch (RuntimeException e) {
        System.err.println("uploader cycle failed (will retry): " + e);
      }
    }
  }

  /**
   * Print a one-line activity heartbeat to stderr so `fly logs` shows progress, not just startup.
   */
  private void heartbeatLoop() {
    while (running.get()) {
      try {
        Thread.sleep(HEARTBEAT_INTERVAL_MILLIS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
      StringBuilder line =
          new StringBuilder(
              String.format(
                  "🛰  sentry: peers=%d/%d events=%d spool-dropped=%d",
                  activeFollowers.get(),
                  config.targetPeers(),
                  sink.publishedCount(),
                  sink.droppedCount()));
      if (bodyCoordinator != null) {
        line.append(
            String.format(
                " bodies[up=%d skip=%d drop=%d queued=%dKiB]",
                bodyCoordinator.uploadedCount(),
                bodyCoordinator.skippedCount(),
                bodyCoordinator.droppedCount(),
                bodyCoordinator.queuedBytes() / 1024));
      }
      System.err.println(line);
    }
  }

  /** Stop following, flush, do a final drain, and close the spools. */
  public void stop() {
    if (!running.compareAndSet(true, false)) {
      return;
    }
    if (bodyCoordinator != null) {
      bodyCoordinator.close();
    }
    sink.flush();
    try {
      uploader.drainOnce(sink);
    } catch (RuntimeException ignored) {
      // best-effort final drain
    }
    sink.close();
  }

  /** Periodically pull the coordinator's known-bodies bloom into the local {@link KnownSet}. */
  private void bloomRefreshLoop() {
    String net = config.network().tag();
    while (running.get()) {
      try {
        long have = knownSet.generation(net).orElse(0L);
        coordinatorClient.fetchBloom(net, have).ifPresent(b -> knownSet.update(net, b));
        Thread.sleep(config.bloomRefreshIntervalMillis());
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      } catch (RuntimeException keepGoing) {
        // best-effort; a bloom fetch error just means we keep the current filter
      }
    }
  }

  @Override
  public void close() {
    stop();
  }

  /** The event sink — exposed for tests and for an in-process operator console. */
  public SpoolingEventSink sink() {
    return sink;
  }
}
