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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Regression for STATE-01 / finding A1 (2026-07-15 code+security review): the per-block undo
 * journal must make a <b>nested / abandoned frame unrepresentable</b>.
 *
 * <p>{@code LedgerState.beginBlock} used to assign {@code current = new BlockUndo(point)}
 * unconditionally — so if a prior block's mutations were neither committed nor rolled back (a
 * decode/sink throw between {@code beginBlock} and {@code commitBlock} on the single-peer follow
 * path), the next {@code beginBlock} silently <em>overwrote</em> the still-open frame, discarding
 * its inverse ops and making the partially-applied block impossible to roll back. {@code
 * beginBlock} must instead reject a still-open frame so the caller is forced to {@code
 * commitBlock()} or {@code rollbackTo(...)} first.
 */
final class Regression_state01_begin_block_rejects_nested_frame {

  private static LedgerPoint pt(long slot) {
    byte[] h = new byte[32];
    Arrays.fill(h, (byte) (slot & 0xff));
    return new LedgerPoint(slot, h);
  }

  @Test
  void beginBlockRejectsAStillOpenFrame() {
    LedgerState s = new LedgerState();
    s.enableJournal(10);
    s.beginBlock(pt(100));
    // A second begin without an intervening commit/rollback would clobber the open frame — reject
    // it.
    assertThrows(
        IllegalStateException.class,
        () -> s.beginBlock(pt(200)),
        "a nested beginBlock must be rejected, not silently overwrite the open undo frame");
  }

  @Test
  void beginBlockAfterCommitOpensCleanly() {
    // Positive: commitBlock() closes the frame, so the next block opens without complaint.
    LedgerState s = new LedgerState();
    s.enableJournal(10);
    s.beginBlock(pt(100));
    s.commitBlock();
    assertDoesNotThrow(() -> s.beginBlock(pt(200)));
  }

  @Test
  void beginBlockAfterRollbackOpensCleanly() {
    // Positive: rollbackTo() also clears the open frame, so a retry after a reorg opens cleanly.
    LedgerState s = new LedgerState();
    s.enableJournal(10);
    s.beginBlock(pt(100));
    s.rollbackTo(pt(0));
    assertDoesNotThrow(() -> s.beginBlock(pt(200)));
  }

  @Test
  void nestedBeginIsANoOpWhenJournalingDisabled() {
    // Behaviour-preserving negative: with journaling off (seeding / fresh chain / unit tests) no
    // frame is ever opened, so repeated beginBlock is inert — the guard must not fire there.
    LedgerState s = new LedgerState(); // journalK == 0 by default
    s.beginBlock(pt(100));
    assertDoesNotThrow(() -> s.beginBlock(pt(200)));
  }
}
