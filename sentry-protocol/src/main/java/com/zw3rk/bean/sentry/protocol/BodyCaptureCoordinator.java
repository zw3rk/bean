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
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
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
  private final long maxQueueBytes;
  private final AtomicLong queuedBytes = new AtomicLong();
  private final AtomicLong uploaded = new AtomicLong();
  private final AtomicLong skipped = new AtomicLong();
  // Drops split by reason so we can tell apart "egress can't keep up" from "coordinator is down":
  //   backpressure — the queue (count or byte budget) overflowed, oldest bodies shed (egress slow);
  //   coordinator  — claim() failed, the whole batch dropped (the coordinator is UNREACHABLE — a
  //                  real problem, logged below); upload — a presigned PUT to R2 failed.
  private final AtomicLong droppedBackpressure = new AtomicLong();
  private final AtomicLong droppedCoordinator = new AtomicLong();
  private final AtomicLong droppedUpload = new AtomicLong();

  /**
   * Max concurrent R2 PUTs per batch — parallelise the (independent, I/O-bound) uploads so the
   * egress drains faster and backpressure-shedding stays rare (safety net).
   */
  private static final int UPLOAD_PARALLELISM = 6;

  /** Retry a failed presigned R2 PUT this many times (transient errors usually recover). */
  private static final int PUT_RETRIES = 2;

  /** Base backoff between PUT retries (doubles per attempt: 100 ms, 200 ms). */
  private static final long PUT_RETRY_BACKOFF_MILLIS = 100;

  /** Throttle the coordinator-unreachable warning so a sustained outage does not flood the log. */
  private static final long COORDINATOR_WARN_THROTTLE_NANOS = 30_000_000_000L; // 30 s

  private final AtomicLong lastCoordinatorWarnNanos = new AtomicLong(Long.MIN_VALUE);

  // Bounded-parallel PUT pool: virtual threads gated by a semaphore so at most UPLOAD_PARALLELISM
  // PUTs run at once (independent I/O — the worker fans a batch out then joins it).
  private final ExecutorService uploadPool = Executors.newVirtualThreadPerTaskExecutor();
  private final Semaphore uploadSlots = new Semaphore(UPLOAD_PARALLELISM);

  private volatile boolean running;
  private Thread worker;

  public BodyCaptureCoordinator(CoordinatorClient client, int queueCapacity, int maxBatch) {
    this(client, queueCapacity, maxBatch, Long.MAX_VALUE);
  }

  /**
   * As above, additionally bounding the queue by TOTAL BYTES (review R1): block bodies are large
   * (~90 KB+), so a count-only bound could pin hundreds of MB during a coordinator outage and OOM a
   * small VM. Drop-oldest by bytes keeps the heap footprint flat.
   */
  public BodyCaptureCoordinator(
      CoordinatorClient client, int queueCapacity, int maxBatch, long maxQueueBytes) {
    this.client = client;
    this.queue = new ArrayBlockingQueue<>(queueCapacity);
    this.maxBatch = maxBatch;
    this.maxQueueBytes = maxQueueBytes;
  }

  /** Enqueue a fetched body; non-blocking, drops the oldest to honour the byte + count bounds. */
  public void submit(String network, RawObject.Kind kind, byte[] id, byte[] bytes) {
    Pending p = new Pending(network, kind, id.clone(), bytes.clone());
    // Drop oldest until the new body fits BOTH the byte budget and the count capacity (raw bodies
    // shed first under pressure, §6.2). Byte accounting is approximate under concurrent submits —
    // fine for a best-effort buffer.
    while (queue.remainingCapacity() == 0 || queuedBytes.get() + p.bytes().length > maxQueueBytes) {
      Pending old = queue.poll();
      if (old == null) {
        break; // queue empty and the body alone exceeds the budget — let this one through
      }
      queuedBytes.addAndGet(-old.bytes().length);
      droppedBackpressure.incrementAndGet(); // egress can't keep up — shed the oldest raw body
    }
    if (queue.offer(p)) {
      queuedBytes.addAndGet(p.bytes().length);
    } else {
      droppedBackpressure.incrementAndGet();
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
    long bytes = 0;
    for (Pending p : batch) {
      bytes += p.bytes().length;
    }
    queuedBytes.addAndGet(-bytes);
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
      // Coordinator UNREACHABLE — a real problem (not best-effort shedding): drop this batch's
      // bodies
      // (ids already went to the ingest; the unconfirmed claim's TTL re-offers the body to
      // whichever
      // sentry fetches it next). Never propagate into the capture loop. Log it (throttled).
      droppedCoordinator.addAndGet(byId.size());
      warnCoordinatorUnreachable(network, byId.size(), coordinatorDown);
      return;
    }
    // Fan the (independent) PUTs out across the bounded pool, then join — so a batch's uploads run
    // concurrently (bounded by UPLOAD_PARALLELISM) instead of one slow PUT at a time.
    List<Future<?>> uploads = new ArrayList<>();
    for (ClaimResponse.ClaimResult result : resp.results()) {
      if (result.decision() != ClaimResponse.Decision.UPLOAD) {
        skipped.incrementAndGet();
        continue;
      }
      Pending p = byId.get(HexFormat.of().formatHex(result.id()));
      if (p == null) {
        continue;
      }
      String url = result.putUrl();
      byte[] bytes = p.bytes();
      uploads.add(
          uploadPool.submit(
              () -> {
                uploadSlots.acquireUninterruptibly();
                try {
                  uploadWithRetries(url, bytes);
                } finally {
                  uploadSlots.release();
                }
              }));
    }
    for (Future<?> u : uploads) {
      try {
        u.get();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      } catch (ExecutionException ignored) {
        // uploadWithRetries already accounts the outcome (uploaded/droppedUpload); never propagate
      }
    }
  }

  /**
   * PUT one body to R2, retrying a transient failure {@link #PUT_RETRIES} times (small backoff)
   * before giving up — a presigned PUT usually succeeds on a second try, and retrying is
   * memory-safe (the body is already in hand, no queue growth). On exhaustion the body is dropped
   * (the claim TTL re-offers it fleet-wide).
   */
  private void uploadWithRetries(String putUrl, byte[] bytes) {
    for (int attempt = 0; ; attempt++) {
      try {
        client.putBody(putUrl, bytes);
        uploaded.incrementAndGet();
        return;
      } catch (RuntimeException putFailed) {
        if (attempt >= PUT_RETRIES) {
          droppedUpload.incrementAndGet();
          return;
        }
        try {
          Thread.sleep(PUT_RETRY_BACKOFF_MILLIS << attempt); // 100 ms, 200 ms
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          droppedUpload.incrementAndGet();
          return;
        }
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

  /** Total bodies dropped (sum of all reasons) — backward-compatible. */
  public long droppedCount() {
    return droppedBackpressure.get() + droppedCoordinator.get() + droppedUpload.get();
  }

  /**
   * Dropped because the queue overflowed — the egress can't keep up (consider parallel uploads).
   */
  public long droppedBackpressureCount() {
    return droppedBackpressure.get();
  }

  /** Dropped because the coordinator was unreachable (claim failed) — a real problem. */
  public long droppedCoordinatorCount() {
    return droppedCoordinator.get();
  }

  /** Dropped because the presigned R2 PUT failed. */
  public long droppedUploadCount() {
    return droppedUpload.get();
  }

  /** Log the coordinator-unreachable case loudly but throttled (a sustained outage repeats it). */
  private void warnCoordinatorUnreachable(String network, int count, RuntimeException cause) {
    long now = System.nanoTime();
    long last = lastCoordinatorWarnNanos.get();
    if (now - last >= COORDINATOR_WARN_THROTTLE_NANOS
        && lastCoordinatorWarnNanos.compareAndSet(last, now)) {
      System.err.println(
          "bean-sentry: coordinator UNREACHABLE — dropping "
              + count
              + " body upload(s) for "
              + network
              + " ("
              + cause
              + "); ids already captured, body re-offered on the claim's TTL");
    }
  }

  /** Current bytes held in the queue — bounded by {@code maxQueueBytes} (R1). */
  public long queuedBytes() {
    return queuedBytes.get();
  }

  @Override
  public void close() {
    running = false;
    if (worker != null) {
      worker.interrupt();
    }
    uploadPool.shutdownNow();
  }
}
