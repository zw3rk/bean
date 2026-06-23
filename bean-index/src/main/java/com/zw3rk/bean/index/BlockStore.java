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
package com.zw3rk.bean.index;

import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Whole-block retrieval (ADR-0011) — the backing for UtxoRPC {@code SyncService.FetchBlock}/{@code
 * DumpHistory} and the Ogmios {@code nextBlock} firehose, which need entire blocks (the match index
 * keeps only tx/derived data, not whole blocks). Blocks are returned as their raw era-tagged CBOR
 * bytes (verbatim — never re-encoded, so a hash over them is stable).
 *
 * <p>Two impls keep the footprint goal honest: {@code ImmutableDbBlockStore} serves a co-located
 * node's settled blocks straight from disk (no extra heap), and {@code InMemoryBlockStore} retains
 * a bounded recent window for a standalone deployment.
 */
public interface BlockStore {

  /** The raw block bytes for a block hash, if retained. */
  Optional<byte[]> blockByHash(byte[] hash);

  /** The raw block bytes at a block height, if retained. */
  Optional<byte[]> blockByHeight(long blockNo);

  /** The tip (highest) block's raw bytes, if any. */
  Optional<byte[]> tipBlock();

  /** The lowest retained block height (the earliest a chain-sync firehose can stream from). */
  default OptionalLong lowestHeight() {
    return OptionalLong.empty();
  }

  /** The height of a retained block by its hash (to resolve a chain-sync intersection point). */
  default OptionalLong heightByHash(byte[] hash) {
    return OptionalLong.empty();
  }

  /**
   * Block-or-await {@code blockByHeight} for the chain-sync firehose: return the block at {@code
   * blockNo} if retained, otherwise wait up to {@code timeoutMillis} for the ingest to add it
   * (Ogmios {@code nextBlock} blocks at the tip). The default has no live ingest to wait on and
   * just returns {@link #blockByHeight}.
   */
  default Optional<byte[]> awaitBlockByHeight(long blockNo, long timeoutMillis) {
    return blockByHeight(blockNo);
  }

  /** Up to {@code count} consecutive blocks from height {@code fromBlockNo} (for DumpHistory). */
  default List<byte[]> range(long fromBlockNo, int count) {
    List<byte[]> out = new java.util.ArrayList<>();
    for (long n = fromBlockNo; n < fromBlockNo + count; n++) {
      Optional<byte[]> b = blockByHeight(n);
      if (b.isEmpty()) {
        break;
      }
      out.add(b.get());
    }
    return out;
  }
}
