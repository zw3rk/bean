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
package com.zw3rk.bean.network.protocols.leios.demo;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore.W49VoteDiscipline;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore.W49VoteDiscipline.Verdict;
import java.nio.ByteBuffer;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * w50 / ouroboros-consensus #2590/#2589: {@link W49VoteDiscipline} must not retain a vote record
 * per slot per peer for the whole Mainnet immutable-tip lag ({@code k=2160} slots, ~12h). Slots
 * older than {@code maxSlot - MAX_VOTE_RETENTION_SLOTS} are pruned even when the immutable tip is
 * at zero, seats are deduplicated in a {@code BitSet}, and a negative or absurdly huge voter id
 * cannot force a giant {@code BitSet} allocation.
 */
final class Regression_w50_vote_discipline_prune_and_bitset {

  private static byte[] rb(int seed) {
    byte[] hash = new byte[32];
    Arrays.fill(hash, (byte) seed);
    return hash;
  }

  private static void announce(W49VoteDiscipline discipline, byte[] rbHash, long slot) {
    discipline.announcedRb(ByteBuffer.wrap(rbHash), slot, 0L);
  }

  private static DemoLeiosNotify.Vote vote(byte[] rbHash, int voterId) {
    return new DemoLeiosNotify.Vote(rbHash, voterId, new byte[48]);
  }

  @Test
  void slotsOlderThanMaxSlotMinusRetentionArePrunedEvenWhenImmutableTipIsZero() {
    assertEquals(600L, W49VoteDiscipline.MAX_VOTE_RETENTION_SLOTS);
    W49VoteDiscipline discipline = new W49VoteDiscipline();
    byte[] oldRb = rb(1);
    byte[] edgeRb = rb(2);
    byte[] newRb = rb(3);

    announce(discipline, oldRb, 10_000L);
    assertEquals(Verdict.SEND, discipline.admit(vote(oldRb, 3), 0L));
    announce(discipline, edgeRb, 10_400L);
    announce(discipline, newRb, 11_000L);

    assertEquals(11_000L, discipline.maxSlotForTest());
    // Slot 10_000 < 11_000 - 600: forgotten promptly, immutableTipSlot == 0 notwithstanding.
    assertEquals(Verdict.UNANNOUNCED, discipline.admit(vote(oldRb, 3), 0L));
    assertEquals(Verdict.UNANNOUNCED, discipline.admit(vote(oldRb, 99), 0L));
    // Slot 10_400 == 11_000 - 600: exactly at the floor, still retained.
    assertEquals(Verdict.SEND, discipline.admit(vote(edgeRb, 1), 0L));
    assertEquals(Verdict.REPEATED, discipline.admit(vote(edgeRb, 1), 0L));
    assertEquals(2, discipline.trackedSlotCountForTest(), "only the edge and newest slots remain");
  }

  @Test
  void immutableTipStillWinsWhenAheadOfTheRetentionFloor() {
    W49VoteDiscipline discipline = new W49VoteDiscipline();
    byte[] rbHash = rb(4);
    discipline.announcedRb(ByteBuffer.wrap(rbHash), 20_000L, 21_000L);
    assertEquals(Verdict.UNANNOUNCED, discipline.admit(vote(rbHash, 1), 21_000L));
    assertEquals(0, discipline.trackedSlotCountForTest());
  }

  @Test
  void duplicateSeatWithinTheWindowIsRepeatedAndDistinctSeatsSend() {
    W49VoteDiscipline discipline = new W49VoteDiscipline();
    byte[] rbHash = rb(5);
    announce(discipline, rbHash, 5_000L);

    assertEquals(Verdict.SEND, discipline.admit(vote(rbHash, 7), 0L));
    assertEquals(Verdict.REPEATED, discipline.admit(vote(rbHash, 7), 0L));
    assertEquals(Verdict.SEND, discipline.admit(vote(rbHash, 8), 0L));
    assertEquals(Verdict.SEND, discipline.admit(vote(rbHash, 0), 0L));
    assertEquals(Verdict.SEND, discipline.admit(vote(rbHash, 65_535), 0L));
  }

  @Test
  void negativeOrHugeVoterIdCannotForceAGiantBitSet() {
    W49VoteDiscipline discipline = new W49VoteDiscipline();
    byte[] rbHash = rb(6);
    announce(discipline, rbHash, 7_000L);

    assertEquals(
        Verdict.REPEATED,
        assertDoesNotThrow(() -> discipline.admit(vote(rbHash, -1), 0L)));
    assertEquals(
        Verdict.REPEATED,
        assertDoesNotThrow(() -> discipline.admit(vote(rbHash, Integer.MAX_VALUE), 0L)));
    assertEquals(
        Verdict.REPEATED,
        assertDoesNotThrow(() -> discipline.admit(vote(rbHash, 1_000_001), 0L)));

    // The guard refuses out-of-range seats without disturbing legitimate ones.
    assertEquals(Verdict.SEND, discipline.admit(vote(rbHash, 5), 0L));
    assertEquals(Verdict.REPEATED, discipline.admit(vote(rbHash, 5), 0L));
    assertEquals(Verdict.SEND, discipline.admit(vote(rbHash, 1_000_000), 0L));
    assertEquals(1, discipline.trackedSeatSlotCountForTest());
  }
}
