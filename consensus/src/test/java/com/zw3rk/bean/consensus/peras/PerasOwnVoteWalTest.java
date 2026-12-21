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
package com.zw3rk.bean.consensus.peras;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PerasOwnVoteWalTest {

  @Test
  void recordAndIdempotentReRecord(@TempDir Path dir) throws Exception {
    var vote = PerasP3TestSupport.vote(7, 600, 3, 21);
    try (var wal = PerasOwnVoteWal.open(dir)) {
      var receipt = wal.recordOwnVote(PerasP3TestSupport.poolId(1), vote);
      assertEquals(vote, receipt.vote());
      // Identical re-record: idempotent, no second append (size stays 1).
      var again = wal.recordOwnVote(PerasP3TestSupport.poolId(1), vote);
      assertEquals(receipt, again);
      assertEquals(1, wal.size());
      assertEquals(1, wal.activeOwnVotes(new PerasRoundNo(0)).size());
      assertEquals(receipt, wal.ownVote(new PerasRoundNo(7), PerasP3TestSupport.poolId(1)).orElseThrow());
    }
  }

  @Test
  void conflictingVoteRefusedSameSessionAndAcrossReopen(@TempDir Path dir) throws Exception {
    var first = PerasP3TestSupport.vote(7, 600, 3, 21);
    var conflictingBlock = PerasP3TestSupport.vote(7, 601, 3, 22); // different boosted block
    var conflictingSig = PerasP3TestSupport.vote(7, 600, 3, 23); // same block, different signature
    try (var wal = PerasOwnVoteWal.open(dir)) {
      wal.recordOwnVote(PerasP3TestSupport.poolId(1), first);
      assertThrows(
          PerasOwnVoteWal.EquivocationPreventedException.class,
          () -> wal.recordOwnVote(PerasP3TestSupport.poolId(1), conflictingBlock));
      assertThrows(
          PerasOwnVoteWal.EquivocationPreventedException.class,
          () -> wal.recordOwnVote(PerasP3TestSupport.poolId(1), conflictingSig));
      // Different pool, same round: a different key, allowed.
      wal.recordOwnVote(PerasP3TestSupport.poolId(2), conflictingBlock);
      assertEquals(2, wal.size());
    }
    // Across reopen the committed vote still bars equivocation; identical vote re-diffuses.
    try (var wal = PerasOwnVoteWal.open(dir)) {
      assertThrows(
          PerasOwnVoteWal.EquivocationPreventedException.class,
          () -> wal.recordOwnVote(PerasP3TestSupport.poolId(1), conflictingBlock));
      var receipt = wal.recordOwnVote(PerasP3TestSupport.poolId(1), first);
      assertEquals(first, receipt.vote());
    }
  }

  @Test
  void poolIdLengthEnforced(@TempDir Path dir) throws Exception {
    try (var wal = PerasOwnVoteWal.open(dir)) {
      assertThrows(
          IllegalArgumentException.class,
          () -> wal.recordOwnVote(new byte[27], PerasP3TestSupport.vote(1, 10, 0, 1)));
    }
  }

  @Test
  void singleWriterLockRejectsConcurrentOpener(@TempDir Path dir) throws Exception {
    try (var wal = PerasOwnVoteWal.open(dir)) {
      var failure = assertThrows(
          PerasOwnVoteWal.SingleWriterLockException.class, () -> PerasOwnVoteWal.open(dir));
      assertTrue(failure.getMessage().contains("peras-own-vote.lock"));
    }
    // After close the lock is free again.
    try (var wal2 = PerasOwnVoteWal.open(dir)) {
      assertEquals(0, wal2.size());
    }
  }

  @Test
  void tornTailTruncatedAndCommittedVotesSurvive(@TempDir Path dir) throws Exception {
    var v1 = PerasP3TestSupport.vote(3, 300, 1, 31);
    var v2 = PerasP3TestSupport.vote(4, 400, 1, 32);
    try (var wal = PerasOwnVoteWal.open(dir)) {
      wal.recordOwnVote(PerasP3TestSupport.poolId(9), v1);
    }
    // Simulate a mid-write kill -9: half a frame appended.
    Path data = dir.resolve(PerasOwnVoteWal.DATA_FILE);
    Files.write(data, new byte[] {0x50, 0x4F, 0x56, 0x57, 1, 0, 0}, StandardOpenOption.APPEND);
    try (var wal = PerasOwnVoteWal.open(dir)) {
      assertEquals(1, wal.size());
      assertEquals(v1, wal.ownVote(new PerasRoundNo(3), PerasP3TestSupport.poolId(9)).orElseThrow().vote());
      wal.recordOwnVote(PerasP3TestSupport.poolId(9), v2);
      assertEquals(2, wal.size());
    }
    try (var wal = PerasOwnVoteWal.open(dir)) {
      assertEquals(2, wal.activeOwnVotes(new PerasRoundNo(0)).size());
    }
  }

  @Test
  void corruptCrcTailTruncated(@TempDir Path dir) throws Exception {
    var v1 = PerasP3TestSupport.vote(3, 300, 1, 41);
    try (var wal = PerasOwnVoteWal.open(dir)) {
      wal.recordOwnVote(PerasP3TestSupport.poolId(9), v1);
    }
    Path data = dir.resolve(PerasOwnVoteWal.DATA_FILE);
    // Append a full-looking frame whose CRC is wrong (flip last byte of a valid frame).
    byte[] validFrame = Files.readAllBytes(data);
    byte[] corrupted = validFrame.clone();
    corrupted[corrupted.length - 1] ^= 0xFF;
    // Append only the corrupted copy's tail record (second copy with bad CRC at its end).
    Files.write(data, corrupted, StandardOpenOption.APPEND);
    try (var wal = PerasOwnVoteWal.open(dir)) {
      // First (good) record survives; the corrupt second copy is truncated away entirely.
      assertEquals(1, wal.size());
      assertEquals(v1, wal.ownVote(new PerasRoundNo(3), PerasP3TestSupport.poolId(9)).orElseThrow().vote());
    }
  }

  @Test
  void compactDropsAncientRoundsAtomically(@TempDir Path dir) throws Exception {
    try (var wal = PerasOwnVoteWal.open(dir)) {
      for (long round = 0; round < 6; round++) {
        wal.recordOwnVote(
            PerasP3TestSupport.poolId(5), PerasP3TestSupport.vote(round, 100 + round, 2, (int) (50 + round)));
      }
      wal.compact(new PerasRoundNo(4));
      assertEquals(2, wal.size());
      assertEquals(2, wal.activeOwnVotes(new PerasRoundNo(0)).size());
      // Retained rounds still anti-equivocate; pruned rounds are REFUSED by the durable
      // compactedFloorRound watermark (C-2) — recording afresh below the floor would equivocate.
      assertThrows(
          PerasOwnVoteWal.EquivocationPreventedException.class,
          () -> wal.recordOwnVote(
              PerasP3TestSupport.poolId(5), PerasP3TestSupport.vote(4, 999, 2, 99)));
      assertThrows(
          PerasOwnVoteWal.EquivocationPreventedException.class,
          () -> wal.recordOwnVote(
              PerasP3TestSupport.poolId(5), PerasP3TestSupport.vote(3, 999, 2, 98)));
      assertEquals(2, wal.size());
      assertEquals(new PerasRoundNo(4), wal.compactedFloorRound());
    }
    try (var wal = PerasOwnVoteWal.open(dir)) {
      assertEquals(2, wal.size());
      assertEquals(new PerasRoundNo(4), wal.compactedFloorRound());
    }
  }

  @Test
  void crashLoopSoakZeroEquivocationZeroLoss(@TempDir Path dir) throws Exception {
    // Repeated cycles: commit a round, then (50%) append garbage/torn bytes, reopen, verify
    // every committed vote is present byte-identical and still bars a conflicting vote.
    Random rnd = new Random(99L);
    java.util.Map<Long, PerasVote> committed = new java.util.TreeMap<>();
    for (long cycle = 0; cycle < 25; cycle++) {
      long round = cycle;
      var vote = PerasP3TestSupport.vote(round, 1000 + round * 10, 4, (int) (60 + round));
      byte[] pool = PerasP3TestSupport.poolId(7);
      try (var wal = PerasOwnVoteWal.open(dir)) {
        wal.recordOwnVote(pool, vote);
        committed.put(round, vote);
        // Every previously committed vote survived this reopen.
        for (var entry : committed.entrySet()) {
          var stored = wal.ownVote(new PerasRoundNo(entry.getKey()), pool).orElseThrow();
          assertEquals(entry.getValue(), stored.vote(), "round " + entry.getKey());
        }
        // Equivocation still refused at every cycle.
        var conflict = PerasP3TestSupport.vote(round, 1, 4, 111);
        assertThrows(
            PerasOwnVoteWal.EquivocationPreventedException.class,
            () -> wal.recordOwnVote(pool, conflict));
        if (cycle % 5 == 4) {
          wal.compact(new PerasRoundNo(Math.max(0, round - 3)));
          committed.keySet().removeIf(r -> r < round - 3);
        }
      }
      if (rnd.nextBoolean()) {
        byte[] garbage = new byte[1 + rnd.nextInt(40)];
        rnd.nextBytes(garbage);
        Files.write(
            dir.resolve(PerasOwnVoteWal.DATA_FILE), garbage, StandardOpenOption.APPEND);
      }
    }
    try (var wal = PerasOwnVoteWal.open(dir)) {
      assertEquals(committed.size(), wal.size());
      for (var entry : committed.entrySet()) {
        assertEquals(
            entry.getValue(),
            wal.ownVote(new PerasRoundNo(entry.getKey()), PerasP3TestSupport.poolId(7)).orElseThrow().vote());
      }
    }
  }
}
