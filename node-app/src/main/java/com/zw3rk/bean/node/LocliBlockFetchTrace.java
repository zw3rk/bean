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
package com.zw3rk.bean.node;

import com.zw3rk.bean.consensus.SlotClock;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.BlockSizeEstimate;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.observability.trace.TraceEvents;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Node-app translator for BlockFetch locli lines. One {@link Observer} is installed on a {@link
 * BlockFetchClient}; the caller arms the header list immediately before {@code fetchRangeDetailed}
 * so {@link Observer#requested} can name the head and the block-number span. Completions are
 * emitted by the body-check caller, only for an index that passed.
 *
 * <p>The slot clock is the node's real anchor: {@link #installFromBoot} uses {@link
 * FullNodeMain#networkSystemStart(long, Optional)} so a genesis-backed devnet (magic 42, magic
 * 164) gets that genesis {@code systemStart} and a slot duration taken from {@code
 * slotLengthMicros}. Named public networks keep the virtual Shelley anchor and a 1-second slot,
 * even when the loaded genesis length is fractional. A completion is omitted only when no anchor
 * was installed, rather than stamped with a guessed delay.
 */
final class LocliBlockFetchTrace {

  private static volatile SlotClock slotClock;

  private LocliBlockFetchTrace() {}

  /**
   * Install the clock from the boot anchor, unless one is already installed. Public magics use
   * the virtual Shelley start and a 1-second slot; a loaded genesis does not override that anchor
   * or that slot. Any other magic uses the loaded shelley genesis start and a duration built from
   * {@code slotLengthMicros}. A non-positive microsecond length keeps the 1-second fallback.
   */
  static void installFromBoot(long magic, Optional<ShelleyGenesis> genesis) {
    if (slotClock != null) {
      return;
    }
    Optional<ShelleyGenesis> loaded = genesis == null ? Optional.empty() : genesis;
    FullNodeMain.networkSystemStart(magic, loaded)
        .ifPresent(
            start -> {
              if (slotClock != null) {
                return;
              }
              Duration slotLength = Duration.ofSeconds(1);
              if (FullNodeMain.networkSystemStart(magic).isEmpty() && loaded.isPresent()) {
                long micros = loaded.get().slotLengthMicros();
                if (micros > 0) {
                  slotLength = Duration.ofNanos(Math.multiplyExact(micros, 1_000L));
                }
              }
              slotClock = new SlotClock(start, slotLength);
            });
  }

  /**
   * Public-magic fallback used when a connection opens before {@link #installFromBoot}. Unknown
   * magics leave the clock unset.
   */
  static void noteNetwork(long magic) {
    installFromBoot(magic, Optional.empty());
  }

  /** Test seam. Replaces any clock {@link #noteNetwork} installed. */
  static void setSlotClockForTests(SlotClock clock) {
    slotClock = clock;
  }

  /** Test seam. The trace-off / unknown-magic state: no clock, so no completion delay. */
  static void clearSlotClockForTests() {
    slotClock = null;
  }

  /**
   * {@code last.blockNo - first.blockNo + 1} for a contiguous parsed Praos/Conway/Dijkstra batch.
   * Throws when the batch is empty, unparsed, or not contiguous — the length locli records is that
   * span, and a gap must not be reported as a header count.
   */
  static long blockSpan(List<BlockHeader> headers) {
    if (headers == null || headers.isEmpty()) {
      throw new IllegalArgumentException("fetch batch is empty");
    }
    BlockHeader first = headers.get(0);
    if (!first.isParsed()) {
      throw new IllegalArgumentException("unparsed header in fetch batch at block " + first.blockNo());
    }
    long prev = first.blockNo();
    for (int i = 1; i < headers.size(); i++) {
      BlockHeader header = headers.get(i);
      if (!header.isParsed()) {
        throw new IllegalArgumentException(
            "unparsed header in fetch batch at block " + header.blockNo());
      }
      if (header.blockNo() != prev + 1) {
        throw new IllegalArgumentException(
            "fetch batch block numbers are not contiguous: "
                + prev
                + " then "
                + header.blockNo());
      }
      prev = header.blockNo();
    }
    long length = headers.get(headers.size() - 1).blockNo() - first.blockNo() + 1;
    if (length != headers.size()) {
      throw new IllegalArgumentException(
          "fetch batch span " + length + " is not the header count " + headers.size());
    }
    return length;
  }

  /**
   * One client's fetch observer. Arm before each detailed fetch. An unarmed {@link #requested}
   * emits nothing, so a fetch that did not go through the body-check sites stays silent.
   */
  static final class Observer implements BlockFetchClient.FetchObserver {
    private List<BlockHeader> headers = List.of();
    private boolean headAlreadyStored;
    private String connectionId = "";

    void arm(List<BlockHeader> headers, boolean headAlreadyStored, String connectionId) {
      this.headers = headers == null || headers.isEmpty() ? List.of() : List.copyOf(headers);
      this.headAlreadyStored = headAlreadyStored;
      this.connectionId = connectionId == null ? "" : connectionId;
    }

    void disarm() {
      headers = List.of();
      headAlreadyStored = false;
    }

    @Override
    public void requested(Point from, Point to) {
      List<BlockHeader> armed = headers;
      if (armed.isEmpty() || headAlreadyStored || LocliTraceHookup.installed() == null) {
        return;
      }
      // Span is checked outside the supplier, and only while the emitter is live. A gap fails
      // that traced fetch. A throw inside emit is swallowed, and a trace-off fetch must not
      // abort on the span.
      long length = blockSpan(armed);
      BlockHeader head = armed.get(armed.size() - 1);
      String id = connectionId;
      LocliTraceHookup.emit(
          () ->
              TraceEvents.sendFetchRequest(
                  TraceEvents.peer(id), LocliTraceHookup.hex(head.headerHash()), length));
    }

    @Override
    public void rejected() {}
  }

  /**
   * One {@code CompletedBlockFetch} for a body check that passed. Nothing when the hash was already
   * stored before this fetch, the arrival instant is missing, or the slot clock is not installed.
   * The envelope time is this call (the post-check emit); {@code delay} is arrival minus slot
   * start.
   */
  static void completed(
      BlockHeader header, Instant arrivedAt, String connectionId, boolean alreadyStored) {
    if (alreadyStored || header == null || arrivedAt == null) {
      return;
    }
    SlotClock clock = slotClock;
    if (clock == null) {
      return;
    }
    String id = connectionId == null ? "" : connectionId;
    LocliTraceHookup.emit(
        () -> {
          double delay =
              Duration.between(clock.startOf(header.slot()), arrivedAt).toNanos() / 1_000_000_000.0;
          return TraceEvents.completedBlockFetch(
              TraceEvents.peer(id),
              LocliTraceHookup.hex(header.headerHash()),
              BlockSizeEstimate.conwayOrDijkstra(header),
              delay);
        });
  }
}
