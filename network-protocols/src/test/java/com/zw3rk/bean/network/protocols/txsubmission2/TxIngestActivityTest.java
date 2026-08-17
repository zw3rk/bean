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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;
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

  /** The production absolute backstop: silence this long, and the idlest session is recovered. */
  private static final long HARD = 2 * 3600 * SECOND;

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

  /**
   * BEAN-ADR-20260817-22, the half the first fix over-shot: a label for a connection WE DIALLED
   * must keep its port, because that port is the destination's LISTENER, not an ephemeral source
   * port.
   *
   * <p>This repository's canonical port map is mainnet 3000 / preview 3001 / preprod 3002 / leios
   * 3003, on SHARED hostnames, with one relay JVM serving every network. Stripping the port off an
   * outbound label therefore merges two networks' ingest into a single {@code
   * bean_txsub2_ingest_*{peer="out host"}} series: wedge DETECTION survives (the exposition takes
   * the worst idle age across the merged sessions) but ATTRIBUTION does not — an operator cannot
   * tell which network's ingest died. It is also a cardinality-free port to keep: it is drawn from
   * the handful of listeners we dial, not from the 16-bit ephemeral range.
   */
  @Test
  void aDialledPeersListenPortIsKeptSoTwoNetworksOnOneHostStayDistinct() {
    // Mux.connect stamps "out host:port" — the port is our dial target, i.e. which network.
    assertEquals(
        "out relay.example.com:3000", TxIngestActivity.stableLabel("out relay.example.com:3000"));
    assertEquals(
        "out relay.example.com:3003", TxIngestActivity.stableLabel("out relay.example.com:3003"));
    assertNotEquals(
        TxIngestActivity.stableLabel("out relay.example.com:3000"),
        TxIngestActivity.stableLabel("out relay.example.com:3003"),
        "mainnet and leios on one hostname must not share one ingest series");

    // OutboundN2nCaptureTransport.captureLabel stamps "capture/ip:port" for a peer IT dialled, and
    // BEAN-ADR-20260817-16 added that port precisely so two concurrent capture sessions cannot
    // publish the same label set — a duplicate Prometheus rejects, costing EVERY bean metric.
    assertEquals(
        "capture/198.51.100.7:3001", TxIngestActivity.stableLabel("capture/198.51.100.7:3001"));
    assertNotEquals(
        TxIngestActivity.stableLabel("capture/198.51.100.7:3001"),
        TxIngestActivity.stableLabel("capture/198.51.100.7:3002"),
        "two capture sessions against one host's preview and preprod listeners must stay distinct");

    // A bracketed IPv6 destination keeps both its address and its listen port.
    assertEquals("out [2001:db8::1]:3002", TxIngestActivity.stableLabel("out [2001:db8::1]:3002"));
    assertNotEquals(
        TxIngestActivity.stableLabel("out [2001:db8::1]:3002"),
        TxIngestActivity.stableLabel("out [2001:db8::1]:3003"));
  }

  /**
   * The other half, unchanged: an ACCEPTED connection's trailing port is the peer's ephemeral
   * source port, which changes on every redial, so it must go — otherwise each reconnect mints a
   * fresh time series and no series spans the redial.
   */
  @Test
  void anAcceptedPeersEphemeralPortIsStrippedSoARedialKeepsItsSeries() {
    // RelayServer's two renderings: "inbound:" + remoteSocketAddress, and Mux.peerLabel("in " + …).
    assertEquals(
        "inbound:/198.51.100.11", TxIngestActivity.stableLabel("inbound:/198.51.100.11:51234"));
    assertEquals("in /198.51.100.11", TxIngestActivity.stableLabel("in /198.51.100.11:51234"));
    assertEquals(
        TxIngestActivity.stableLabel("in /198.51.100.11:51234"),
        TxIngestActivity.stableLabel("in /198.51.100.11:41002"),
        "a redial from the same peer must land on the same series");
    // …including when the socket address resolved a hostname.
    assertEquals(
        "in relay-3/198.51.100.11", TxIngestActivity.stableLabel("in relay-3/198.51.100.11:51234"));
    // Bracketed IPv6 (the JDK 14+ InetSocketAddress rendering) keeps its address, loses its port.
    assertEquals("in /[2001:db8::1]", TxIngestActivity.stableLabel("in /[2001:db8::1]:51234"));
    assertEquals(
        TxIngestActivity.stableLabel("inbound:/[2001:db8::1]:51234"),
        TxIngestActivity.stableLabel("inbound:/[2001:db8::1]:41002"));
  }

  /** A label with no port to reason about is returned verbatim, dialled or accepted. */
  @Test
  void aPortlessLabelIsNeverRewritten() {
    assertEquals("?", TxIngestActivity.stableLabel("?")); // Mux's pre-handshake placeholder
    assertEquals("out relay.example.com", TxIngestActivity.stableLabel("out relay.example.com"));
    assertEquals("capture/198.51.100.7", TxIngestActivity.stableLabel("capture/198.51.100.7"));
    assertEquals("in /198.51.100.11", TxIngestActivity.stableLabel("in /198.51.100.11"));
    assertEquals("out ", TxIngestActivity.stableLabel("out "));
    assertEquals("", TxIngestActivity.stableLabel(""));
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
  void aSessionThatNeverSpokeIsNotFedHoweverLongItStaysOpen() {
    // BEAN-ADR-20260817-02, the NEGATIVE case. This is what the death verdict must consult instead
    // of idleNanos(): a session ages from openedNanos for GAUGE purposes, which made a never-fed
    // session indistinguishable from "fed at connection time" and got it convicted. A bean relay
    // accepting our dial never sends MsgInit at all, so this is a steady state, not a fault.
    TxIngestActivity.Session quiet = activity.open("never-spoke");
    assertFalse(quiet.everFed(), "a session that has not answered must not read as fed");

    advance(3600); // an hour of silence changes nothing about whether it EVER spoke
    assertFalse(quiet.everFed(), "elapsed time must not manufacture a feed");

    // The gauge still has a number to show — that fallback is fine, it is only the verdict that
    // must not read it as evidence.
    assertTrue(quiet.idleNanos() > 0, "the gauge still ages an unspoken session");
  }

  @Test
  void aSessionThatAnsweredOnceIsFedForeverAfterAndStaysEligibleForTheVerdict() {
    // BEAN-ADR-20260817-02, the POSITIVE case: the relay-3 shape the feature exists for
    // (tx.r r303/s301 — 303 receives, then 55.46 h of silence) MUST still be convictable.
    TxIngestActivity.Session fed = activity.open("spoke-once");
    assertFalse(fed.everFed());

    fed.noteOffer(0); // even an EMPTY answer is an answer — it proves the peer is talking to us
    assertTrue(fed.everFed(), "one answer makes the session eligible for the wedge verdict");

    advance(3600);
    assertTrue(fed.everFed(), "going silent later must not clear the fact that it once spoke");
    assertTrue(fed.idleNanos() >= 3600 * SECOND, "and it is now measurably idle");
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
  void theBackstopIsRateLimitedProcessWideSoTheFleetCannotCascade() {
    // BEAN-ADR-20260817-03, the NEGATIVE case. A fleet that was being fed and then went quiet
    // together has every session past the hard bound at the same moment, so "only the idlest acts"
    // buys nothing on its own: TxSubmission2Server.run holds its session in a try-with-resources,
    // Java closes a resource BEFORE the catch body runs, and the deregistered session promotes the
    // next-idlest — which is convicted on its next poll slice (30 s), not two hours later.
    TxIngestActivity.Session a = activity.open("a");
    TxIngestActivity.Session b = activity.open("b");
    TxIngestActivity.Session c = activity.open("c");

    a.noteOffer(1);
    b.noteOffer(1);
    c.noteOffer(1);
    advance(7200); // two transaction-free hours: routine on preview, preprod and Musashi

    assertTrue(a.claimHardBackstop(HARD), "the idlest session is still convicted at the deadline");

    a.close(); // exactly what try-with-resources does before the verdict is handled
    assertTrue(b.isMostIdle(), "b is now the idlest — this is where the pre-fix cascade started");
    assertFalse(
        b.claimHardBackstop(HARD),
        "…but one conviction per window, process-wide: b keeps its bearer and its block diffusion");

    b.close();
    assertTrue(c.isMostIdle());
    assertFalse(c.claimHardBackstop(HARD), "…and so does c, however far past the bound it is");
  }

  @Test
  void theBackstopStillRecoversTheNextSessionOnceTheWindowHasPassed() {
    // BEAN-ADR-20260817-03, the POSITIVE case: the backstop is rate-limited, not disabled. A wedge
    // that outlives an epoch's single elected slot is the thing this feature exists to stop, so the
    // next-idlest session must still be recovered — one window later, which is the documented
    // "recovered one at a time".
    TxIngestActivity.Session a = activity.open("a");
    TxIngestActivity.Session b = activity.open("b");

    a.noteOffer(1);
    b.noteOffer(1);
    advance(7200);

    assertTrue(a.claimHardBackstop(HARD));
    a.close();
    assertFalse(b.claimHardBackstop(HARD), "not yet");

    advance(7200); // one full backstop window later
    assertTrue(b.claimHardBackstop(HARD), "the next session is recovered, just not in lockstep");
  }

  @Test
  void theFirstBackstopOfTheProcessIsGrantedImmediately() {
    // No cooldown has been consumed yet, so a genuine wedge is convicted AT the deadline rather
    // than a window after it — the 50.5 h incident must not be extended by the rate limit.
    TxIngestActivity.Session only = activity.open("alone");
    only.noteOffer(1);
    advance(7200);
    assertTrue(only.claimHardBackstop(HARD));
  }

  @Test
  void aSessionThatIsNotTheIdlestNeverClaimsTheBackstopEvenWithTheWindowFree() {
    TxIngestActivity.Session older = activity.open("older");
    TxIngestActivity.Session newer = activity.open("newer");

    older.noteOffer(1);
    advance(60);
    newer.noteOffer(1);
    advance(7200);

    assertFalse(newer.claimHardBackstop(HARD), "the idlest session acts, not whoever polls first");
    assertTrue(older.claimHardBackstop(HARD), "…and the window was not consumed by the refusal");
  }

  @Test
  void identicalIdleAgesAreBrokenByRegistrationOrderSoExactlyOneSessionActs() {
    // Sessions last fed in the same instant must not all consider themselves idlest.
    //
    // The sessions are FED first, deliberately. isMostIdle ranks only sessions that have ever been
    // fed, because a never-fed session's liveness is frozen at its openedNanos and -02 means such a
    // session never ends — ranking it would make the backstop unreachable for everyone else. So a
    // never-fed session is not a competitor, and it is also never a candidate: -02 exempts it from
    // the death verdict, so it cannot act however this answers. Feeding both is therefore the only
    // fixture in which the tie-break is reachable at all; the property under test — identical idle
    // ages resolve by registration order, so exactly one session acts — is unchanged.
    TxIngestActivity.Session a = activity.open("a");
    TxIngestActivity.Session b = activity.open("b");
    a.noteOffer(1);
    b.noteOffer(1);
    advance(3600);

    assertTrue(a.isMostIdle());
    assertFalse(b.isMostIdle());
  }

  /**
   * The mixed arm the -02/-03 interaction turns on, and which no existing test covered: an OLDER
   * never-fed session must not block a fed-then-wedged session's backstop.
   *
   * <p>A never-fed session's {@code lastLivenessNanos()} is frozen at its {@code openedNanos}, so it
   * is permanently "more idle" than any session that was fed later — and because -02 exempts a
   * never-fed session from the death verdict, it never ends and never leaves {@code live}. Ranking it
   * therefore made {@code claimHardBackstop} unreachable for every other session: the 2 h absolute
   * backstop could never fire while any older never-fed session existed, which is the 50.5 h wedge
   * -03 exists to bound, reopened on exactly the topology -02 describes — a bean relay accepting our
   * dial never sends MsgInit, because RelayServer constructs no TxSubmission2Client.
   */
  @Test
  void anOlderNeverFedSessionDoesNotBlockAWedgedPeersBackstop() {
    TxIngestActivity.Session neverFed = activity.open("silent"); // opened first: lower seq, older
    advance(60);
    TxIngestActivity.Session wedged = activity.open("was-feeding");
    wedged.noteOffer(1); // fed once, then goes quiet
    advance(3600);

    assertFalse(neverFed.everFed(), "fixture: the first session never spoke");
    assertTrue(wedged.everFed(), "fixture: the second session was fed once");
    assertTrue(
        wedged.isMostIdle(),
        "a never-fed session must not out-rank a fed-then-wedged one — it can never be convicted "
            + "itself, so ranking it only starves the peer that genuinely wedged");
    assertTrue(
        wedged.claimHardBackstop(HARD),
        "the absolute backstop must remain reachable while a never-fed session is live");
  }

  @Test
  void aLoneSessionIsAlwaysTheIdlestAndNeverHasAPeerToCompareAgainst() {
    TxIngestActivity.Session only = activity.open("a");
    advance(3600);
    assertTrue(only.isMostIdle(), "a single-peer node still gets the absolute backstop");
    assertFalse(only.anotherSessionFedWithin(600 * SECOND), "…but never the peer-relative rule");
  }
}
