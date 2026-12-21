/*
 * Copyright 2026 zw3rk pte. ltd.
 * Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with this License.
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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Adversarial regression tests for the Wave P3 {@code neon#xhigh} review findings C-1..C-5,
 * H-1..H-7, M-1..M-4, L-1..L-3: mid-file WAL corruption, compaction watermark, callback lock
 * discipline, durable relative time, bounded alert state, unsigned Word64 boundaries, lock
 * registry, whole-round GC, post-prune split-brain, and candidate-slot bounds.
 */
class PerasAdversarialRegressionTest {

  private static final PerasParams PARAMS = PerasP3TestSupport.params(3, 5, 10, 4, 30);
  private static final int WAL_MAGIC = 0x504F5657; // "POVW" (PerasOwnVoteWal.MAGIC)

  // ---- C-1: mid-file corruption fails closed without truncating ---------------------------

  @Test
  void walMidFileCorruptionThrowsAndDoesNotTruncate(@TempDir Path dir) throws Exception {
    try (var wal = PerasOwnVoteWal.open(dir)) {
      for (long round = 1; round <= 3; round++) {
        wal.recordOwnVote(
            PerasP3TestSupport.poolId(9), PerasP3TestSupport.vote(round, 100 * round, 1, (int) (70 + round)));
      }
    }
    Path data = dir.resolve(PerasOwnVoteWal.DATA_FILE);
    byte[] bytes = Files.readAllBytes(data);
    bytes[12] ^= 0xFF; // payload byte of record #1: CRC bad, records #2/#3 follow
    Files.write(data, bytes);
    long sizeBefore = Files.size(data);
    assertThrows(IOException.class, () -> PerasOwnVoteWal.open(dir));
    assertEquals(sizeBefore, Files.size(data), "mid-file corruption must never truncate committed records");
    // Lock was released on the failed open: a retry fails the same way (not lock contention).
    var failure = assertThrows(IOException.class, () -> PerasOwnVoteWal.open(dir));
    assertTrue(failure.getMessage().contains("mid-file"), failure.getMessage());
  }

  @Test
  void certMidFileCorruptionThrowsAndDoesNotTruncate(@TempDir Path dir) throws Exception {
    try (var store = PerasCertStore.open(dir, PARAMS)) {
      store.addCert(PerasP3TestSupport.cert(1, 100, 71), 1L);
      store.addCert(PerasP3TestSupport.cert(2, 200, 72), 2L);
      store.addCert(PerasP3TestSupport.cert(3, 300, 73), 3L);
    }
    Path data = dir.resolve(PerasCertStore.DATA_FILE);
    byte[] bytes = Files.readAllBytes(data);
    bytes[15] ^= 0xFF; // payload byte of the first cert record
    Files.write(data, bytes);
    long sizeBefore = Files.size(data);
    assertThrows(IOException.class, () -> PerasCertStore.open(dir, PARAMS));
    assertEquals(sizeBefore, Files.size(data));
  }

  @Test
  void walBadMagicMidFileThrows(@TempDir Path dir) throws Exception {
    try (var wal = PerasOwnVoteWal.open(dir)) {
      wal.recordOwnVote(PerasP3TestSupport.poolId(9), PerasP3TestSupport.vote(1, 100, 1, 81));
      wal.recordOwnVote(PerasP3TestSupport.poolId(9), PerasP3TestSupport.vote(2, 200, 1, 82));
    }
    Path data = dir.resolve(PerasOwnVoteWal.DATA_FILE);
    byte[] bytes = Files.readAllBytes(data);
    bytes[0] ^= 0xFF; // magic of record #1 destroyed; a valid frame follows
    Files.write(data, bytes);
    assertThrows(IOException.class, () -> PerasOwnVoteWal.open(dir));
  }

  @Test
  void frameEnforcesMaxPayloadAndRaisesIt() {
    assertEquals(4 * 1024 * 1024, PerasWalSupport.MAX_PAYLOAD);
    assertThrows(
        IllegalArgumentException.class,
        () -> PerasWalSupport.frame(WAL_MAGIC, new byte[PerasWalSupport.MAX_PAYLOAD + 1]));
  }

  // ---- H-7: conflicting duplicate WAL records fail closed --------------------------------

  private static byte[] walPayload(PerasVote vote, byte[] poolId) {
    byte[] voteBytes = vote.encode();
    return ByteBuffer.allocate(8 + 1 + poolId.length + voteBytes.length)
        .putLong(vote.roundNo().value())
        .put((byte) poolId.length)
        .put(poolId)
        .put(voteBytes)
        .array();
  }

  @Test
  void walConflictingDuplicateRecordsFailClosedAtOpen(@TempDir Path dir) throws Exception {
    byte[] pool = PerasP3TestSupport.poolId(4);
    var first = PerasP3TestSupport.vote(7, 600, 3, 91);
    var conflicting = PerasP3TestSupport.vote(7, 601, 3, 92);
    byte[] content =
        concat(
            PerasWalSupport.frame(WAL_MAGIC, walPayload(first, pool)),
            PerasWalSupport.frame(WAL_MAGIC, walPayload(conflicting, pool)));
    Files.createDirectories(dir);
    Files.write(dir.resolve(PerasOwnVoteWal.DATA_FILE), content);
    assertThrows(IOException.class, () -> PerasOwnVoteWal.open(dir));
  }

  @Test
  void walIdenticalDuplicateRecordsOpenFine(@TempDir Path dir) throws Exception {
    byte[] pool = PerasP3TestSupport.poolId(4);
    var vote = PerasP3TestSupport.vote(7, 600, 3, 93);
    byte[] content =
        concat(
            PerasWalSupport.frame(WAL_MAGIC, walPayload(vote, pool)),
            PerasWalSupport.frame(WAL_MAGIC, walPayload(vote, pool)));
    Files.createDirectories(dir);
    Files.write(dir.resolve(PerasOwnVoteWal.DATA_FILE), content);
    try (var wal = PerasOwnVoteWal.open(dir)) {
      assertEquals(1, wal.size());
    }
  }

  private static byte[] concat(byte[] a, byte[] b) {
    byte[] out = new byte[a.length + b.length];
    System.arraycopy(a, 0, out, 0, a.length);
    System.arraycopy(b, 0, out, a.length, b.length);
    return out;
  }

  // ---- H-4: duplicate same-JVM open must not strip the OS lock ----------------------------

  @Test
  void duplicateOpenPreservesOriginalLockAndWriter(@TempDir Path dir) throws Exception {
    try (var wal = PerasOwnVoteWal.open(dir)) {
      assertThrows(PerasOwnVoteWal.SingleWriterLockException.class, () -> PerasOwnVoteWal.open(dir));
      // If the failed second open had closed an FD on the locked inode (POSIX), the OS lock
      // would be gone; the original writer must still work and persist.
      wal.recordOwnVote(PerasP3TestSupport.poolId(2), PerasP3TestSupport.vote(5, 500, 1, 95));
      assertEquals(1, wal.size());
    }
    try (var wal = PerasOwnVoteWal.open(dir)) {
      assertEquals(1, wal.size(), "registration removed on close: reopen works");
    }
  }

  // ---- C-2: durable compactedFloorRound watermark -----------------------------------------

  @Test
  void compactionWatermarkRefusesOldRoundsAcrossReopen(@TempDir Path dir) throws Exception {
    byte[] pool = PerasP3TestSupport.poolId(6);
    try (var wal = PerasOwnVoteWal.open(dir)) {
      for (long round = 0; round < 6; round++) {
        wal.recordOwnVote(pool, PerasP3TestSupport.vote(round, 100 + round, 2, (int) (100 + round)));
      }
      wal.compact(new PerasRoundNo(4));
      assertThrows(
          PerasOwnVoteWal.EquivocationPreventedException.class,
          () -> wal.recordOwnVote(pool, PerasP3TestSupport.vote(3, 999, 2, 199)));
      // Monotonic floor: compacting to a lower round never lowers the watermark.
      wal.compact(new PerasRoundNo(2));
      assertEquals(new PerasRoundNo(4), wal.compactedFloorRound());
      assertThrows(
          PerasOwnVoteWal.EquivocationPreventedException.class,
          () -> wal.recordOwnVote(pool, PerasP3TestSupport.vote(3, 999, 2, 199)));
    }
    try (var wal = PerasOwnVoteWal.open(dir)) {
      assertEquals(new PerasRoundNo(4), wal.compactedFloorRound(), "watermark restored on open");
      assertThrows(
          PerasOwnVoteWal.EquivocationPreventedException.class,
          () -> wal.recordOwnVote(pool, PerasP3TestSupport.vote(0, 999, 2, 198)));
      // Retained rounds still work: identical re-record idempotent, new round above floor ok.
      wal.recordOwnVote(pool, PerasP3TestSupport.vote(5, 105, 2, 105));
      wal.recordOwnVote(pool, PerasP3TestSupport.vote(6, 106, 2, 106));
      assertEquals(3, wal.size());
    }
  }

  // ---- C-3: callback outside stateLock, never during open ---------------------------------

  @Test
  void certCallbackInvokedOutsideStateLock(@TempDir Path dir) throws Exception {
    AtomicBoolean heldDuringCallback = new AtomicBoolean(true);
    try (var store = PerasCertStore.open(dir, PARAMS)) {
      store.setOnWeightSnapshotChanged(
          () -> heldDuringCallback.set(Thread.holdsLock(store.stateLock)));
      store.addCert(PerasP3TestSupport.cert(1, 100, 41), 1L);
      assertFalse(heldDuringCallback.get(), "callback must not run under stateLock (AB-BA deadlock)");
    }
  }

  @Test
  void certCallbackNotInvokedDuringOpen(@TempDir Path dir) throws Exception {
    try (var store = PerasCertStore.open(dir, PARAMS)) {
      store.addCert(PerasP3TestSupport.cert(1, 100, 42), 1L);
      store.addCert(PerasP3TestSupport.cert(2, 200, 43), 2L);
    }
    AtomicInteger callbacks = new AtomicInteger();
    try (var store = PerasCertStore.open(dir, PARAMS, callbacks::incrementAndGet)) {
      assertEquals(0, callbacks.get(), "no premature callback during open()/replay");
      assertEquals(2, store.size());
      store.addCert(PerasP3TestSupport.cert(3, 300, 44), 3L);
      assertEquals(1, callbacks.get(), "callback fires for post-open snapshot changes");
    }
  }

  @Test
  void certCallbackAbBaStressDoesNotDeadlock(@TempDir Path dir) throws Exception {
    Object followerLock = new Object();
    CountDownLatch callbackEntered = new CountDownLatch(1);
    AtomicReference<Throwable> adderFailure = new AtomicReference<>();
    try (var store = PerasCertStore.open(dir, PARAMS)) {
      store.setOnWeightSnapshotChanged(
          () -> {
            callbackEntered.countDown();
            synchronized (followerLock) {
              // follower work under its own lock
            }
          });
      Thread adder =
          new Thread(
              () -> {
                try {
                  store.addCert(PerasP3TestSupport.cert(1, 100, 45), 1L);
                } catch (Throwable t) {
                  adderFailure.set(t);
                }
              });
      adder.setDaemon(true);
      synchronized (followerLock) {
        adder.start();
        assertTrue(callbackEntered.await(5, TimeUnit.SECONDS), "callback entered");
        // While the callback waits for followerLock, a thread holding followerLock must still
        // be able to read the store (needs stateLock). Under the old code this deadlocked.
        AtomicBoolean checkerDone = new AtomicBoolean();
        Thread checker =
            new Thread(
                () -> {
                  store.certIds();
                  checkerDone.set(true);
                });
        checker.setDaemon(true);
        checker.start();
        checker.join(3000);
        assertTrue(checkerDone.get(), "store readable while callback waits on follower lock");
      }
      adder.join(5000);
      assertFalse(adder.isAlive(), "adder completed after follower lock released");
      assertEquals(null, adderFailure.get());
    }
  }

  // ---- C-4: no System.nanoTime() default; durable relative arrival -------------------------

  @Test
  void noNanoTimeDefaultAddCertOverload() {
    assertThrows(
        NoSuchMethodException.class,
        () -> PerasCertStore.class.getMethod("addCert", PerasCert.class),
        "the JVM-local System.nanoTime() overload must not exist");
  }

  @Test
  void arrivalRelativeNanosPersistedAcrossRestart(@TempDir Path dir) throws Exception {
    try (var store = PerasCertStore.open(dir, PARAMS)) {
      store.addCert(PerasP3TestSupport.cert(1, 100, 46), 123_456_789L);
    }
    try (var store = PerasCertStore.open(dir, PARAMS)) {
      assertEquals(
          123_456_789L,
          store.cert(new PerasRoundNo(1)).orElseThrow().arrivalRelativeNanos());
    }
  }

  // ---- VoteStore fixtures ---------------------------------------------------------------

  private static PerasEpochContextResolver.BoundedContext context(
      long startRound, long endRound) {
    return new PerasEpochContextResolver.BoundedContext(
        PerasP1TestSupport.committee().epoch(),
        new PerasRoundNo(startRound),
        new PerasRoundNo(endRound),
        PerasP1TestSupport.committee(),
        1000L,
        90L);
  }

  private static PerasVoteStore wideStore(long currentRound) {
    var ctx = context(0L, 10_000L);
    return new PerasVoteStore(
        round -> Optional.of(ctx), 100, 1000, 100_000, new PerasRoundNo(currentRound));
  }

  // ---- C-5: equivocation flood is deduped and bounded ------------------------------------

  @Test
  void equivocationFloodReplayIsDedupedAndBounded() {
    var store = wideStore(20);
    var ctxRound20Start = 1000L + 90L * 20;
    store.admit(PerasP3TestSupport.vote(20, ctxRound20Start, 4, 51));
    var conflicting = PerasP3TestSupport.vote(20, ctxRound20Start - 1, 4, 52);
    for (int i = 0; i < 10_000; i++) {
      assertEquals(PerasVoteStore.Admission.EQUIVOCATION_RECORDED, store.admit(conflicting));
    }
    assertEquals(1L, store.equivocationCount());
    assertEquals(1, store.equivocations().size());
    // Distinct seats: exact counter grows, retained detail ring caps at 256.
    for (int seat = 10; seat < 310; seat++) {
      store.admit(PerasP3TestSupport.vote(20, ctxRound20Start, seat, 53));
      store.admit(PerasP3TestSupport.vote(20, ctxRound20Start - 1, seat, 54));
    }
    assertEquals(301L, store.equivocationCount());
    assertEquals(256, store.equivocations().size());
  }

  @Test
  void duplicateWinnerFloodReplayIsDedupedAndBounded(@TempDir Path dir) throws Exception {
    try (var store = PerasCertStore.open(dir, PARAMS)) {
      store.addCert(PerasP3TestSupport.cert(9, 500, 61), 1L);
      var rejected = PerasP3TestSupport.cert(9, 501, 62);
      for (int i = 0; i < 5_000; i++) {
        assertEquals(
            PerasCertStore.AddOutcome.Status.DUPLICATE_WINNER, store.addCert(rejected, 2L).status());
      }
      assertEquals(1L, store.duplicateWinnerCount());
      assertEquals(1, store.duplicateWinners().size());
      for (int fill = 100; fill < 400; fill++) {
        store.addCert(PerasP3TestSupport.cert(9, 500 + fill, fill), fill);
      }
      assertEquals(301L, store.duplicateWinnerCount());
      assertEquals(256, store.duplicateWinners().size());
      assertEquals(256, store.retainedDuplicateAlertKeys(), "dedup keys bounded with the alerts");
    }
  }

  // ---- H-3: unsigned round window at Long.MAX_VALUE / -1L --------------------------------

  @Test
  void roundWindowUnsignedAtMaxValue() {
    // current = 2^63-1: unsigned successor is 2^63 (Long.MIN_VALUE signed), must be admissible.
    var ctx = context(Long.MAX_VALUE - 5L, -1L);
    var store =
        new PerasVoteStore(
            round -> Optional.of(ctx), 10, 100, 1000, new PerasRoundNo(Long.MAX_VALUE));
    assertEquals(
        PerasVoteStore.Admission.ADMITTED,
        store.admit(PerasP3TestSupport.originVote(Long.MIN_VALUE, 1, 71)));
    assertEquals(
        PerasVoteStore.Admission.REJECTED_ROUND_OUT_OF_WINDOW,
        store.admit(PerasP3TestSupport.originVote(Long.MIN_VALUE + 1, 1, 72)));
    assertEquals(
        PerasVoteStore.Admission.ADMITTED,
        store.admit(PerasP3TestSupport.originVote(Long.MAX_VALUE, 2, 73)));
  }

  @Test
  void roundWindowUnsignedAtMinusOne() {
    // current = 2^64-1 (-1L): no next round exists, but the current round itself is admissible.
    var ctx = context(Long.MAX_VALUE - 5L, -1L);
    var store =
        new PerasVoteStore(
            round -> Optional.of(ctx), 10, 100, 1000, new PerasRoundNo(-1L));
    // Round -1 passes the window (the H-3 bug rejected it as out-of-window); it then fails the
    // context bound because no BoundedContext can contain the maximal unsigned round.
    assertEquals(
        PerasVoteStore.Admission.REJECTED_NO_CONTEXT,
        store.admit(PerasP3TestSupport.originVote(-1L, 1, 74)));
    assertEquals(
        PerasVoteStore.Admission.REJECTED_ROUND_OUT_OF_WINDOW,
        store.admit(PerasP3TestSupport.originVote(0L, 1, 75)));
  }

  // ---- H-5: context.contains upper bound + whole-round GC + monotonic immTip -------------

  @Test
  void contextUpperBoundEnforcedForOriginVotes() {
    var ctx = context(0L, 10_000L); // [0, 10000)
    var store =
        new PerasVoteStore(
            round -> Optional.of(ctx), 20_000, 100, 1000, new PerasRoundNo(9999));
    // Round 10000 is inside the admission window (<= current+1) but outside the context.
    assertEquals(
        PerasVoteStore.Admission.REJECTED_NO_CONTEXT,
        store.admit(PerasP3TestSupport.originVote(10_000, 1, 76)));
    assertEquals(
        PerasVoteStore.Admission.ADMITTED,
        store.admit(PerasP3TestSupport.originVote(9999, 1, 76)));
  }

  @Test
  void wholeRoundImmTipGcPreservesLiveRoundEquivocationMemory() {
    var store = wideStore(20);
    var first = PerasP3TestSupport.vote(20, 500, 1, 77);
    var conflicting = PerasP3TestSupport.vote(20, 400, 1, 78);
    assertEquals(PerasVoteStore.Admission.ADMITTED, store.admit(first));
    assertEquals(PerasVoteStore.Admission.EQUIVOCATION_RECORDED, store.admit(conflicting));
    // A second admitted vote at slot 900 keeps the round live (max targeted slot 900).
    assertEquals(
        PerasVoteStore.Admission.ADMITTED, store.admit(PerasP3TestSupport.vote(20, 900, 2, 80)));
    store.pruneStrictlyBefore(501L); // partial: must NOT erase seat 1's memory
    assertEquals(2, store.size());
    assertEquals(
        PerasVoteStore.Admission.EQUIVOCATION_RECORDED,
        store.admit(conflicting),
        "live-round equivocation memory survives partial immTip prune");
    assertTrue(store.votesForRound(new PerasRoundNo(20)).contains(first));
    store.pruneStrictlyBefore(901L); // whole round settled (max admitted slot 900 < 901)
    assertEquals(0, store.size());
    assertEquals(0, store.equivocations().size(), "expired round detail pruned with the round");
    // Monotonic immTip: a regression to 50 must not resurrect the old (lower) tip —
    // a new vote at slot 600 is evicted immediately under the retained tip 901.
    assertEquals(
        PerasVoteStore.Admission.ADMITTED, store.admit(PerasP3TestSupport.vote(20, 600, 3, 79)));
    store.pruneStrictlyBefore(50L);
    assertEquals(0, store.size(), "immTip regression ignored: effective tip stays 901");
  }

  // ---- L-1: preCheck is read-only; weightOf runs outside the lock ------------------------

  @Test
  void preCheckDoesNotMutate() {
    var store = wideStore(20);
    long start = 1000L + 90L * 20;
    var vote = PerasP3TestSupport.vote(20, start, 3, 81);
    assertEquals(PerasVoteStore.Admission.ADMITTED, store.preCheck(vote));
    assertEquals(0, store.size(), "preCheck stores nothing");
    assertEquals(PerasVoteStore.Admission.ADMITTED, store.admit(vote));
    assertEquals(PerasVoteStore.Admission.DUPLICATE_IDENTICAL, store.preCheck(vote));
    var conflicting = PerasP3TestSupport.vote(20, start - 1, 3, 82);
    assertEquals(PerasVoteStore.Admission.EQUIVOCATION_RECORDED, store.preCheck(conflicting));
    assertEquals(0L, store.equivocationCount(), "preCheck records no equivocation");
    assertEquals(
        PerasVoteStore.Admission.REJECTED_FUTURE_SLOT,
        store.preCheck(PerasP3TestSupport.vote(20, Long.MAX_VALUE, 9, 83)));
    assertEquals(1, store.size());
  }

  @Test
  void accumulatedWeightAppliesWeightOfOutsideLock() {
    var store = wideStore(20);
    store.admit(PerasP3TestSupport.vote(20, 100, 1, 84));
    AtomicBoolean held = new AtomicBoolean(true);
    var weight =
        store.accumulatedWeight(
            new PerasRoundNo(20),
            PerasP3TestSupport.boosted(100, 84),
            v -> {
              held.set(Thread.holdsLock(store));
              return PerasRational.of(1, 4);
            });
    assertEquals(PerasRational.of(1, 4), weight);
    assertFalse(held.get(), "weightOf must not run under the store lock");
  }

  // ---- H-6: post-prune split-brain, settled arrivals, monotonic immTip --------------------

  @Test
  void prunedRoundCannotBeSplitBraidedByConflictingWinner(@TempDir Path dir) throws Exception {
    try (var store = PerasCertStore.open(dir, PARAMS)) {
      var canonical = PerasP3TestSupport.cert(9, 50, 85);
      store.addCert(canonical, 1L);
      store.pruneStrictlyBefore(100L); // round 9 pruned from byRound, retained in history
      assertTrue(store.certIds().isEmpty());
      assertEquals(canonical, store.latestCertSeen().orElseThrow().cert());
      var conflicting = PerasP3TestSupport.cert(9, 60, 86);
      var outcome = store.addCert(conflicting, 2L);
      assertEquals(PerasCertStore.AddOutcome.Status.DUPLICATE_WINNER, outcome.status());
      assertEquals(canonical, outcome.canonicalCert());
      assertTrue(store.certIds().isEmpty(), "conflicting winner must not re-enter byRound");
      assertEquals(canonical, store.latestCertSeen().orElseThrow().cert(), "no split-brain");
      assertEquals(
          PerasCertStore.AddOutcome.Status.DUPLICATE_IDENTICAL,
          store.addCert(canonical, 3L).status());
    }
  }

  @Test
  void alreadySettledCertNotInsertedIntoByRound(@TempDir Path dir) throws Exception {
    try (var store = PerasCertStore.open(dir, PARAMS)) {
      store.pruneStrictlyBefore(100L);
      var settled = PerasP3TestSupport.cert(10, 50, 87); // slot 50 < immTip 100
      assertEquals(PerasCertStore.AddOutcome.Status.ADDED, store.addCert(settled, 1L).status());
      assertFalse(store.certIds().contains(new PerasRoundNo(10)), "settled cert kept out of byRound");
      assertEquals(0, store.size());
      // ...but its round is anchored in history: a conflicting winner is still refused.
      assertEquals(
          PerasCertStore.AddOutcome.Status.DUPLICATE_WINNER,
          store.addCert(PerasP3TestSupport.cert(10, 55, 88), 2L).status());
    }
  }

  @Test
  void certImmTipPruneRegressionIgnored(@TempDir Path dir) throws Exception {
    try (var store = PerasCertStore.open(dir, PARAMS)) {
      store.pruneStrictlyBefore(100L);
      store.pruneStrictlyBefore(50L);
      assertEquals(100L, store.immTipSlot(), "immTipSlot never moves backwards");
    }
  }

  // ---- M-1: candidateSlot bound on the immutable branch -----------------------------------

  @Test
  void hasCertOnChainCandidateSlotBound(@TempDir Path dir) throws Exception {
    try (var store = PerasCertStore.open(dir, PARAMS)) {
      store.addCert(PerasP3TestSupport.cert(5, 500, 89), 1L);
      store.pruneStrictlyBefore(600L); // point 500 <= 600: immutable branch
      // Candidate slot 400 < point 500: candidate does not extend the boosted block.
      assertFalse(
          store.hasCertOnChain(new PerasRoundNo(5), (s, h) -> false, (s, h) -> true, 400L));
      assertTrue(
          store.hasCertOnChain(new PerasRoundNo(5), (s, h) -> false, (s, h) -> true, 500L));
      assertTrue(
          store.hasCertOnChain(new PerasRoundNo(5), (s, h) -> false, (s, h) -> true, 501L));
    }
  }

  // ---- M-2: atomic compact() persists prune/history/survivors ------------------------------

  @Test
  void certCompactPersistsImmTipLatestAndPrunedHistory(@TempDir Path dir) throws Exception {
    try (var store = PerasCertStore.open(dir, PARAMS)) {
      store.addCert(PerasP3TestSupport.cert(1, 100, 91), 111L);
      store.addCert(PerasP3TestSupport.cert(2, 200, 92), 222L);
      store.addCert(PerasP3TestSupport.originCert(3, 93), 333L);
      store.pruneStrictlyBefore(150L); // rounds 1 and 3 (Origin) move to pruned history
      store.compact();
      assertEquals(java.util.Set.of(new PerasRoundNo(2)), store.certIds());
    }
    try (var store = PerasCertStore.open(dir, PARAMS)) {
      assertEquals(java.util.Set.of(new PerasRoundNo(2)), store.certIds());
      assertEquals(150L, store.immTipSlot());
      assertEquals(222L, store.cert(new PerasRoundNo(2)).orElseThrow().arrivalRelativeNanos());
      assertEquals(3L, store.latestCertSeen().orElseThrow().roundNo().value());
      assertEquals(
          PerasCertStore.AddOutcome.Status.DUPLICATE_WINNER,
          store.addCert(PerasP3TestSupport.cert(1, 101, 94), 9L).status(),
          "pruned canonical round survives compaction");
    }
  }

  // ---- M-4: bootstrap VR-1A gate, vr2 overload, degenerate R/L -----------------------------

  private static PerasVotingRules.View rulesView(
      PerasParams params, long curr, Optional<PerasVotingRules.LatestCertSeen> seen) {
    return new PerasVotingRules.View(
        params,
        new PerasRoundNo(curr),
        seen,
        Optional.empty(),
        PerasP3TestSupport.boosted(500, 7));
  }

  @Test
  void vr1aRoundZeroGatedByBootstrapRound() {
    var gated = PARAMS.withBootstrapRound(100);
    assertFalse(PerasVotingRules.vr1a(rulesView(gated, 0, Optional.empty())));
    assertTrue(PerasVotingRules.vr1a(rulesView(PARAMS, 0, Optional.empty())));
    assertTrue(
        PerasVotingRules.vr1a(rulesView(PARAMS.withBootstrapRound(0), 0, Optional.empty())));
  }

  @Test
  void vr2OverloadHonoursExplicitPolicy() {
    var v = rulesView(PARAMS, 4, Optional.empty()); // R=3<=4, K=5: 4 mod 5 == K-1
    assertTrue(PerasVotingRules.vr2(v, PerasBootstrapPolicy.STRICT_UPSTREAM));
    assertFalse(PerasVotingRules.vr2(v, (curr, params) -> false));
    assertTrue(PerasVotingRules.vr2(v)); // params-derived default agrees
  }

  @Test
  void degenerateParamsRejectedAtIngestion() {
    assertThrows(
        IllegalArgumentException.class, () -> PerasP3TestSupport.params(0, 5, 10, 4, 30));
    assertThrows(
        IllegalArgumentException.class, () -> PerasP3TestSupport.params(3, 5, 0, 4, 30));
  }

  // ---- L-3: high-bit unsigned Word64 across rules + inclusion ------------------------------

  @Test
  void votingRulesHighBitUnsignedRounds() {
    // VR-1A: certRound = 2^63-1, curr = 2^63 (unsigned successor) must satisfy previousRound.
    var seen =
        new PerasVotingRules.LatestCertSeen(
            PerasP3TestSupport.cert(Long.MAX_VALUE, 400, 3), 1000, 1000, true);
    var v =
        new PerasVotingRules.View(
            PARAMS,
            new PerasRoundNo(Long.MIN_VALUE),
            Optional.of(seen),
            Optional.empty(),
            PerasP3TestSupport.boosted(500, 7));
    assertTrue(PerasVotingRules.vr1a(v));
    // VR-2B at curr = 2^64-1: (2^64-1) mod 5 == 0 == 5 mod 5, and curr > cert unsigned.
    var v2 =
        new PerasVotingRules.View(
            PARAMS,
            new PerasRoundNo(-1L),
            Optional.empty(),
            Optional.of(new PerasRoundNo(5)),
            PerasP3TestSupport.boosted(500, 7));
    assertTrue(PerasVotingRules.vr2b(v2));
    // VR-2A boundary far below the high-bit current round stays false.
    assertFalse(PerasVotingRules.vr1a(rulesView(PARAMS, Long.MIN_VALUE, Optional.empty())));
  }

  @Test
  void certInclusionHighBitUnsignedRounds() {
    // curr = 2^63: curr-2 unsigned = 2^63-2 == Long.MAX_VALUE-1, held in certIds -> false.
    var view =
        new PerasCertInclusion.View(
            PARAMS,
            new PerasRoundNo(Long.MIN_VALUE),
            PerasP3TestSupport.cert(Long.MAX_VALUE, 100, 5),
            Optional.empty(),
            java.util.Set.of(new PerasRoundNo(Long.MAX_VALUE - 1)));
    assertFalse(PerasCertInclusion.noCertsFromTwoRoundsAgo(view));
    // Latest seen (2^63-1 unsigned) is newer than on-chain 5.
    var view2 =
        new PerasCertInclusion.View(
            PARAMS,
            new PerasRoundNo(-1L),
            PerasP3TestSupport.cert(Long.MAX_VALUE, 100, 5),
            Optional.of(new PerasRoundNo(5)),
            java.util.Set.of());
    assertTrue(PerasCertInclusion.latestCertSeenIsNewerThanLatestCertOnChain(view2));
  }

  // ---- Blocker 1: duplicate-winner keys bounded on live AND pruned rounds ----------------

  @Test
  void duplicateWinnerKeysBoundedForLiveAndPrunedRounds(@TempDir Path dir) throws Exception {
    Path liveDir = Files.createDirectories(dir.resolve("live"));
    try (var store = PerasCertStore.open(liveDir, PARAMS)) {
      store.addCert(PerasP3TestSupport.cert(9, 500, 61), 1L);
      for (int i = 0; i < 400; i++) {
        assertEquals(
            PerasCertStore.AddOutcome.Status.DUPLICATE_WINNER,
            store.addCert(PerasP3TestSupport.cert(9, 2000 + i, 62), i).status());
      }
      assertEquals(400L, store.duplicateWinnerCount());
      assertTrue(store.duplicateWinners().size() <= 256);
      assertEquals(256, store.duplicateWinners().size());
      assertTrue(store.retainedDuplicateAlertKeys() <= 256);
      assertEquals(256, store.retainedDuplicateAlertKeys());
    }
    Path prunedDir = Files.createDirectories(dir.resolve("pruned"));
    try (var store = PerasCertStore.open(prunedDir, PARAMS)) {
      store.addCert(PerasP3TestSupport.cert(9, 50, 61), 1L);
      store.pruneStrictlyBefore(100L); // round 9 pruned (summary + latest-seen)
      for (int i = 0; i < 400; i++) {
        assertEquals(
            PerasCertStore.AddOutcome.Status.DUPLICATE_WINNER,
            store.addCert(PerasP3TestSupport.cert(9, 2000 + i, 62), i).status());
      }
      assertEquals(400L, store.duplicateWinnerCount());
      assertTrue(store.duplicateWinners().size() <= 256);
      assertEquals(256, store.duplicateWinners().size());
      assertTrue(store.retainedDuplicateAlertKeys() <= 256);
      assertEquals(256, store.retainedDuplicateAlertKeys());
      assertTrue(store.certIds().isEmpty(), "pruned round never re-enters byRound");
    }
  }

  @Test
  void prunedSummaryDedupAndConflictWhenNotLatest(@TempDir Path dir) throws Exception {
    try (var store = PerasCertStore.open(dir, PARAMS)) {
      var canonical = PerasP3TestSupport.cert(1, 100, 91);
      store.addCert(canonical, 1L);
      store.addCert(PerasP3TestSupport.cert(2, 200, 92), 2L); // latest = round 2
      store.pruneStrictlyBefore(150L); // round 1 -> summary only (not latest-seen)
      var identical = store.addCert(canonical, 3L);
      assertEquals(PerasCertStore.AddOutcome.Status.DUPLICATE_IDENTICAL, identical.status());
      assertEquals(canonical, identical.canonicalCert());
      var conflict = store.addCert(PerasP3TestSupport.cert(1, 101, 94), 4L);
      assertEquals(PerasCertStore.AddOutcome.Status.DUPLICATE_WINNER, conflict.status());
      assertTrue(conflict.multipleWinnersInRound());
      assertEquals(null, conflict.canonicalCert(), "full canonical dropped at prune time");
      assertEquals(java.util.Set.of(new PerasRoundNo(2)), store.certIds());
      assertEquals(1, store.duplicateWinners().size());
    }
  }

  // ---- Blocker 2: compact() drops historical full certs; floor refuses split-brain --------

  @Test
  void compactAfterPruning300RoundsShrinksAndFloorRefusesSplitBrain(@TempDir Path dir)
      throws Exception {
    Path data = dir.resolve(PerasCertStore.DATA_FILE);
    try (var store = PerasCertStore.open(dir, PARAMS)) {
      for (long round = 1; round <= 300; round++) {
        store.addCert(PerasP3TestSupport.cert(round, 100 * round, (int) round), round);
      }
      store.pruneStrictlyBefore(1_000_000L);
      assertEquals(0, store.size());
      assertTrue(store.retainedPrunedSummaryCount() <= 256);
      assertEquals(256, store.retainedPrunedSummaryCount());
      assertEquals(Optional.of(new PerasRoundNo(44)), store.prunedFloorRound());
      long before = Files.size(data);
      store.compact();
      long after = Files.size(data);
      assertTrue(after < before, "compact must shrink: full historical certs not rewritten");
      assertTrue(store.retainedPrunedSummaryCount() <= 256);
    }
    try (var store = PerasCertStore.open(dir, PARAMS)) {
      assertEquals(256, store.retainedPrunedSummaryCount());
      assertEquals(Optional.of(new PerasRoundNo(44)), store.prunedFloorRound());
      assertEquals(300L, store.latestCertSeen().orElseThrow().roundNo().value());
      // Evicted round (<= floor): historical refusal, no mutation of byRound/latest.
      var historical = store.addCert(PerasP3TestSupport.cert(1, 999_999, 7), 1L);
      assertEquals(PerasCertStore.AddOutcome.Status.PRUNED_HISTORICAL, historical.status());
      assertTrue(store.certIds().isEmpty());
      assertEquals(300L, store.latestCertSeen().orElseThrow().roundNo().value());
      // Retained summary round: conflict detected by digest, still no split-brain.
      assertEquals(
          PerasCertStore.AddOutcome.Status.DUPLICATE_WINNER,
          store.addCert(PerasP3TestSupport.cert(299, 888_888, 7), 2L).status());
      assertTrue(store.certIds().isEmpty());
      // Latest-seen round: identical re-add deduped.
      assertEquals(
          PerasCertStore.AddOutcome.Status.DUPLICATE_IDENTICAL,
          store.addCert(PerasP3TestSupport.cert(300, 30_000, 300), 3L).status());
    }
  }

  // ---- NEW-HIGH-1: minimum-round (not FIFO) eviction of pruned summaries -------------------

  @Test
  void originPrunedSummaryDoesNotPoisonFloorForLiveRounds(@TempDir Path dir) throws Exception {
    var live350 = PerasP3TestSupport.cert(350, 4_500, 50);
    try (var store = PerasCertStore.open(dir, PARAMS)) {
      store.pruneStrictlyBefore(1_000L); // immTipKnown == true, immTipSlot == 1000
      // Origin cert for round 400 settles immediately (summary only), while rounds 1..256 live.
      assertEquals(
          PerasCertStore.AddOutcome.Status.ADDED,
          store.addCert(PerasP3TestSupport.originCert(400, 90), 400L).status());
      assertTrue(store.certIds().isEmpty(), "settled Origin cert summarised, not live");
      for (long round = 1; round <= 256; round++) {
        assertEquals(
            PerasCertStore.AddOutcome.Status.ADDED,
            store.addCert(PerasP3TestSupport.cert(round, 1_000L + 10 * round, (int) round), round)
                .status());
      }
      store.pruneStrictlyBefore(4_000L); // rounds 1..256 (slots <= 3560) now settled
      // 257 pruned summaries (400 + 1..256) trigger exactly one eviction: the minimum round.
      assertEquals(256, store.retainedPrunedSummaryCount());
      assertEquals(
          Optional.of(new PerasRoundNo(1)),
          store.prunedFloorRound(),
          "floor must advance only to the minimum evicted round (1), never to Origin round 400");
      // Advance latest past 400 so round 400 can only be found via its retained summary.
      assertEquals(
          PerasCertStore.AddOutcome.Status.ADDED,
          store.addCert(PerasP3TestSupport.cert(401, 5_000, 141), 401L).status());
      assertEquals(401L, store.latestCertSeen().orElseThrow().roundNo().value());
      assertTrue(
          store.hasCertOnChain(new PerasRoundNo(400), (slot, hash) -> false, (slot, hash) -> false),
          "round 400 summary (Origin) retained after latestCertSeen advanced past it");
      var conflict400 = store.addCert(PerasP3TestSupport.originCert(400, 91), 402L);
      assertEquals(PerasCertStore.AddOutcome.Status.DUPLICATE_WINNER, conflict400.status());
      assertTrue(conflict400.multipleWinnersInRound());
      assertEquals(null, conflict400.canonicalCert(), "full canonical dropped at prune time");
      // Intermediate live, unsettled round 350 (slot 4500 > immTipSlot 4000) must be admitted,
      // never falsely rejected as PRUNED_HISTORICAL by a floor poisoned to 400.
      assertEquals(
          PerasCertStore.AddOutcome.Status.ADDED, store.addCert(live350, 403L).status());
      assertTrue(store.certIds().contains(new PerasRoundNo(350)));
      assertTrue(store.cert(new PerasRoundNo(350)).isPresent());
      store.compact();
    }
    try (var store = PerasCertStore.open(dir, PARAMS)) {
      assertEquals(Optional.of(new PerasRoundNo(1)), store.prunedFloorRound());
      assertEquals(256, store.retainedPrunedSummaryCount());
      assertEquals(401L, store.latestCertSeen().orElseThrow().roundNo().value());
      assertTrue(
          store.hasCertOnChain(new PerasRoundNo(400), (slot, hash) -> false, (slot, hash) -> false),
          "round 400 summary survives compact + reopen");
      var conflict400 = store.addCert(PerasP3TestSupport.originCert(400, 92), 404L);
      assertEquals(PerasCertStore.AddOutcome.Status.DUPLICATE_WINNER, conflict400.status());
      assertTrue(conflict400.multipleWinnersInRound());
      assertEquals(null, conflict400.canonicalCert());
      assertTrue(store.certIds().contains(new PerasRoundNo(350)), "live round 350 survives reopen");
      assertEquals(
          PerasCertStore.AddOutcome.Status.DUPLICATE_IDENTICAL,
          store.addCert(live350, 405L).status());
      // The evicted minimum round itself is still refused by the floor.
      assertEquals(
          PerasCertStore.AddOutcome.Status.PRUNED_HISTORICAL,
          store.addCert(PerasP3TestSupport.cert(1, 9_999, 7), 406L).status());
    }
  }

  // ---- LOW-1: hasCertOnChain predicates run outside stateLock ----------------------------

  @Test
  void hasCertOnChainInvokesPredicatesOutsideStateLock(@TempDir Path dir) throws Exception {
    try (var store = PerasCertStore.open(dir, PARAMS)) {
      store.addCert(PerasP3TestSupport.cert(5, 500, 89), 1L);
      store.addCert(PerasP3TestSupport.cert(6, 600, 90), 2L);
      AtomicBoolean heldInVolatile = new AtomicBoolean(true);
      var volatileResult =
          store.hasCertOnChain(
              new PerasRoundNo(5),
              (slot, hash) -> {
                heldInVolatile.set(Thread.holdsLock(store.stateLock));
                store.latestCertSeen(); // re-entrant probe inside the predicate must work
                store.immTipKnown();
                return true;
              },
              (slot, hash) -> false);
      assertTrue(volatileResult);
      assertFalse(heldInVolatile.get(), "volatileContains must not run under stateLock");
      store.pruneStrictlyBefore(601L); // round 5 -> pruned summary; immutable branch
      AtomicBoolean heldInImmutable = new AtomicBoolean(true);
      var immutableResult =
          store.hasCertOnChain(
              new PerasRoundNo(5),
              (slot, hash) -> false,
              (slot, hash) -> {
                heldInImmutable.set(Thread.holdsLock(store.stateLock));
                store.latestCertSeen();
                return true;
              },
              500L);
      assertTrue(immutableResult);
      assertFalse(heldInImmutable.get(), "immutableContains must not run under stateLock");
    }
  }

  // ---- MEDIUM-1: dataPath open failure releases the lock registration ---------------------

  @Test
  void certStoreDataPathOpenFailureReleasesLock(@TempDir Path dir) throws Exception {
    Path dataAsDir = Files.createDirectories(dir.resolve(PerasCertStore.DATA_FILE));
    assertThrows(IOException.class, () -> PerasCertStore.open(dir, PARAMS));
    Files.delete(dataAsDir);
    try (var store = PerasCertStore.open(dir, PARAMS)) {
      store.addCert(PerasP3TestSupport.cert(1, 100, 51), 1L);
      assertEquals(1, store.size(), "reopen after failed open succeeds (no stranded registration)");
    }
  }

  @Test
  void ownVoteWalDataPathOpenFailureReleasesLock(@TempDir Path dir) throws Exception {
    Path dataAsDir = Files.createDirectories(dir.resolve(PerasOwnVoteWal.DATA_FILE));
    assertThrows(IOException.class, () -> PerasOwnVoteWal.open(dir));
    Files.delete(dataAsDir);
    try (var wal = PerasOwnVoteWal.open(dir)) {
      wal.recordOwnVote(PerasP3TestSupport.poolId(9), PerasP3TestSupport.vote(1, 100, 1, 81));
      assertEquals(1, wal.size(), "reopen after failed open succeeds (no stranded registration)");
    }
  }

  // ---- H-1: failed append latches the taint and fails closed -------------------------------

  @Test
  void walAppendFailureTaintsAndFailsClosed(@TempDir Path dir) throws Exception {
    try (var wal = PerasOwnVoteWal.open(dir)) {
      wal.recordOwnVote(PerasP3TestSupport.poolId(9), PerasP3TestSupport.vote(1, 100, 1, 81));
      Field channelField = PerasOwnVoteWal.class.getDeclaredField("dataChannel");
      channelField.setAccessible(true);
      ((FileChannel) channelField.get(wal)).close();
      channelField.set(wal, new FailingWriteChannel());
      assertThrows(
          IOException.class,
          () ->
              wal.recordOwnVote(
                  PerasP3TestSupport.poolId(9), PerasP3TestSupport.vote(2, 200, 1, 82)));
      var tainted = assertThrows(
          IOException.class,
          () ->
              wal.recordOwnVote(
                  PerasP3TestSupport.poolId(9), PerasP3TestSupport.vote(3, 300, 1, 83)));
      assertTrue(tainted.getMessage().contains("tainted"), tainted.getMessage());
    }
  }

  /** A channel whose writes and truncations fail, so the append taint latch must engage. */
  private static final class FailingWriteChannel extends FileChannel {
    @Override
    public int read(ByteBuffer dst) throws IOException {
      throw new IOException("fake read failure");
    }

    @Override
    public long read(ByteBuffer[] dsts, int offset, int length) throws IOException {
      throw new IOException("fake read failure");
    }

    @Override
    public int write(ByteBuffer src) throws IOException {
      throw new IOException("fake write failure");
    }

    @Override
    public long write(ByteBuffer[] srcs, int offset, int length) throws IOException {
      throw new IOException("fake write failure");
    }

    @Override
    public long position() throws IOException {
      return 0L;
    }

    @Override
    public FileChannel position(long newPosition) throws IOException {
      return this;
    }

    @Override
    public long size() throws IOException {
      return 0L;
    }

    @Override
    public FileChannel truncate(long size) throws IOException {
      throw new IOException("fake truncate failure");
    }

    @Override
    public void force(boolean metaData) throws IOException {}

    @Override
    public long transferTo(long position, long count, java.nio.channels.WritableByteChannel target)
        throws IOException {
      throw new IOException("fake transfer failure");
    }

    @Override
    public long transferFrom(java.nio.channels.ReadableByteChannel source, long position, long count)
        throws IOException {
      throw new IOException("fake transfer failure");
    }

    @Override
    public int read(ByteBuffer dst, long position) throws IOException {
      throw new IOException("fake read failure");
    }

    @Override
    public int write(ByteBuffer src, long position) throws IOException {
      throw new IOException("fake write failure");
    }

    @Override
    public java.nio.MappedByteBuffer map(MapMode mode, long position, long size)
        throws IOException {
      throw new IOException("fake map failure");
    }

    @Override
    public java.nio.channels.FileLock lock(long position, long size, boolean shared)
        throws IOException {
      throw new IOException("fake lock failure");
    }

    @Override
    public java.nio.channels.FileLock tryLock(long position, long size, boolean shared)
        throws IOException {
      throw new IOException("fake lock failure");
    }

    @Override
    protected void implCloseChannel() throws IOException {}
  }
}



