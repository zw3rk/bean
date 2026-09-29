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
package com.zw3rk.bean.consensus.runtime;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import java.util.Arrays;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

/**
 * WS52 L2 (b) / WS57: {@link LedgerStateTracker#historyPinStale} used {@link
 * LedgerState#journalRetains} alone, which is a slot-only pre-check — {@code true} whenever a
 * pinned point's SLOT number is inside the bounded undo journal's retention window, even when a
 * reorg has replaced that EXACT block with a different one. {@code rollbackTo} removes the
 * reorged-away frame from the journal, but {@code oldestRetainedSlot} (the window's age bound) can
 * stay at or below the old point's slot once the replacement branch has committed enough blocks —
 * so the fast check answers "still retained" for a point that is no longer in the journal at all.
 * The lazy reward/cert-history lookup ({@code LedgerState.lookupAt}/{@code certStateAt}, an exact
 * slot+hash match) then finds nothing and throws, and {@code MultiPeerBranchLedgerGate} counts a
 * thrown validation as {@code INVALID} (a false divergence) instead of staleness.
 *
 * <p>Fixture: journalK = 2. Commit P1 (slot 100) then P2 (slot 200) and pin P2 — fresh. Reorg: roll
 * back to P1, then commit a DIFFERENT block at the SAME slot 200 (a different hash). P2 is no
 * longer in the journal, but its slot (200) is still {@code >= oldestRetainedSlot} (100, from P1),
 * so the fast check alone would still call the pin fresh.
 */
final class Regression_ws57_l2b_reorged_pin_counts_stale {

  @Test
  void aParentReplacedByAReorgAtTheSameSlotCountsStaleNotRetained() {
    LedgerState ls = new LedgerState();
    // journalK = 2: neither P1 nor its slot-200 replacement is evicted purely by count, so only the
    // reorg (not an age eviction) explains the fast check's false "retained".
    LedgerStateTracker t =
        new LedgerStateTracker(ls, EpochSchedule.forNetwork("preview"), 0, 0, 0, 2);

    LedgerPoint p1 = new LedgerPoint(100L, filled(32, 1));
    LedgerPoint p2 = new LedgerPoint(200L, filled(32, 2));
    ls.beginBlock(p1);
    ls.commitBlock();
    ls.beginBlock(p2);
    ls.commitBlock();

    BooleanSupplier staleAtP2 = t.historyPinStale(p2);
    assertFalse(staleAtP2.getAsBoolean(), "fresh: p2 is the newest retained frame");

    // Reorg: undo p2, then commit a DIFFERENT block at the SAME slot (200) with a different hash.
    ls.rollbackTo(p1);
    LedgerPoint p2Reorged = new LedgerPoint(200L, filled(32, 9));
    ls.beginBlock(p2Reorged);
    ls.commitBlock();

    // Fixture check: the fast, slot-only pre-check alone still calls p2 "retained" — its slot (200)
    // is still >= oldestRetainedSlot (100, from p1), though p2 itself is gone.
    assertTrue(
        ls.journalRetains(p2), "fixture: the slot-only fast check does not see the reorg at all");
    assertFalse(
        ls.journalRetainsExactly(p2),
        "fixture: the exact point was replaced and is no longer here");

    // The fix: a pin whose exact parent is no longer on the retained chain must count as stale.
    assertTrue(
        staleAtP2.getAsBoolean(), "WS57 L2b: p2 was reorged away; the pin must not read as fresh");

    // The replacement block at the same point-in-time is unaffected: a FRESH pin taken on it reads
    // fresh, not stale.
    assertFalse(
        t.historyPinStale(p2Reorged).getAsBoolean(), "the reorged-in block's own pin is fresh");
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
