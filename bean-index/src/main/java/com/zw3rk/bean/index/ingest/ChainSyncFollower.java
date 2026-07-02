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
package com.zw3rk.bean.index.ingest;

import com.zw3rk.bean.index.IndexPoint;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Drives the live-follow seam (ADR-0011, Tier&nbsp;0): pump a {@link BlockSource}'s {@link
 * ChainEvent}s into the {@link IndexIngestor}, resuming from the index's current tip. The
 * <em>source</em> is the SPI: the offline {@link ImmutableDbBackfill} is one producer, and a live
 * N2C LocalChainSync follower (a {@link BlockSource} that decodes RollForward block bytes via
 * {@link ImmutableDbBackfill#conway()}-style decode and maps RollBackward to a point) is the other.
 * That live N2C client lives where the node's mini-protocols are (node-app) — bean-index keeps it
 * behind this interface rather than depend upward or duplicate the node's follow loop. A live
 * source blocks at the tip and is long-running; run {@link #runOnce} on a virtual thread with
 * reconnect/backoff.
 */
public final class ChainSyncFollower {

  /**
   * A producer of chain events for the index, resuming from a hash-bearing point. {@code
   * resumeFrom} is empty at origin (fresh index) and otherwise the index's last point — the source
   * intersects there and streams forward (and rolls back on a fork).
   */
  @FunctionalInterface
  public interface BlockSource {
    void stream(Optional<IndexPoint> resumeFrom, Consumer<ChainEvent> sink) throws Exception;

    /**
     * Force-close the connection this source is currently streaming over (task&nbsp;#42). The
     * default is a no-op — a connectionless source (the offline {@link ImmutableDbBackfill}, a
     * scripted test source, a lambda) holds nothing to close. A socket-backed source ({@link
     * N2nBlockSource}) overrides this to close its active bearer so a worker blocked in a network
     * read unwinds <em>promptly</em> when a bounded catch-up is aborted or times out, rather than
     * lingering until the socket eventually errors — which, across repeated catch-ups / retries,
     * would leak worker threads and connections. Idempotent and best-effort; safe to call from a
     * thread other than the one running {@link #stream} (the watchdog closing an abandoned fetch).
     */
    default void close() {}
  }

  private final IndexIngestor ingestor;
  private final BlockSource source;

  public ChainSyncFollower(IndexIngestor ingestor, BlockSource source) {
    this.ingestor = Objects.requireNonNull(ingestor, "ingestor");
    this.source = Objects.requireNonNull(source, "source");
  }

  /**
   * Stream from the index's current tip into the ingestor. Returns when the source completes; a
   * live N2C source stays at the tip indefinitely, so callers run this on a virtual thread and
   * re-invoke on disconnect (resume picks up from the new tip).
   */
  public void runOnce() throws Exception {
    source.stream(ingestor.index().tip(), ingestor::ingest);
  }
}
