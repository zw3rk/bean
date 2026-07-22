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
import static org.junit.jupiter.api.Assertions.assertSame;

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import org.junit.jupiter.api.Test;

/**
 * Goal #1: a sentry has no chain, but {@link CaptureFollow} sees every header its followed peers
 * roll forward. {@link CaptureState#observeTip} is the monotone (by {@link Tip#blockNo}) holder
 * that turns that stream into a single "best (highest) tip seen" value — the input {@link
 * BestSeenTipReader} advertises over ChainSync instead of the hardcoded {@code Tip(ORIGIN, 0)}
 * {@link EmptyChainReader} always answered.
 */
final class CaptureStateTest {

  private static Tip tipAt(long slot, long blockNo) {
    // A distinct, deterministic hash per slot so equality/identity is unambiguous in assertions.
    byte[] hash = new byte[32];
    hash[0] = (byte) slot;
    return new Tip(Point.at(slot, hash), blockNo);
  }

  @Test
  void startsAtOriginZero() {
    CaptureState state = CaptureState.create(10, 10);

    assertEquals(
        new Tip(Point.ORIGIN, 0), state.bestSeenTip(), "no header seen yet ⇒ Tip(ORIGIN, 0)");
  }

  @Test
  void observeTipAdoptsAStrictlyHigherBlockNo() {
    CaptureState state = CaptureState.create(10, 10);
    Tip candidate = tipAt(100, 5);

    state.observeTip(candidate);

    assertSame(
        candidate, state.bestSeenTip(), "a higher blockNo replaces the ORIGIN/0 starting point");
  }

  @Test
  void observeTipKeepsTheHighestAcrossSeveralCalls() {
    CaptureState state = CaptureState.create(10, 10);

    state.observeTip(tipAt(100, 5));
    state.observeTip(tipAt(200, 12));
    state.observeTip(tipAt(300, 9)); // lower than the current best (12) — ignored

    assertEquals(12, state.bestSeenTip().blockNo(), "the highest blockNo seen so far wins");
  }

  @Test
  void observeTipIgnoresAnEqualBlockNo() {
    CaptureState state = CaptureState.create(10, 10);
    Tip first = tipAt(100, 5);
    Tip equalButLater = tipAt(150, 5); // same blockNo, different point — must NOT replace `first`

    state.observeTip(first);
    state.observeTip(equalButLater);

    assertSame(
        first,
        state.bestSeenTip(),
        "an equal blockNo does not replace the current best (strict >)");
  }

  @Test
  void observeTipIgnoresALowerBlockNoEvenAfterARollback() {
    CaptureState state = CaptureState.create(10, 10);
    state.observeTip(tipAt(300, 50));

    // Simulates a peer rollback / a different (shorter) peer chain reporting a lower tip: the
    // sentry's advertised tip must never regress — it is "highest ever seen", not "current peer".
    state.observeTip(tipAt(310, 3));

    assertEquals(50, state.bestSeenTip().blockNo(), "observeTip is monotone: never lowered");
  }

  @Test
  void createDefaultAlsoStartsAtOriginZero() {
    CaptureState state = CaptureState.createDefault();

    assertEquals(new Tip(Point.ORIGIN, 0), state.bestSeenTip());
  }
}
