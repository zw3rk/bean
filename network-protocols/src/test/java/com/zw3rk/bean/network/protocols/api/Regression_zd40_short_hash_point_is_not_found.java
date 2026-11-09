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
package com.zw3rk.bean.network.protocols.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * ZD40: the wire decoders accept a 1..32 byte point hash but the facade {@code Point} only 32. A
 * peer FindIntersect / BlockFetch point with a short hash must be answered as "not on our chain",
 * not thrown as an IllegalArgumentException out of the facade adapter.
 */
final class Regression_zd40_short_hash_point_is_not_found {

  private static final class Recording implements InboundN2nListener.ChainView {
    final List<List<N2nResponderSession.Point>> intersects = new ArrayList<>();
    int ranges;

    @Override
    public N2nResponderSession.Tip tip() {
      return new N2nResponderSession.Tip(N2nResponderSession.Point.origin(), -1);
    }

    @Override
    public Optional<N2nResponderSession.Point> findIntersect(
        List<N2nResponderSession.Point> points) {
      intersects.add(points);
      return points.isEmpty() ? Optional.empty() : Optional.of(points.get(0));
    }

    @Override
    public Optional<N2nResponderSession.Header> nextHeader(N2nResponderSession.Point cursor) {
      return Optional.empty();
    }

    @Override
    public Optional<byte[]> block(N2nResponderSession.Point point) {
      return Optional.empty();
    }

    @Override
    public List<byte[]> blockRange(N2nResponderSession.Point from, N2nResponderSession.Point to) {
      ranges++;
      return List.of(new byte[] {1});
    }
  }

  private static Point full(long slot) {
    return Point.at(slot, new byte[32]);
  }

  private static Point shortHash(long slot) {
    return Point.at(slot, new byte[] {1, 2, 3});
  }

  @Test
  void shortHashIntersectPointIsSkippedAndFullOnesStillServed() {
    Recording view = new Recording();
    ChainReader reader = InboundN2nListener.adapt(view, "p", e -> {});
    Optional<Point> hit = reader.findIntersect(List.of(shortHash(9), full(7)));
    assertTrue(hit.isPresent());
    assertEquals(7, hit.get().slotNo());
    assertEquals(1, view.intersects.get(0).size());
  }

  @Test
  void onlyShortHashIntersectPointsAreNotFoundWithoutThrowing() {
    Recording view = new Recording();
    ChainReader reader = InboundN2nListener.adapt(view, "p", e -> {});
    assertTrue(reader.findIntersect(List.of(shortHash(9))).isEmpty());
  }

  @Test
  void shortHashBlockRangeIsEmptyAndFullRangeIsServed() {
    Recording view = new Recording();
    ChainReader reader = InboundN2nListener.adapt(view, "p", e -> {});
    assertTrue(reader.blockRange(shortHash(1), full(2)).isEmpty());
    assertTrue(reader.blockRange(full(1), shortHash(2)).isEmpty());
    assertEquals(0, view.ranges);
    assertEquals(1, reader.blockRange(full(1), full(2)).size());
  }
}
