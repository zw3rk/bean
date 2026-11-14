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
package com.zw3rk.bean.consensus.utxo;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

/**
 * Coalesces concurrent {@code GetUTxOByAddress} queries into shared full scans (the 2026-11-14 LSQ
 * collapse fix).
 *
 * <p><b>Why.</b> Without an address index every by-address answer is a full UTxO scan,
 * single-flight so concurrent scans cannot multiply heap. 142 flood wallets each asking for their
 * own address meant 142 back-to-back scans (~5.5 s each on the Leios producer): ~13 minutes per
 * round, while the clients gave up after 300 s and reconnected — so the queue never drained. A scan
 * costs the same whether it filters on one address or on a thousand, so the queries waiting while a
 * scan runs are answered together by the NEXT scan: N concurrent queries cost about two scans, not
 * N.
 *
 * <p><b>Leader/follower.</b> A caller enqueues its {@link Request}. When no scan is running, the
 * first caller to notice takes every queued request ({@link #drainLocked}) and runs one scan for
 * all of them outside the lock; the others wait on a condition and are woken when their batch
 * completes. A request that arrives while a scan runs is never added to it: every answer comes from
 * a scan that started after its query arrived, exactly as if it had run alone.
 *
 * <p><b>Dead work.</b> A request whose client has gone ({@link Request#clientOpen} false — the N2C
 * connection closed) is dropped before its scan starts, both while it waits (checked every {@link
 * #CLIENT_CHECK_NANOS}) and when a batch is drained, and fails with {@link
 * QueryAbandonedException}. An interrupted waiter that is still queued leaves the queue the same
 * way. A request already inside a running scan is answered normally — the scan is shared, so there
 * is nothing to cancel.
 *
 * <p>{@code -Dcardano.bean.n2c.utxoScanCoalesce=false} turns batching off (one request per scan,
 * the old cost) while keeping the dead-work drop — an operational kill switch, not a tuning knob.
 */
final class ByAddressBatcher {

  /** System property: {@code false} runs one scan per query (no batching). */
  static final String COALESCE_PROPERTY = "cardano.bean.n2c.utxoScanCoalesce";

  /** How often a waiting request re-checks that its client is still there. */
  static final long CLIENT_CHECK_NANOS = TimeUnit.MILLISECONDS.toNanos(250);

  /** A by-address query was dropped without a scan because its client had gone. */
  static final class QueryAbandonedException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    QueryAbandonedException(String message) {
      super(message);
    }
  }

  /**
   * One pending query. The scanning leader writes {@link #answer} or {@link #failure} before {@link
   * #done} is set under the batcher lock, so a waiter that sees {@code done} sees the outcome.
   */
  static final class Request {
    final byte[] addressSetCbor;
    final SnapshotUtxoLsm.AddressSet wanted;
    final int maxBytes;
    private final BooleanSupplier clientOpen;
    byte[] answer;
    RuntimeException failure;
    private boolean done; // guarded by the batcher lock

    Request(
        byte[] addressSetCbor,
        SnapshotUtxoLsm.AddressSet wanted,
        int maxBytes,
        BooleanSupplier clientOpen) {
      this.addressSetCbor = addressSetCbor;
      this.wanted = wanted;
      this.maxBytes = maxBytes;
      this.clientOpen = clientOpen;
    }

    /** Whether the client is known to be gone. A probe that throws counts as "still there". */
    boolean clientGone() {
      if (clientOpen == null) {
        return false;
      }
      try {
        return !clientOpen.getAsBoolean();
      } catch (RuntimeException probeFailed) {
        return false;
      }
    }
  }

  /**
   * Runs one scan for a batch. Must leave every request with an {@link Request#answer} or a {@link
   * Request#failure}; a throw fails every request it left without one.
   */
  @FunctionalInterface
  interface BatchScan {
    void scan(List<Request> batch);
  }

  private final ReentrantLock lock = new ReentrantLock();
  private final Condition batchDone = lock.newCondition();
  private final ArrayDeque<Request> pending = new ArrayDeque<>(); // guarded by lock
  private boolean scanning; // guarded by lock
  private int lastDropped; // guarded by lock; requests abandoned by the latest drain
  private final ByAddressScanMetrics metrics;
  private volatile boolean coalesce =
      Boolean.parseBoolean(System.getProperty(COALESCE_PROPERTY, "true"));

  ByAddressBatcher(ByAddressScanMetrics metrics) {
    this.metrics = metrics;
  }

  /** Tests and the harness: switch batching on or off (the {@link #COALESCE_PROPERTY} default). */
  void coalesce(boolean on) {
    coalesce = on;
  }

  /**
   * Answer {@code req}, by a scan this thread leads or by one another caller leads.
   *
   * @return the encoded answer (owned by the request; the caller copies before sharing)
   * @throws QueryAbandonedException if the client went away (or the thread was interrupted) before
   *     a scan picked the request up
   * @throws RuntimeException the scan's failure for this request
   */
  byte[] submit(Request req, BatchScan scan) {
    boolean interrupted = false;
    Error leaderError = null;
    metrics.enterWait();
    lock.lock();
    try {
      pending.addLast(req);
      while (!req.done) {
        if (!scanning) {
          List<Request> batch = drainLocked();
          if (batch.isEmpty()) {
            continue; // every queued request (this one included) was abandoned
          }
          scanning = true;
          int dropped = lastDropped;
          lock.unlock();
          long t0 = System.nanoTime();
          try {
            leaderError = runBatch(batch, scan);
          } finally {
            long nanos = System.nanoTime() - t0;
            lock.lock();
            scanning = false;
            for (Request r : batch) {
              r.done = true;
            }
            metrics.scanned(batch.size(), dropped, nanos);
            batchDone.signalAll();
          }
          continue;
        }
        if (req.clientGone() && pending.remove(req)) {
          abandonLocked(req, "N2C client connection closed while its GetUTxOByAddress waited");
          continue;
        }
        try {
          batchDone.awaitNanos(CLIENT_CHECK_NANOS);
        } catch (InterruptedException e) {
          interrupted = true;
          if (pending.remove(req)) {
            abandonLocked(req, "interrupted while its GetUTxOByAddress waited");
          }
          // else: already inside a running scan — wait for its (shared) answer.
        }
      }
    } finally {
      lock.unlock();
      metrics.exitWait();
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
    if (leaderError != null) {
      throw leaderError;
    }
    if (req.failure != null) {
      throw req.failure;
    }
    return req.answer;
  }

  /**
   * Take the queued requests for the next scan — all of them when coalescing, else the oldest —
   * dropping (failing) every one whose client has gone. Caller holds the lock.
   */
  private List<Request> drainLocked() {
    List<Request> batch = new ArrayList<>();
    int dropped = 0;
    while (!pending.isEmpty()) {
      Request r = pending.pollFirst();
      if (r.clientGone()) {
        abandonLocked(r, "N2C client connection closed before its GetUTxOByAddress scan started");
        dropped++;
        continue;
      }
      batch.add(r);
      if (!coalesce) {
        break;
      }
    }
    lastDropped = dropped;
    return batch;
  }

  private void abandonLocked(Request r, String why) {
    r.failure = new QueryAbandonedException(why);
    r.done = true;
    metrics.abandoned();
    batchDone.signalAll();
  }

  /**
   * Run {@code scan} and make sure every request leaves with an outcome.
   *
   * @return an {@link Error} the scan threw, for the leader to rethrow; the batch's other requests
   *     fail with it wrapped
   */
  private static Error runBatch(List<Request> batch, BatchScan scan) {
    Throwable failed = null;
    try {
      scan.scan(batch);
    } catch (RuntimeException | Error e) {
      failed = e;
    }
    for (Request r : batch) {
      if (r.answer == null && r.failure == null) {
        r.failure =
            failed instanceof RuntimeException re
                ? re
                : new IllegalStateException("GetUTxOByAddress scan failed", failed);
      }
    }
    return failed instanceof Error err ? err : null;
  }
}
