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
 * <p><b>Heap bound.</b> A batch never holds more answer bytes at once than one lone answer may (its
 * largest {@code maxBytes}) plus one entry: the scan defers requests that would cross that budget
 * ({@link Request#deferred}) and they return to the head of the queue for the next scan.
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

    /**
     * Set by the scan instead of an outcome when answering this request would push the batch past
     * its byte budget ({@link SnapshotUtxoLsm}'s N2 bound): the request goes back to the head of
     * the queue for the next scan, which still started after it arrived.
     */
    boolean deferred;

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

    /** Why the probe declared the client gone, when it did so by throwing an {@link Error}. */
    private Throwable probeError;

    /**
     * Whether the client is known to be gone. A probe that throws a RuntimeException counts as
     * "still there" (a flaky probe must not drop a live client); one that throws an {@link Error}
     * counts as gone, so that request alone is abandoned (with the Error as cause) instead of the
     * Error escaping into whichever caller happened to drain the queue.
     */
    boolean clientGone() {
      if (clientOpen == null) {
        return false;
      }
      try {
        return !clientOpen.getAsBoolean();
      } catch (RuntimeException probeFailed) {
        return false;
      } catch (Error probeFailed) {
        probeError = probeFailed;
        return true;
      }
    }
  }

  /**
   * Runs one scan for a batch. Must leave every request with an {@link Request#answer}, a {@link
   * Request#failure}, or {@link Request#deferred} set — never deferring the batch's first request,
   * so every scan finishes at least one; a throw fails every request it left without an outcome.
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
    List<String> logLines = new ArrayList<>(1); // per-scan log lines, written outside the lock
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
          // The scan is shared: an interrupt meant for this caller must not fail it for the others
          // (a FileChannel read would throw ClosedByInterruptException). Restored afterwards.
          boolean leaderInterrupted = Thread.interrupted();
          long t0 = System.nanoTime();
          try {
            leaderError = runBatch(batch, scan);
          } finally {
            long nanos = System.nanoTime() - t0;
            if (leaderInterrupted) {
              interrupted = true;
            }
            lock.lock();
            scanning = false;
            int answered = 0;
            // Deferred requests go back to the head of the queue, oldest first, ahead of newcomers.
            for (int i = batch.size() - 1; i >= 0; i--) {
              Request r = batch.get(i);
              if (r.deferred) {
                r.deferred = false;
                pending.addFirst(r);
              } else {
                r.done = true;
                answered++;
              }
            }
            String line = metrics.scanned(answered, batch.size() - answered, dropped, nanos);
            if (line != null) {
              logLines.add(line);
            }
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
      for (String line : logLines) {
        metrics.log(line); // never under the batcher lock: a stalled logger must not stall callers
      }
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
      if (r.clientGone()) { // never throws: an Error from the probe counts as gone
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
    QueryAbandonedException e = new QueryAbandonedException(why);
    if (r.probeError != null) {
      e.initCause(r.probeError);
    }
    r.failure = e;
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
      if (failed != null) {
        r.deferred = false; // a failed scan fails the whole batch, deferred requests included
      }
      if (r.answer == null && r.failure == null && !r.deferred) {
        r.failure =
            failed instanceof RuntimeException re
                ? re
                : new IllegalStateException("GetUTxOByAddress scan failed", failed);
      }
    }
    return failed instanceof Error err ? err : null;
  }
}
