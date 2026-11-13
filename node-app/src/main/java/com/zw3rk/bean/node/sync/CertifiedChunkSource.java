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

import java.util.Objects;
import java.util.concurrent.atomic.LongAdder;

/**
 * The chunk tool's gate (C7, option 1A of the import residue design): every chunk a {@link
 * ChunkSource} serves is checked against the Mithril-certified digest list ({@link
 * CertifiedChunkDigests#requireChunk}) on the fetch thread, before {@link TurboChunkSync} hands its
 * blocks to the store. A chunk that is not the certified file throws, and the run stops on it
 * naming the chunk and both digests; there is no setting that turns the check off or into a
 * warning.
 *
 * <p>The source ends at the certified tip: {@link #chunkCount} is the smaller of what the source
 * holds and what the list certifies. {@link #stopsAtCertifiedTip} tells the tool that chunks were
 * left for the node's own follow.
 *
 * <p>Only the {@code .chunk} file is checked: it holds the blocks, it is its own certified entry of
 * the list, and the tool reads nothing else (the two index files carry no block content).
 *
 * <p>Per-phase timer, default off ({@code -Dcardano.bean.sync.certify.timers=true}): the SHA-256
 * wall time and bytes of the check, summed over the fetch threads ({@link #timerLine}).
 */
public final class CertifiedChunkSource implements ChunkSource {

  /** Arms the check's timer; only the string {@code true} does. */
  public static final String TIMERS_PROPERTY = "cardano.bean.sync.certify.timers";

  private final ChunkSource delegate;
  private final CertifiedChunkDigests certified;
  private final boolean timed;
  private final LongAdder checkNanos = new LongAdder();
  private final LongAdder checkedBytes = new LongAdder();
  private final LongAdder checkedChunks = new LongAdder();

  public CertifiedChunkSource(ChunkSource delegate, CertifiedChunkDigests certified) {
    this(delegate, certified, Boolean.getBoolean(TIMERS_PROPERTY));
  }

  CertifiedChunkSource(ChunkSource delegate, CertifiedChunkDigests certified, boolean timed) {
    this.delegate = Objects.requireNonNull(delegate, "delegate");
    this.certified = Objects.requireNonNull(certified, "certified");
    this.timed = timed;
  }

  @Override
  public long chunkCount() {
    return Math.min(delegate.chunkCount(), certified.chunkCount());
  }

  /** Whether the source holds chunks past the certified tip, which this run leaves alone. */
  public boolean stopsAtCertifiedTip() {
    return delegate.chunkCount() > certified.chunkCount();
  }

  /** The chunks the source holds (the certified ones and any past the tip). */
  public long sourceChunkCount() {
    return delegate.chunkCount();
  }

  @Override
  public boolean certifiesEmptyChunks() {
    return true; // fetchChunk checks every chunk, an empty one too, against the certified list
  }

  @Override
  public byte[] fetchChunk(long index) {
    byte[] chunk = delegate.fetchChunk(index);
    long t0 = timed ? System.nanoTime() : 0;
    certified.requireChunk(index, chunk);
    if (timed) {
      checkNanos.add(System.nanoTime() - t0);
      checkedBytes.add(chunk.length);
      checkedChunks.increment();
    }
    return chunk;
  }

  /** The check's timer line, or empty when the timer is off. */
  public String timerLine() {
    if (!timed) {
      return "";
    }
    double ms = checkNanos.sum() / 1e6;
    return String.format(
        "certify: chunks=%d bytes=%d sha256=%.1f ms (summed over fetch threads, %.1f MB/s per"
            + " thread)",
        checkedChunks.sum(),
        checkedBytes.sum(),
        ms,
        checkedBytes.sum() / 1e6 / Math.max(ms / 1e3, 1e-9));
  }
}
