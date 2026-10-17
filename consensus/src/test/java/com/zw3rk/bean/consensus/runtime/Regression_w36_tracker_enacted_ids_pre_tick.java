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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Finding 1, test 9 — the tracker half of the reorder.
 *
 * <p>{@code LedgerStateTracker.advanceEpochTo} is the only production caller that knows which gov
 * actions ratification removed at a boundary ({@code RatifyMonitor::enactedIdsForEpoch}, wired by
 * {@code FullNodeMain}). Under Conway's order it may evaluate that supplier AFTER the tick, because
 * the return lands after SNAP anyway. Under Dijkstra's order ({@code
 * Dijkstra/Rules/Epoch.hs:195,234}) the deposits must be back in the accounts BEFORE the freeze
 * reads them — so the supplier has to be evaluated before the tick and the ids handed to it.
 *
 * <p>Two properties are pinned:
 *
 * <ol>
 *   <li>The epoch ARGUMENT is the same in both arms — the epoch being ENTERED. Only the evaluation
 *       TIME moves. Getting this wrong would ask RATIFY about the wrong epoch.
 *   <li>Under w36 the supplier sees the PRE-tick state (the freeze has not run, the epoch has not
 *       rotated); under w35 it sees the post-tick state, exactly as deployed.
 * </ol>
 *
 * <p>{@code LedgerStateTrackerTest}'s existing enact cases pin the Conway behaviour and are not
 * touched. This lives in the {@code runtime} package because {@code advanceEpochTo} is
 * package-visible for exactly this kind of boundary test.
 */
final class Regression_w36_tracker_enacted_ids_pre_tick {

  private static final long EPOCH_LENGTH = 86_400L; // preview
  private static final long DEPOSIT = 100_000_000_000L;
  private static final Credential RETURN_CRED = Credential.keyHash(filled(28, 0x11));
  private static final byte[] POOL = filled(28, 0x99);
  private static final Governance.GovActionId ID = new Governance.GovActionId(filled(32, 0x01), 0);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] rewardAccount(int stakeByte) {
    byte[] a = new byte[29];
    a[0] = (byte) 0xE0;
    Arrays.fill(a, 1, 29, (byte) stakeByte);
    return a;
  }

  /** Epoch 0, one registered+delegating return account, one tabled deposit that cannot expire. */
  private static LedgerState state(LeiosPrototype prototype) {
    LedgerState ls = new LedgerState();
    ls.setLeiosPrototype(prototype);
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 0L);
    ls.seedDelegations(new HashMap<>(Map.of(RETURN_CRED, POOL)));
    ls.seedProposalDeposits(
        Map.of(
            ID,
            new Governance.ProposalProcedure(
                DEPOSIT, rewardAccount(0x11), new Governance.GovAction.InfoAction())),
        Map.of(ID, 50L)); // far past this boundary — only the ENACT path can return it here
    return ls;
  }

  /** What the supplier saw: the epoch it was asked about, and the ledger epoch at that instant. */
  private record Invocation(long askedEpoch, long ledgerEpochAtCall, long rewardAtCall) {}

  private static List<Invocation> crossOneBoundary(LedgerState ls) {
    List<Invocation> seen = new ArrayList<>();
    LedgerStateTracker t = new LedgerStateTracker(ls, EpochSchedule.forNetwork("preview"));
    t.setEnactedIdsForEpoch(
        epoch -> {
          seen.add(new Invocation(epoch, ls.currentEpoch(), ls.rewardBalanceOf(RETURN_CRED)));
          return List.of(ID);
        });
    t.advanceEpochTo(EPOCH_LENGTH); // cross into epoch 1
    return seen;
  }

  /** (+) w36: asked about the ENTERED epoch, before the tick has moved anything. */
  @Test
  void aW36TrackerAsksForTheEnteredEpochBeforeTheFreeze() {
    LedgerState ls = state(LeiosPrototype.W36);

    List<Invocation> seen = crossOneBoundary(ls);

    assertEquals(1, seen.size(), "the supplier is consulted exactly once per boundary");
    assertEquals(
        1L, seen.get(0).askedEpoch(), "the epoch being ENTERED — the same argument as under w35");
    assertEquals(
        0L,
        seen.get(0).ledgerEpochAtCall(),
        "evaluated BEFORE the tick: the rotate that increments the epoch has not run yet");
    assertEquals(
        1L, ls.currentEpoch(), "and the boundary was crossed");
    assertEquals(
        DEPOSIT, ls.rewardBalanceOf(RETURN_CRED), "the enacted deposit was returned");
    assertEquals(
        DEPOSIT,
        ls.poolDistributionForEpoch(2L).orElseThrow().totalActiveStake(),
        "and — the point of the whole change — it is inside the mark this boundary froze");
  }

  /** (−) w35: unchanged from what is deployed — asked after the tick, credited after the freeze. */
  @Test
  void aW35TrackerStillAsksAfterTheTick() {
    LedgerState ls = state(LeiosPrototype.NONE);

    List<Invocation> seen = crossOneBoundary(ls);

    assertEquals(1, seen.size());
    assertEquals(1L, seen.get(0).askedEpoch(), "the same epoch argument as under w36");
    assertEquals(
        1L,
        seen.get(0).ledgerEpochAtCall(),
        "evaluated AFTER the tick, exactly as deployed — this timing must not be 'fixed'");
    assertEquals(DEPOSIT, ls.rewardBalanceOf(RETURN_CRED), "the deposit was still returned");
    assertEquals(
        1L,
        ls.poolDistributionForEpoch(2L).orElseThrow().totalActiveStake(),
        "but it missed this boundary's mark, which is Conway's documented behaviour");
  }

  /** The supplier is never consulted with a stale balance under w36 — it sees the pre-tick one. */
  @Test
  void theW36SupplierSeesPreTickBalances() {
    LedgerState ls = state(LeiosPrototype.W36);

    List<Invocation> seen = crossOneBoundary(ls);

    assertTrue(
        seen.get(0).rewardAtCall() == 0L,
        "RatifyMonitor computes its candidate against pre-boundary balances under w36 — a"
            + " deliberate, documented consequence of returning the deposits before the freeze");
  }
}
