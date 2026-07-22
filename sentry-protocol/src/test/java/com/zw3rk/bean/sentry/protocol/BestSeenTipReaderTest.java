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
package com.zw3rk.bean.sentry.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Goal #1: {@link BestSeenTipReader} replaces {@link EmptyChainReader} as the {@code ChainReader}
 * {@link SentryInbound} serves ChainSync from — it must still serve NO blocks/headers (a sentry
 * holds no chain), but its {@link com.zw3rk.bean.network.protocols.ChainReader#tip} must
 * track the shared {@link CaptureState}'s best-seen tip instead of a hardcoded origin.
 */
final class BestSeenTipReaderTest {

  @Test
  void tipStartsAtOriginZeroBeforeAnyHeaderIsObserved() {
    CaptureState state = CaptureState.create(10, 10);
    BestSeenTipReader reader = new BestSeenTipReader(state);

    assertEquals(new Tip(Point.ORIGIN, 0), reader.tip());
  }

  @Test
  void tipReflectsTheStateAfterObserveTip() {
    CaptureState state = CaptureState.create(10, 10);
    BestSeenTipReader reader = new BestSeenTipReader(state);

    Tip observed = new Tip(Point.at(42, new byte[32]), 7);
    state.observeTip(observed);

    assertEquals(observed, reader.tip(), "tip() reflects the shared CaptureState's holder live");
  }

  @Test
  void tipIsLiveNotSnapshottedAtConstruction() {
    CaptureState state = CaptureState.create(10, 10);
    BestSeenTipReader reader = new BestSeenTipReader(state);
    assertEquals(0, reader.tip().blockNo(), "constructed before any header ⇒ still ORIGIN/0");

    state.observeTip(new Tip(Point.at(1, new byte[32]), 1));

    assertEquals(
        1, reader.tip().blockNo(), "a later observeTip is visible without re-constructing");
  }

  @Test
  void findIntersectAlwaysReturnsEmpty() {
    BestSeenTipReader reader = new BestSeenTipReader(CaptureState.create(10, 10));

    assertTrue(
        reader.findIntersect(List.of(Point.ORIGIN)).isEmpty(),
        "the sentry serves no chain — never reports an intersection");
  }

  @Test
  void nextHeaderAlwaysReturnsEmpty() {
    BestSeenTipReader reader = new BestSeenTipReader(CaptureState.create(10, 10));

    assertTrue(
        reader.nextHeader(Point.ORIGIN).isEmpty(),
        "the sentry serves no headers — a syncing peer parks on MsgAwaitReply");
  }

  @Test
  void blockAlwaysReturnsEmpty() {
    BestSeenTipReader reader = new BestSeenTipReader(CaptureState.create(10, 10));

    assertTrue(
        reader.block(Point.at(1, new byte[32])).isEmpty(), "the sentry serves no block bodies");
  }
}
