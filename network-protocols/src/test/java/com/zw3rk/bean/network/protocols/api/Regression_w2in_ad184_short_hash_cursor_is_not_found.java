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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * AD184: the ZD40 short-hash guard also covers the peer-derived CURSOR/POINT reads the BlockFetch
 * preflight and responders make, which used to throw IllegalArgumentException from the adapter.
 */
final class Regression_w2in_ad184_short_hash_cursor_is_not_found {

  private int reads;

  private final InboundN2nListener.ChainView view =
      new InboundN2nListener.ChainView() {
        @Override
        public N2nResponderSession.Tip tip() {
          return new N2nResponderSession.Tip(N2nResponderSession.Point.origin(), -1);
        }

        @Override
        public Optional<N2nResponderSession.Point> findIntersect(
            List<N2nResponderSession.Point> points) {
          return Optional.empty();
        }

        @Override
        public Optional<N2nResponderSession.Header> nextHeader(N2nResponderSession.Point cursor) {
          reads++;
          return Optional.empty();
        }

        @Override
        public Optional<byte[]> block(N2nResponderSession.Point point) {
          reads++;
          return Optional.of(new byte[] {1});
        }
      };

  private static Point shortHash() {
    return Point.at(5, new byte[] {1, 2, 3});
  }

  @Test
  void shortHashPointsAreNotFoundAndNeverReachTheOwner() {
    // (-) and AD184 regression
    ChainReader reader = InboundN2nListener.adapt(view, "p", e -> {});
    assertTrue(reader.nextHeader(shortHash()).isEmpty());
    assertTrue(reader.block(shortHash()).isEmpty());
    assertTrue(reader.peekBlock(shortHash()).isEmpty());
    assertTrue(reader.rollbackPoint(shortHash()).isEmpty());
    assertFalse(reader.servesCursor(shortHash()));
    reader.onUnserveableCursor(shortHash());
    assertEquals(0, reads, "the owner must not be asked about a non-chain point");
  }

  @Test
  void fullHashPointsAreStillServed() {
    // (+)
    ChainReader reader = InboundN2nListener.adapt(view, "p", e -> {});
    assertTrue(reader.block(Point.at(5, new byte[32])).isPresent());
    assertEquals(1, reads);
  }
}
