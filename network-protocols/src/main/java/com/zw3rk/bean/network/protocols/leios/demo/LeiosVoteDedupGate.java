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

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A bounded seen-set in front of {@link LeiosRelayStore#putVotes} — the mandatory companion of
 * multi-peer offer intake ({@link LeiosOfferIntake}).
 *
 * <p><b>Why this is not an optimization.</b> Today votes reach the store from exactly ONE
 * connection ({@code LeiosEbFollower.followIntoImpl}), and every {@code putVotes} batch is
 * re-broadcast to EVERY downstream subscriber of that store and re-entered into the producer's
 * tally. The moment bean subscribes to the notify stream of all ~13 ring peers, the SAME network
 * vote arrives up to 13 times — each arrival would republish it to every subscriber and re-run the
 * BLS verification work behind the tally. The tally itself dedups by seat, so the damage would not
 * be a wrong count; it would be a ~13× amplification of the vote fan-out on precisely the link
 * budget the participation fix is trying to buy back.
 *
 * <p>Keyed exactly like {@code LeiosVoteBuffer.voteKey} — {@code (rbHash, voterId, signature)} — so
 * the two dedup surfaces cannot disagree about what "the same vote" means. Bounded and
 * insertion-ordered: the oldest key is evicted first, which matches the traffic (a vote is only
 * useful inside its four-slot window, so a key that has aged out of the set can never gate a live
 * vote).
 *
 * <p><b>Not the relay bound.</b> An evicted key is admitted again: once more distinct votes
 * circulate than the gate holds (the rc-2026w47 vote storm), old votes come back through it. That
 * is safe only because {@link LeiosRelayStore#setVotable} decides what is relayed: a re-admitted
 * vote reaches the tally (which dedups by seat before any signature work) but goes downstream only
 * if its point is still votable and it was not relayed before.
 *
 * <p>{@link #DISABLED} is the default everywhere: {@link #admit} returns the caller's own list
 * object, so a call site that has no gate wired behaves byte-for-byte as it did before this class
 * existed.
 */
public final class LeiosVoteDedupGate {

  /** Keys retained by default — comfortably over one vote window's traffic on magic-164. */
  public static final int DEFAULT_CAPACITY = 8192;

  /**
   * The pass-through gate: never filters, never counts, returns the caller's list unchanged. Wired
   * wherever multi-peer intake is not armed, so the single-link behaviour is exactly today's.
   */
  public static final LeiosVoteDedupGate DISABLED = new LeiosVoteDedupGate(0);

  private final int capacity;
  // PERF-BYTES-R2-03: binary keys — no per-vote hex formatting or string concatenation.
  private final LinkedHashSet<LeiosVoteBuffer.VoteKey> seen = new LinkedHashSet<>();
  private final AtomicLong receivedCount = new AtomicLong();
  private final AtomicLong duplicateCount = new AtomicLong();

  /** {@code capacity <= 0} builds the pass-through gate ({@link #DISABLED}). */
  public LeiosVoteDedupGate(int capacity) {
    this.capacity = Math.max(0, capacity);
  }

  /** Whether this gate filters at all. */
  public boolean enabled() {
    return capacity > 0;
  }

  /**
   * The votes of {@code batch} that have not been seen before, in order.
   *
   * <p>Returns the CALLER'S OWN list object when nothing was filtered — identity, not just equality
   * — so a disabled gate (and an all-new batch) costs the deposit path nothing and cannot change
   * what reaches the store. An all-duplicate batch returns an empty list; the caller drops it
   * rather than republishing it.
   */
  public List<DemoLeiosNotify.Vote> admit(List<DemoLeiosNotify.Vote> batch) {
    if (!enabled() || batch == null || batch.isEmpty()) {
      return batch;
    }
    receivedCount.addAndGet(batch.size());
    List<DemoLeiosNotify.Vote> fresh = null; // stays null while nothing has been filtered
    synchronized (seen) {
      for (int i = 0; i < batch.size(); i++) {
        DemoLeiosNotify.Vote vote = batch.get(i);
        // R3-S3-015: probe without cloning — promote to an owning key only for a new vote.
        LeiosVoteBuffer.VoteKey candidate =
            vote == null ? null : LeiosVoteBuffer.VoteKey.probe(vote);
        boolean duplicate = candidate == null || seen.contains(candidate);
        if (!duplicate) {
          candidate.ownBytes();
          duplicate = !seen.add(candidate);
        }
        if (duplicate) {
          duplicateCount.incrementAndGet();
          if (fresh == null) {
            fresh = new ArrayList<>(batch.subList(0, i)); // everything up to here was new
          }
          continue;
        }
        evictOldestBeyondCapacity();
        if (fresh != null) {
          fresh.add(vote);
        }
      }
    }
    return fresh == null ? batch : List.copyOf(fresh);
  }

  /** Drop-oldest so the set stays inside its budget; called with {@code seen} held. */
  private void evictOldestBeyondCapacity() {
    while (seen.size() > capacity) {
      var oldest = seen.iterator();
      oldest.next();
      oldest.remove();
    }
  }

  /** Votes offered to the gate (tests/ops). */
  public long received() {
    return receivedCount.get();
  }

  /** Votes the gate refused as already-seen — the amplification this class prevents (tests/ops). */
  public long duplicates() {
    return duplicateCount.get();
  }

  /** Status-line fragment. */
  public String status() {
    return "vote-dedup: seen=" + receivedCount.get() + " dropped=" + duplicateCount.get();
  }
}
