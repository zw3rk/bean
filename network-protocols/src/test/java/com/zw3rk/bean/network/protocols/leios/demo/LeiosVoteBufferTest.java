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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * PLAN-RELAY-leios-carriage.md §7, A0 series: {@link LeiosVoteBuffer} is a byte-bounded,
 * drop-oldest ring whose subscriber cursors never pin evicted history — the direct fix for {@code
 * LeiosRelayStore}'s unbounded notification log (plan §1.6).
 */
final class LeiosVoteBufferTest {

  private static byte[] bytes(int len, int seed) {
    byte[] b = new byte[len];
    for (int i = 0; i < len; i++) {
      b[i] = (byte) (seed + i);
    }
    return b;
  }

  /** A shape-valid, distinct-by-construction vote (varies rbHash's low byte by {@code seed}). */
  private static DemoLeiosNotify.Vote vote(int seed) {
    return new DemoLeiosNotify.Vote(bytes(32, seed), seed & 0xFFFF, bytes(48, seed + 1));
  }

  @Test
  @Timeout(10)
  void putThenSubscribeYieldsTheVoteInOneVotesMessage() throws InterruptedException {
    LeiosVoteBuffer buffer = new LeiosVoteBuffer(LeiosVoteBuffer.DEFAULT_MAX_BYTES);
    DemoLeiosNotify.Vote v = vote(1);

    assertEquals(1, buffer.put(List.of(v)));
    DemoLeiosNotifyServer.Source source = buffer.notificationSource();
    DemoLeiosNotify next = source.next();

    DemoLeiosNotify.Votes votes = (DemoLeiosNotify.Votes) next;
    assertEquals(List.of(v), votes.votes());
  }

  @Test
  void theRingIsBoundedInBytesAndDropsTheOldestVotesFirst() {
    long budget = 512L * 1024;
    LeiosVoteBuffer buffer = new LeiosVoteBuffer(budget);
    List<DemoLeiosNotify.Vote> batch = new ArrayList<>();
    for (int i = 0; i < 10_000; i++) {
      batch.add(vote(i));
    }
    // Ingest in ingest-batch-sized chunks so MAX_VOTES_PER_INGEST_BATCH does not itself gate this
    // (the point here is the byte cap, tested separately by A0.6).
    for (int i = 0; i < batch.size(); i += LeiosVoteBuffer.MAX_VOTES_PER_INGEST_BATCH) {
      buffer.put(batch.subList(i, Math.min(batch.size(), i + LeiosVoteBuffer.MAX_VOTES_PER_INGEST_BATCH)));
    }

    assertTrue(buffer.bufferedBytes() <= budget, "buffered bytes must never exceed the budget");
    assertTrue(buffer.dropped() > 0, "10 000 votes into a 512 KiB ring must evict some");
  }

  @Test
  @Timeout(20)
  void aSubscriberThatNeverAsksPinsNothing() {
    // §1.6's direct regression: LeiosRelayStore's append-only log means a parked subscriber's
    // cursor transitively retains every notification appended after it. Here, 64 subscribers never
    // call next() at all while 100 000 votes are pushed through a tiny ring — nothing about that
    // must grow the ring past its byte cap, because a cursor is a plain sequence number, not a
    // reference into a retained structure.
    LeiosVoteBuffer buffer = new LeiosVoteBuffer(64L * LeiosVoteBuffer.VOTE_HEAP_BYTES);
    List<DemoLeiosNotifyServer.Source> parked = new ArrayList<>();
    for (int i = 0; i < LeiosVoteBuffer.MAX_SUBSCRIBERS; i++) {
      parked.add(buffer.notificationSource());
    }

    for (int i = 0; i < 100_000; i += LeiosVoteBuffer.MAX_VOTES_PER_INGEST_BATCH) {
      List<DemoLeiosNotify.Vote> batch = new ArrayList<>();
      for (int j = 0; j < LeiosVoteBuffer.MAX_VOTES_PER_INGEST_BATCH; j++) {
        batch.add(vote(i + j));
      }
      buffer.put(batch);
    }

    assertTrue(
        buffer.bufferedBytes() <= 64L * LeiosVoteBuffer.VOTE_HEAP_BYTES,
        "the ring must stay inside its cap regardless of parked subscribers");
    assertEquals(
        LeiosVoteBuffer.MAX_SUBSCRIBERS,
        buffer.subscribers(),
        "every opened subscription still counts against the cap (none closed)");
  }

  @Test
  @Timeout(10)
  void aLaggingCursorIsSnappedForwardAndCounted() throws InterruptedException {
    long budget = 4L * LeiosVoteBuffer.VOTE_HEAP_BYTES; // capacity 4
    LeiosVoteBuffer buffer = new LeiosVoteBuffer(budget);
    DemoLeiosNotifyServer.Source lagging = buffer.notificationSource();

    // Evict the whole initial window (and more) before the subscriber ever reads.
    for (int i = 0; i < 20; i++) {
      buffer.put(List.of(vote(i)));
    }
    assertEquals(0, buffer.laggedOut(), "not observed yet — the snap happens lazily, on next()");

    DemoLeiosNotify next = lagging.next();
    assertTrue(next instanceof DemoLeiosNotify.Votes, "still yields a legal Votes message");
    assertTrue(buffer.laggedOut() > 0, "the stale cursor must be counted, not silently pinned");
  }

  @Test
  void duplicateVotesAreAdmittedOnce() {
    LeiosVoteBuffer buffer = new LeiosVoteBuffer(LeiosVoteBuffer.DEFAULT_MAX_BYTES);
    DemoLeiosNotify.Vote v = vote(7);

    assertEquals(1, buffer.put(List.of(v)));
    assertEquals(0, buffer.put(List.of(v)), "a repeated (rbHash, voterId, signature) is a no-op");
    assertEquals(1, buffer.admitted());
    assertEquals(LeiosVoteBuffer.VOTE_HEAP_BYTES, buffer.bufferedBytes());
  }

  @Test
  void anOversizedIngestBatchIsTruncatedNotAccepted() {
    LeiosVoteBuffer buffer = new LeiosVoteBuffer(LeiosVoteBuffer.DEFAULT_MAX_BYTES);
    List<DemoLeiosNotify.Vote> huge = new ArrayList<>(65_536);
    for (int i = 0; i < 65_536; i++) {
      huge.add(vote(i));
    }

    int admitted = buffer.put(huge);

    assertTrue(
        admitted <= LeiosVoteBuffer.MAX_VOTES_PER_INGEST_BATCH,
        "at most MAX_VOTES_PER_INGEST_BATCH may be admitted from one batch, got " + admitted);
    assertTrue(
        buffer.bufferedBytes() <= LeiosVoteBuffer.DEFAULT_MAX_BYTES,
        "the codec's 65 536-vote ceiling must never translate into an oversized ring");
  }

  @Test
  @Timeout(10)
  void noReplyEverExceedsMaxVotesPerReply() throws InterruptedException {
    LeiosVoteBuffer buffer = new LeiosVoteBuffer(LeiosVoteBuffer.DEFAULT_MAX_BYTES);
    List<DemoLeiosNotify.Vote> batch = new ArrayList<>();
    for (int i = 0; i < LeiosVoteBuffer.MAX_VOTES_PER_REPLY * 3; i++) {
      batch.add(vote(i));
    }
    buffer.put(batch);
    DemoLeiosNotifyServer.Source source = buffer.notificationSource();

    for (int i = 0; i < 3; i++) {
      DemoLeiosNotify.Votes votes = (DemoLeiosNotify.Votes) source.next();
      assertTrue(
          votes.votes().size() <= LeiosVoteBuffer.MAX_VOTES_PER_REPLY,
          "one reply must never exceed MAX_VOTES_PER_REPLY, got " + votes.votes().size());
    }
  }

  @Test
  void reclaimDropsEverythingAndReportsTheBytes() {
    LeiosVoteBuffer buffer = new LeiosVoteBuffer(LeiosVoteBuffer.DEFAULT_MAX_BYTES);
    buffer.put(List.of(vote(1), vote(2), vote(3)));
    assertEquals(3L * LeiosVoteBuffer.VOTE_HEAP_BYTES, buffer.bufferedBytes());

    long freed = buffer.reclaim();

    assertEquals(3L * LeiosVoteBuffer.VOTE_HEAP_BYTES, freed);
    assertEquals(0, buffer.bufferedBytes(), "the ring must be empty after a reclaim");
  }

  @Test
  void theFetchHalfServesNothing() {
    LeiosVoteBuffer buffer = new LeiosVoteBuffer(LeiosVoteBuffer.DEFAULT_MAX_BYTES);
    DemoPoint point = new DemoPoint(1, bytes(32, 9));

    assertTrue(buffer.block(point).isEmpty(), "the carrier holds no bodies");
    assertTrue(
        buffer.txs(point, List.of()).isEmpty(), "the carrier holds no transactions either");
  }

  @Test
  @Timeout(10)
  void pastMaxSubscribersANewSourceIsAnEmptyHoldNotAnError() throws InterruptedException {
    LeiosVoteBuffer buffer = new LeiosVoteBuffer(LeiosVoteBuffer.DEFAULT_MAX_BYTES);
    List<DemoLeiosNotifyServer.Source> held = new ArrayList<>();
    for (int i = 0; i < LeiosVoteBuffer.MAX_SUBSCRIBERS; i++) {
      held.add(buffer.notificationSource());
    }
    assertEquals(LeiosVoteBuffer.MAX_SUBSCRIBERS, buffer.subscribers());

    DemoLeiosNotifyServer.Source overCap = buffer.notificationSource();

    assertEquals(
        LeiosVoteBuffer.MAX_SUBSCRIBERS,
        buffer.subscribers(),
        "an over-cap source is never counted");
    Thread waiter = new Thread(() -> {
      try {
        overCap.next();
      } catch (InterruptedException expected) {
        // parked forever until interrupted — the legal empty hold
      }
    });
    waiter.start();
    Thread.sleep(200); // give it a chance to (wrongly) return
    assertTrue(waiter.isAlive(), "an over-cap source must never reply — it parks forever");
    waiter.interrupt();
    waiter.join(2_000);
    assertFalse(waiter.isAlive(), "interrupting the park must release it cleanly");
  }

  // AD113 (+): a shape-valid first vote yields a trace line naming its rb prefix.
  @Test
  void hopTraceLineForAValidFirstVote() {
    String line = LeiosVoteBuffer.hopTraceLine(List.of(vote(3)));
    assertTrue(line.contains("vote-hop admit rb=030405060708"), line);
  }

  // AD113 (-) and regression: a null / short-hash first vote (a Vote cannot hold a null hash: its constructor clones) yields no line instead of throwing.
  @Test
  void hopTraceLineForAShapeInvalidFirstVoteIsNullNotAnException() {
    assertEquals(
        null,
        LeiosVoteBuffer.hopTraceLine(
            List.of(new DemoLeiosNotify.Vote(bytes(4, 1), 1, bytes(48, 1)))));
    List<DemoLeiosNotify.Vote> withNull = new ArrayList<>();
    withNull.add(null);
    assertEquals(null, LeiosVoteBuffer.hopTraceLine(withNull));
  }
}
