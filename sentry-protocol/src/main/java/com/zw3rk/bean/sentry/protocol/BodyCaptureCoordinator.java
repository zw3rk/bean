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

import com.zw3rk.bean.sentry.event.ClaimRequest;
import com.zw3rk.bean.sentry.event.ClaimResponse;
import com.zw3rk.bean.sentry.event.RawObject;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The store-side of GLOBAL_DEDUP (lode/plan/bean-sentry-coordinator.md §2): bodies the sentry
 * fetched (because the bloom missed) are submitted here; a worker batches them into a {@code claim}
 * and PUTs only the {@code UPLOAD}s straight to R2 — {@code SKIP}s (another sentry already stored
 * it) are dropped. This gates the expensive <em>egress</em>: each unique body is uploaded once
 * fleet-wide.
 *
 * <p>{@link #submit} never blocks a protocol thread (bounded queue, drop-oldest under pressure —
 * raw bodies are the first to shed, §6.2). Processing is off-thread; tests drive it via {@link
 * #drainBatch()}.
 */
public final class BodyCaptureCoordinator implements AutoCloseable {

  /** A fetched body awaiting claim+upload. */
  private record Pending(String network, RawObject.Kind kind, byte[] id, byte[] bytes) {}

  private final CoordinatorClient client;
  private final BlockingQueue<Pending> queue;
  private final int maxBatch;
  private final AtomicLong uploaded = new AtomicLong();
  private final AtomicLong skipped = new AtomicLong();
  private final AtomicLong dropped = new AtomicLong();

  private volatile boolean running;
  private Thread worker;

  public BodyCaptureCoordinator(CoordinatorClient client, int queueCapacity, int maxBatch) {
    this.client = client;
    this.queue = new ArrayBlockingQueue<>(queueCapacity);
    this.maxBatch = maxBatch;
  }

  /** Enqueue a fetched body; non-blocking, drops the oldest if the queue is full. */
  public void submit(String network, RawObject.Kind kind, byte[] id, byte[] bytes) {
    Pending p = new Pending(network, kind, id.clone(), bytes.clone());
    while (!queue.offer(p)) {
      if (queue.poll() != null) {
        dropped.incrementAndGet();
      }
    }
  }

  /**
   * Process up to {@code maxBatch} queued bodies: batch-claim per network, then PUT the {@code
   * UPLOAD}s. Returns the number of bodies processed. Safe to call from one thread (the worker or a
   * test).
   */
  public int drainBatch() {
    List<Pending> batch = new ArrayList<>(maxBatch);
    queue.drainTo(batch, maxBatch);
    if (batch.isEmpty()) {
      return 0;
    }
    // Group by network; remember each id's bytes (dedup within the batch — last wins).
    Map<String, Map<String, Pending>> byNetwork = new LinkedHashMap<>();
    for (Pending p : batch) {
      byNetwork
          .computeIfAbsent(p.network(), k -> new LinkedHashMap<>())
          .put(HexFormat.of().formatHex(p.id()), p);
    }
    for (var entry : byNetwork.entrySet()) {
      claimAndUpload(entry.getKey(), entry.getValue());
    }
    return batch.size();
  }

  private void claimAndUpload(String network, Map<String, Pending> byId) {
    List<ClaimRequest.ClaimItem> items = new ArrayList<>(byId.size());
    for (Pending p : byId.values()) {
      items.add(new ClaimRequest.ClaimItem(p.kind(), p.id()));
    }
    ClaimResponse resp;
    try {
      resp = client.claim(new ClaimRequest(network, items));
    } catch (RuntimeException coordinatorDown) {
      // Coordinator unreachable — drop this batch's bodies (ids already went to the ingest; the
      // body will be re-offered on a later sighting). Never propagate into the capture loop.
      dropped.addAndGet(byId.size());
      return;
    }
    for (ClaimResponse.ClaimResult result : resp.results()) {
      if (result.decision() != ClaimResponse.Decision.UPLOAD) {
        skipped.incrementAndGet();
        continue;
      }
      Pending p = byId.get(HexFormat.of().formatHex(result.id()));
      if (p == null) {
        continue;
      }
      try {
        client.putBody(result.putUrl(), p.bytes());
        uploaded.incrementAndGet();
      } catch (RuntimeException putFailed) {
        // The presigned PUT failed; another sentry's claim TTL will re-offer the body.
        dropped.incrementAndGet();
      }
    }
  }

  /** Start the background drain loop (virtual thread). */
  public void start(long pollMillis) {
    running = true;
    worker =
        Thread.ofVirtual()
            .name("bean-sentry-body-coordinator")
            .start(
                () -> {
                  while (running) {
                    try {
                      if (drainBatch() == 0) {
                        TimeUnit.MILLISECONDS.sleep(pollMillis);
                      }
                    } catch (InterruptedException e) {
                      Thread.currentThread().interrupt();
                      return;
                    } catch (RuntimeException keepGoing) {
                      // never let the drain loop die on a transient error
                    }
                  }
                });
  }

  public long uploadedCount() {
    return uploaded.get();
  }

  public long skippedCount() {
    return skipped.get();
  }

  public long droppedCount() {
    return dropped.get();
  }

  @Override
  public void close() {
    running = false;
    if (worker != null) {
      worker.interrupt();
    }
  }
}
