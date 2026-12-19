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

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

/**
 * Which of a peer's votes {@link LeiosRelayStore} forwards downstream: the rc-2026w47 rule (see
 * {@link LeiosVotable}) that a vote is relayed only while its point is votable, and, per seat, only
 * the first one whose signature decodes (owner, 2026-11-22: "per seat, first valid wins").
 *
 * <p><b>One vote per (point, seat).</b> Upstream keys "already seen" by the voter's seat ({@code
 * seenIn}, {@code Ord LeiosVote} on {@code (announcingRbHash, voterId)}, {@code
 * LeiosDemoTypes.hs:1372-1375} at d91b35575) and records a seat only after the signature verified.
 * Bean relays before the tally verifies, so it records the FIRST vote for a seat whose signature is
 * a G1 point, refuses any other signature for that seat ({@link #seatTaken()}), and lets the tally
 * free the seat once: when it proves the relayed vote's signature invalid ({@link #provenInvalid}),
 * ONE more vote for that seat may be relayed; and a vote the tally fully verified and counted is
 * relayed even when a forgery holds its seat ({@link #provenValid}). A seat is therefore relayed at
 * most {@link #MAX_RELAYS_PER_SEAT_TOTAL} times per point, however many signatures a peer invents.
 *
 * <p><b>No re-relay after eviction.</b> A point's seats are dropped only once the point has left
 * the window; a vote for a dropped point is refused by the window check first, so forgetting it
 * cannot let a later copy through (the property the upstream storm lacked).
 *
 * <p><b>Malformed in the window ends the session.</b> A vote that would be relayed (votable, seat
 * free) and whose 48 flagged bytes are not a G1 point in the subgroup is upstream's {@code
 * MalformedSignature}: w47 disconnects the peer ({@code disconnectsPeer}, {@code
 * LeiosVoteState.hs:78-79}; {@code throwIO LeiosNotifyMalformedVote}, {@code NodeToNode.hs:745-751}
 * at d91b35575), and w46 never gets that far because its decoder unpacks the point and fails the
 * message ({@code decodeFixedSized}, {@code LeiosDemoTypes.hs:1362} at e65115275). {@link
 * #relayable} reports the first such vote and the store throws {@link LeiosVoteMalformedException}.
 * A malformed vote that is not votable, or whose seat is already taken, never reaches the check
 * and keeps the peer, as in w47 (the window and seen checks come before validation; #2536:
 * "garbage outside the window is dropped while garbage inside it disconnects").
 *
 * <p><b>Bounds.</b> At most {@link #MAX_POINTS} points (pruned once out of the window; the oldest
 * evicted only if the predicate keeps more votable, never under the chain window) and {@link
 * #MAX_SEATS_PER_POINT} seats per point (past that a new seat is refused, {@link #full()}).
 *
 * <p><b>Re-entry.</b> A point pruned after leaving the window can come back by a fork switch back;
 * its seats are then relayed once more (a w47 receiver answers {@code AlreadyKnown}).
 *
 * <p>Thread-safe. The votable predicate is called under this filter's monitor; it must not call
 * back into the store (the chain window takes only the ChainDb monitor, and nothing holding that
 * calls {@code putVotes}). The point check runs outside it.
 */
final class LeiosVoteRelayFilter {

  /** Held points: four windows, so honest pruning never reaches the forced eviction. */
  static final int MAX_POINTS = 4 * LeiosVotable.LEIOS_VOTE_WINDOW;

  /** Seats held per point, over four times magic-164's 900 seats. */
  static final int MAX_SEATS_PER_POINT = 4096;

  /** Relays per (point, seat): the first valid one, and one more after the tally disproves it. */
  static final int MAX_RELAYS_PER_SEAT = 2;

  /**
   * All relays a seat can make per point: {@link #MAX_RELAYS_PER_SEAT}, plus the one vote the tally
   * fully verified and accepted ({@link #provenValid}), at most once per seat.
   */
  static final int MAX_RELAYS_PER_SEAT_TOTAL = MAX_RELAYS_PER_SEAT + 1;

  /** No in-window malformed vote in the batch: {@link Decision#malformedAt()}. */
  static final int NONE = -1;

  private final LeiosVotable votable;

  /**
   * Whether a signature decodes as a G1 point in the subgroup (production: {@code
   * BlsVote::isSignaturePoint}). Called OUTSIDE the monitor, and only for a vote that would
   * otherwise be relayed, so a non-votable or repeated vote never pays the unpack (#2536).
   */
  private final Predicate<byte[]> signaturePoint;

  /** What was relayed for one seat of one point. Guarded by the filter's monitor. */
  private static final class Seat {
    byte[] signature;
    int relays;
    boolean disproven;
    boolean acceptedRelayed;

    Seat(byte[] signature) {
      this.signature = signature;
      this.relays = 1;
    }
  }

  /** Seats relayed, per point, in first-seen point order. Guarded by {@code this}. */
  private final LinkedHashMap<ByteBuffer, Map<Integer, Seat>> relayed = new LinkedHashMap<>();

  private final AtomicLong notVotable = new AtomicLong();
  private final AtomicLong malformed = new AtomicLong();
  private final AtomicLong malformedInWindow = new AtomicLong();
  private final AtomicLong duplicates = new AtomicLong();
  private final AtomicLong seatTaken = new AtomicLong();
  private final AtomicLong reopened = new AtomicLong();
  private final AtomicLong relayedThenDisproven = new AtomicLong();
  private final AtomicLong acceptedRelays = new AtomicLong();
  private final AtomicLong full = new AtomicLong();
  private final AtomicLong pointsEvicted = new AtomicLong();
  private final AtomicLong pointChecks = new AtomicLong();

  /** A filter that checks the signature's wire shape only (tests, tools without a BLS backend). */
  LeiosVoteRelayFilter(LeiosVotable votable) {
    this(votable, sig -> true);
  }

  LeiosVoteRelayFilter(LeiosVotable votable, Predicate<byte[]> signaturePoint) {
    this.votable = java.util.Objects.requireNonNull(votable, "votable");
    this.signaturePoint = java.util.Objects.requireNonNull(signaturePoint, "signaturePoint");
  }

  /**
   * What to do with a batch: the votes to relay, in order, and the index of the first vote that
   * ends the session ({@link #NONE} when none does). Votes at and after {@code malformedAt} are
   * neither relayed nor recorded, as upstream stops at the vote it disconnects on.
   */
  record Decision(List<DemoLeiosNotify.Vote> relay, int malformedAt) {}

  /** The votes of {@code batch} to relay ({@link #decide}), for callers that never disconnect. */
  List<DemoLeiosNotify.Vote> relayable(List<DemoLeiosNotify.Vote> batch) {
    return decide(batch).relay();
  }

  /**
   * Decide a batch in three steps, upstream's order ({@code addVote}: window, then seen, then
   * validation, which unpacks the signature first): under the monitor, the shape, window, seat and
   * capacity checks pick the candidates (one per (point, seat) in the batch); outside it, each
   * candidate's signature is checked to be a G1 point, stopping at the first that is not; under
   * the monitor again the candidates before it are recorded, re-checking their seat, so two
   * threads racing on one seat relay one vote. Returns the caller's own list when every vote is
   * relayed.
   */
  Decision decide(List<DemoLeiosNotify.Vote> batch) {
    int n = batch.size();
    boolean[] candidate = new boolean[n];
    int candidates = 0;
    // Per (point, seat), the first candidate in the batch; a later one is a duplicate (same
    // signature) or a taken seat (another), and pays no point check.
    Map<SeatKey, byte[]> inBatch = n > 1 ? new HashMap<>() : null;
    synchronized (this) {
      for (int i = 0; i < n; i++) {
        DemoLeiosNotify.Vote vote = batch.get(i);
        candidate[i] = isCandidate(vote);
        if (candidate[i] && inBatch != null) {
          byte[] first = inBatch.putIfAbsent(SeatKey.of(vote), vote.signature());
          if (first != null) {
            (Arrays.equals(first, vote.signature()) ? duplicates : seatTaken).incrementAndGet();
            candidate[i] = false;
          }
        }
        candidates += candidate[i] ? 1 : 0;
      }
    }
    int malformedAt = NONE;
    for (int i = 0; i < n && candidates > 0; i++) {
      if (candidate[i]) {
        pointChecks.incrementAndGet();
        if (!signaturePoint.test(batch.get(i).signature())) {
          malformed.incrementAndGet();
          malformedInWindow.incrementAndGet();
          malformedAt = i;
          break;
        }
      }
    }
    int end = malformedAt == NONE ? n : malformedAt;
    int relayedCount = 0;
    synchronized (this) {
      for (int i = 0; i < end; i++) {
        if (candidate[i] && !record(batch.get(i))) {
          candidate[i] = false;
        }
        relayedCount += candidate[i] ? 1 : 0;
      }
    }
    if (relayedCount == n) {
      return new Decision(batch, NONE);
    }
    List<DemoLeiosNotify.Vote> out = new ArrayList<>(relayedCount);
    for (int i = 0; i < end; i++) {
      if (candidate[i]) {
        out.add(batch.get(i));
      }
    }
    return new Decision(List.copyOf(out), malformedAt);
  }

  /** A seat of a point, for the in-batch first-wins map. */
  private record SeatKey(ByteBuffer point, int seat) {
    static SeatKey of(DemoLeiosNotify.Vote vote) {
      return new SeatKey(ByteBuffer.wrap(vote.rbHash()), vote.voterId());
    }
  }

  /** The checks short of the point check; counts a refusal. Caller holds the monitor. */
  private boolean isCandidate(DemoLeiosNotify.Vote vote) {
    if (!compressedSignature(vote)) {
      malformed.incrementAndGet();
      return false;
    }
    if (vote.rbHash() == null || !votable.votable(vote.rbHash())) {
      notVotable.incrementAndGet();
      return false;
    }
    Map<Integer, Seat> seats = relayed.get(ByteBuffer.wrap(vote.rbHash()));
    Seat seat = seats == null ? null : seats.get(vote.voterId());
    if (seat != null) {
      return admitsAnother(seat, vote);
    }
    if (seats != null && seats.size() >= MAX_SEATS_PER_POINT) {
      full.incrementAndGet();
      return false;
    }
    return true;
  }

  /**
   * Whether a held seat takes {@code vote}: never its own signature again (a duplicate), and
   * another signature only once the tally disproved the relayed one, within {@link
   * #MAX_RELAYS_PER_SEAT}. Counts a refusal. Caller holds the monitor.
   */
  private boolean admitsAnother(Seat seat, DemoLeiosNotify.Vote vote) {
    if (Arrays.equals(seat.signature, vote.signature())) {
      duplicates.incrementAndGet();
      return false;
    }
    if (seat.acceptedRelayed || !seat.disproven || seat.relays >= MAX_RELAYS_PER_SEAT) {
      seatTaken.incrementAndGet();
      return false;
    }
    return true;
  }

  /**
   * Record a candidate that passed the point check; {@code false} (counted) when a concurrent
   * batch took its seat, or filled its point, in between. Caller holds the monitor.
   */
  private boolean record(DemoLeiosNotify.Vote vote) {
    ByteBuffer point = ByteBuffer.wrap(vote.rbHash());
    Map<Integer, Seat> seats = relayed.get(point);
    if (seats == null) {
      seats = new HashMap<>();
      makeRoomForAPoint();
      relayed.put(ByteBuffer.wrap(vote.rbHash().clone()), seats);
    }
    Seat seat = seats.get(vote.voterId());
    if (seat == null) {
      if (seats.size() >= MAX_SEATS_PER_POINT) {
        full.incrementAndGet();
        return false;
      }
      seats.put(vote.voterId(), new Seat(vote.signature().clone()));
      return true;
    }
    if (!admitsAnother(seat, vote)) {
      return false;
    }
    seat.signature = vote.signature().clone();
    seat.relays++;
    seat.disproven = false;
    reopened.incrementAndGet();
    return true;
  }

  /**
   * The tally proved this vote's signature invalid for its seat. If it is the vote relayed for
   * that seat, the seat may take ONE more vote (within {@link #MAX_RELAYS_PER_SEAT}); any other
   * vote is ignored, so a peer cannot free a seat by sending junk the tally rejects. A relayed
   * vote disproven here is counted once ({@link #relayedThenDisproven()}): it went downstream, and
   * an rc-2026w49 receiver disconnects on it.
   */
  synchronized void provenInvalid(byte[] rbHash, int voterId, byte[] signature) {
    provenInvalidLocked(rbHash, voterId, signature);
  }

  /**
   * The tally fully verified {@code vote} and counted it (owner, 2026-11-22, "relay tally-accepted
   * votes too"): if its seat already relayed ANOTHER signature (a forgery that won the race), this
   * vote is relayed as well, once per seat. Returns whether the caller must publish it. The window
   * is checked again (the verdict comes after the relay decision). Bounded by {@link
   * #MAX_RELAYS_PER_SEAT_TOTAL}: the tally accepts one vote per seat, and the flag makes it one
   * even across a committee change.
   */
  synchronized boolean provenValid(DemoLeiosNotify.Vote vote) {
    if (vote == null || vote.rbHash() == null || vote.signature() == null) {
      return false;
    }
    Map<Integer, Seat> seats = relayed.get(ByteBuffer.wrap(vote.rbHash()));
    Seat seat = seats == null ? null : seats.get(vote.voterId());
    if (seat == null || seat.acceptedRelayed) {
      return false; // the relay never held the seat, or the accepted relay already happened
    }
    if (Arrays.equals(seat.signature, vote.signature())) {
      seat.acceptedRelayed = true; // the relayed vote IS the counted one: the seat is settled
      return false;
    }
    if (!votable.votable(vote.rbHash())) {
      return false; // the point left the window since the relay decision
    }
    seat.acceptedRelayed = true;
    seat.signature = vote.signature().clone(); // later copies of it are duplicates
    seat.disproven = false;
    seat.relays++;
    acceptedRelays.incrementAndGet();
    return true;
  }

  private void provenInvalidLocked(byte[] rbHash, int voterId, byte[] signature) {
    if (rbHash == null || signature == null) {
      return;
    }
    Map<Integer, Seat> seats = relayed.get(ByteBuffer.wrap(rbHash));
    Seat seat = seats == null ? null : seats.get(voterId);
    if (seat != null && !seat.acceptedRelayed && Arrays.equals(seat.signature, signature)) {
      if (!seat.disproven) {
        relayedThenDisproven.incrementAndGet(); // once per relayed signature, not per verdict
      }
      seat.disproven = true; // an accepted vote is never disproven: the tally counted it
    }
  }

  /**
   * rc-2026w47's decoder check, short of unpacking the point ({@code mkLeiosSignatureBytes},
   * ouroboros-consensus #2536, {@code LeiosDemoTypes.hs} at d91b35575): 48 bytes with the
   * compression flag (the top bit of the first byte) set. A w47 peer fails the DECODE of any other
   * signature and disconnects the sender, and a w46 peer fails it too (it unpacks the full point),
   * so relaying one would cost bean that link. Bean's own decoder checks the length only.
   */
  private static boolean compressedSignature(DemoLeiosNotify.Vote vote) {
    byte[] sig = vote == null ? null : vote.signature();
    return sig != null && sig.length == 48 && (sig[0] & 0x80) != 0;
  }

  /** Prune points that left the window; evict the oldest only past {@link #MAX_POINTS}. */
  private void makeRoomForAPoint() {
    if (relayed.size() < LeiosVotable.LEIOS_VOTE_WINDOW) {
      return; // fewer points than one window: nothing can be stale enough to matter yet
    }
    relayed.keySet().removeIf(p -> !votable.votable(p.array()));
    Iterator<Map.Entry<ByteBuffer, Map<Integer, Seat>>> oldest = relayed.entrySet().iterator();
    while (relayed.size() >= MAX_POINTS && oldest.hasNext()) {
      oldest.next();
      oldest.remove();
      pointsEvicted.incrementAndGet();
    }
  }

  /** Votes not relayed because their point was not votable (upstream {@code NotVotable}). */
  long notVotable() {
    return notVotable.get();
  }

  /** Point checks run (each a blst uncompress + subgroup check in production). */
  long pointChecks() {
    return pointChecks.get();
  }

  /**
   * Votes not relayed because the signature is not 48 bytes with the compression flag set, or
   * does not decode as a G1 point in the subgroup.
   */
  long malformed() {
    return malformed.get();
  }

  /** Votes not relayed because the same vote was already relayed while its point was votable. */
  long duplicates() {
    return duplicates.get();
  }

  /** In-window votes with a non-point signature: each ended its peer's session. */
  long malformedInWindow() {
    return malformedInWindow.get();
  }

  /** Votes not relayed because their seat already had a relayed, not disproven, vote. */
  long seatTaken() {
    return seatTaken.get();
  }

  /** Seats that relayed a second vote after the tally disproved the first. */
  long reopened() {
    return reopened.get();
  }

  /**
   * Votes this filter relayed whose signature the tally later proved invalid ({@link
   * #provenInvalid} naming the seat's relayed signature), counted once per relayed vote. Unlike
   * {@link #reopened()}, which counts only the seats a second vote then took, every such vote is
   * counted: each went downstream, and rc-2026w49 ends the session of a peer that sends one ({@code
   * VoteInvalid} → {@code ExnLeiosInvalidVote}). Counting only; nothing is dropped.
   */
  long relayedThenDisproven() {
    return relayedThenDisproven.get();
  }

  /** Tally-accepted votes relayed for a seat a forgery had taken ({@link #provenValid}). */
  long acceptedRelays() {
    return acceptedRelays.get();
  }

  /** Votes not relayed because their point already held {@link #MAX_SEATS_PER_POINT} seats. */
  long full() {
    return full.get();
  }

  /** Votable points evicted past {@link #MAX_POINTS} (never under the chain window). */
  long pointsEvicted() {
    return pointsEvicted.get();
  }

  /** Points currently held (tests). */
  synchronized int heldPoints() {
    return relayed.size();
  }

  /** Status-line fragment. */
  String status() {
    return "vote-relay: not-votable="
        + notVotable.get()
        + " malformed="
        + malformed.get()
        + " malformed-in-window="
        + malformedInWindow.get()
        + " dup="
        + duplicates.get()
        + " seat-taken="
        + seatTaken.get()
        + " reopened="
        + reopened.get()
        + " relayed-disproven="
        + relayedThenDisproven.get()
        + " accepted-relayed="
        + acceptedRelays.get()
        + " full="
        + full.get()
        + " point-checks="
        + pointChecks.get()
        + " evicted="
        + pointsEvicted.get();
  }
}
