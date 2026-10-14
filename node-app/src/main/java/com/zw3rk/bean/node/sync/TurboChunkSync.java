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
 * A permit semaphore bounds the chunks held in memory. Resumable: start at the chunk index after
 * what is already stored.
 */
public final class TurboChunkSync {

  private final ChunkSource source;
  private final ChainStore store;
  private final int fetchThreads;

  public TurboChunkSync(ChunkSource source, ChainStore store, int fetchThreads) {
    this.source = source;
    this.store = store;
    this.fetchThreads = fetchThreads;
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
                        byte[] chunk = source.fetchChunk(idx);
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
        if (blocks.isEmpty()) {
          // P33: an announced chunk holds blocks. An empty body decodes to no block, links to
          // nothing and fails nothing, so a source could end the chain at any chunk boundary and
          // the run would still report every index as applied. Refuse it as a truncation.
          throw new IllegalStateException(
              "chunk " + idx + " is empty (" + chunk.length + " bytes): the source is truncated");
        }
        List<byte[]> raw = new ArrayList<>(blocks.size());
        for (ImmutableChunk.Block b : blocks) {
          raw.add(b.raw());
        }
        if (idx == startChunk) {
          // P38: a run killed mid-chunk left a stored prefix of this chunk; continue after it.
          raw = store.dropStoredPrefix(raw);
        }
        if (!raw.isEmpty()) {
          store.applyAndStore(raw);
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
}
