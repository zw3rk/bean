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

import com.zw3rk.bean.storage.LedgerHandle;
import java.util.List;

/**
 * Vote-time closure check seam: does the announcing RB's EB closure phase-1-validate, at the
 * moment {@link LeiosProducerService} is deciding whether to cast a vote for it?
 *
 * <p>Production wires this to an adapter over {@link
 * LeiosEbValidatingGate#validateForVote(long, byte[], List)} — the same Gate B phase-1 rules the
 * certified fold uses, but through the memo-free entry point (see that method's javadoc for why
 * this seam must never touch {@code foldMemo}).
 *
 * <h2>Mode is the whole point</h2>
 *
 * <ul>
 *   <li>{@link Mode#MONITOR} — the shipped default. The check runs strictly <b>after</b> the vote
 *       has already left, purely to measure what {@link Mode#ENFORCE} would have refused. A
 *       MONITOR-mode implementation must be provably unable to delay or suppress a vote; if it
 *       can, it is wired wrong.
 *   <li>{@link Mode#ENFORCE} — owner-gated (post-soak). The check runs <b>before</b> the
 *       local-seat gate and a non-{@link Status#VALID} outcome withholds the vote: not voting is
 *       recoverable (another honest seat still votes), helping certify an invalid EB is not.
 * </ul>
 */
public interface LeiosVoteClosureCheck {

  /** Fail-closed posture, staged like Gate B's own {@link LeiosEbValidatingGate.Mode}. */
  enum Mode {
    /** Measure only — the check never gates a vote (see the class doc). */
    MONITOR,
    /** Owner-gated: a non-{@link Status#VALID} outcome withholds the vote. */
    ENFORCE
  }

  /** The three things a vote-time check can find. */
  enum Status {
    /** The closure phase-1-validated. */
    VALID,
    /** The closure was available and failed phase-1. */
    INVALID,
    /** The closure bytes were not available to check (fail closed under {@link Mode#ENFORCE}). */
    UNAVAILABLE
  }

  /**
   * The result of one vote-time closure check.
   *
   * <p>{@code detail} is a compact, machine-greppable measurement carried alongside the
   * human-readable {@code reason} — the failing closure entry's index and, for a {@code
   * BadInputsUTxO}, the 3-state classification of the missing inputs (spent-by-us vs never-seen;
   * see {@link MissingInputStates}). It answers "is this refusal ours or the EB's?" without parsing
   * prose. Empty when nothing was measured.
   */
  record Outcome(Status status, String reason, String detail) {

    /** The closure validated cleanly. */
    public static final Outcome VALID_OUTCOME = new Outcome(Status.VALID, "", "");

    /** The closure was available and failed phase-1, for {@code reason}. */
    public static Outcome invalid(String reason) {
      return invalid(reason, "");
    }

    /** As above, carrying the measurement {@code detail}. */
    public static Outcome invalid(String reason, String detail) {
      return new Outcome(Status.INVALID, reason, detail);
    }

    /** The closure could not be checked, for {@code reason}. */
    public static Outcome unavailable(String reason) {
      return new Outcome(Status.UNAVAILABLE, reason, "");
    }
  }

  /** MONITOR (measure only) or ENFORCE (owner-gated). */
  Mode mode();

  /**
   * Phase-1-validate {@code closure} for the EB {@code ebHash} announced at {@code announceSlot}.
   * Uses whatever base the implementation already holds.
   */
  Outcome check(long announceSlot, byte[] ebHash, List<byte[]> closure);

  /**
   * The selected-fork ledger while the tip is the announcing RB, or null when this check has no
   * ledger to pin. The producer keeps the first non-null result and passes it back to {@link
   * #check(long, byte[], List, LedgerHandle)}.
   */
  default LedgerHandle announcerLedger() {
    return null;
  }

  /**
   * The ledger state AT the announcing RB itself ({@code announceSlot}, {@code rbHash}): the state
   * after that RB's own body, and for a CertRB after the certified parent EB's closure, was folded.
   * Returns null while that exact state is not yet available (the chain tip moves when the block is
   * stored, before the ledger fold); the producer then does not check, does not cache any verdict,
   * and asks again on its next pulse. Production implementations MUST read the exact point; this
   * default only serves test doubles that predate the exact-point capture.
   */
  default LedgerHandle announcerLedgerAt(long announceSlot, byte[] rbHash) {
    return announcerLedger();
  }

  /**
   * Phase-1-validate {@code closure} against {@code announcerLedger} when that handle is non-null.
   * A null handle delegates to {@link #check(long, byte[], List)}.
   */
  default Outcome check(
      long announceSlot, byte[] ebHash, List<byte[]> closure, LedgerHandle announcerLedger) {
    return check(announceSlot, ebHash, closure);
  }

  /**
   * Witness triples the shared verification cache answered (no Ed25519 ran for them) during the
   * current thread's last {@link #check(long, byte[], List, LedgerHandle)}. The producer reads
   * this right after the check returns, on the same thread, to log the vote-path line's {@code
   * cacheHits=}. The default (test doubles that verify nothing) reports zero.
   */
  default long lastCacheHits() {
    return 0;
  }
}
