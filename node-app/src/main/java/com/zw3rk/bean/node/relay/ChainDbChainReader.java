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
    // No concrete point matched; the origin is a valid intersection if offered.
    return points.stream().anyMatch(Point::isOrigin) ? Optional.of(Point.ORIGIN) : Optional.empty();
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
}
