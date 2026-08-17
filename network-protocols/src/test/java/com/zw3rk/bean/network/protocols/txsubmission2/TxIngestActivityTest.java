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

  @Test
  void twoSessionsSharingAPeerLabelAreStillPublishedAsDistinctSeries() {
    // BEAN-ADR-20260817-16, the NEGATIVE case. These labels become
    // bean_txsub2_ingest_*{peer="…"}, and Prometheus rejects a scrape that repeats one label set
    // OUTRIGHT — losing every bean metric from the process, not just this family. Two sessions share
    // a label whenever the caller had no identity to give: TxSubmission2Server's two-argument form
    // and Mux.peerLabel both default to "?", which the capture transport used for every session.
    TxIngestActivity.Session first = activity.open("?");
    TxIngestActivity.Session second = activity.open("?");
    first.noteOffer(1);
    advance(5);
    second.noteOffer(1);

    List<String> labels = activity.samples().stream().map(TxIngestActivity.Sample::peer).toList();
    assertEquals(2, labels.size());
    assertEquals(
        2,
        Set.copyOf(labels).size(),
        "one scrape must never repeat a label set; labels were " + labels);
    assertTrue(labels.contains("?"), "the earliest session keeps the bare label: " + labels);
  }

  @Test
  void aPeerLabelThatIsAlreadyUniqueIsPublishedVerbatim() {
    // The POSITIVE case, and the reason the suffix is conditional: operator dashboards and
    // MetricsServerTest both match the label exactly, so the ordinary one-session-per-peer scrape
    // must stay byte-identical.
    TxIngestActivity.Session a = activity.open("in/20.0.0.11:3000");
    TxIngestActivity.Session b = activity.open("capture/20.0.0.12:3001");
    a.noteOffer(2);
    advance(3);
    b.noteOffer(1);

    List<String> labels = activity.samples().stream().map(TxIngestActivity.Sample::peer).toList();
    assertEquals(List.of("in/20.0.0.11:3000", "capture/20.0.0.12:3001"), labels);
    assertTrue(activity.describe().contains("in/20.0.0.11:3000 idle=3s offers=1 txids=2"));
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
