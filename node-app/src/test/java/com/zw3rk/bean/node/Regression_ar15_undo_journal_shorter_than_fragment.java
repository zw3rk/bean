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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * BEAN-AR-20260818-15 — a rollback the undo journal cannot reach must be REPORTED, not silently
 * half-applied.
 *
 * <p>{@code rollbackTo} unwinds while the journal holds steps newer than the target, and stops when
 * the journal runs out — which is not the same as reaching the target. The journal is bounded by
 * {@code maxHistory} (k in production) while the #184 anchor-hold lets {@code CandidateFragment}
 * retain up to 64x that during forward catch-up. A deep in-window RollBackward therefore emptied the
 * journal with the nonce still evolved past the rollback point and said nothing, after which every
 * header of the re-anchored fork is scored against a wrong eta and false-rejects.
 *
 * <p>The comment on the trim loop asserted the opposite — "reorgs never roll back past k" — which is
 * what made this look safe.
 */
final class Regression_ar15_undo_journal_shorter_than_fragment {

  private static final EpochSchedule TEN_SLOT_EPOCHS = new EpochSchedule(10, 0, 0, 10);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** Accepts everything: this test is about the journal's extent, not about crypto. */
  private static final class AcceptAll implements PeerHeaderValidator.HeaderCrypto {
    @Override
    public boolean verify(
        byte[] rawHeader,
        byte[] epochNonce,
        com.zw3rk.bean.ledger.conway.Ratio sigma,
        boolean checkLeadership,
        byte[] registeredVrfKeyHash) {
      return true;
    }
  }

  private static BlockHeader header(long slot) {
    return new BlockHeader(
        BlockHeader.CONWAY_ERA,
        slot,
        slot,
        new byte[0],
        filled(32, 0xAB),
        filled(64, 0x20),
        1L,
        filled(32, 0x44),
        0L,
        9L,
        0L,
        new byte[] {(byte) slot});
  }

  private static PraosNonces seed() {
    return new PraosNonces(
        new Nonce(filled(32, 0x01)),
        new Nonce(filled(32, 0x02)),
        new Nonce(filled(32, 0x03)),
        new Nonce(filled(32, 0x04)),
        new Nonce(filled(32, 0x05)));
  }

  private static PeerHeaderValidator withHistory(int maxHistory) {
    return new PeerHeaderValidator(
        seed(),
        0L,
        new HashMap<>(),
        -1L,
        Map.<String, PoolDistribution.PoolStake>of(),
        TEN_SLOT_EPOCHS,
        2L,
        new AcceptAll(),
        maxHistory);
  }

  @Test
  void aRollbackDeeperThanTheJournalIsReportedRatherThanHalfApplied() {
    PeerHeaderValidator v = withHistory(2); // keeps 2 steps; five headers means three are trimmed
    for (long slot : new long[] {10, 20, 30, 40, 50}) {
      assertTrue(v.verify(header(slot)), "precondition: the header is admitted");
    }
    assertFalse(
        v.rollbackTo(15),
        "the journal kept only the newest steps, so it cannot restore the state as of slot 15 —"
            + " that must be reported, not silently left mis-evolved");
  }

  @Test
  void aRollbackWithinTheJournalStillSucceeds() {
    // The over-rejection direction: an ordinary in-journal reorg must not start failing.
    PeerHeaderValidator v = withHistory(64);
    for (long slot : new long[] {10, 20, 30}) {
      assertTrue(v.verify(header(slot)), "precondition: the header is admitted");
    }
    assertTrue(v.rollbackTo(10), "a rollback the journal covers must still succeed");
  }

  @Test
  void anUntrimmedJournalCanUnwindCompletely() {
    // Emptying a journal that never dropped anything IS a complete unwind, and must not be mistaken
    // for the uncovered case.
    PeerHeaderValidator v = withHistory(64);
    for (long slot : new long[] {10, 20}) {
      assertTrue(v.verify(header(slot)), "precondition: the header is admitted");
    }
    assertTrue(v.rollbackTo(0), "unwinding every step of an untrimmed journal is exact");
  }
}
