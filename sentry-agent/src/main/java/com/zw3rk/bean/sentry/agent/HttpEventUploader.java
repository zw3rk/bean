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

import com.zw3rk.bean.sentry.event.IngestBatch;
import com.zw3rk.bean.sentry.event.IngestBatchCodec;
import com.zw3rk.bean.sentry.protocol.SpoolingEventSink;
import com.zw3rk.bean.sentry.spool.Spool;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The production {@link EventUploader}: drains the spools and POSTs an {@link IngestBatch} to {@code
 * bean-sentry-ingest} over HTTP (JDK {@link HttpClient}; TLS/mTLS terminated by the proxy in front).
 * It advances the spools <em>only after a 200</em> — a collector outage, timeout, or non-200 leaves
 * the spool intact for the next cycle, and the server's {@code event_id} dedup makes that retry
 * idempotent (design §6.2, §11.1).
 *
 * <p>Batches are byte-capped so a post-outage backlog ships in bounded chunks (the agent's uploader
 * loop calls {@link #drainOnce} repeatedly) and never trips the server's body-size limit.
 */
public final class HttpEventUploader implements EventUploader {

  private final URI endpoint;
  private final String authToken; // empty => no Authorization header
  private final long maxBatchBytes;
  private final Duration requestTimeout;
  private final HttpClient client;

  public HttpEventUploader(
      String collectorUrl,
      String authToken,
      long maxBatchBytes,
      Duration connectTimeout,
      Duration requestTimeout) {
    String base = collectorUrl.endsWith("/") ? collectorUrl : collectorUrl + "/";
    this.endpoint = URI.create(base + "v1/ingest/batch");
    this.authToken = authToken == null ? "" : authToken;
    this.maxBatchBytes = maxBatchBytes;
    this.requestTimeout = requestTimeout;
    this.client = HttpClient.newBuilder().connectTimeout(connectTimeout).build();
  }

  @Override
  public int drainOnce(SpoolingEventSink sink) {
    ReentrantLock lock = sink.lock();
    List<byte[]> events = new ArrayList<>();
    List<byte[]> raws = new ArrayList<>();
    long[] budget = {maxBatchBytes};
    long maxEventSeq;
    long maxRawSeq;

    // Snapshot a byte-capped run of unacked records under the lock; ship + ack outside it.
    lock.lock();
    try {
      maxEventSeq = fillContiguous(sink.eventSpool(), events, budget);
      maxRawSeq = fillContiguous(sink.rawSpool(), raws, budget);
    } finally {
      lock.unlock();
    }
    if (events.isEmpty() && raws.isEmpty()) {
      return 0;
    }

    if (!post(IngestBatchCodec.encode(
        new IngestBatch(
            IngestBatch.SCHEMA_VERSION,
            sink.identity().sensorId(),
            sink.identity().bootId(),
            events,
            raws)))) {
      return 0; // not accepted — leave everything unacked for the next cycle
    }

    lock.lock();
    try {
      ackThrough(sink.eventSpool(), maxEventSeq);
      ackThrough(sink.rawSpool(), maxRawSeq);
    } finally {
      lock.unlock();
    }
    return events.size() + raws.size();
  }

  /**
   * Add {@code spool}'s unacked records to {@code out} in sequence order until one does not fit the
   * remaining {@code budget}, and return the highest seq actually added ({@code -1} if none).
   *
   * <p><b>Contiguity (SENTRY-1).</b> The drain <em>stops</em> at the first record that does not fit
   * (the {@code full} latch); it never skips a too-big record and keeps admitting later smaller
   * ones. So the returned seq is always the end of a contiguous <em>shipped</em> prefix, and the
   * caller's {@link #ackThrough} can never advance past a record we did not ship. The earlier
   * per-record filter skipped an over-budget record while a later smaller one advanced the seq past
   * it — the 200-ack then reclaimed the skipped record's segment, silently and permanently losing it
   * under exactly the backlog the spool exists to survive.
   *
   * <p>Head-of-line: a single record larger than {@code maxBatchBytes} can never ship and would wedge
   * the spool. Production sizes {@code maxBatchBytes} at 16 MiB, above the largest capturable object
   * (a block body), so this cannot arise on the fleet; a smaller cap must exceed the largest record.
   */
  private static long fillContiguous(Spool spool, List<byte[]> out, long[] budget) {
    long[] maxSeq = {-1};
    boolean[] full = {false};
    spool.replayUnacked(
        (seq, r) -> {
          if (full[0]) {
            return; // already stopped at an earlier record — never advance past it
          }
          if (budget[0] - r.length >= 0) {
            out.add(r);
            budget[0] -= r.length;
            maxSeq[0] = seq;
          } else {
            full[0] = true; // stop: the ack must reflect only the contiguous shipped prefix
          }
        });
    return maxSeq[0];
  }

  /** POST the batch; returns true on a 200 (durable accept), false on anything else (retry). */
  private boolean post(byte[] body) {
    HttpRequest.Builder req =
        HttpRequest.newBuilder(endpoint)
            .timeout(requestTimeout)
            .header("Content-Type", "application/cbor")
            .POST(HttpRequest.BodyPublishers.ofByteArray(body));
    if (!authToken.isEmpty()) {
      req.header("Authorization", "Bearer " + authToken);
    }
    try {
      HttpResponse<Void> resp = client.send(req.build(), HttpResponse.BodyHandlers.discarding());
      return resp.statusCode() == 200;
    } catch (IOException collectorDown) {
      return false; // transient — retry next cycle from the intact spool
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  private static void ackThrough(Spool spool, long seq) {
    if (seq >= 0) {
      spool.ackThrough(seq);
    }
  }
}
