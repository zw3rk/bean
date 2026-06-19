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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.network.protocols.Point;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The from-genesis sync's resume intersect (M8-net #28): a restart must intersect the header stream
 * at the stored tip so it streams only the new blocks — never re-stream from origin onto a
 * non-empty store (which re-fetches the whole chain and re-appends what is already stored).
 */
final class FromGenesisSyncTest {

  @Test
  void resumeIntersectIsTheStoredTipWhenResuming() {
    Point tip = Point.at(4_500_000L, new byte[] {1, 2, 3});
    assertEquals(
        List.of(tip),
        FromGenesisSync.resumeIntersect(Optional.of(tip)),
        "a resume intersects at the stored tip, not origin");
  }

  @Test
  void resumeIntersectIsOriginForAFreshStore() {
    assertEquals(
        List.of(Point.ORIGIN),
        FromGenesisSync.resumeIntersect(Optional.empty()),
        "a fresh store starts the header stream at origin");
  }
}
