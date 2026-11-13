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


/**
 * A source of immutable <b>chunk files</b> for the turbo bulk sync (M8-net #29) — each chunk is a
 * cardano-node ImmutableDB chunk (a contiguous run of era-tagged blocks, the on-disk format {@link
 * com.zw3rk.bean.consensus.runtime.ImmutableChunk} decodes). The turbo path fetches whole chunks in
 * <b>bulk and in parallel</b> (HTTP / disk), bypassing the ChainSync header protocol whose
 * one-point-at-a-time stream caps the from-genesis network sync. Chunks are addressed by index so a
 * pool of fetch threads can pull them out of order and a reorder buffer applies them in chain
 * order.
 *
 * <p>Implementations must be safe to call {@link #fetchChunk} concurrently from many threads (the
 * turbo engine fans out). The bytes returned are a complete chunk, ready for {@code
 * ImmutableChunk.blocks}.
 */
public interface ChunkSource {

  /** The number of chunks available (chunk indices {@code 0 .. count()-1}), in chain order. */
  long chunkCount();

  /**
   * Fetch the {@code index}-th chunk's bytes (the whole chunk). Thread-safe: the turbo engine calls
   * this concurrently for distinct indices.
   */
  byte[] fetchChunk(long index);

  /**
   * True when every chunk this source returns, an empty one included, was checked against a
   * certified digest before it was returned. Only then is an empty chunk (one no block landed in,
   * which the ImmutableDB still writes as a file) accepted rather than refused as a truncation.
   *
   * <p>The flag alone is not trusted: {@link TurboChunkSync} also requires the source to be a
   * {@link CertifiedChunkSource}, so a wrapper that forwards this flag does not reopen the P33
   * refusal. Do not override it elsewhere.
   */
  default boolean certifiesEmptyChunks() {
    return false;
  }
}
