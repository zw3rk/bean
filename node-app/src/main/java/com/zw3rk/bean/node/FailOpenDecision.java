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
package com.zw3rk.bean.node;

import java.util.Set;

/**
 * #77 follow-path fail-open — the <b>pure, side-effect-free</b> decision at the heart of the
 * durability fix. Given the set of distinct peers that have rejected one header hash on the follow
 * path, the configured seed/bootstrap peers, and a quorum threshold, decide whether that reject is
 * an <em>adversary</em> to ban (as today) or a likely <em>bean bug</em> to fail open on.
 *
 * <h2>Why fail open at all</h2>
 *
 * <p>A single follow-path header-validation false-reject bans the peer that served that header
 * ({@link MultiPeerFollower}, the {@code fragment.extend()==false} → {@code registry.ban} path).
 * When the rejected header is <em>canonical</em> — every peer, including the configured bootstrap
 * seed, serves it — banning them all leaves the node with no peers ahead of its tip and it wedges
 * (a self-inflicted "no fresh peers / all caught up to us" stall). Two real bean bugs (a σ
 * leadership under-count and a resume-time nonce fast-forward) each triggered this outage; the
 * fatal amplifier was the ban-all behaviour itself.
 *
 * <h2>The rule (and why it is safe)</h2>
 *
 * <p>When {@code N} <em>distinct</em> peers — <b>including the operator-configured seed</b> — all
 * serve the SAME header bean's follow path rejects, that is overwhelmingly a bean bug, not {@code
 * N} independent adversaries. So this classifier returns {@link Action#FAIL_OPEN} when EITHER:
 *
 * <ul>
 *   <li>a configured <b>seed</b> peer is among the rejectors — the strongest signal, since the seed
 *       is the operator's trust anchor: if bean rejects a header its own seed serves, it is almost
 *       certainly bean's bug, and the seed must <em>never</em> be permanently banned (banning it is
 *       exactly what removed the last peer ahead and wedged the node); or
 *   <li>the distinct-rejector set reaches the {@code quorum} (default {@link #DEFAULT_QUORUM}) — a
 *       strong "many honest peers agree" signal for the seedless case.
 * </ul>
 *
 * <p>Otherwise ({@link Action#BAN}) the reject is treated as a genuine single/sub-quorum adversary
 * and the peer is banned exactly as before. <b>This does not weaken validation:</b> failing open
 * means only "do not ban + do not wedge + alert"; the caller never <em>adopts</em> the unvalidated
 * header, so the ledger stays byte-correct. The safety invariant — a single (or sub-quorum) bad
 * peer is still rejected/banned — holds as long as {@code quorum ≥ 2} (see {@link
 * MultiPeerFollower}, which clamps the {@code -D} override to that floor).
 */
public final class FailOpenDecision {

  /**
   * Default distinct-peer quorum for the seedless path (a strong "many honest peers agree" signal).
   * Overridable via {@code -Dcardano.bean.follow.failopen.quorum=N} (clamped to ≥ 2 by {@link
   * MultiPeerFollower} so a misconfiguration can never disable adversary banning).
   */
  public static final int DEFAULT_QUORUM = 3;

  /** What to do with a peer whose follow-path header extend failed. */
  public enum Action {
    /** Genuine single/sub-quorum adversary: ban the peer (unchanged behaviour). */
    BAN,
    /** Likely a bean bug (quorum and/or seed agree): do NOT ban, do NOT wedge, alert loudly. */
    FAIL_OPEN
  }

  /**
   * The decision plus the inputs that drove it (for a precise, attributable alert).
   *
   * @param action ban vs fail-open
   * @param distinctRejectors how many distinct peers have rejected this header hash
   * @param seedRejected whether a configured seed peer is among the rejectors
   * @param quorum the threshold that was applied
   */
  public record Result(Action action, int distinctRejectors, boolean seedRejected, int quorum) {
    public boolean failOpen() {
      return action == Action.FAIL_OPEN;
    }

    public boolean ban() {
      return action == Action.BAN;
    }
  }

  private FailOpenDecision() {}

  /**
   * Classify a follow-path header reject. Pure: depends only on its arguments and allocates nothing
   * observable.
   *
   * @param rejectingPeers the distinct peers that have rejected this exact header hash (including
   *     the one that just did) — an adversary count of one is the common case
   * @param seedPeers the configured {@code --peers} seed/bootstrap peers (the trust anchors)
   * @param quorum the distinct-rejector threshold for the seedless fail-open path
   */
  public static Result classify(Set<String> rejectingPeers, Set<String> seedPeers, int quorum) {
    boolean seedRejected = false;
    for (String p : rejectingPeers) {
      if (seedPeers.contains(p)) {
        seedRejected = true;
        break;
      }
    }
    int distinct = rejectingPeers.size();
    boolean failOpen = seedRejected || distinct >= quorum;
    return new Result(failOpen ? Action.FAIL_OPEN : Action.BAN, distinct, seedRejected, quorum);
  }
}
