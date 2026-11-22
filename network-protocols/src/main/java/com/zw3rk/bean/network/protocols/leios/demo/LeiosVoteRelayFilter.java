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
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

/**
 * Which of a peer's votes {@link LeiosRelayStore} forwards downstream: the rc-2026w47 rule (see
 * {@link LeiosVotable}) that a vote is relayed only while its point is votable, and only once while
 * it is.
 *
 * <p><b>No re-relay after eviction.</b> The set of votes already relayed is kept PER POINT, and a
 * point's set is dropped only once the point has left the window. A vote for a dropped point is
 * refused by the window check before the set is consulted, so forgetting it cannot let a later copy
 * through. That is the property the upstream storm lacked (its 128-point first-seen bound forgot
 * points that were still in circulation) and that {@link LeiosVoteDedupGate}'s 8192-key
 * insertion-ordered bound lacks too.
 *
 * <p><b>Bounds.</b> At most {@link #MAX_POINTS} points are held: a new point first prunes every
 * held point that is no longer votable, and only when the predicate still calls more than that
 * many votable (never for the chain window, which names at most {@link
 * LeiosVotable#LEIOS_VOTE_WINDOW}) is the oldest evicted, counted in {@link #pointsEvicted()}. A
 * point holds at most {@link #MAX_VOTES_PER_POINT} distinct votes; past that a new vote for it is
 * not relayed ({@link #full()}) rather than evicting one already relayed. Honest traffic is one
 * vote per seat (BLS signatures are deterministic over {@code 0x5820‖rbHash}), and magic-164 seats
 * 900.
 *
 * <p><b>Re-entry.</b> A point pruned after leaving the window can come back into it by a fork
 * switch back; its votes are then relayed once more. Bounded (one extra relay per re-entry) and
 * no storm: a w47 receiver still holds the point and answers {@code AlreadyKnown}.
 *
 * <p><b>Decodes, not verifies.</b> A relayed vote's signature is checked to DECODE as upstream
 * decodes it: the compression flag ({@link #compressedSignature}, w47's decoder) and, through the
 * injected point check, a G1 point in the subgroup (w46's decoder, and w47's {@code
 * MalformedSignature}, on which a w47 peer disconnects the sender). It is not verified against a
 * key here; the tally does that after the relay, as before. Relaying a validly-encoded vote whose
 * signature does not verify costs bean nothing with either pin (w47: {@code InvalidSignature},
 * peer kept).
 *
 * <p>Thread-safe. The votable predicate is called under this filter's monitor; it must not call
 * back into the store (the chain window takes only the ChainDb monitor, and nothing holding that
 * calls {@code putVotes}). The point check runs outside it.
 */
final class LeiosVoteRelayFilter {

  /** Held points: four windows, so honest pruning never reaches the forced eviction. */
  static final int MAX_POINTS = 4 * LeiosVotable.LEIOS_VOTE_WINDOW;

  /** Distinct votes relayed per point, over four times magic-164's 900 seats. */
  static final int MAX_VOTES_PER_POINT = 4096;

  private final LeiosVotable votable;

  /**
   * Whether a signature decodes as a G1 point in the subgroup (production: {@code
   * BlsVote::isSignaturePoint}). Called OUTSIDE the monitor, and only for a vote that would
   * otherwise be relayed, so a non-votable or repeated vote never pays the unpack (#2536).
   */
  private final Predicate<byte[]> signaturePoint;

  /** Votes relayed, per point, in first-seen point order. Guarded by {@code this}. */
  private final LinkedHashMap<ByteBuffer, Set<LeiosVoteBuffer.VoteKey>> relayed =
      new LinkedHashMap<>();

  private final AtomicLong notVotable = new AtomicLong();
  private final AtomicLong malformed = new AtomicLong();
  private final AtomicLong duplicates = new AtomicLong();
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
   * The votes of {@code batch} to relay, in order: well-formed, votable, and not relayed before.
   * Returns the caller's own list when every vote qualifies, so a fully fresh batch is published
   * unchanged.
   *
   * <p>Three steps, upstream's order ({@code addVote}: window, then seen, then validation, which
   * unpacks the signature first): under the monitor, the shape, window, duplicate and capacity
   * checks pick the candidates; outside it, each candidate's signature is checked to be a G1
   * point (the unpack must not serialise every intake thread); under the monitor again the
   * survivors are recorded. Two threads holding the same new vote may both check it; only the
   * first records it, the other counts a duplicate (upstream's "one redundant verification per
   * concurrently-received duplicate").
   */
  List<DemoLeiosNotify.Vote> relayable(List<DemoLeiosNotify.Vote> batch) {
    int n = batch.size();
    boolean[] candidate = new boolean[n];
    int candidates = 0;
    // A batch may hold the same new vote more than once: only its first copy is a candidate, so a
    // repeat inside one batch pays no point check either.
    Set<LeiosVoteBuffer.VoteKey> inBatch = n > 1 ? new HashSet<>() : null;
    synchronized (this) {
      for (int i = 0; i < n; i++) {
        DemoLeiosNotify.Vote vote = batch.get(i);
        candidate[i] = isCandidate(vote);
        if (candidate[i] && inBatch != null && !inBatch.add(LeiosVoteBuffer.VoteKey.probe(vote))) {
          duplicates.incrementAndGet();
          candidate[i] = false;
        }
        candidates += candidate[i] ? 1 : 0;
      }
    }
    for (int i = 0; i < n && candidates > 0; i++) {
      if (candidate[i]) {
        pointChecks.incrementAndGet();
        if (!signaturePoint.test(batch.get(i).signature())) {
          malformed.incrementAndGet();
          candidate[i] = false;
          candidates--;
        }
      }
    }
    if (candidates > 0) {
      synchronized (this) {
        for (int i = 0; i < n; i++) {
          if (candidate[i] && !record(batch.get(i))) {
            candidate[i] = false;
            candidates--;
          }
        }
      }
    }
    if (candidates == n) {
      return batch;
    }
    List<DemoLeiosNotify.Vote> out = new ArrayList<>(candidates);
    for (int i = 0; i < n; i++) {
      if (candidate[i]) {
        out.add(batch.get(i));
      }
    }
    return List.copyOf(out);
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
    Set<LeiosVoteBuffer.VoteKey> votes = relayed.get(ByteBuffer.wrap(vote.rbHash()));
    if (votes != null && votes.contains(LeiosVoteBuffer.VoteKey.probe(vote))) {
      duplicates.incrementAndGet();
      return false;
    }
    if (votes != null && votes.size() >= MAX_VOTES_PER_POINT) {
      full.incrementAndGet();
      return false;
    }
    return true;
  }

  /**
   * Record a candidate that passed the point check; {@code false} (counted) when a concurrent
   * batch recorded the same vote, or filled its point, in between. Caller holds the monitor.
   */
  private boolean record(DemoLeiosNotify.Vote vote) {
    ByteBuffer point = ByteBuffer.wrap(vote.rbHash());
    Set<LeiosVoteBuffer.VoteKey> votes = relayed.get(point);
    LeiosVoteBuffer.VoteKey probe = LeiosVoteBuffer.VoteKey.probe(vote);
    if (votes != null && votes.contains(probe)) {
      duplicates.incrementAndGet();
      return false;
    }
    if (votes == null) {
      votes = new HashSet<>();
      makeRoomForAPoint();
      relayed.put(ByteBuffer.wrap(vote.rbHash().clone()), votes);
    } else if (votes.size() >= MAX_VOTES_PER_POINT) {
      full.incrementAndGet();
      return false;
    }
    probe.ownBytes();
    votes.add(probe);
    return true;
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
    Iterator<Map.Entry<ByteBuffer, Set<LeiosVoteBuffer.VoteKey>>> oldest =
        relayed.entrySet().iterator();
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

  /** Votes not relayed because their point already held {@link #MAX_VOTES_PER_POINT}. */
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
        + " dup="
        + duplicates.get()
        + " full="
        + full.get()
        + " point-checks="
        + pointChecks.get()
        + " evicted="
        + pointsEvicted.get();
  }
}
