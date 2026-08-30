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
package com.zw3rk.bean.node.leios;

/**
 * Observability-only accounting seam of the {@link LeiosProducerService} vote path — the events
 * the per-announced-EB {@link LeiosVoteLedger} consumes. Every method is a no-op by default so the
 * service is inert without accounting; implementations must be cheap and must never throw (they
 * are invoked from the follow/adoption threads and the vote pulse). This seam <b>never</b> feeds
 * back into voting decisions — it is the one allowed touch of the vote path for the ledger.
 */
public interface LeiosVoteAccounting {

  /** An announcing RB was observed (a fresh per-RB voting context was created). */
  default void onAnnouncement(byte[] rbHash, byte[] ebHash, long announceSlot) {}

  /** One of bean's committee seats cast its vote for {@code rbHash}. */
  default void onVoteCast(byte[] rbHash, int seat) {}

  /** A peer vote arrived for an announcing RB bean never observed (the follow gap). */
  default void onUnknownRbVote(byte[] rbHash) {}

  /**
   * The sweep classified a missed window ONCE at deadline passage — {@code serviceReason} is the
   * per-gate label (tip-not-announcer / no-closure / window-missed / no-local-seat /
   * expired-backlog). Fired before the same tick's {@link #onSlot}, so the label is available
   * when the ledger finalizes the row.
   */
  default void onMissClassified(byte[] rbHash, String serviceReason) {}

  /**
   * The sweep's tally snapshot for {@code rbHash}, taken once at vote-deadline passage (fired
   * right after {@link #onMissClassified}, before the same tick's {@link #onSlot}): the network's
   * tally weight fraction (0.0–1.0) and distinct signer count from the producer's tally state —
   * so a NO_CLOSURE ledger row can self-document a network-wide diffusion failure (everyone near
   * 0%) vs a bean-local fetch failure (the network tallied fine without us).
   */
  default void onTallyAtDeadline(byte[] rbHash, double fraction, int signers) {}

  /**
   * A vote-time closure check ran for {@code rbHash} — see {@link LeiosVoteClosureCheck}.
   * {@code enforced} is whether the wired check was in {@link LeiosVoteClosureCheck.Mode#ENFORCE}
   * (so a non-VALID status actually withheld the vote) as opposed to {@code MONITOR} (measured
   * only, after the vote had already left); {@code micros} is how long the check took.
   */
  default void onClosureCheck(
      byte[] rbHash,
      LeiosVoteClosureCheck.Status status,
      boolean enforced,
      String reason,
      long micros) {}

  /** The vote pulse ticked at wall-clock slot {@code now} (drives window-close finalization). */
  default void onSlot(long now) {}

  /** The vote pulse stopped (producer shutdown) — no further votes are possible. */
  default void onShutdown() {}

  /** A one-line periodic summary for the status log; empty ⇒ nothing to print. */
  default String summaryLine() {
    return "";
  }

  /** The no-op default (accounting off). */
  LeiosVoteAccounting NONE = new LeiosVoteAccounting() {};
}
