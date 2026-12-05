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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Round 4 of the rc-2026w47 vote work (owner, 2026-11-22).
 *
 * <p><b>Disconnect like upstream.</b> A peer vote for an in-window RB, for a seat with nothing
 * relayed yet, whose flagged signature is not a G1 point in the subgroup ends that peer's
 * LeiosNotify session: rc-2026w47 returns {@code VoteInvalid MalformedSignature} and throws {@code
 * LeiosNotifyMalformedVote} ({@code LeiosVoteState.hs:78-79}, {@code NodeToNode.hs:745-751} at
 * d91b35575); rc-2026w46 fails the message's decode on any non-point. A vote for an RB outside the
 * window never reaches the check and keeps the peer, as in w47 (its decoder no longer unpacks the
 * point, #2536, and the window check comes first); w46 would disconnect it, and "accept what either
 * accepts" keeps the peer.
 *
 * <p><b>Per seat, first valid wins.</b> At most one vote per (RB point, seat) is relayed: the
 * first that passes the point check. Only when the tally proves that vote's signature invalid may
 * ONE more be relayed for the seat ({@link LeiosRelayStore#voteProvenInvalid}).
 *
 * <p>The point check here is a stand-in that refuses signatures whose last byte is {@code 0x66};
 * node-app's {@code Regression_w47_r4_malformed_vote_ends_the_session} runs the real blst check.
 */
final class Regression_w47_r4_per_seat_and_disconnect {

  private static final byte NOT_A_POINT = 0x66;

  private static byte[] point(int i) {
    byte[] b = new byte[32];
    b[0] = (byte) 0xAC;
    b[31] = (byte) i;
    return b;
  }

  private static DemoLeiosNotify.Vote vote(int point, int seat, int variant) {
    byte[] sig = new byte[48];
    sig[0] = (byte) 0x80;
    sig[44] = (byte) point;
    sig[45] = (byte) seat;
    sig[46] = (byte) (seat >>> 8);
    sig[47] = (byte) variant; // a distinct signature per variant
    return new DemoLeiosNotify.Vote(point(point), seat, sig);
  }

  private static DemoLeiosNotify.Vote junk(int point, int seat) {
    return vote(point, seat, NOT_A_POINT);
  }

  private static boolean isPoint(byte[] sig) {
    return sig[47] != NOT_A_POINT;
  }

  /** Votable: points 0..7 (the window); point 100 is outside it. */
  private static boolean votable(byte[] rb) {
    return rb[0] == (byte) 0xAC && (rb[31] & 0xFF) < 8;
  }

  private static LeiosVoteRelayFilter filter() {
    return new LeiosVoteRelayFilter(
        Regression_w47_r4_per_seat_and_disconnect::votable,
        Regression_w47_r4_per_seat_and_disconnect::isPoint);
  }

  // ---- per seat, first valid wins -----------------------------------------------------------

  @Test
  void aSecondSignatureForASeatIsNotRelayedWhileTheFirstStands() {
    LeiosVoteRelayFilter f = filter();
    DemoLeiosNotify.Vote first = vote(0, 5, 1);
    assertEquals(List.of(first), f.relayable(List.of(first)));
    assertTrue(f.relayable(List.of(vote(0, 5, 2))).isEmpty(), "seat 5 already relayed a vote");
    assertTrue(f.relayable(List.of(vote(0, 5, 3), vote(0, 5, 4))).isEmpty());
    assertEquals(3, f.seatTaken());
    assertEquals(1, f.pointChecks(), "a taken seat pays no point check");
    // Proving some OTHER signature invalid frees nothing.
    f.provenInvalid(point(0), 5, vote(0, 5, 2).signature());
    assertTrue(f.relayable(List.of(vote(0, 5, 6))).isEmpty());
    // Another seat, or the same seat of another point, is unaffected.
    assertEquals(1, f.relayable(List.of(vote(0, 6, 2))).size());
    assertEquals(1, f.relayable(List.of(vote(1, 5, 2))).size());
  }

  @Test
  void afterTheTallyDisprovesTheRelayedVoteOneMoreIsRelayedAndNoMore() {
    LeiosVoteRelayFilter f = filter();
    DemoLeiosNotify.Vote forged = vote(0, 5, 1);
    DemoLeiosNotify.Vote honest = vote(0, 5, 2);
    f.relayable(List.of(forged));
    f.provenInvalid(point(0), 5, forged.signature());
    assertEquals(List.of(honest), f.relayable(List.of(honest)), "the freed seat takes one more");
    assertTrue(f.relayable(List.of(honest)).isEmpty(), "and that one is now the seat's vote");
    f.provenInvalid(point(0), 5, honest.signature());
    assertTrue(
        f.relayable(List.of(vote(0, 5, 3))).isEmpty(),
        "bounded: at most " + LeiosVoteRelayFilter.MAX_RELAYS_PER_SEAT + " relays per seat");
    assertEquals(1, f.reopened());
  }

  @Test
  void fourThousandJunkSignaturesForOneSeatRelayOne() {
    LeiosVoteRelayFilter f = filter();
    int relayed = 0;
    for (int v = 0; v < 4096; v++) {
      byte[] sig = vote(2, 9, 0).signature();
      sig[40] = (byte) v;
      sig[41] = (byte) (v >>> 8);
      relayed += f.relayable(List.of(new DemoLeiosNotify.Vote(point(2), 9, sig))).size();
    }
    assertEquals(1, relayed, "4096 distinct signatures for one seat: one is relayed");
    assertEquals(4095, f.seatTaken());
  }

  @Test
  void aBatchHoldingTwoSignaturesForOneSeatRelaysTheFirst() {
    LeiosVoteRelayFilter f = filter();
    DemoLeiosNotify.Vote a = vote(0, 1, 1);
    DemoLeiosNotify.Vote b = vote(0, 1, 2);
    assertEquals(List.of(a), f.relayable(List.of(a, b, a)));
    assertEquals(1, f.seatTaken());
    assertEquals(1, f.duplicates());
    assertEquals(1, f.pointChecks());
  }

  // ---- relay tally-accepted votes too (round 5) ----------------------------------------------

  @Test
  void twoForgeriesTakeTheSeatThenTheAcceptedHonestVoteIsRelayedOnce() {
    LeiosVoteRelayFilter f = filter();
    DemoLeiosNotify.Vote forged1 = vote(0, 5, 1);
    DemoLeiosNotify.Vote forged2 = vote(0, 5, 2);
    DemoLeiosNotify.Vote honest = vote(0, 5, 3);
    f.relayable(List.of(forged1));
    f.provenInvalid(point(0), 5, forged1.signature());
    assertEquals(List.of(forged2), f.relayable(List.of(forged2)), "the one reopen");
    f.provenInvalid(point(0), 5, forged2.signature());
    assertTrue(f.relayable(List.of(honest)).isEmpty(), "both relays spent: the honest vote waits");
    assertTrue(f.provenValid(honest), "the tally accepted it: relay it");
    assertFalse(f.provenValid(honest), "once");
    assertEquals(1, f.acceptedRelays());
    // The seat now holds the accepted vote: its copies are duplicates, anything else is refused,
    // and no verdict reopens it.
    assertTrue(f.relayable(List.of(honest)).isEmpty());
    f.provenInvalid(point(0), 5, honest.signature());
    assertTrue(f.relayable(List.of(vote(0, 5, 4))).isEmpty());
    assertFalse(f.provenValid(vote(0, 5, 4)), "the accepted relay happens once per seat");
  }

  @Test
  void theThreeRelayBoundHoldsUnderJunk() {
    // Any verdict stream: every junk vote is both "disproven" and "accepted" (a hostile or buggy
    // tally); however the verdicts fall, seat 7 never relays more than the bound.
    LeiosVoteRelayFilter f = filter();
    int relayed = 0;
    for (int v = 0; v < 4096; v++) {
      DemoLeiosNotify.Vote junkVote = junkSignature(3, 7, v);
      relayed += f.relayable(List.of(junkVote)).size();
      f.provenInvalid(point(3), 7, junkVote.signature());
      relayed += f.provenValid(junkVote) ? 1 : 0;
    }
    assertTrue(relayed <= LeiosVoteRelayFilter.MAX_RELAYS_PER_SEAT_TOTAL, "relayed " + relayed);
    // The tally's real order reaches the bound exactly: the two relayed votes disproven, a third
    // one accepted; nothing after that, whatever arrives.
    LeiosVoteRelayFilter g = filter();
    int reached = 0;
    for (int v = 0; v < 4096; v++) {
      DemoLeiosNotify.Vote junkVote = junkSignature(4, 7, v);
      List<DemoLeiosNotify.Vote> out = g.relayable(List.of(junkVote));
      reached += out.size();
      if (!out.isEmpty()) {
        g.provenInvalid(point(4), 7, junkVote.signature()); // a relayed forgery: disproven
      } else {
        // Seat taken: the first such vote the tally counts is relayed (v == 2); any later
        // "acceptance" changes nothing.
        reached += g.provenValid(junkVote) ? 1 : 0;
      }
    }
    assertEquals(LeiosVoteRelayFilter.MAX_RELAYS_PER_SEAT_TOTAL, reached);
  }

  private static DemoLeiosNotify.Vote junkSignature(int point, int seat, int v) {
    byte[] sig = vote(point, seat, 0).signature();
    sig[40] = (byte) v;
    sig[41] = (byte) (v >>> 8);
    return new DemoLeiosNotify.Vote(point(point), seat, sig);
  }

  @Test
  void anAcceptedVoteThatIsTheRelayedOneOrHasNoSeatIsNotRelayedAgain() {
    LeiosVoteRelayFilter f = filter();
    DemoLeiosNotify.Vote first = vote(0, 1, 1);
    f.relayable(List.of(first));
    assertFalse(f.provenValid(first), "it is the vote already relayed");
    assertFalse(f.provenValid(vote(0, 2, 1)), "no seat taken: the relay never refused it");
    assertFalse(f.provenValid(vote(100, 1, 1)), "out of the window");
    assertEquals(0, f.acceptedRelays());
  }

  @Test
  @Timeout(30)
  void theStorePublishesAnAcceptedVoteWithoutDeliveringItAgain() throws Exception {
    LeiosRelayStore store = new LeiosRelayStore();
    store.setVotable(
        Regression_w47_r4_per_seat_and_disconnect::votable,
        Regression_w47_r4_per_seat_and_disconnect::isPoint);
    List<DemoLeiosNotify.Vote> observed = new CopyOnWriteArrayList<>();
    store.setVoteObserver(observed::addAll);
    DemoLeiosNotifyServer.Source sub = store.notificationSource();
    DemoLeiosNotify.Vote forged = vote(0, 5, 1);
    DemoLeiosNotify.Vote honest = vote(0, 5, 2);
    store.putVotes(List.of(forged));
    store.putVotes(List.of(honest)); // seat taken: observed, not relayed
    store.voteProvenValid(honest); // the tally accepted it
    DemoLeiosNotify.Vote end = vote(0, 6, 1);
    store.putVotes(List.of(end));
    List<DemoLeiosNotify.Vote> served = new ArrayList<>();
    while (!served.contains(end)) {
      if (sub.next() instanceof DemoLeiosNotify.Votes vs) {
        served.addAll(vs.votes());
      }
    }
    assertEquals(List.of(forged, honest, end), served);
    assertEquals(List.of(forged, honest, end), observed, "the accepted relay is not re-delivered");
    assertEquals(1, store.votesRelayAccepted());
  }

  // ---- disconnect like upstream -------------------------------------------------------------

  @Test
  void anInWindowNonPointEndsTheBatchThere() {
    LeiosVoteRelayFilter f = filter();
    DemoLeiosNotify.Vote before = vote(0, 1, 1);
    DemoLeiosNotify.Vote bad = junk(0, 2);
    DemoLeiosNotify.Vote after = vote(0, 3, 1);
    LeiosVoteRelayFilter.Decision d = f.decide(List.of(before, bad, after));
    assertEquals(1, d.malformedAt());
    assertEquals(List.of(before), d.relay());
    assertEquals(1, f.malformedInWindow());
    // Nothing after the malformed vote was recorded: it is a fresh seat next time.
    assertEquals(List.of(after), f.relayable(List.of(after)));
  }

  @Test
  void aNonPointThatNeverReachesTheCheckKeepsThePeer() {
    LeiosVoteRelayFilter f = filter();
    // Out of the window: w47 drops it NotVotable before any unpack (#2536).
    LeiosVoteRelayFilter.Decision outside = f.decide(List.of(junk(100, 1)));
    assertEquals(LeiosVoteRelayFilter.NONE, outside.malformedAt());
    // Seat already relayed: w47's seen check answers AlreadyKnown before validation.
    f.relayable(List.of(vote(0, 4, 1)));
    LeiosVoteRelayFilter.Decision taken = f.decide(List.of(junk(0, 4)));
    assertEquals(LeiosVoteRelayFilter.NONE, taken.malformedAt());
    assertEquals(0, f.malformedInWindow());
    assertEquals(1, f.pointChecks(), "neither paid a point check");
  }

  @Test
  @Timeout(30)
  void theStoreTakesThePrefixThenThrows() {
    LeiosRelayStore store = new LeiosRelayStore();
    store.setVotable(
        Regression_w47_r4_per_seat_and_disconnect::votable,
        Regression_w47_r4_per_seat_and_disconnect::isPoint);
    List<DemoLeiosNotify.Vote> observed = new CopyOnWriteArrayList<>();
    store.setVoteObserver(observed::addAll);
    DemoLeiosNotify.Vote before = vote(0, 1, 1);
    DemoLeiosNotify.Vote bad = junk(0, 2);
    DemoLeiosNotify.Vote after = vote(0, 3, 1);
    LeiosVoteMalformedException ended =
        assertThrows(
            LeiosVoteMalformedException.class, () -> store.putVotes(List.of(before, bad, after)));
    assertEquals(2, ended.voterId());
    assertEquals(List.of(before), observed, "upstream took the votes before it, and no more");
    assertEquals(1, store.votesMalformedInWindow());
  }

  /** One standing-link follow over loopback; the votes the bean store's observer received. */
  private static List<DemoLeiosNotify.Vote> follow(
      List<List<DemoLeiosNotify.Vote>> batches, AtomicBoolean ended) throws Exception {
    LeiosRelayStore upstream = new LeiosRelayStore();
    LeiosRelayStore bean = new LeiosRelayStore();
    bean.setVotable(
        Regression_w47_r4_per_seat_and_disconnect::votable,
        Regression_w47_r4_per_seat_and_disconnect::isPoint);
    List<DemoLeiosNotify.Vote> observed = new CopyOnWriteArrayList<>();
    bean.setVoteObserver(observed::addAll);
    AtomicBoolean running = new AtomicBoolean(true);
    try (Muxes muxes = new Muxes()) {
      DemoLeiosNotifyServer.Source source = upstream.notificationSource();
      MuxChannel responder = muxes.server.responderChannel(DemoLeiosNotify.MINI_PROTOCOL_ID);
      Thread.ofVirtual()
          .start(() -> new DemoLeiosNotifyServer(responder, source).serve(running::get));
      for (List<DemoLeiosNotify.Vote> b : batches) {
        upstream.putVotes(b);
      }
      try {
        LeiosEbFollower.followInto(
            muxes.client.channel(DemoLeiosNotify.MINI_PROTOCOL_ID),
            muxes.client.channel(DemoLeiosFetch.MINI_PROTOCOL_ID),
            bean,
            batches.size());
      } catch (LeiosVoteMalformedException malformed) {
        ended.set(true);
      }
    } finally {
      running.set(false);
    }
    return observed;
  }

  @Test
  @Timeout(60)
  void anInWindowNonPointEndsTheStandingSession() throws Exception {
    AtomicBoolean ended = new AtomicBoolean();
    DemoLeiosNotify.Vote honest = vote(0, 1, 1);
    DemoLeiosNotify.Vote bad = junk(0, 2);
    List<DemoLeiosNotify.Vote> observed =
        follow(List.of(List.of(honest), List.of(bad), List.of(vote(0, 3, 1))), ended);
    assertTrue(ended.get(), "the follow ended on the malformed vote");
    assertEquals(List.of(honest), observed, "the third batch was never read");
  }

  @Test
  @Timeout(60)
  void honestVotesAndAnOutOfWindowNonPointKeepTheSession() throws Exception {
    AtomicBoolean ended = new AtomicBoolean();
    List<DemoLeiosNotify.Vote> sent =
        List.of(vote(0, 1, 1), junk(100, 2), vote(1, 2, 1), vote(0, 1, 2));
    List<List<DemoLeiosNotify.Vote>> batches = new ArrayList<>();
    for (DemoLeiosNotify.Vote v : sent) {
      batches.add(List.of(v));
    }
    List<DemoLeiosNotify.Vote> observed = follow(batches, ended);
    assertEquals(false, ended.get(), "no vote here ends the session");
    assertEquals(sent, observed, "every vote reached the tally");
  }

  /** A connected pair of muxes over a loopback TCP socket pair. */
  private static final class Muxes implements AutoCloseable {
    final Mux client;
    final Mux server;
    private final ServerSocket listener;
    private final Socket clientSocket;
    private final Socket serverSocket;

    Muxes() throws IOException {
      listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
      clientSocket = new Socket(listener.getInetAddress(), listener.getLocalPort());
      serverSocket = listener.accept();
      client =
          new Mux(new StreamBearer(clientSocket.getInputStream(), clientSocket.getOutputStream()));
      server =
          new Mux(new StreamBearer(serverSocket.getInputStream(), serverSocket.getOutputStream()));
      client.start();
      server.start();
    }

    @Override
    public void close() throws IOException {
      client.close();
      server.close();
      clientSocket.close();
      serverSocket.close();
      listener.close();
    }
  }
}
