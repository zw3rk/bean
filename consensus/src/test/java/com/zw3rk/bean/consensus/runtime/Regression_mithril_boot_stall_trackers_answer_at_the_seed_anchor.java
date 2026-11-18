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

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Mithril boot stall (2026-11-18): a snapshot-seeded tracker that has folded nothing IS the state
 * at the snapshot point. Before the fix its point-exact reads ({@code lookupAt}, {@code
 * certStateAt}, {@code govStateAt}, {@code committeeHotAuthorizationsAt}) answered the snapshot
 * point with "not retained", because the seed point was never recorded, and the multi-peer branch
 * ledger gate held the first branch of every fresh snapshot boot for ever. Upstream answers a
 * lookup at the LedgerDB anchor from the snapshot state (ouroboros-consensus 0ce94ef21:
 * Storage/LedgerDB/V2.hs:90-99, V2/LedgerSeq.hs:508-510).
 */
final class Regression_mithril_boot_stall_trackers_answer_at_the_seed_anchor {

  private static final LedgerPoint SNAPSHOT = new LedgerPoint(128_286_699L, filled(0x7f));
  private static final LedgerPoint ELSEWHERE = new LedgerPoint(128_286_699L, filled(0x01));
  private static final List<Credential> NOBODY = List.of(Credential.keyHash(new byte[28]));

  @Test
  void aSeededLedgerTrackerAnswersAtTheSnapshotPoint() {
    LedgerStateTracker tracker =
        new LedgerStateTracker(new LedgerState(), EpochSchedule.forNetwork("preview"));
    tracker.seedAnchor(SNAPSHOT);
    assertTrue(tracker.lookupAt(SNAPSHOT, NOBODY).isPresent(), "reward accounts at the anchor");
    assertTrue(
        tracker.certStateAt(SNAPSHOT, NOBODY, List.of()).isPresent(), "cert state at the anchor");
  }

  @Test
  void aSeededGovernanceTrackerAnswersAtTheSnapshotPoint() {
    GovernanceTracker tracker = new GovernanceTracker();
    tracker.seedAnchor(SNAPSHOT);
    assertTrue(tracker.govStateAt(SNAPSHOT).isPresent(), "governance state at the anchor");
    assertTrue(
        tracker.committeeHotAuthorizationsAt(SNAPSHOT).isPresent(), "committee at the anchor");
  }

  /** (−) unchanged: only the exact seed point is answered, and an unseeded tracker answers none. */
  @Test
  void anotherPointOrAnUnseededTrackerStaysUnavailable() {
    LedgerStateTracker ledger =
        new LedgerStateTracker(new LedgerState(), EpochSchedule.forNetwork("preview"));
    GovernanceTracker gov = new GovernanceTracker();
    assertTrue(ledger.lookupAt(SNAPSHOT, NOBODY).isEmpty(), "unseeded: no state at any point");
    assertTrue(gov.govStateAt(SNAPSHOT).isEmpty(), "unseeded: no state at any point");
    ledger.seedAnchor(SNAPSHOT);
    gov.seedAnchor(SNAPSHOT);
    assertTrue(ledger.lookupAt(ELSEWHERE, NOBODY).isEmpty(), "same slot, other hash: not ours");
    assertTrue(gov.govStateAt(ELSEWHERE).isEmpty(), "same slot, other hash: not ours");
  }

  private static byte[] filled(int b) {
    byte[] out = new byte[32];
    Arrays.fill(out, (byte) b);
    return out;
  }
}
