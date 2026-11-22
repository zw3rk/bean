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
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * HC21 F8.2 (HARDEN review 2026-11-21): two pin-merge paths no test failed without. Both are
 * correct; these tests pin them.
 *
 * <ul>
 *   <li><b>M4</b>: an enact sink writes after the ledger committed the block ({@code
 *       applyEnactedParameterUpdates}, the DRep-major migration, staged reward parameters), so its
 *       priors land on the newest committed frame after a view already merged that frame. The
 *       view's overlay must merge that frame again; without it the pinned view reads the live,
 *       enacted value.
 *   <li><b>M5</b>: a rollback that orphans a pin across two frames that both replaced a whole field
 *       (two epoch boundaries' block-count rotations) must keep, for the pin, the value of the
 *       newer frame (the pin's own state), not overwrite it with the older one's.
 * </ul>
 */
final class Regression_hc21_f8_pin_merge_mutation_gaps {

  /** (M4) A post-commit enactment on the newest frame: the pin below it keeps its own value. */
  @Test
  void aPostCommitEnactmentOnTheNewestFrameDoesNotReachAPinBelowIt() {
    LedgerState s = new LedgerState();
    s.enableJournal(16);
    block(s, 10, () -> s.recordBlock("aa"));
    block(s, 11, () -> s.recordBlock("bb"));
    LedgerState.Pin pin = s.pinAt(point(10)).orElseThrow();
    long before = s.keyDeposit();
    assertEquals(before, s.viewOf(pin).keyDeposit(), "fixture: the view merged frame 11");

    // The enact sink of block 11's boundary, after the tracker committed block 11.
    s.applyEnactedParameterUpdates(
        1,
        List.of(
            new CborWriter().writeMapHeader(1).writeUInt(5).writeUInt(3_000_000L).toByteArray()));
    assertEquals(3_000_000L, s.keyDeposit(), "fixture: the live key deposit was enacted");

    assertEquals(before, s.viewOf(pin).keyDeposit(), "the pin at 10 keeps the deposit at 10");
    s.releasePin(pin);
  }

  /**
   * (M5) Two boundaries' rotations (blocks 31 and 32 each tick an epoch), the pin at 32, a rollback
   * to 30 and a competing branch: the pin's block counts are 32's.
   */
  @Test
  void anOrphanedPinAcrossTwoWholeFieldFramesKeepsTheNewerFramesValue() {
    LedgerState s = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    s.seedSnapshots(empty, empty, empty, 5L);
    s.enableJournal(16);
    block(s, 30, () -> s.recordBlock("aa"));
    block(
        s,
        31,
        () -> {
          s.recordBlock("bb");
          s.tickEpoch();
        });
    List<Object> atThirtyTwo =
        block(
            s,
            32,
            () -> {
              s.recordBlock("cc");
              s.tickEpoch();
              s.recordBlock("cc");
            });
    LedgerState.Pin pin = s.pinAt(point(32)).orElseThrow();

    s.rollbackTo(point(30));
    fork(s, 31, () -> s.recordBlock("dd"));
    fork(
        s,
        32,
        () -> {
          s.recordBlock("ee");
          s.tickEpoch();
        });

    assertNotEquals(atThirtyTwo, fingerprint(s), "fixture: the live state moved on");
    assertEquals(atThirtyTwo, fingerprint(s.viewOf(pin)), "the orphaned pin keeps 32's state");
    s.releasePin(pin);
  }

  // ---- fixture ---------------------------------------------------------------------------------

  private static List<Object> block(LedgerState s, long slot, Runnable body) {
    s.beginBlock(point(slot));
    body.run();
    s.commitBlock();
    return fingerprint(s);
  }

  private static void fork(LedgerState s, long slot, Runnable body) {
    s.beginBlock(forkPoint(slot));
    body.run();
    s.commitBlock();
  }

  private static List<Object> fingerprint(LedgerState s) {
    return List.of(
        java.util.HexFormat.of().formatHex(LedgerStateCheckpointCodec.encode(s.snapshot())),
        Map.copyOf(s.blocksThisEpoch()));
  }

  private static LedgerPoint point(long slot) {
    byte[] h = new byte[32];
    Arrays.fill(h, (byte) slot);
    return new LedgerPoint(slot, h);
  }

  private static LedgerPoint forkPoint(long slot) {
    byte[] h = new byte[32];
    Arrays.fill(h, (byte) (0x80 | slot));
    return new LedgerPoint(slot, h);
  }
}
