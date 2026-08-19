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

import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * BEAN-AR2-20260818-13 — <b>the PEER-RELATIVE conviction arm needs the same process-wide rate limit
 * the absolute backstop already has</b>, and BEAN-AR2-20260818-12 — <b>a conviction must be
 * countable and readable</b>.
 *
 * <p>The staggering added by BEAN-ADR-20260817-03 lives only on the hard-backstop branch. The
 * peer-relative branch fires whenever a session has been silent for {@code peerRelativeIdleNanos}
 * <em>and</em> some other session was fed inside that window — with no claim and no cooldown. One
 * peer trickling valid transactions keeps {@code anotherSessionFedWithin} permanently true, so every
 * quiet-but-honest session that has ever been fed is convicted inside a single poll slice. That is
 * unrecoverable on an inbound link: the responder ends, {@code startNonFatalResponder} keeps the
 * bearer alive, and a stock peer that dialled us never re-initiates its provider role — so one
 * malicious feeder strips N ingest sources at once and nothing brings them back.
 *
 * <p>Everything here runs on a virtual clock, so the assertions are on the claim decisions and the
 * counters, never on elapsed time.
 */
final class TxIngestConvictionRateLimitTest {

  private static final long SECOND = 1_000_000_000L;

  /** The production peer-relative window: silence this long, while another peer is being fed. */
  private static final long PEER_RELATIVE = 10 * 60 * SECOND;

  /** The production absolute backstop window. */
  private static final long HARD = 2 * 3600 * SECOND;

  private final AtomicLong clock = new AtomicLong(1_000 * SECOND);
  private final TxIngestActivity activity = new TxIngestActivity(clock::get);

  private void advance(long seconds) {
    clock.addAndGet(seconds * SECOND);
  }

  // --- the rate limit (AR2-13) ---------------------------------------------------------------

  @Test
  void oneMaliciousFeederCannotClaimEveryQuietSessionInOneSlice() {
    // The attack. `feeder` keeps delivering, so anotherSessionFedWithin() is true for every other
    // session forever; a, b and c are honest peers whose mempools have simply had nothing for us.
    // Pre-fix all three claims were granted in the same poll slice.
    TxIngestActivity.Session feeder = activity.open("feeder");
    TxIngestActivity.Session a = activity.open("a");
    TxIngestActivity.Session b = activity.open("b");
    TxIngestActivity.Session c = activity.open("c");

    feeder.noteOffer(1);
    a.noteOffer(1);
    b.noteOffer(1);
    c.noteOffer(1);

    advance(20 * 60); // twice the peer-relative window, with only the feeder still delivering
    feeder.noteOffer(1);

    assertTrue(a.anotherSessionFedWithin(PEER_RELATIVE), "fixture: the feeder is demonstrably live");
    assertTrue(b.anotherSessionFedWithin(PEER_RELATIVE));
    assertTrue(c.anotherSessionFedWithin(PEER_RELATIVE));

    assertTrue(a.claimPeerRelativeConviction(PEER_RELATIVE), "the first suspect is still convicted");
    a.close(); // exactly what try-with-resources does before the verdict is handled
    assertFalse(
        b.claimPeerRelativeConviction(PEER_RELATIVE),
        "…but one peer-relative conviction per window, process-wide: b keeps its ingest source");
    assertFalse(
        c.claimPeerRelativeConviction(PEER_RELATIVE),
        "…and so does c, however far past the window it is");
  }

  @Test
  void theRateLimitDelaysTheNextConvictionInsteadOfDisablingIt() {
    // The POSITIVE case: a genuinely wedged second peer must still be recovered, one window later.
    TxIngestActivity.Session feeder = activity.open("feeder");
    TxIngestActivity.Session a = activity.open("a");
    TxIngestActivity.Session b = activity.open("b");

    feeder.noteOffer(1);
    a.noteOffer(1);
    b.noteOffer(1);
    advance(20 * 60);
    feeder.noteOffer(1);

    assertTrue(a.claimPeerRelativeConviction(PEER_RELATIVE));
    a.close();
    assertFalse(b.claimPeerRelativeConviction(PEER_RELATIVE), "not yet");

    advance(10 * 60); // one full peer-relative window later
    feeder.noteOffer(1);
    assertTrue(b.claimPeerRelativeConviction(PEER_RELATIVE), "recovered, just not in lockstep");
  }

  @Test
  void theFirstPeerRelativeConvictionOfTheProcessIsGrantedImmediately() {
    // The rate limit must not extend a real wedge: with no window consumed yet, the verdict lands
    // at the deadline rather than a window after it.
    TxIngestActivity.Session feeder = activity.open("feeder");
    TxIngestActivity.Session wedged = activity.open("wedged");
    feeder.noteOffer(1);
    wedged.noteOffer(1);
    advance(20 * 60);
    feeder.noteOffer(1);

    assertTrue(wedged.claimPeerRelativeConviction(PEER_RELATIVE));
  }

  @Test
  void thePeerRelativeAndAbsoluteArmsDoNotConsumeEachOthersWindow() {
    // The two arms bound different things over very different windows (10 min vs 2 h). Sharing one
    // slot would let a single peer-relative conviction disable the absolute backstop for two hours —
    // the backstop being the only thing that recovers a node whose peers are ALL silent.
    TxIngestActivity.Session feeder = activity.open("feeder");
    TxIngestActivity.Session wedged = activity.open("wedged");
    feeder.noteOffer(1);
    wedged.noteOffer(1);
    advance(20 * 60);
    feeder.noteOffer(1);

    assertTrue(wedged.claimPeerRelativeConviction(PEER_RELATIVE));
    wedged.close();

    // …and now the whole network goes quiet, which is the backstop's case (and the only case it
    // can see): the feeder hangs up, and the one remaining session is left with nobody to compare
    // against.
    feeder.close();
    TxIngestActivity.Session alone = activity.open("alone");
    alone.noteOffer(1);
    advance(7200);
    assertTrue(
        alone.claimHardBackstop(HARD),
        "the absolute backstop must not have been consumed by the peer-relative arm");
  }

  // --- the counter is readable (AR2-12) ------------------------------------------------------

  @Test
  void aConvictionIsDistinguishableFromAnOrdinaryHangup() {
    // The half-delivered part of BEAN-AR-20260818-17: both production sites increment this counter,
    // but nothing read it, so a conviction and a peer that simply hung up were the same event in
    // every operator surface. An ordinary close must move `closed` only.
    TxIngestActivity.Session hangup = activity.open("hangup");
    hangup.close();
    assertEquals(1L, activity.totals().closedSessions());
    assertEquals(0L, activity.convictedSessions(), "a hangup is not a conviction");

    TxIngestActivity.Session convicted = activity.open("convicted");
    convicted.close();
    activity.recordConviction(); // what TxSubmission2Server's onDead does, after the session closes
    assertEquals(2L, activity.totals().closedSessions());
    assertEquals(1L, activity.convictedSessions());
    assertTrue(
        activity.convictedSessions() <= activity.totals().closedSessions(),
        "a conviction always ends its session, so convictions can never outrun terminations");
  }

  @Test
  void theOperatorLineNamesTheConvictionsInsteadOfHidingThemInTheChurnCount() {
    // describe() is what the node prints on its tx-ingest warning path. Without the conviction count
    // an operator reads exactly the same line whether ingest sources were dropped by a verdict or
    // the peers hung up on their own.
    TxIngestActivity.Session live = activity.open("in/20.0.0.11:3000");
    live.noteOffer(2);
    assertFalse(
        activity.describe().contains("convicted"),
        "nothing to report until a verdict has actually been passed: " + activity.describe());

    activity.recordConviction();
    assertTrue(
        activity.describe().contains("convicted=1"),
        "a conviction must be visible in the operator line: " + activity.describe());
  }
}
