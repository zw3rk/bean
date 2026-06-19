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
    long[] maxEventSeq = {-1};
    long[] maxRawSeq = {-1};
    long[] budget = {maxBatchBytes};

    // Snapshot a byte-capped run of unacked records under the lock; ship + ack outside it.
    lock.lock();
    try {
      sink.eventSpool()
          .replayUnacked(
              (seq, r) -> {
                if (budget[0] - r.length >= 0) {
                  events.add(r);
                  budget[0] -= r.length;
                  maxEventSeq[0] = seq;
                }
              });
      sink.rawSpool()
          .replayUnacked(
              (seq, r) -> {
                if (budget[0] - r.length >= 0) {
                  raws.add(r);
                  budget[0] -= r.length;
                  maxRawSeq[0] = seq;
                }
              });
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
      ackThrough(sink.eventSpool(), maxEventSeq[0]);
      ackThrough(sink.rawSpool(), maxRawSeq[0]);
    } finally {
      lock.unlock();
    }
    return events.size() + raws.size();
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
