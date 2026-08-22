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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosBlsStakeDistribution;
import com.zw3rk.bean.consensus.leios.LeiosCommittee;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.LeiosVoteTally;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosAnnounce;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * A committee refresh must NOT wait for the whole notification log to drain.
 *
 * <p><b>The defect.</b> {@code tryVoteRespin} held the committee-lifecycle READ lock across the
 * relay store's {@code putVotes}, and {@code putVotes} both APPENDED the batch and, when it won the
 * single-drainer election, DRAINED the notification log until it was empty. The drain has no event,
 * work or time bound: every other publisher returns immediately (that is the point of one drainer),
 * so peer batches keep arriving behind the elected caster and the caster keeps consuming them —
 * all inside its read hold. A queued committee refresh cannot preempt an existing reader, and the
 * deliveries re-enter the read lock reentrantly, so the fair writer is bypassed rather than served:
 * the refresh waits for as long as the peers care to keep the log non-empty. One {@code
 * MsgLeiosVotes} carries up to 65 536 votes and each vote can cost several BLS pairings, so even a
 * single peer batch inside the hold is a delay the epoch boundary cannot afford.
 *
 * <p>This is a STARVATION path, not the {store monitor}↔{lifecycle} cycle that {@code
 * Regression_leios_vote_observer_off_the_store_monitor} closed — the drain acquires no store lock
 * at all. Removing the cycle is what created it.
 *
 * <p><b>The rule.</b> Only the caster's OWN batch — bounded by this bean's own pools, which is the
 * bound the lifecycle-lock contract already claims — may be delivered inside the hold. Every other
 * publisher's work is drained after the hold is released. The batch's log POSITION is still fixed
 * under the hold (that is what stops a vote naming a superseded seat), and the deliveries still run
 * in one order on one drainer; only the unbounded part moves out.
 *
 * <p><b>Deterministic, not raced.</b> Nothing here waits for a duration to decide the outcome. The
 * refresh is required to be genuinely QUEUED on the lifecycle lock before the log grows, the extra
 * work is appended from INSIDE the drain (so the caster is provably the elected drainer and no
 * other thread can take the election), and the probe that matters reads this thread's lifecycle
 * read-hold count — an exact, local fact — rather than timing anything.
 */
final class Regression_leios_ordered_drain_does_not_starve_a_refresh {

  /** The respin params the live magic-164 path uses: vote window [announce+3, announce+7], τ=3/4. */
  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  /** A hang guard, never a timing gate: every wait below is state-driven. */
  private static final long BUDGET_MILLIS = 30_000;

  private static byte[] pool(int n) {
    byte[] b = new byte[28];
    for (int i = 0; i < 28; i++) {
      b[i] = (byte) (n * 11 + i + 1);
    }
    return b;
  }

  private static byte[] rb(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed * 17 + i);
    }
    return b;
  }

  private static final byte[] P0 = pool(0); // bean's own pool
  private static final byte[] P1 = pool(1);
  private static final byte[] P2 = pool(2);

  /** Committee A: bean (100) + P1 (300). */
  private static LeiosBlsStakeDistribution distA() {
    return LeiosTestStake.keyed(List.of(new PoolStake(P0, 100), new PoolStake(P1, 300)));
  }

  /** Committee B: A plus P2 (400) — an EFFECTIVE change, so the refresh must swap. */
  private static LeiosBlsStakeDistribution distB() {
    return LeiosTestStake.keyed(
        List.of(new PoolStake(P0, 100), new PoolStake(P1, 300), new PoolStake(P2, 400)));
  }

  private static LeiosProducerService serviceOnA() {
    return LeiosProducerService.build(
            0,
            LeiosTestStake.DEVNET_EPOCHS,
            distA(),
            LeiosTestStake.operators(List.of(P0)),
            List.of(P0),
            PARAMS,
            new Mempool(new HashMap<>(), null, -1, 1 << 20),
            new LeiosProducerStore())
        .orElseThrow();
  }

  /** Register {@code rbHash} as an announcer at {@code slot} AND hold its EB closure. */
  private static void announceWithClosure(LeiosProducerService svc, byte[] rbHash, long slot) {
    EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(rb(90), 48)));
    svc.onRbAnnouncement(rbHash, slot, eb.id());
    svc.sink().announced(new LeiosAnnounce.BlockAnnouncement(slot, eb.id(), 0));
    svc.sink().ebFetched(eb, List.of(new byte[48]));
  }

  private static LeiosCommittee committeeOf(LeiosBlsStakeDistribution dist) {
    return LeiosProducerService.buildCommitteeState(
            0, dist, LeiosTestStake.operators(List.of(P0)), List.of(P0))
        .orElseThrow()
        .committee();
  }

  /** {@code pool}'s vote for {@code rbHash}, stamped with its seat on {@code committee}. */
  private static DemoLeiosNotify.Vote voteOf(
      byte[] poolId, byte[] rbHash, LeiosCommittee committee) {
    byte[] sig =
        BlsVote.signDemoVote(LeiosTestStake.secretFor(poolId), LeiosVoteTally.preimage(rbHash));
    return new DemoLeiosNotify.Vote(rbHash, committee.voterId(poolId).orElseThrow(), sig);
  }

  /**
   * (-) A caster elected drainer must not consume ANOTHER publisher's batch inside the lifecycle
   * read hold, and a refresh queued behind it must land while the drain is still running.
   *
   * <p>The scenario is the live one, compressed to two batches. Bean casts and publishes its own
   * votes; an epoch boundary queues for the write lock at that instant; a peer batch is appended
   * while bean owns the drain. Before the fix bean carried straight on into the peer batch without
   * ever leaving its hold — with a peer free to keep appending, the refresh waits for as long as
   * the peer wants. After it, the peer batch is delivered with NO lifecycle lock held and the
   * refresh completes in the middle of the drain.
   */
  @Test
  @DisplayName("(-) the ordered drain must not hold the lifecycle read lock over a peer's batch")
  void aPeerBatchMustNotBeDrainedInsideTheCastersLifecycleHold() throws InterruptedException {
    LeiosProducerService svc = serviceOnA();
    LeiosRelayStore store = svc.enableDemoWire();
    byte[] rbX = rb(31);
    announceWithClosure(svc, rbX, 31_000);
    svc.setSelectedTipSupplier(() -> Optional.of(rbX));

    int ownSeat = committeeOf(distA()).voterId(P0).orElseThrow();
    int peerSeat = committeeOf(distA()).voterId(P1).orElseThrow();

    // Delivery order, by the seat each batch names — the drain must keep it.
    List<Integer> deliveredSeats = new CopyOnWriteArrayList<>();
    AtomicInteger holdsOnOwnBatch = new AtomicInteger(-1);
    AtomicInteger holdsOnPeerBatch = new AtomicInteger(-1);
    AtomicBoolean refreshLandedMidDrain = new AtomicBoolean();
    AtomicReference<Throwable> failure = new AtomicReference<>();
    AtomicReference<Thread> refresherRef = new AtomicReference<>();
    AtomicReference<Boolean> refreshResult = new AtomicReference<>();
    AtomicBoolean refreshWasQueued = new AtomicBoolean();
    CountDownLatch refreshDone = new CountDownLatch(1);

    store.setVoteObserver(
        votes -> {
          int seat = votes.get(0).voterId();
          deliveredSeats.add(seat);
          if (seat == ownSeat) {
            holdsOnOwnBatch.set(svc.lifecycleReadHoldCount());
            // 1. The epoch boundary lands the instant our batch is published, and queues.
            Thread refresher =
                daemon(
                    "committee-refresh",
                    () -> {
                      try {
                        refreshResult.set(svc.refreshCommittee(0, distB()));
                      } finally {
                        refreshDone.countDown();
                      }
                    },
                    failure);
            refresherRef.set(refresher);
            refresher.start();
            // Exact, not timed: a writer shut out by a held read lock is enqueued at once, and one
            // that is not shut out never enqueues at all.
            spinUntil(() -> svc.lifecycleQueueLength() > 0 || !refresher.isAlive());
            refreshWasQueued.set(svc.lifecycleQueueLength() > 0);

            // 2. A peer batch arrives while WE own the drain: the publisher returns at once
            //    (observerWip != 0) and its delivery becomes our work. This is the unbounded
            //    stream, expressed as its smallest possible instance.
            store.putVotes(List.of(voteOf(P1, rbX, committeeOf(distA()))));
          } else {
            holdsOnPeerBatch.set(svc.lifecycleReadHoldCount());
            if (svc.lifecycleReadHoldCount() == 0) {
              // Only meaningful once the hold is gone; awaiting under the hold would simply hang
              // out the whole budget and say nothing the hold count has not already said.
              try {
                refreshLandedMidDrain.set(refreshDone.await(BUDGET_MILLIS, TimeUnit.MILLISECONDS));
              } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
              }
            }
          }
          svc.onDemoVotes(votes); // THE production wiring (FullNodeMain), after the probe
        });

    Thread caster = daemon("vote-caster", () -> svc.onVoteTick(31_003), failure);
    caster.start();
    caster.join(BUDGET_MILLIS);
    assertFalse(caster.isAlive(), "the caster must finish — a wedge here is a dead vote path");

    Thread refresher = refresherRef.get();
    assertTrue(refresher != null, "precondition: bean actually cast and published a vote");
    refresher.join(BUDGET_MILLIS);
    assertFalse(refresher.isAlive(), "the refresh must complete");
    if (failure.get() != null) {
      throw new AssertionError("a thread on the vote path failed", failure.get());
    }
    assertTrue(refreshWasQueued.get(), "precondition: the refresh really was shut out, not a no-op");
    assertEquals(
        List.of(ownSeat, peerSeat),
        List.copyOf(deliveredSeats),
        "precondition: both batches were delivered, in publication order");

    assertEquals(
        0,
        holdsOnPeerBatch.get(),
        "the drain consumed ANOTHER publisher's batch while still holding the lifecycle read lock."
            + " A peer can keep the log non-empty for as long as it likes and every batch it sends"
            + " is up to 65 536 votes of BLS work, so the queued epoch-boundary refresh waits on a"
            + " peer-chosen amount of work — a fair writer cannot preempt an existing reader");
    assertTrue(
        refreshLandedMidDrain.get(),
        "the refresh must acquire the write lock WHILE the drain is still running — it is the"
            + " release of the caster's hold, not the emptying of the log, that lets an epoch"
            + " boundary through");
    assertEquals(
        Boolean.TRUE,
        refreshResult.get(),
        "and it must REPORT its swap — a refresher that threw, or returned without ever taking the"
            + " write lock, would otherwise pass");

    // The two properties the fix must NOT trade away.
    assertTrue(
        holdsOnOwnBatch.get() > 0,
        "our OWN batch is still delivered inside the hold that chose its seats: the tally"
            + " application and the hand-on to the generic observer must not be separable from the"
            + " committee generation that stamped them");
    assertEquals(1L, svc.contextFor(rbX).generation(), "and the refresh did rebind the context");
  }

  /** A named daemon worker that records the first throwable it sees into {@code failure}. */
  private static Thread daemon(String name, Runnable body, AtomicReference<Throwable> failure) {
    Thread t =
        new Thread(
            () -> {
              try {
                body.run();
              } catch (Throwable caught) {
                failure.compareAndSet(null, caught);
              }
            },
            name);
    t.setDaemon(true); // a wedge must fail a join, never hold the test JVM open
    return t;
  }

  /** Spin until {@code condition} holds, with a hang guard so a regression fails rather than hangs. */
  private static void spinUntil(java.util.function.BooleanSupplier condition) {
    long deadline = System.nanoTime() + BUDGET_MILLIS * 1_000_000L;
    while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
      Thread.onSpinWait();
    }
  }
}
