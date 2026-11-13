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
package com.zw3rk.bean.node.sync;

import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Turbo bulk-chunk sync (M8-net #29) — the answer to the ChainSync header limit. Instead of a
 * single ChainSync stream emitting one point at a time (which caps the from-genesis network sync at
 * a few thousand points/s regardless of how many BlockFetch connections feed off it), the turbo
 * path pulls whole immutable <b>chunk files</b> from a {@link ChunkSource} <b>in parallel</b> —
 * each chunk is a contiguous run of blocks, so no per-block protocol round-trip is needed at all.
 * Chunks are fetched out of order by a pool of threads, reordered, and applied in chain order
 * through the same {@link ChainStore} (sharded-parallel validate: UTXOW witnesses + value
 * conservation + UTxO fold, then chain-link + store). The bottleneck becomes the download bandwidth
 * and the (now fully parallel) validation — never a single sequential header stream.
 *
 * <pre>
 *   ChunkSource ──▶ fetch pool (N threads, parallel) ──▶ reorder buffer ──▶ ChainStore (validate+store)
 * </pre>
 *
 * A permit semaphore bounds the chunks held in memory, and a byte budget bounds what they weigh.
 * Resumable: start at the chunk index after what is already stored.
 */
public final class TurboChunkSync {

  /** Default bound on the bytes the in-flight chunks reserve (Q28). */
  public static final long DEFAULT_MAX_BUFFERED_BYTES = 512L << 20;

  /** Default size assumed for a chunk before it is fetched (a Mithril chunk is ~25 MB). */
  public static final long DEFAULT_EXPECTED_CHUNK_BYTES = 32L << 20;

  private final ChunkSource source;
  private final ChainStore store;
  private final int fetchThreads;
  private final long maxBufferedBytes;
  private final long expectedChunkBytes;

  /**
   * Test seam (b127): called by a fetcher with the index it just took, before it asks the budget
   * for admission. Lets a test hold the oldest chunk's fetcher back so the others reach the budget
   * first. A no-op in production.
   */
  private final java.util.function.LongConsumer beforeAdmission;

  public TurboChunkSync(ChunkSource source, ChainStore store, int fetchThreads) {
    this(source, store, fetchThreads, DEFAULT_MAX_BUFFERED_BYTES, DEFAULT_EXPECTED_CHUNK_BYTES);
  }

  /**
   * @param maxBufferedBytes the bytes the chunks in flight may reserve (Q28): a fetch of a chunk
   *     other than the next one to apply starts only while the reserved bytes plus {@code
   *     expectedChunkBytes} stay within it. The next chunk to apply is always admitted, so a slow
   *     oldest chunk cannot stall the run. A body larger than expected is counted when it arrives,
   *     so the overshoot is at most one body per fetcher.
   * @param expectedChunkBytes what a chunk is assumed to weigh until it has been fetched
   */
  public TurboChunkSync(
      ChunkSource source,
      ChainStore store,
      int fetchThreads,
      long maxBufferedBytes,
      long expectedChunkBytes) {
    this(source, store, fetchThreads, maxBufferedBytes, expectedChunkBytes, idx -> {});
  }

  /** As above, with the {@link #beforeAdmission} test seam. */
  TurboChunkSync(
      ChunkSource source,
      ChainStore store,
      int fetchThreads,
      long maxBufferedBytes,
      long expectedChunkBytes,
      java.util.function.LongConsumer beforeAdmission) {
    if (fetchThreads < 1 || maxBufferedBytes < 1 || expectedChunkBytes < 1) {
      throw new IllegalArgumentException("fetchThreads, maxBufferedBytes and chunk size are > 0");
    }
    this.source = source;
    this.store = store;
    this.fetchThreads = fetchThreads;
    this.maxBufferedBytes = maxBufferedBytes;
    this.expectedChunkBytes = expectedChunkBytes;
    this.beforeAdmission = beforeAdmission;
  }

  /** What one turbo run accomplished. */
  public record Result(
      long chunksApplied, long blocksStored, long chainLinkViolations, long witnessViolations) {}

  /** Validate + store chunks {@code [startChunk, chunkCount)} in chain order. */
  public Result run(long startChunk) {
    long total = source.chunkCount();
    Object lock = new Object();
    Map<Long, byte[]> ready = new HashMap<>();
    AtomicLong nextToFetch = new AtomicLong(startChunk);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    // Bound chunks held in memory (each ~25 MB): produced-but-unapplied ≤ this.
    Semaphore inFlight = new Semaphore(2 * fetchThreads + 2);
    // Q28: and bound them in bytes. `reserved` is guarded by `budget`; `nextApply` is the chunk the
    // consumer applies next (always admitted).
    ReentrantLock budget = new ReentrantLock();
    Condition changed = budget.newCondition();
    long[] reserved = {0};
    long[] nextApply = {startChunk};
    // The chunks that hold a reservation now. The next chunk to apply is always admitted, even over
    // the budget, so the others must leave room for it while it has not reserved yet (b127): a
    // fetcher that reaches the budget before the oldest chunk's fetcher must not spend that room.
    java.util.Set<Long> holding = new java.util.HashSet<>();

    List<Thread> fetchers = new ArrayList<>();
    for (int i = 0; i < fetchThreads; i++) {
      fetchers.add(
          Thread.ofVirtual()
              .name("turbo-fetch-" + i)
              .start(
                  () -> {
                    try {
                      long idx;
                      while ((idx = nextToFetch.getAndIncrement()) < total
                          && failure.get() == null) {
                        inFlight.acquire();
                        beforeAdmission.accept(idx);
                        budget.lockInterruptibly();
                        try {
                          while (idx != nextApply[0]
                              && reserved[0]
                                      + expectedChunkBytes
                                      + (holding.contains(nextApply[0]) ? 0 : expectedChunkBytes)
                                  > maxBufferedBytes) {
                            changed.await();
                          }
                          reserved[0] += expectedChunkBytes;
                          holding.add(idx);
                        } finally {
                          budget.unlock();
                        }
                        byte[] chunk = source.fetchChunk(idx);
                        budget.lock();
                        try {
                          reserved[0] += chunk.length - expectedChunkBytes;
                          changed.signalAll();
                        } finally {
                          budget.unlock();
                        }
                        synchronized (lock) {
                          ready.put(idx, chunk);
                          lock.notifyAll();
                        }
                      }
                    } catch (InterruptedException e) {
                      Thread.currentThread().interrupt();
                    } catch (Throwable t) {
                      failure.compareAndSet(null, t);
                      synchronized (lock) {
                        lock.notifyAll();
                      }
                    }
                  }));
    }

    try {
      for (long idx = startChunk; idx < total; idx++) {
        byte[] chunk;
        synchronized (lock) {
          while (!ready.containsKey(idx) && failure.get() == null) {
            // #197 NOTE (audited, deliberately NOT converted): this timed Object.wait is safe ONLY
            // because run() executes on a PLATFORM thread (TurboChunkSyncMain's main thread) — the
            // vthread fetchers above never wait here, they only notifyAll. A platform thread's
            // monitor wait cannot pin an FJP carrier. If run() is ever moved onto a virtual
            // thread, convert this to the ReentrantLock/Condition pattern first (see
            // Mempool.awaitChange, 6ca149ab4; RCA lode/reports/2026-07-18-197-wedge-birth-rca.md).
            lock.wait(1000);
          }
          if (failure.get() != null) {
            break;
          }
          chunk = ready.remove(idx);
        }
        // Each chunk's blocks validated + stored in one batch — the store's shard-parallel fold +
        // witness check run across all cores (the chunk is all-segwit for the deep eras).
        List<ImmutableChunk.Block> blocks = ImmutableChunk.blocks(chunk);
        if (blocks.isEmpty() && !acceptsEmptyChunks(source)) {
          // P33: an announced chunk holds blocks. An empty body decodes to no block, links to
          // nothing and fails nothing, so a source could end the chain at any chunk boundary and
          // the run would still report every index as applied. Refuse it as a truncation, unless
          // the source has checked the empty file against a certified digest: the ImmutableDB
          // writes a chunk file for every chunk number, and a chunk no block landed in (a slow
          // stretch on preprod) is a legitimate, certified, empty file. Fail closed: only the
          // final CertifiedChunkSource qualifies, see acceptsEmptyChunks.
          throw new IllegalStateException(
              "chunk " + idx + " is empty (" + chunk.length + " bytes): the source is truncated");
        }
        if (!blocks.isEmpty()) {
          List<byte[]> raw = new ArrayList<>(blocks.size());
          for (ImmutableChunk.Block b : blocks) {
            raw.add(b.raw());
          }
          // Decode once: the prefix drop and the store below share the batch's metas instead of
          // decoding the remaining suffix a second time.
          ChainStore.DecodedBatch batch = store.decodeBatch(raw);
          if (idx == startChunk) {
            // P38: a run killed mid-chunk left a stored prefix of this chunk; continue after it.
            batch = store.dropStoredPrefix(batch);
          }
          if (!batch.blocks().isEmpty()) {
            store.applyAndStore(batch);
          }
        }
        budget.lock();
        try {
          reserved[0] -= chunk.length;
          holding.remove(idx);
          nextApply[0] = idx + 1;
          changed.signalAll();
        } finally {
          budget.unlock();
        }
        inFlight.release();
      }
    } catch (Throwable t) {
      failure.compareAndSet(null, t);
    } finally {
      for (Thread t : fetchers) {
        t.interrupt();
      }
      inFlight.release(fetchThreads + 2);
    }
    Throwable t = failure.get();
    if (t != null) {
      throw new RuntimeException("turbo chunk sync failed: " + t, t);
    }
    return new Result(
        total - startChunk,
        store.storedBlocks(),
        store.chainLinkViolations(),
        store.replay().witnessViolations());
  }

  /**
   * Whether an empty chunk from {@code source} is a certified empty file rather than a truncation.
   * Fail closed: the source must BE a {@link CertifiedChunkSource} (a final class that checks every
   * chunk against the certified digest list) and say so. A wrapper that merely forwards {@link
   * ChunkSource#certifiesEmptyChunks()} is not enough, it may sit above a source that checks
   * nothing.
   */
  static boolean acceptsEmptyChunks(ChunkSource source) {
    return source instanceof CertifiedChunkSource && source.certifiesEmptyChunks();
  }
}
