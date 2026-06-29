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
package com.zw3rk.bean.node.relay;

import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * Adapts the {@link ChainDb} to the {@link ChainReader} view the relay servers (ChainSync /
 * BlockFetch) read from. It maps the storage layer's hash-keyed blocks to chain {@link Point}s and
 * returns the stored header and body verbatim — the relay re-serves byte-for-byte exactly what it
 * received, so there is no re-encoding that could diverge from a real upstream.
 */
public final class ChainDbChainReader implements ChainReader {

  private final ChainDb chainDb;

  public ChainDbChainReader(ChainDb chainDb) {
    this.chainDb = chainDb;
  }

  private static Point pointOf(StoredBlock block) {
    return Point.at(block.slotNo(), block.hash());
  }

  @Override
  public Tip tip() {
    return chainDb
        .tip()
        .map(b -> new Tip(pointOf(b), b.blockNo()))
        .orElse(new Tip(Point.ORIGIN, 0));
  }

  @Override
  public Optional<Point> findIntersect(List<Point> points) {
    List<byte[]> hashes = points.stream().filter(p -> !p.isOrigin()).map(Point::hash).toList();
    Optional<Point> real =
        chainDb.findIntersect(hashes).flatMap(h -> chainDb.get(h).map(ChainDbChainReader::pointOf));
    if (real.isPresent()) {
      return real;
    }
    // No concrete point matched. The origin is a valid intersection ONLY if we still hold the chain
    // from block 0; a snapshot-bootstrapped or front-pruned (ADR-0020) store starts above block 0
    // and cannot honestly serve from genesis — serving its oldest block as the block-after-origin
    // would hand the peer a broken prevHash chain. Such a store reports not-found, and the peer
    // syncs the early chain from an archival node / Mithril instead.
    return points.stream().anyMatch(Point::isOrigin) && chainDb.holdsGenesis()
        ? Optional.of(Point.ORIGIN)
        : Optional.empty();
  }

  @Override
  public Optional<ServedHeader> nextHeader(Point cursor) {
    byte[] afterHash = cursor.isOrigin() ? null : cursor.hash();
    return chainDb.next(afterHash).map(b -> new ServedHeader(pointOf(b), b.header()));
  }

  @Override
  public Optional<byte[]> block(Point point) {
    return chainDb.get(point.hash()).map(StoredBlock::body);
  }

  /**
   * Detect a reorg that dropped {@code cursor} from our chain (a {@code rollbackTo}/{@code
   * switchToFork} removed it from the volatile fragment, so {@link ChainDb#get} no longer finds it)
   * and name the point the peer must roll back to. The settled (immutable) tip is a
   * <em>guaranteed</em> common ancestor — a switch never crosses the immutable boundary ({@code
   * switchToFork} refuses a &gt;k reorg) — so rolling back to it (or the origin, when nothing is
   * settled) is always valid and never over-rolls beyond the safe window; the peer then re-fetches
   * the new suffix forward. The origin is always on chain (never a rollback target), and a
   * still-retrievable cursor needs none.
   */
  @Override
  public Optional<Point> rollbackPoint(Point cursor) {
    if (cursor.isOrigin() || chainDb.get(cursor.hash()).isPresent()) {
      return Optional.empty(); // origin is always on chain; a retained cursor was not reorged away
    }
    return chainDb
        .immutable()
        .tip()
        .map(ChainDbChainReader::pointOf)
        .or(() -> Optional.of(Point.ORIGIN));
  }

  /**
   * Event-driven: blocks on the ChainDB's tip-change signal rather than polling, so a forged block
   * is rolled forward to a parked peer the instant {@code addBlock} adopts it (zero poll latency).
   * Reading the tip version <em>before</em> the {@link #nextHeader} check closes the race — a block
   * that lands in between bumps the version, so {@code awaitTipChange} returns at once instead of
   * sleeping through a missed wakeup.
   */
  @Override
  public Optional<ServedHeader> awaitNextHeader(Point cursor, Duration timeout) {
    long deadlineNanos = System.nanoTime() + timeout.toNanos();
    while (true) {
      long version = chainDb.tipVersion();
      Optional<ServedHeader> header = nextHeader(cursor);
      if (header.isPresent()) {
        return header;
      }
      long remainingNanos = deadlineNanos - System.nanoTime();
      if (remainingNanos <= 0) {
        return Optional.empty();
      }
      chainDb.awaitTipChange(version, Duration.ofNanos(remainingNanos));
    }
  }
}
