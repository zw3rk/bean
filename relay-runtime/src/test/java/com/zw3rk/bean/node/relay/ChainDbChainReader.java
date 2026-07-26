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
 * Test-only storage adapter for relay-runtime integration tests.
 *
 * <p>The production adapter belongs to the retained node application. Keeping this equivalent
 * fixture in the Bitgong test source set prevents the standalone relay verification closure from
 * depending on the zw3rk node application artifact.
 */
public final class ChainDbChainReader implements ChainReader {

  private final ChainDb chainDb;
  private final boolean relayBackfill;

  public ChainDbChainReader(ChainDb chainDb) {
    this(chainDb, false);
  }

  public ChainDbChainReader(ChainDb chainDb, boolean relayBackfill) {
    this.chainDb = chainDb;
    this.relayBackfill = relayBackfill;
  }

  private static Point pointOf(StoredBlock block) {
    return Point.at(block.slotNo(), block.hash());
  }

  @Override
  public Tip tip() {
    return chainDb
        .tip()
        .map(block -> new Tip(pointOf(block), block.blockNo()))
        .orElse(new Tip(Point.ORIGIN, 0));
  }

  @Override
  public Optional<Point> findIntersect(List<Point> points) {
    List<byte[]> hashes =
        points.stream().filter(point -> !point.isOrigin()).map(Point::hash).toList();
    Optional<Point> real =
        chainDb
            .findIntersect(hashes)
            .flatMap(hash -> chainDb.get(hash).map(ChainDbChainReader::pointOf));
    if (real.isPresent()) {
      return real;
    }
    if (points.stream().noneMatch(Point::isOrigin)) {
      return Optional.empty();
    }
    return chainDb.holdsGenesis() || relayBackfill ? Optional.of(Point.ORIGIN) : Optional.empty();
  }

  @Override
  public Optional<ServedHeader> nextHeader(Point cursor) {
    if (cursor.isOrigin() && relayBackfill && !chainDb.holdsGenesis()) {
      return chainDb
          .immutable()
          .tip()
          .or(() -> chainDb.next(null))
          .map(block -> new ServedHeader(pointOf(block), block.header()));
    }
    if (cursor.isOrigin() && !chainDb.holdsGenesis()) {
      return Optional.empty();
    }
    byte[] afterHash = cursor.isOrigin() ? null : cursor.hash();
    return chainDb.next(afterHash).map(block -> new ServedHeader(pointOf(block), block.header()));
  }

  @Override
  public Optional<byte[]> block(Point point) {
    return chainDb.get(point.hash()).map(StoredBlock::body);
  }

  @Override
  public Optional<Point> rollbackPoint(Point cursor) {
    if (cursor.isOrigin() || chainDb.get(cursor.hash()).isPresent()) {
      return Optional.empty();
    }
    return chainDb
        .immutable()
        .tip()
        .map(ChainDbChainReader::pointOf)
        .or(() -> Optional.of(Point.ORIGIN));
  }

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
      if (chainDb.isClosed()) {
        return Optional.empty();
      }
    }
  }
}
