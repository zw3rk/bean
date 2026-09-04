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

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * {@link LeiosVoteTrace} is the single join point for end-to-end vote-diffusion measurement.
 *
 * <p>Every hop a vote crosses — cast, producer egress, relay ring admission, serve to a subscriber
 * — emits one record keyed on {@code (rb, seat)} so the hops can be joined offline across both
 * repositories and every relay machine. Clocks are good to well under a millisecond while the
 * effects being measured run from tens of milliseconds to seconds, so no skew correction is needed.
 *
 * <p>Cardinality is bounded by a traced-seat allow-list: a relay ring carries every pool's votes
 * (40+ per RB), but only our own seats need tracing, which keeps this at ~6 records per hop per RB
 * and removes any need for sampling. Sampling is what made the previous {@code hopTrace} probe
 * useless — it stamped only the batch HEAD, and the tail is the half being cut.
 */
final class LeiosVoteTraceTest {

  private static byte[] h(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed + i);
    }
    return b;
  }

  @Test
  @Timeout(30)
  void theSystemPropertyActuallyReachesTheTrace() {
    // The regression this pins: the trace was plumbed through DemoLeiosNotifyServer but every
    // call site used the constructor that hard-coded OFF, so the property armed nothing and the
    // probe was silent in production while looking correctly deployed.
    String prop = "cardano.bean.leios.vote.trace.seats";
    String saved = System.getProperty(prop);
    try {
      System.clearProperty(prop);
      assertFalse(LeiosVoteTrace.fromSystemProperty().enabled(), "unset property => disabled");
      System.setProperty(prop, "4,5,36,49");
      LeiosVoteTrace armed = LeiosVoteTrace.fromSystemProperty();
      assertTrue(armed.enabled(), "a set property must arm the trace");
      assertTrue(armed.traces(36), "and must carry the seats it names");
      assertFalse(armed.traces(7));
    } finally {
      if (saved == null) {
        System.clearProperty(prop);
      } else {
        System.setProperty(prop, saved);
      }
    }
  }

  @Test
  @Timeout(30)
  void ownFollowsTheSeatsTheProducerActuallyHolds() {
    // A hand-maintained seat list goes stale at every epoch boundary: seats rotate (105 had 35,
    // 106 had 36, 107 has 36/40/48) and a union across epochs is worse than incomplete -- it
    // silently traces seats that now belong to OTHER pools, mixing foreign votes into our data.
    LeiosVoteTrace own = LeiosVoteTrace.forSeats("own");
    LeiosVoteTrace.registerOwnSeats(java.util.Set.of(4, 5, 36, 40, 48, 49));
    assertTrue(own.enabled());
    assertTrue(own.traces(40) && own.traces(48), "this epoch's seats are traced");
    assertFalse(own.traces(35), "last epoch's seat now belongs to someone else");

    // and it FOLLOWS a boundary without redeploying or editing a flag
    LeiosVoteTrace.registerOwnSeats(java.util.Set.of(4, 5, 37, 41, 50, 51));
    assertTrue(own.traces(37) && own.traces(51), "the new epoch's seats");
    assertFalse(own.traces(40), "the previous epoch's seat is dropped");
    LeiosVoteTrace.registerOwnSeats(java.util.Set.of());
  }

  @Test
  @Timeout(30)
  void ownIsDisabledUntilTheProducerRegistersSeats() {
    LeiosVoteTrace.registerOwnSeats(java.util.Set.of());
    LeiosVoteTrace own = LeiosVoteTrace.forSeats("own");
    assertFalse(own.enabled(), "no seats registered yet => nothing traced, not everything");
    assertFalse(own.traces(4));
  }

  @Test
  @Timeout(30)
  void allTracesEverySeatIncludingOnesNeverSeenBefore() {
    LeiosVoteTrace trace = LeiosVoteTrace.forSeats("all");
    assertTrue(trace.enabled(), "\"all\" is an explicit opt-in, so it must be enabled");
    // The committee is redrawn every boundary and can grow, so "all" cannot be a fixed set: it has
    // to answer for a seat index this process has never observed.
    for (int seat : new int[] {0, 4, 113, 200, Integer.MAX_VALUE}) {
      assertTrue(trace.traces(seat), "seat " + seat + " must be traced under \"all\"");
    }
  }

  @Test
  @Timeout(30)
  void allIsCaseInsensitiveAndTolerantOfSurroundingSpace() {
    for (String spelling : new String[] {"ALL", " all ", "All"}) {
      LeiosVoteTrace trace = LeiosVoteTrace.forSeats(spelling);
      assertTrue(trace.enabled(), spelling + " => enabled");
      assertTrue(trace.traces(7), spelling + " => traces seat 7");
    }
  }

  @Test
  @Timeout(30)
  void allIsNotConfusedWithASeatListThatMentionsIt() {
    // "all" is a whole-value keyword, never a CSV member: a stray token must not widen the filter.
    LeiosVoteTrace trace = LeiosVoteTrace.forSeats("4,all,5");
    assertTrue(trace.traces(4));
    assertTrue(trace.traces(5));
    assertFalse(trace.traces(6), "a bare \"all\" inside a CSV must not turn on every seat");
  }

  @Test
  @Timeout(30)
  void offByDefaultSoProductionPaysNothing() {
    LeiosVoteTrace trace = LeiosVoteTrace.forSeats("");
    assertFalse(trace.enabled(), "no traced seats configured => disabled");
    assertFalse(trace.traces(4), "a disabled trace never matches a seat");
  }

  @Test
  @Timeout(30)
  void tracesOnlyTheConfiguredSeats() {
    LeiosVoteTrace trace = LeiosVoteTrace.forSeats("4,5,35,39,47,49");
    assertTrue(trace.enabled());
    for (int seat : new int[] {4, 5, 35, 39, 47, 49}) {
      assertTrue(trace.traces(seat), "seat " + seat + " is in the allow-list");
    }
    assertFalse(trace.traces(6), "a foreign seat is not traced — this is the cardinality bound");
    assertFalse(trace.traces(0));
  }

  @Test
  @Timeout(30)
  void aRecordCarriesEveryFieldTheOfflineJoinNeeds() {
    LeiosVoteTrace trace = LeiosVoteTrace.forSeats("4");
    String line = trace.record("serve", h(1), 4, "fra", "peer:1.2.3.4", 6, 2, 1234567890123L);
    assertTrue(line.startsWith("VTRACE "), "one greppable prefix across both repos");
    assertTrue(line.contains("hop=serve"), line);
    assertTrue(line.contains("seat=4"), line);
    assertTrue(line.contains("t=1234567890123"), line);
    assertTrue(line.contains("node=fra"), line);
    assertTrue(line.contains("link=peer:1.2.3.4"), line);
    assertTrue(line.contains("n=6"), line);
    assertTrue(line.contains("pos=2"), line);
    // rb is abbreviated but must be wide enough to key a join without collisions
    assertTrue(line.matches(".*\\brb=[0-9a-f]{12}\\b.*"), line);
  }

  @Test
  @Timeout(30)
  void theBatchTailIsRecordedNotJustTheHead() {
    LeiosVoteTrace trace = LeiosVoteTrace.forSeats("4,5,35");
    List<DemoLeiosNotify.Vote> batch =
        List.of(
            new DemoLeiosNotify.Vote(h(1), 4, new byte[48]),
            new DemoLeiosNotify.Vote(h(1), 5, new byte[48]),
            new DemoLeiosNotify.Vote(h(1), 35, new byte[48]));
    List<String> lines = trace.recordBatch("admit", batch, "iad", "gossip:fra", 99L);
    assertEquals(3, lines.size(), "every traced vote in the batch, head THROUGH tail");
    assertTrue(lines.get(2).contains("seat=35") && lines.get(2).contains("pos=3"), lines.get(2));
  }

  @Test
  @Timeout(30)
  void ingestTruncationIsCountedBecauseItIsTheOneLocalTailCut() {
    LeiosVoteBuffer buffer = new LeiosVoteBuffer(LeiosVoteBuffer.DEFAULT_MAX_BYTES);
    assertEquals(0, buffer.ingestTruncated(), "nothing truncated yet");
    List<DemoLeiosNotify.Vote> oversized = new java.util.ArrayList<>();
    for (int i = 0; i < LeiosVoteBuffer.MAX_VOTES_PER_INGEST_BATCH + 7; i++) {
      oversized.add(new DemoLeiosNotify.Vote(h(i), i, new byte[48]));
    }
    buffer.put(oversized);
    assertEquals(7, buffer.ingestTruncated(), "the cut tail is counted, not folded into dedup");
  }

  @Test
  @Timeout(30)
  void subscriberOverflowIsCountedBecauseItIsOtherwiseInvisible() {
    // Past MAX_SUBSCRIBERS a subscriber gets a source that parks FOREVER and never delivers a
    // vote. The count is decremented on that path, so `subs=` cannot show the overflow -- the
    // failure is invisible by construction, which is exactly why it needs its own counter.
    LeiosVoteBuffer buffer = new LeiosVoteBuffer(LeiosVoteBuffer.DEFAULT_MAX_BYTES);
    assertEquals(0, buffer.subscribersExhausted(), "nothing rejected yet");
    for (int i = 0; i < LeiosVoteBuffer.MAX_SUBSCRIBERS; i++) {
      buffer.notificationSource();
    }
    assertEquals(0, buffer.subscribersExhausted(), "exactly at the cap is still served");
    buffer.notificationSource();
    buffer.notificationSource();
    assertEquals(2, buffer.subscribersExhausted(), "each overflow past the cap is counted");
  }

  @Test
  @Timeout(30)
  void theCapIsHighEnoughForTheDeployedSwarm() {
    // fra alone reached subs=63 with 34 external peers on 2026-09-02. A cap of 64 left one
    // subscriber of headroom before silent starvation, and the buffer costs O(1) per subscriber
    // (a long cursor into a fixed ring), so the cap was protecting almost nothing.
    assertTrue(
        LeiosVoteBuffer.MAX_SUBSCRIBERS >= 256,
        "cap must clear the observed live subscriber count with real headroom, got "
            + LeiosVoteBuffer.MAX_SUBSCRIBERS);
  }

  @Test
  @Timeout(30)
  void untracedSeatsAreSkippedButPositionsStayTrueToTheBatch() {
    LeiosVoteTrace trace = LeiosVoteTrace.forSeats("35");
    List<DemoLeiosNotify.Vote> batch =
        List.of(
            new DemoLeiosNotify.Vote(h(2), 4, new byte[48]),
            new DemoLeiosNotify.Vote(h(2), 35, new byte[48]));
    List<String> lines = trace.recordBatch("admit", batch, "sjc", "producer", 7L);
    assertEquals(1, lines.size(), "only the traced seat is emitted");
    assertTrue(lines.get(0).contains("pos=2"), "position is the seat's index in the REAL batch");
    assertTrue(lines.get(0).contains("n=2"), "n is the real batch size, not the traced count");
  }
}
