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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * HC21 review F2: a node that neither serves nor shadows past points switches the journal's typed
 * priors off ({@link LedgerState#recordTypedPriors}). Off, no point can be pinned and the frames
 * keep no priors; rollback, which runs the inverse closures, is unchanged; the switch is refused
 * while a pin is held and is one-way.
 */
final class Regression_hc21_typed_priors_switch_off {

  private static LedgerPoint point(long slot) {
    byte[] hash = new byte[32];
    Arrays.fill(hash, (byte) slot);
    return new LedgerPoint(slot, hash);
  }

  private static String fingerprint(LedgerState s) {
    return java.util.HexFormat.of().formatHex(LedgerStateCheckpointCodec.encode(s.snapshot()));
  }

  private static void block(LedgerState s, long slot, boolean pointerStakeActive) {
    s.beginBlock(point(slot));
    s.setPointerStakeActive(pointerStakeActive);
    s.commitBlock();
  }

  @Test
  void offNothingIsPinnableRollbackIsUnchangedAndTheSwitchIsOneWay() {
    LedgerState s = new LedgerState();
    s.enableJournal(16);
    block(s, 10, true);
    block(s, 11, false);
    assertTrue(s.recordsTypedPriors());
    assertTrue(
        s.retainedPoints().containsAll(List.of(point(10), point(11))), "both blocks are pinnable");
    LedgerState.Pin pin = s.pinAt(point(10)).orElseThrow();
    assertThrows(
        IllegalStateException.class,
        () -> s.recordTypedPriors(false),
        "refused while a pin is held: its view would go wrong");
    assertTrue(s.recordsTypedPriors());
    s.releasePin(pin);

    s.recordTypedPriors(false);

    assertFalse(s.recordsTypedPriors());
    assertEquals(List.of(), s.retainedPoints(), "no point is pinnable");
    assertTrue(s.pinAt(point(11)).isEmpty());
    String atEleven = fingerprint(s);
    block(s, 12, true);
    block(s, 13, false);
    block(s, 14, true);
    assertTrue(s.pinAt(point(14)).isEmpty(), "still nothing pinnable");
    s.rollbackTo(point(11));
    assertEquals(atEleven, fingerprint(s), "rollback runs the closures as before");
    assertThrows(IllegalStateException.class, () -> s.recordTypedPriors(true), "one-way");
    s.recordTypedPriors(false); // idempotent
    assertEquals(0, s.pinCount());
  }
}
