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
package com.zw3rk.bean.node.mithril.history;

import com.zw3rk.bean.node.mithril.ImmutableFileReconstructor;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Ordered parallel fetch for the history backfill. The archive fetch of chunk {@code k} (HTTP,
 * unpack, read) depends on no other chunk, so a pool of threads fetches a bounded window of chunks
 * ahead of the consumer while {@link #fetch} still hands them out strictly in chunk order. Only the
 * consumer ({@link HistoryBackfillRunner}) does the order-dependent work: digest check, hash-chain
 * link, range fold, appends.
 *
 * <p>The model is {@code com.zw3rk.bean.node.sync.TurboChunkSync}: a pool of fetch threads, a
 * reorder buffer keyed by chunk number, in-order application, a failure that stops the pool. It is
 * not shared code: TurboChunkSync bounds only a chunk count, has no byte bound, no end bound and no
 * cleanup, and extracting a common core would change its behaviour. This class adds those, because
 * the backfill's chunks run to 128 MiB of unpacked data (see {@link
 * HistoryBackfillRunner#requiredTempBytes()}).
 *
 * <p><b>Window.</b> Two bounds hold at once. (1) Count: chunk {@code c} is claimed only while
 * {@code c < next + maxChunks}, where {@code next} is the chunk the consumer asks for next, so at
 * most {@code maxChunks} chunks are in flight or buffered. (2) Bytes: a chunk other than {@code
 * next} is claimed only while the bytes already buffered (completed, not yet delivered) are below
 * {@code maxBufferedBytes}. The chunk the consumer needs next is always allowed, so the window
 * cannot deadlock. A chunk's size is known only when it completes, so the byte bound is soft by the
 * fetches already in flight: buffered bytes stay below {@code maxBufferedBytes + threads * (largest
 * chunk)}.
 *
 * <p><b>Failure.</b> A failed fetch of chunk {@code k} stops every claim and interrupts the fetches
 * of chunks above {@code k}; fetches below {@code k} finish, so the consumer still receives every
 * chunk before {@code k} and then sees the failure at {@code k} (and at every later call). The
 * transient-failure retry of {@link MithrilCdnClient} runs per chunk inside the delegate, before a
 * failure is final. Nothing above {@code lastChunk} is ever requested, and {@link #close()} stops
 * the threads, drops what is buffered, and waits for them, so the delegate's own scratch cleanup (a
 * {@code finally} in {@link MithrilCdnClient#fetch}) has run when it returns.
 *
 * <p><b>Trust.</b> The consumer verifies every chunk against the certified digest list before it
 * reaches a store; this class only moves bytes. Compose it OVER {@link CertifiedDigestsSource} so
 * that no archive is requested before the list is certified.
 */
public final class PrefetchingChunkSource implements ImmutableChunkSource, AutoCloseable {

  private static final long CLOSE_WAIT_MILLIS = 15_000;

  /** The shared budget {@link #close} gives all workers together; a seam for tests (AD67). */
  volatile long closeWaitMillis = CLOSE_WAIT_MILLIS;

  private final ImmutableChunkSource delegate;
  private final int threads;
  private final int maxChunks;
  private final long maxBufferedBytes;
  private final long lastChunk;

  private final ReentrantLock lock = new ReentrantLock();
  private final Condition changed = lock.newCondition();
  private final Map<Long, Buffered> done = new HashMap<>();
  private final Map<Long, Thread> inFlight = new HashMap<>();
  private final List<Thread> workers = new ArrayList<>();

  private boolean started;
  private boolean closed;
  private long next; // the chunk the consumer asks for next
  private long claim; // the next chunk a worker will take
  private long bufferedBytes;
  private long failedAt = Long.MAX_VALUE;
  private Throwable failure;

  private record Buffered(ImmutableFileReconstructor.Trio trio, long bytes) {}

  /**
   * @param threads fetch threads (1 or more)
   * @param maxChunks window size in chunks (at least {@code threads})
   * @param maxBufferedBytes soft bound on completed-but-undelivered bytes
   * @param lastChunk the last chunk ever requested, inclusive ({@code --to-chunk})
   */
  public PrefetchingChunkSource(
      ImmutableChunkSource delegate,
      int threads,
      int maxChunks,
      long maxBufferedBytes,
      long lastChunk) {
    if (threads < 1) {
      throw new IllegalArgumentException("threads must be at least 1: " + threads);
    }
    if (maxChunks < threads) {
      throw new IllegalArgumentException(
          "maxChunks (" + maxChunks + ") must be at least threads (" + threads + ")");
    }
    if (maxBufferedBytes < 1) {
      throw new IllegalArgumentException("maxBufferedBytes must be positive");
    }
    this.delegate = Objects.requireNonNull(delegate, "delegate");
    this.threads = threads;
    this.maxChunks = maxChunks;
    this.maxBufferedBytes = maxBufferedBytes;
    this.lastChunk = lastChunk;
  }

  @Override
  public ImmutableFileReconstructor.Trio fetch(long chunkNo) throws IOException {
    lock.lock();
    try {
      if (closed) {
        throw new IOException("prefetching chunk source is closed");
      }
      if (!started) {
        if (chunkNo > lastChunk) {
          throw new IllegalStateException(
              "chunk " + chunkNo + " is past the last chunk " + lastChunk);
        }
        started = true;
        next = chunkNo;
        claim = chunkNo;
        // ZD206: lastChunk - chunkNo + 1 overflows (to 0 threads, a silent hang) for a span that
        // reaches Long.MAX_VALUE; compare before adding one.
        long remaining = lastChunk - chunkNo; // chunks after this one; >= 0 (checked above)
        int n = remaining >= threads - 1L ? threads : (int) remaining + 1;
        for (int i = 0; i < n; i++) {
          Thread t =
              Thread.ofPlatform()
                  .daemon()
                  .name("history-prefetch-" + i)
                  .uncaughtExceptionHandler((th, e) -> workerDied(e))
                  .unstarted(this::work);
          workers.add(t);
          t.start();
        }
      }
      if (failedAt <= chunkNo) {
        throw failureFor(failedAt);
      }
      if (chunkNo != next) {
        throw new IllegalStateException(
            "chunks are delivered in order: expected " + next + " but asked for " + chunkNo);
      }
      while (!done.containsKey(chunkNo)) {
        if (failedAt <= chunkNo) {
          throw failureFor(failedAt);
        }
        if (closed) {
          throw new IOException("prefetching chunk source closed while waiting for " + chunkNo);
        }
        changed.awaitUninterruptibly();
      }
      Buffered b = done.remove(chunkNo);
      bufferedBytes -= b.bytes();
      next = chunkNo + 1;
      changed.signalAll();
      return b.trio();
    } finally {
      lock.unlock();
    }
  }

  /**
   * A worker died outside the guarded fetch (a bug, an Error): fail the whole source at the chunk
   * the consumer needs next, so the consumer sees it instead of waiting for a chunk no thread will
   * ever deliver.
   */
  private void workerDied(Throwable e) {
    lock.lock();
    try {
      if (next < failedAt) {
        failedAt = next;
        failure = e;
      }
      changed.signalAll();
    } finally {
      lock.unlock();
    }
  }

  private IOException failureFor(long chunk) {
    return new IOException("fetching chunk " + chunk + " failed: " + failure, failure);
  }

  /** One fetch thread: claim the next chunk inside the window, fetch it, publish it. */
  private void work() {
    while (true) {
      long idx;
      lock.lock();
      try {
        while (true) {
          if (closed || failedAt != Long.MAX_VALUE || claim > lastChunk) {
            return;
          }
          boolean inWindow = claim < next + maxChunks;
          boolean withinBytes = claim == next || bufferedBytes < maxBufferedBytes;
          if (inWindow && withinBytes) {
            break;
          }
          changed.awaitUninterruptibly();
        }
        idx = claim++;
        inFlight.put(idx, Thread.currentThread());
      } finally {
        lock.unlock();
      }

      ImmutableFileReconstructor.Trio trio = null;
      Throwable error = null;
      try {
        trio = delegate.fetch(idx);
      } catch (Throwable t) {
        error = t;
      }
      long bytes = trio == null ? 0 : sizeOf(trio);

      lock.lock();
      try {
        inFlight.remove(idx);
        if (error != null) {
          if (idx < failedAt && !closed) {
            failedAt = idx;
            failure = error;
            for (Map.Entry<Long, Thread> e : inFlight.entrySet()) {
              if (e.getKey() > idx) {
                e.getValue().interrupt();
              }
            }
          }
        } else if (!closed) {
          done.put(idx, new Buffered(trio, bytes));
          bufferedBytes += bytes;
        }
        changed.signalAll();
      } finally {
        lock.unlock();
      }
      Thread.interrupted(); // an interrupt aimed at the finished fetch must not leak into the next
    }
  }

  /** Sum of the three files' lengths, without cloning (the accessors clone per call). */
  private static long sizeOf(ImmutableFileReconstructor.Trio trio) {
    return trio.totalLength();
  }

  @Override
  public void close() {
    List<Thread> toJoin;
    lock.lock();
    try {
      closed = true;
      done.clear();
      bufferedBytes = 0;
      for (Thread t : inFlight.values()) {
        t.interrupt();
      }
      changed.signalAll();
      toJoin = new ArrayList<>(workers);
    } finally {
      lock.unlock();
    }
    // AD67: ONE shared deadline for all workers, not threads x the wait.
    final long deadline = System.nanoTime() + closeWaitMillis * 1_000_000L;
    for (Thread t : toJoin) {
      try {
        long remainingMillis = (deadline - System.nanoTime()) / 1_000_000L;
        if (remainingMillis <= 0) {
          break;
        }
        t.join(remainingMillis);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }
}
