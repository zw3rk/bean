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
import java.time.Instant;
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

  /**
   * AD101: a whole-batch throughput floor. The per-message deadline alone lets a slow-drip server
   * (one block every under 60 s) hold its growing share of the shared {@link
   * FetchInflightBudget#GLOBAL} for an unbounded time. After {@link #RATE_GRACE_NANOS} a batch
   * whose average rate is below {@link #MIN_BATCH_BYTES_PER_SECOND} is aborted (the finally
   * releases the reservation). The floor is far below any honest link yet cuts a drip's hold to a
   * few minutes. Bean-specific hardening; the reference has per-state timeouts only.
   */
  static final long RATE_GRACE_NANOS = 120_000_000_000L;

  static final long MIN_BATCH_BYTES_PER_SECOND = 8L * 1024;

  /**
   * BEAN-AR-20260818-16 — how long the server may take to send a message it already owes.
   *
   * <p>Unlike chain-sync, every message in a fetch batch is owed promptly: after {@code
   * MsgRequestRange} the server sends {@code StartBatch}, the blocks, then {@code BatchDone}, and it
   * has no protocol state in which waiting is correct. So the whole batch collection is bounded.
   *
   * <p>This is a PER-MESSAGE deadline, not a whole-batch one, which is what a large honest range
   * needs: a 200k-block catch-up may legitimately take many minutes in total while no single message
   * is ever slow. The mux read timeout does not cover this — it fires only on total bearer silence,
   * and a peer that answers KeepAlive while withholding the owed {@code BatchDone} keeps the bearer
   * lively and the fetch parked forever.
   */
  public static final long DEFAULT_MESSAGE_TIMEOUT_NANOS = 60_000_000_000L;

  /**
   * Hears one wire range. {@link #requested} is one call per {@code MsgRequestRange}, not per
   * block. {@link #rejected} is {@code MsgNoBlocks} only. Batch start and batch done are not
   * BlockProp phases and are not reported. The client does not emit a fetch completion.
   */
  public interface FetchObserver {
    FetchObserver NOOP = new FetchObserver() {};

    /** Immediately after the range request is handed to the mux. */
    default void requested(Point from, Point to) {}

    /** The server answered {@code MsgNoBlocks}. */
    default void rejected() {}
  }

  private final MuxChannel channel;
  private final long messageTimeoutNanos;
  private final FetchInflightBudget budget;
  private volatile FetchObserver observer = FetchObserver.NOOP;

  public BlockFetchClient(MuxChannel channel) {
    this(channel, DEFAULT_MESSAGE_TIMEOUT_NANOS);
  }

  /** As above, with an explicit per-message deadline (tests, and callers with tighter budgets). */
  public BlockFetchClient(MuxChannel channel, long messageTimeoutNanos) {
    this(channel, messageTimeoutNanos, FetchInflightBudget.GLOBAL);
  }

  /**
   * As above, with an explicit cross-session in-flight budget (A3 of the de-static plan — the
   * test seam; every current production call site wants the shared {@link
   * FetchInflightBudget#GLOBAL}). DO NOT give each client its own default budget: see {@link
   * FetchInflightBudget#GLOBAL}'s javadoc.
   */
  BlockFetchClient(MuxChannel channel, long messageTimeoutNanos, FetchInflightBudget budget) {
    this.channel = channel;
    this.messageTimeoutNanos = messageTimeoutNanos;
    this.budget = budget;
  }

  /** Replace the range observer. {@code null} restores {@link FetchObserver#NOOP}. */
  public void setFetchObserver(FetchObserver observer) {
    this.observer = observer == null ? FetchObserver.NOOP : observer;
  }

  /**
   * Fetch the inclusive range {@code [from, to]}, returning each block's raw (era-tagged) bytes in
   * order. Empty if the server reports no blocks.
   */
  public List<byte[]> fetchRange(Point from, Point to) {
    return bytesOnly(fetchRangeDetailed(from, to));
  }

  /**
   * Fetch {@code [from, to]} with an explicit block-count cap — for a caller that already knows how
   * many blocks the range holds (e.g. a from-genesis sync that collected exactly that many
   * consecutive ChainSync points). This sidesteps the slot-span heuristic of {@link
   * #fetchRange(Point, Point)}, which under-counts across Byron epoch-boundary blocks (an EBB
   * shares its successor's slot, so a Byron range has more blocks than slots).
   */
  public List<byte[]> fetchRange(Point from, Point to, long maxBlocks) {
    return bytesOnly(fetchRangeDetailed(from, to, maxBlocks));
  }

  /**
   * As {@link #fetchRange(Point, Point)}, keeping each block's arrival instant. The instant is
   * taken when {@code collectBatch} accepts the {@code MsgBlock}, before any completion trace.
   */
  public List<FetchedBlock> fetchRangeDetailed(Point from, Point to) {
    return fetchRangeDetailed(from, to, maxBlocksFor(from, to));
  }

  /** As {@link #fetchRange(Point, Point, long)}, keeping each block's arrival instant. */
  public List<FetchedBlock> fetchRangeDetailed(Point from, Point to, long maxBlocks) {
    // One MsgRequestRange for the whole fragment. requested fires once, immediately after that
    // send, not once per block.
    channel.send(BlockFetch.requestRange(from, to));
    FetchObserver current = observer;
    current.requested(from, to);
    CollectedBatch batch =
        collectDetailed(
            () -> channel.receive(BlockFetch::decode, messageTimeoutNanos), maxBlocks, budget);
    if (batch.noBlocks()) {
      current.rejected();
    }
    return batch.blocks();
  }

  private static List<byte[]> bytesOnly(List<FetchedBlock> blocks) {
    if (blocks.isEmpty()) {
      return List.of();
    }
    List<byte[]> bytes = new ArrayList<>(blocks.size());
    for (FetchedBlock block : blocks) {
      bytes.add(block.bytes());
    }
    return bytes;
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
   * As below, against the shared {@link FetchInflightBudget#GLOBAL} — kept so existing tests of
   * the block/byte-count bound need not be wired to a budget they are not exercising.
   */
  static List<byte[]> collectBatch(Supplier<BlockFetchMessage> source, long maxBlocks) {
    return bytesOnly(collectDetailed(source, maxBlocks, FetchInflightBudget.GLOBAL).blocks());
  }

  /**
   * Collect a BlockFetch batch from {@code source}, refusing more than {@code maxBlocks} blocks or
   * {@code MAX_BATCH_BYTES} bytes — so a peer cannot grow our heap without bound by streaming an
   * endless batch after {@code StartBatch}. Package-private for unit testing the bound.
   */
  static List<byte[]> collectBatch(
      Supplier<BlockFetchMessage> source, long maxBlocks, FetchInflightBudget budget) {
    return bytesOnly(collectDetailed(source, maxBlocks, budget).blocks());
  }

  /**
   * As {@link #collectBatch(Supplier, long, FetchInflightBudget)}, keeping the accept instant of
   * each {@code MsgBlock} and whether the server said {@code MsgNoBlocks}. An empty batch that
   * still opened with {@code StartBatch} is not a rejection.
   */
  static CollectedBatch collectDetailed(
      Supplier<BlockFetchMessage> source, long maxBlocks, FetchInflightBudget budget) {
    return collectDetailed(source, maxBlocks, budget, System::nanoTime);
  }

  /** As above with an injectable monotonic clock (AD101 test seam). */
  static CollectedBatch collectDetailed(
      Supplier<BlockFetchMessage> source,
      long maxBlocks,
      FetchInflightBudget budget,
      java.util.function.LongSupplier nanoClock) {
    BlockFetchMessage first = source.get();
    if (first instanceof BlockFetchMessage.NoBlocks) {
      return new CollectedBatch(List.of(), true);
    }
    if (!(first instanceof BlockFetchMessage.StartBatch)) {
      throw new ProtocolException("expected StartBatch or NoBlocks, got " + first);
    }
    List<FetchedBlock> blocks = new ArrayList<>();
    long bytes = 0;
    long reserved = 0;
    long startedNanos = nanoClock.getAsLong();
    try {
      while (true) {
        BlockFetchMessage message = source.get();
        switch (message) {
          case BlockFetchMessage.Block block -> {
            if (blocks.size() >= maxBlocks) {
              throw new ProtocolException(
                  "block-fetch batch exceeds the requested range (" + maxBlocks + " blocks)");
            }
            int len = block.raw().length;
            bytes += len;
            if (bytes > MAX_BATCH_BYTES) {
              throw new ProtocolException("block-fetch batch exceeds the byte budget");
            }
            long elapsed = nanoClock.getAsLong() - startedNanos;
            if (elapsed > RATE_GRACE_NANOS
                && bytes * 1_000_000_000L / elapsed < MIN_BATCH_BYTES_PER_SECOND) {
              throw new ProtocolException(
                  "block-fetch batch below the minimum throughput (" + bytes + " bytes in "
                      + elapsed / 1_000_000_000L + " s)");
            }
            // AR4-09a: reserve against the cross-session budget before buffering. A rejected
            // reservation is rolled back inside tryReserve itself, so `reserved` only ever
            // accumulates bytes this call actually holds — exactly what the finally must release.
            if (!budget.tryReserve(len)) {
              throw new ProtocolException(
                  "block-fetch batches exceed the global in-flight byte budget across peers");
            }
            reserved += len;
            // Accept site: the MsgBlock has passed the count, byte, and in-flight checks and is
            // now part of the batch. This instant is the arrival the caller later puts on a
            // completion; this client does not emit one.
            blocks.add(new FetchedBlock(block.raw(), Instant.now()));
          }
          case BlockFetchMessage.BatchDone done -> {
            return new CollectedBatch(blocks, false);
          }
          default -> throw new ProtocolException("unexpected message within batch: " + message);
        }
      }
    } finally {
      // Release this session's accumulation reservation. The returned blocks are drained promptly
      // by the caller (fetch has no waiting protocol state), so accounting the transient
      // accumulation window is what bounds the concurrent spike.
      budget.release(reserved);
    }
  }

  /** A collected batch. {@code noBlocks} is set only for {@code MsgNoBlocks}. */
  record CollectedBatch(List<FetchedBlock> blocks, boolean noBlocks) {}
}
