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

import com.zw3rk.bean.consensus.CandidateFragment;
import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.SelectView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.util.List;
import java.util.Optional;

/**
 * Bean's own Praos fork choice (Stage D1 of {@code lode/plan/chain-selection-multi-peer.md}): given
 * our current chain tip and a peer's {@link CandidateFragment}, switch <em>only</em> when the
 * candidate is genuinely preferred by the {@link ChainOrder} — so a single (possibly adversarial)
 * peer cannot walk bean onto a worse/minority chain by sending a RollBackward + a shorter or
 * worse-VRF fork. This is the safety upgrade over the old "trust the peer's chain" follow: bean,
 * not the peer, decides.
 *
 * <p>The <em>decision</em> lives here (pure: compare tips); the <em>execution</em> (fetch the
 * branch's bodies, switch the ChainDb, roll the sinks) is delegated to a {@link ReorgExecutor} —
 * see {@link ChainDbReorgExecutor}. Keeping them apart makes the policy unit-testable without I/O
 * and lets the multi-peer stage (E) reuse the same decision over many candidates.
 */
public final class ChainSelection {

  /** The result of considering a candidate. */
  public enum Outcome {
    /** Our chain is still preferred (or the candidate is empty); nothing changed. */
    KEPT,
    /** We switched to the candidate branch. */
    SWITCHED,
    /**
     * The candidate was preferred but its fork is deeper than {@code k} — refused; suspect the
     * peer.
     */
    REJECTED_TOO_DEEP,
    /** The candidate was preferred but its bodies could not be fetched yet; retry later. */
    CANNOT_FETCH,
    /**
     * The candidate was preferred and fetched, but ledger validation refused it (A1): its ordered
     * blocks diverge from bean's phase-1 rules (or phase-2, when that posture enforces). Nothing
     * was committed — the chain store and every derived sink are untouched. A branch the gate could
     * not judge is {@link #HELD_UNJUDGED}, not this.
     *
     * <p>It also covers a branch block rejected when it was applied to the ledger sinks, where
     * {@code ExecReport.rejected()} names the block. Our own chain is then put back above the
     * common ancestor; only a forward extension keeps the valid blocks before the rejected one
     * (upstream adopts a valid prefix that extends the chain, ouroboros-consensus {@code
     * Storage/ChainDB/Impl/ChainSel.hs:1313-1344} at {@code release-ouroboros-consensus-4.2.0.0}).
     */
    REJECTED_INVALID,
    /**
     * C5: the candidate was preferred and fetched, but the enforcing ledger gate could not judge it
     * (its exact ancestor ledger state is not retained here, an Endorser Block closure it certifies
     * is not held, a block could not be decoded for judging, ...), and enforcement does not adopt
     * what it has not judged. Nothing was committed. This is not a verdict on the branch: no peer
     * is banned for it, nothing records it as invalid, and the same branch is judged again when it
     * is next a candidate. A hold that persists while peers are ahead raises the adopt-stuck alarm.
     */
    HELD_UNJUDGED
  }

  /**
   * Executes a decided switch to the candidate's {@code branch} headers (oldest-first). {@code
   * anchorFallbackHash} is the fragment's anchor — used as the common ancestor only when none of
   * the branch's headers are already on our chain; otherwise the executor derives the true common
   * ancestor (the deepest branch header on our chain) so a linear extend rolls back nothing.
   */
  @FunctionalInterface
  public interface ReorgExecutor {
    Outcome execute(byte[] anchorFallbackHash, List<BlockHeader> branch);
  }

  private final ChainOrder order;
  private final ReorgExecutor executor;

  public ChainSelection(ChainOrder order, ReorgExecutor executor) {
    this.order = order;
    this.executor = executor;
  }

  /**
   * Consider switching from our chain (tip {@code ourTip}) to {@code candidate}. Returns {@link
   * Outcome#KEPT} unless the candidate's tip is strictly preferred by the Praos order, in which
   * case the switch is executed and its outcome returned.
   */
  public Outcome consider(SelectView ourTip, CandidateFragment candidate) {
    Optional<SelectView> candidateTip = candidate.tip();
    if (candidateTip.isEmpty()) {
      return Outcome.KEPT; // the peer has not advanced beyond the intersection
    }
    if (!order.preferCandidate(ourTip, candidateTip.get())) {
      return Outcome.KEPT; // our chain is at least as good — do not switch (anti-minority-fork)
    }
    return executor.execute(candidate.anchorHash(), candidate.headers());
  }
}
