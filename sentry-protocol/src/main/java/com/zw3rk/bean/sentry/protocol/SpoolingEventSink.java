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
package com.zw3rk.bean.sentry.protocol;

import com.zw3rk.bean.sentry.event.RawObject;
import com.zw3rk.bean.sentry.event.SentryEvent;
import com.zw3rk.bean.sentry.event.SentryEventCodec;
import com.zw3rk.bean.sentry.event.SentryPayload;
import com.zw3rk.bean.sentry.spool.Spool;
import com.zw3rk.bean.sentry.spool.SpoolFullException;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The default {@link SentryEventSink}: small metadata events go to a high-priority {@code events}
 * spool, and bulky raw tx/block CBOR goes to a separate {@code raw} spool. Splitting them gives the
 * design's priority shedding for free (§6.2): when the raw spool fills, bodies are dropped while
 * ids/headers keep flowing to the still-roomy events spool.
 *
 * <p>Disk appends are fast and guarded by a single lock — this never blocks a protocol thread on
 * the (slow, async) network upload, which is a separate concern that drains the same spools. {@code
 * eventSeq} is a per-sensor monotonic counter for central gap detection.
 */
public final class SpoolingEventSink implements SentryEventSink {

  private final SensorIdentity identity;
  private final SentryClock clock;
  private final Spool eventSpool;
  private final Spool rawSpool;

  private final ReentrantLock lock = new ReentrantLock();
  private final AtomicLong eventSeq = new AtomicLong(0);
  private final AtomicLong dropped = new AtomicLong(0);

  public SpoolingEventSink(
      SensorIdentity identity, SentryClock clock, Spool eventSpool, Spool rawSpool) {
    this.identity = identity;
    this.clock = clock;
    this.eventSpool = eventSpool;
    this.rawSpool = rawSpool;
  }

  /** Open a sink whose two spools live under {@code baseDir/events} and {@code baseDir/raw}. */
  public static SpoolingEventSink open(
      SensorIdentity identity,
      SentryClock clock,
      Path baseDir,
      long eventSegmentBytes,
      long eventMaxBytes,
      long rawSegmentBytes,
      long rawMaxBytes) {
    Spool events = Spool.open(baseDir.resolve("events"), eventSegmentBytes, eventMaxBytes);
    Spool raw = Spool.open(baseDir.resolve("raw"), rawSegmentBytes, rawMaxBytes);
    return new SpoolingEventSink(identity, clock, events, raw);
  }

  @Override
  public void publish(SentryPayload payload, PeerContext peer) {
    byte[] bytes = SentryEventCodec.encode(envelope(payload, peer));
    lock.lock();
    try {
      eventSpool.append(bytes);
    } catch (SpoolFullException full) {
      dropped.incrementAndGet(); // the events spool should rarely fill; ids/headers are tiny
    } finally {
      lock.unlock();
    }
  }

  @Override
  public void publishLocal(SentryPayload payload) {
    publish(payload, PeerContext.NONE);
  }

  @Override
  public String publishRawObject(RawObject object) {
    byte[] bytes = object.toCbor();
    lock.lock();
    try {
      rawSpool.append(bytes);
    } catch (SpoolFullException full) {
      dropped.incrementAndGet(); // raw bodies are the first to be shed under pressure
    } finally {
      lock.unlock();
    }
    return object.localRef();
  }

  @Override
  public void flush() {
    lock.lock();
    try {
      eventSpool.flush();
      rawSpool.flush();
    } finally {
      lock.unlock();
    }
  }

  @Override
  public long droppedCount() {
    return dropped.get();
  }

  /** Total events published so far (the next event sequence number) — for operator heartbeats. */
  public long publishedCount() {
    return eventSeq.get();
  }

  @Override
  public void close() {
    lock.lock();
    try {
      eventSpool.close();
      rawSpool.close();
    } finally {
      lock.unlock();
    }
  }

  /** The sensor identity stamped on events — the uploader reads it to label its batches. */
  public SensorIdentity identity() {
    return identity;
  }

  /** The events spool — for the uploader to drain (it must coordinate via {@link #lock()}). */
  public Spool eventSpool() {
    return eventSpool;
  }

  /** The raw-object spool — for the uploader to drain. */
  public Spool rawSpool() {
    return rawSpool;
  }

  /** The lock guarding both spools; the uploader holds it while replaying/acking. */
  public ReentrantLock lock() {
    return lock;
  }

  private SentryEvent envelope(SentryPayload payload, PeerContext peer) {
    // The network is a per-connection property (multi-network sensors), so tag the event with the
    // connection's network; sensor-local events (PeerContext.NONE) fall back to the identity's.
    String network = peer.network().isEmpty() ? identity.network() : peer.network();
    long networkMagic = peer.network().isEmpty() ? identity.networkMagic() : peer.networkMagic();
    return new SentryEvent(
        SentryEvent.SCHEMA_VERSION,
        UUID.randomUUID().toString(),
        identity.sensorId(),
        identity.bootId(),
        eventSeq.getAndIncrement(),
        clock.nowUnixNanos(),
        clock.nowMonotonicNanos(),
        clock.clockErrorBoundMicros(),
        peer.connectionId(),
        peer.peerIdHmac(),
        peer.peerHmacKeyId(),
        network,
        networkMagic,
        identity.captureProfile(),
        identity.agentVersion(),
        payload);
  }
}
