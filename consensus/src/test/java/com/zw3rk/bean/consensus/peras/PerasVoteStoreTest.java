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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Vote-store admission/GC tests, including the {@code tweag#218} future-slot OOM probe: a vote
 * claiming slot {@code Long.MAX_VALUE} must be refused at admission, and ancient rounds must be
 * evicted by round age even when immTip never advances.
 */
class PerasVoteStoreTest {

  // One bounded context: rounds [0,10000), round r starts at slot 1000 + 90*r.
  private static final PerasEpochContextResolver.BoundedContext CONTEXT =
      new PerasEpochContextResolver.BoundedContext(
          PerasP1TestSupport.committee().epoch(),
          PerasRoundNo.ZERO,
          new PerasRoundNo(10_000),
          PerasP1TestSupport.committee(),
          1000L,
          90L);

  private static long roundStart(long round) {
    return CONTEXT.roundStartSlot(new PerasRoundNo(round));
  }

  private static PerasVoteStore store(long retainedRounds, int perRoundCap, int totalCap, long currentRound) {
    return new PerasVoteStore(
        round -> Optional.of(CONTEXT), retainedRounds, perRoundCap, totalCap, new PerasRoundNo(currentRound));
  }

  @Test
  void admitDedupAndQueries() {
    var store = store(10, 100, 1000, 20);
    var vote = PerasP3TestSupport.vote(20, roundStart(20), 3, 71); // slot == round start: admissible
    assertEquals(PerasVoteStore.Admission.ADMITTED, store.admit(vote));
    assertEquals(PerasVoteStore.Admission.DUPLICATE_IDENTICAL, store.admit(vote));
    assertEquals(1, store.size());
    var boosted = PerasP3TestSupport.boosted(roundStart(20), 71);
    assertEquals(java.util.List.of(vote), store.votesFor(new PerasRoundNo(20), boosted));
    assertEquals(java.util.List.of(), store.votesFor(new PerasRoundNo(20), PerasP3TestSupport.boosted(1, 1)));
    var weight = store.accumulatedWeight(new PerasRoundNo(20), boosted, v -> PerasRational.of(1, 4));
    assertEquals(PerasRational.of(1, 4), weight);
  }

  @Test
  void futureSlotOomProbeRejectedAtAdmission() {
    var store = store(10, 100, 1000, 20);
    // tweag#218 probe: slot Long.MAX_VALUE can never be reached by immTip GC.
    var evil = PerasP3TestSupport.vote(20, Long.MAX_VALUE, 3, 81);
    assertEquals(PerasVoteStore.Admission.REJECTED_FUTURE_SLOT, store.admit(evil));
    assertEquals(0, store.size());
    // One slot past round start is also future.
    var justFuture = PerasP3TestSupport.vote(20, roundStart(20) + 1, 3, 81);
    assertEquals(PerasVoteStore.Admission.REJECTED_FUTURE_SLOT, store.admit(justFuture));
    assertEquals(0, store.size());
    // Origin votes carry no slot bound.
    assertEquals(
        PerasVoteStore.Admission.ADMITTED, store.admit(PerasP3TestSupport.originVote(20, 3, 81)));
  }

  @Test
  void roundWindowRejectsTooOldAndTooFarFuture() {
    // retained=10, current=20 -> window [10, 21].
    var store = store(10, 100, 1000, 20);
    assertEquals(PerasVoteStore.Admission.REJECTED_ROUND_OUT_OF_WINDOW,
        store.admit(PerasP3TestSupport.vote(9, roundStart(9), 1, 91)));
    assertEquals(PerasVoteStore.Admission.ADMITTED,
        store.admit(PerasP3TestSupport.vote(10, roundStart(10), 1, 91)));
    assertEquals(PerasVoteStore.Admission.ADMITTED,
        store.admit(PerasP3TestSupport.vote(21, roundStart(21), 1, 92)));
    assertEquals(PerasVoteStore.Admission.REJECTED_ROUND_OUT_OF_WINDOW,
        store.admit(PerasP3TestSupport.vote(22, roundStart(22), 1, 93)));
    assertEquals(2, store.size());
  }

  @Test
  void noContextRejectedNotCrash() {
    var store = new PerasVoteStore(
        round -> Optional.empty(), 10, 100, 1000, new PerasRoundNo(20));
    assertEquals(PerasVoteStore.Admission.REJECTED_NO_CONTEXT,
        store.admit(PerasP3TestSupport.vote(20, roundStart(20), 1, 95)));
  }

  @Test
  void peerEquivocationRecordedWithoutCrash() {
    var store = store(10, 100, 1000, 20);
    var first = PerasP3TestSupport.vote(20, roundStart(20), 4, 101);
    var conflicting = PerasP3TestSupport.vote(20, roundStart(20) - 1, 4, 102);
    assertEquals(PerasVoteStore.Admission.ADMITTED, store.admit(first));
    assertEquals(PerasVoteStore.Admission.EQUIVOCATION_RECORDED, store.admit(conflicting));
    assertEquals(1, store.size(), "conflicting vote refused from quorum");
    assertEquals(1, store.equivocations().size());
    assertEquals(first, store.equivocations().get(0).first());
    assertEquals(conflicting, store.equivocations().get(0).conflicting());
    // A different seat in the same round is unaffected.
    assertEquals(PerasVoteStore.Admission.ADMITTED,
        store.admit(PerasP3TestSupport.vote(20, roundStart(20) - 1, 5, 102)));
  }

  @Test
  void perRoundAndTotalCapsEnforced() {
    var perRound = store(10, 2, 1000, 20);
    assertEquals(PerasVoteStore.Admission.ADMITTED, perRound.admit(PerasP3TestSupport.vote(20, 100, 1, 1)));
    assertEquals(PerasVoteStore.Admission.ADMITTED, perRound.admit(PerasP3TestSupport.vote(20, 100, 2, 2)));
    assertEquals(PerasVoteStore.Admission.REJECTED_PER_ROUND_CAP,
        perRound.admit(PerasP3TestSupport.vote(20, 100, 3, 3)));
    // Duplicate of an admitted vote still dedups before the cap arm.
    assertEquals(PerasVoteStore.Admission.DUPLICATE_IDENTICAL,
        perRound.admit(PerasP3TestSupport.vote(20, 100, 1, 1)));

    var total = store(10, 100, 3, 20);
    assertEquals(PerasVoteStore.Admission.ADMITTED, total.admit(PerasP3TestSupport.vote(20, 100, 1, 1)));
    assertEquals(PerasVoteStore.Admission.ADMITTED, total.admit(PerasP3TestSupport.vote(20, 100, 2, 2)));
    assertEquals(PerasVoteStore.Admission.ADMITTED, total.admit(PerasP3TestSupport.vote(21, 100, 1, 3)));
    assertEquals(PerasVoteStore.Admission.REJECTED_TOTAL_CAP,
        total.admit(PerasP3TestSupport.vote(21, 100, 2, 4)));
    assertEquals(3, total.size());
  }

  @Test
  void roundAgeGcEvictsEvenWhenImmTipStalls() {
    // retained=5, current=20 -> minAdmissible=15.
    var store = store(5, 100, 1000, 20);
    assertEquals(PerasVoteStore.Admission.ADMITTED,
        store.admit(PerasP3TestSupport.vote(20, roundStart(20), 1, 111)));
    assertEquals(PerasVoteStore.Admission.ADMITTED,
        store.admit(PerasP3TestSupport.vote(16, roundStart(16), 1, 112)));
    assertEquals(2, store.size());
    // immTip stays at 0 forever; advancing current round by age alone must evict round 16
    // once minAdmissible passes it (current 22 -> min 17).
    store.advanceCurrentRound(new PerasRoundNo(22));
    assertEquals(1, store.size());
    assertTrue(store.votesForRound(new PerasRoundNo(16)).isEmpty());
    assertEquals(1, store.votesForRound(new PerasRoundNo(20)).size());
    // And round 20 dies by age at current 26 (min 21) with immTip still 0.
    store.gc(new PerasRoundNo(26), 0L);
    assertEquals(0, store.size());
  }

  @Test
  void immTipGcEvictsWholeRoundsOnly() {
    // H-5 whole-round eviction (upstream PerasVoteDB/Impl.hs): a partial immTip prune must NOT
    // drop individual votes inside a live round (that erased equivocation memory).
    var store = store(100, 100, 1000, 20);
    assertEquals(PerasVoteStore.Admission.ADMITTED,
        store.admit(PerasP3TestSupport.vote(20, 500, 1, 121)));
    assertEquals(PerasVoteStore.Admission.ADMITTED,
        store.admit(PerasP3TestSupport.vote(20, 900, 2, 122)));
    store.pruneStrictlyBefore(501L); // 500 < 501 but max targeted 900 >= 501: round retained whole
    assertEquals(2, store.size());
    assertEquals(2, store.votesForRound(new PerasRoundNo(20)).size());
    store.pruneStrictlyBefore(901L); // max targeted 900 < 901: whole round evicted
    assertEquals(0, store.size());
  }

  @Test
  void accumulatedWeightSumsRationally() {
    var store = store(10, 100, 1000, 20);
    var boostedBlock = PerasP3TestSupport.boosted(100, 131);
    store.admit(PerasP3TestSupport.vote(20, 100, 1, 131));
    store.admit(PerasP3TestSupport.vote(20, 100, 2, 131));
    store.admit(PerasP3TestSupport.vote(20, 200, 3, 132)); // different block: excluded
    var total = store.accumulatedWeight(
        new PerasRoundNo(20), boostedBlock, v -> PerasRational.of(1, 3));
    assertEquals(PerasRational.of(2, 3), total);
  }

  @Test
  void closeWakesBlockedAwaitVotesAfterCleanly() throws Exception {
    var store = store(10, 100, 1000, 20);
    java.util.concurrent.atomic.AtomicReference<Object> result =
        new java.util.concurrent.atomic.AtomicReference<>();
    java.util.concurrent.atomic.AtomicReference<Throwable> failure =
        new java.util.concurrent.atomic.AtomicReference<>();
    Thread waiter =
        Thread.ofVirtual()
            .name("vote-close-waiter")
            .uncaughtExceptionHandler((th, e) -> failure.compareAndSet(null, e))
            .start(
                () -> {
                  try {
                    result.set(store.awaitVotesAfter(0, 10));
                  } catch (InterruptedException interrupted) {
                    failure.compareAndSet(null, interrupted);
                  }
                });
    // Give the waiter time to park inside awaitVotesAfter.
    long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
    while (waiter.getState() != Thread.State.WAITING && System.nanoTime() < deadline) {
      Thread.sleep(5);
    }
    store.close();
    waiter.join(java.util.concurrent.TimeUnit.SECONDS.toMillis(5));
    assertEquals(Thread.State.TERMINATED, waiter.getState(), "close must wake the waiter");
    assertEquals(null, failure.get(), "close wakeup must be clean, never a throw");
    assertTrue(
        result.get() instanceof java.util.NavigableMap<?, ?>
            && ((java.util.NavigableMap<?, ?>) result.get()).isEmpty(),
        "woken waiter returns empty, got: " + result.get());
    assertTrue(store.awaitVotesAfter(0, 10).isEmpty(), "post-close await returns promptly");
  }
}
