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
package com.zw3rk.bean.network.protocols.blockfetch;

import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/** Initiator side of BlockFetch: request an inclusive range and collect the batch. */
public final class BlockFetchClient {

  /**
   * Hard ceiling on blocks accepted in one batch, regardless of the requested span — a backstop for
   * origin/edge ranges where the slot span is unknown. Far above any single follower fetch.
   */
  private static final long HARD_MAX_BLOCKS = 200_000;

  /**
   * Cumulative byte budget for one batch. A malicious server answering a {@code RequestRange} with
   * {@code StartBatch} followed by an endless stream of {@code Block} messages would otherwise grow
   * the heap without bound (N2N-2); each block is already ≤16 MiB (the mux message cap), but the
   * count is not. 256 MiB is generous for any legitimate range and bounds the OOM.
   */
  private static final long MAX_BATCH_BYTES = 256L * 1024 * 1024;

  private final MuxChannel channel;

  public BlockFetchClient(MuxChannel channel) {
    this.channel = channel;
  }

  /**
   * Fetch the inclusive range {@code [from, to]}, returning each block's raw (era-tagged) bytes in
   * order. Empty if the server reports no blocks.
   */
  public List<byte[]> fetchRange(Point from, Point to) {
    channel.send(BlockFetch.requestRange(from, to));
    return collectBatch(() -> channel.receive(BlockFetch::decode), maxBlocksFor(from, to));
  }

  /**
   * Fetch {@code [from, to]} with an explicit block-count cap — for a caller that already knows how
   * many blocks the range holds (e.g. a from-genesis sync that collected exactly that many
   * consecutive ChainSync points). This sidesteps the slot-span heuristic of {@link
   * #fetchRange(Point, Point)}, which under-counts across Byron epoch-boundary blocks (an EBB
   * shares its successor's slot, so a Byron range has more blocks than slots).
   */
  public List<byte[]> fetchRange(Point from, Point to, long maxBlocks) {
    channel.send(BlockFetch.requestRange(from, to));
    return collectBatch(() -> channel.receive(BlockFetch::decode), maxBlocks);
  }

  /**
   * The most blocks the inclusive range {@code [from, to]} can legitimately hold. Praos puts at
   * most one block per slot, so a range of {@code n} slots yields at most {@code n} blocks; a
   * server that streams more is violating the protocol (N2N-2). Falls back to {@link
   * #HARD_MAX_BLOCKS} when a bound cannot be derived (origin endpoints / reversed range).
   */
  static long maxBlocksFor(Point from, Point to) {
    if (!from.isOrigin() && !to.isOrigin() && to.slotNo() >= from.slotNo()) {
      long span = to.slotNo() - from.slotNo() + 1;
      return Math.min(span, HARD_MAX_BLOCKS);
    }
    return HARD_MAX_BLOCKS;
  }

  /**
   * Collect a BlockFetch batch from {@code source}, refusing more than {@code maxBlocks} blocks or
   * {@code MAX_BATCH_BYTES} bytes — so a peer cannot grow our heap without bound by streaming an
   * endless batch after {@code StartBatch}. Package-private for unit testing the bound.
   */
  static List<byte[]> collectBatch(Supplier<BlockFetchMessage> source, long maxBlocks) {
    BlockFetchMessage first = source.get();
    if (first instanceof BlockFetchMessage.NoBlocks) {
      return List.of();
    }
    if (!(first instanceof BlockFetchMessage.StartBatch)) {
      throw new ProtocolException("expected StartBatch or NoBlocks, got " + first);
    }
    List<byte[]> blocks = new ArrayList<>();
    long bytes = 0;
    while (true) {
      BlockFetchMessage message = source.get();
      switch (message) {
        case BlockFetchMessage.Block block -> {
          if (blocks.size() >= maxBlocks) {
            throw new ProtocolException(
                "block-fetch batch exceeds the requested range (" + maxBlocks + " blocks)");
          }
          bytes += block.raw().length;
          if (bytes > MAX_BATCH_BYTES) {
            throw new ProtocolException("block-fetch batch exceeds the byte budget");
          }
          blocks.add(block.raw());
        }
        case BlockFetchMessage.BatchDone done -> {
          return blocks;
        }
        default -> throw new ProtocolException("unexpected message within batch: " + message);
      }
    }
  }
}
