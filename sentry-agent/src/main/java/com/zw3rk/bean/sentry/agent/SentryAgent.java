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

import com.zw3rk.bean.sentry.protocol.CaptureState;
import com.zw3rk.bean.sentry.protocol.PeerAddress;
import com.zw3rk.bean.sentry.protocol.SensorIdentity;
import com.zw3rk.bean.sentry.protocol.SentryClock;
import com.zw3rk.bean.sentry.protocol.SentryConnector;
import com.zw3rk.bean.sentry.protocol.SentryFollower;
import com.zw3rk.bean.sentry.protocol.SpoolingEventSink;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The edge agent: it opens the durable spools, follows every configured peer on its own virtual
 * thread (all sharing one {@link CaptureState} and {@link SpoolingEventSink}), and drains the
 * spools to the {@link EventUploader} on a schedule. Capture and upload are fully decoupled — a
 * collector outage just lets the spool grow (bounded), never blocking capture (design §6.2).
 */
public final class SentryAgent implements AutoCloseable {

  /** The agent version stamped on every event. */
  public static final String VERSION = "bean-sentry/0.1";

  private final SentryConfig config;
  private final SpoolingEventSink sink;
  private final EventUploader uploader;
  private final SentryFollower follower;
  private final AtomicBoolean running = new AtomicBoolean(true);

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
    this.follower =
        new SentryFollower(
            config.network(),
            sink,
            config.hmacSecret(),
            config.hmacKeyId(),
            SentryConnector.tcp(config.connectTimeoutMillis()),
            CaptureState.createDefault(),
            config.captureConfig());
  }

  /**
   * Start following every peer and draining the spool. Returns immediately; runs on virtual
   * threads.
   */
  public void start() {
    for (PeerAddress peer : config.peers()) {
      Thread.ofVirtual()
          .name("sentry-follow-" + peer)
          .start(() -> follower.follow(peer, running::get));
    }
    Thread.ofVirtual().name("sentry-uploader").start(this::uploadLoop);
    System.err.printf(
        "🛰  bean-sentry %s up: sensor=%s network=%s profile=%s peers=%d spool=%s out=%s%n",
        VERSION,
        config.sensorId(),
        config.network().wireName(),
        config.profile(),
        config.peers().size(),
        config.spoolDir(),
        config.outDir());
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

  /** Stop following, flush, do a final drain, and close the spools. */
  public void stop() {
    if (!running.compareAndSet(true, false)) {
      return;
    }
    sink.flush();
    try {
      uploader.drainOnce(sink);
    } catch (RuntimeException ignored) {
      // best-effort final drain
    }
    sink.close();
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
