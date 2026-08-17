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
package com.zw3rk.bean.network.protocols.txsubmission2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * The per-connection tx-ingest gauge and the liveness discriminator, over a virtual clock.
 *
 * <p>These are the properties the 2026-08-05 mainnet mempool blank turns on: a wedged session must
 * be <em>visible</em> (the gauge) and must be distinguishable from a peer that is legitimately
 * quiet (the discriminator), because TxSubmission2's blocking request may correctly wait forever.
 */
final class TxIngestActivityTest {

  private static final long SECOND = 1_000_000_000L;

  private final AtomicLong clock = new AtomicLong(1_000 * SECOND);
  private final TxIngestActivity activity = new TxIngestActivity(clock::get);

  private void advance(long seconds) {
    clock.addAndGet(seconds * SECOND);
  }

  @Test
  void idleAgeIsPublishedPerConnectionMostIdleFirst() {
    TxIngestActivity.Session a = activity.open("in/20.0.0.11:3000");
    TxIngestActivity.Session b = activity.open("in/20.0.0.12:3000");

    a.noteOffer(3);
    advance(10);
    b.noteOffer(1);
    advance(5);

    List<TxIngestActivity.Sample> samples = activity.samples();
    assertEquals(2, samples.size());
    // Most idle first: a has been silent 15 s, b only 5 s.
    assertEquals("in/20.0.0.11:3000", samples.get(0).peer());
    assertEquals(15 * SECOND, samples.get(0).idleNanos());
    assertEquals(15_000L, samples.get(0).idleMillis());
    assertEquals(1L, samples.get(0).offers());
    assertEquals(3L, samples.get(0).txIds());
    assertEquals("in/20.0.0.12:3000", samples.get(1).peer());
    assertEquals(5 * SECOND, samples.get(1).idleNanos());

    assertTrue(activity.describe().contains("in/20.0.0.11:3000 idle=15s offers=1 txids=3"));
  }

  @Test
  void aNeverFedSessionAgesFromItsConnectionOpen() {
    TxIngestActivity.Session a = activity.open("in/20.0.0.11:3000");
    advance(42);
    assertEquals(42 * SECOND, a.idleNanos());
    assertEquals(0L, activity.samples().get(0).offers());
  }

  @Test
  void closingASessionRemovesItFromTheGauge() {
    TxIngestActivity.Session a = activity.open("in/20.0.0.11:3000");
    assertEquals(1, activity.samples().size());
    a.close();
    assertEquals(0, activity.samples().size());
    assertEquals("", activity.describe());
    a.close(); // idempotent
    assertEquals(0, activity.samples().size());
  }

  // --- what survives a session's death (BEAN-ADR-20260817-09) ------------------------------

  /**
   * A session that dies is removed from the registry, so ANY quantity derived only from live
   * sessions disappears at exactly the moment ingest breaks — and an absent series reads as health,
   * not as failure. The registry-wide totals must therefore outlive the sessions: after the last
   * responder has gone, the live count must be a stated {@code 0}, the termination must be counted,
   * and the work the dead session did must still be attributed.
   */
  @Test
  void terminatedSessionsLeaveTotalsBehindInsteadOfTakingThemAway() {
    assertEquals(new TxIngestActivity.Totals(0, 0, 0, 0), activity.totals());

    TxIngestActivity.Session a = activity.open("in/20.0.0.11:3000");
    a.noteOffer(3);
    a.noteOffer(4);
    assertEquals(new TxIngestActivity.Totals(1, 0, 2, 7), activity.totals());

    a.close();
    // The per-session series is gone (that part is correct) but the evidence is not.
    assertEquals(List.of(), activity.samples());
    assertEquals(new TxIngestActivity.Totals(0, 1, 2, 7), activity.totals());

    // A redial's fresh session restarts its OWN counters; the totals keep counting.
    TxIngestActivity.Session b = activity.open("in/20.0.0.11:3000");
    b.noteOffer(1);
    assertEquals(1L, activity.samples().get(0).offers(), "the redial's own counter restarted at 0");
    assertEquals(new TxIngestActivity.Totals(1, 1, 3, 8), activity.totals());
  }

  /** A double close must not inflate the churn counter — it is the same one termination. */
  @Test
  void aTerminationIsCountedOnceEvenWhenCloseIsCalledTwice() {
    TxIngestActivity.Session a = activity.open("in/20.0.0.11:3000");
    a.close();
    a.close();
    assertEquals(1L, activity.totals().closedSessions());
  }

  // --- the bounded-cardinality metric label (BEAN-ADR-20260817-22) -------------------------

  @Test
  void theMetricLabelDropsAnEphemeralPortAndNothingElse() {
    // What RelayServer hands us for an inbound peer, IPv4 and PROXY-recovered.
    assertEquals("inbound:/20.0.0.11", TxIngestActivity.stableLabel("inbound:/20.0.0.11:51234"));
    assertEquals("relay-3/20.0.0.11", TxIngestActivity.stableLabel("relay-3/20.0.0.11:3000"));
    // Bracketed IPv6 keeps its address intact.
    assertEquals(
        "inbound:/[2001:db8::1]", TxIngestActivity.stableLabel("inbound:/[2001:db8::1]:51234"));
    // A label with no trailing port group is left exactly as it is.
    assertEquals("?", TxIngestActivity.stableLabel("?"));
    assertEquals("inbound:/20.0.0.11", TxIngestActivity.stableLabel("inbound:/20.0.0.11"));
    assertEquals("/2001:db8::1", TxIngestActivity.stableLabel("/2001:db8::1"));
    assertEquals("in/20.0.0.11:", TxIngestActivity.stableLabel("in/20.0.0.11:"));
  }

  /** {@link TxIngestActivity#open(String)} labels by the peer itself — the label is opt-in. */
  @Test
  void aSessionKeepsItsFullIdentityAlongsideItsSeriesLabel() {
    TxIngestActivity.Session plain = activity.open("in/20.0.0.11:3000");
    assertEquals("in/20.0.0.11:3000", plain.peer());
    assertEquals("in/20.0.0.11:3000", plain.label());

    TxIngestActivity.Session labelled = activity.open("in/20.0.0.12:51234", "in/20.0.0.12");
    assertEquals("in/20.0.0.12:51234", labelled.peer());
    assertEquals("in/20.0.0.12", labelled.label());
    // describe() reports the connection, not the series.
    assertTrue(activity.describe().contains("in/20.0.0.12:51234"), activity.describe());
  }

  // --- the discriminator -------------------------------------------------------------------

  @Test
  void aQuietNetworkFeedsNobodySoNoSessionLooksDead() {
    // Nothing anywhere is being fed — the legitimate blocking-protocol steady state. No session may
    // conclude anything about any other, however long they have all been silent, and however far
    // apart their connections were opened.
    TxIngestActivity.Session a = activity.open("in/20.0.0.11:3000");
    advance(7); // b's connection opens much later than a's — this must not read as "b is fresher"
    TxIngestActivity.Session b = activity.open("in/20.0.0.12:3000");

    advance(3600);

    assertFalse(a.anotherSessionFedWithin(600 * SECOND));
    assertFalse(b.anotherSessionFedWithin(600 * SECOND));
  }

  @Test
  void aSessionIsDeadWhenAnotherIsBeingFedRightNow() {
    TxIngestActivity.Session wedged = activity.open("in/20.0.0.11:3000");
    TxIngestActivity.Session healthy = activity.open("in/20.0.0.12:3000");

    wedged.noteOffer(2);
    healthy.noteOffer(2);

    // 20 minutes pass in which only the healthy peer keeps answering.
    for (int minute = 0; minute < 20; minute++) {
      advance(60);
      healthy.noteOffer(1);
    }

    assertTrue(
        wedged.anotherSessionFedWithin(600 * SECOND),
        "another peer is delivering right now while this session gets nothing");
    assertFalse(
        healthy.anotherSessionFedWithin(600 * SECOND),
        "the session actually being fed never accuses itself");
  }

  @Test
  void aNetworkThatFallsSilentCollapsesNobodyEvenThoughPeersStoppedAtDifferentTimes() {
    // The regression this predicate exists to avoid: a busy network going quiet does NOT stop all
    // peers at the same instant, and "someone was fed more recently than me" would then convict
    // whichever peer happened to stop first. Requiring the other peer to be fed INSIDE the window
    // is what keeps a quiet network free of disconnects.
    TxIngestActivity.Session first = activity.open("in/20.0.0.11:3000");
    TxIngestActivity.Session last = activity.open("in/20.0.0.12:3000");

    first.noteOffer(1);
    advance(120); // the last transactions reach the other peer two minutes later
    last.noteOffer(1);

    advance(3600); // ...and then the whole network is quiet for an hour

    assertFalse(
        first.anotherSessionFedWithin(600 * SECOND),
        "the peer that fell silent first must not be collapsed for it");
    assertFalse(last.anotherSessionFedWithin(600 * SECOND));
  }

  @Test
  void theHardBackstopPicksOneSessionAtATime() {
    // Every peer silent at once: the peer-relative rule can see nothing, so the absolute backstop
    // acts — but only for the idlest session, so a producer never loses every bearer together.
    TxIngestActivity.Session a = activity.open("a");
    TxIngestActivity.Session b = activity.open("b");
    TxIngestActivity.Session c = activity.open("c");

    a.noteOffer(1);
    advance(1);
    b.noteOffer(1);
    advance(1);
    c.noteOffer(1);
    advance(3600);

    assertTrue(a.isMostIdle());
    assertFalse(b.isMostIdle());
    assertFalse(c.isMostIdle());

    // a is recovered (its session ends and a fresh one replaces it); b is next in line.
    a.close();
    assertTrue(b.isMostIdle());
    assertFalse(c.isMostIdle());
  }

  @Test
  void identicalIdleAgesAreBrokenByRegistrationOrderSoExactlyOneSessionActs() {
    // Sessions opened in the same instant (never fed) must not all consider themselves idlest.
    TxIngestActivity.Session a = activity.open("a");
    TxIngestActivity.Session b = activity.open("b");
    advance(3600);

    assertTrue(a.isMostIdle());
    assertFalse(b.isMostIdle());
  }

  @Test
  void aLoneSessionIsAlwaysTheIdlestAndNeverHasAPeerToCompareAgainst() {
    TxIngestActivity.Session only = activity.open("a");
    advance(3600);
    assertTrue(only.isMostIdle(), "a single-peer node still gets the absolute backstop");
    assertFalse(only.anotherSessionFedWithin(600 * SECOND), "…but never the peer-relative rule");
  }
}
