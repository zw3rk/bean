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
import com.zw3rk.bean.consensus.SelectView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * The header-first follow for one peer (Stage C2 of {@code
 * lode/plan/chain-selection-multi-peer.md}): instead of eagerly fetching every rolled-forward
 * block's body, it admits the validated header to a per-peer {@link CandidateFragment} and runs
 * bean's own {@link ChainSelection} — fetching bodies only for the chain it actually adopts
 * ("fetch-on-select"). This is the per-peer event handler; the surrounding
 * connect/requestNext/reconnect loop (and, for many peers, the registry + cross-peer selection)
 * wraps it — see Stage E.
 *
 * <p>Pure routing of one ChainSync message to a {@link Step}, given the injected fragment,
 * selection, and a supplier of our current chain tip's {@link SelectView}. No I/O here: the
 * fragment's verifier (the Praos header check, e.g. {@code HeaderMonitor}) and the selection's
 * executor (BlockFetch + reorg) are injected, so the routing is unit-testable with scripted events.
 * The caller reacts to the {@link Step}: ban a {@link Step#PEER_MISBEHAVED} peer, re-intersect on
 * {@link Step#NEEDS_REINTERSECT}, reconnect on {@link Step#DONE}.
 */
public final class HeaderFirstFollow {

  /** What a single ChainSync message resulted in. */
  public enum Step {
    /** Nothing to act on (setup message, at-tip wait handled elsewhere, or a deferred fetch). */
    IDLE,
    /** Our chain advanced/switched to the candidate (extend or reorg). */
    ADOPTED,
    /** The candidate was considered but our chain remains preferred. */
    KEPT,
    /** The peer rolled back below our fragment — re-run findIntersect to re-anchor. */
    NEEDS_REINTERSECT,
    /** The peer offered an invalid/non-linking header or a fork deeper than k — ban it. */
    PEER_MISBEHAVED,
    /** The server is at its tip (AwaitReply) — keep waiting. */
    AT_TIP,
    /** The server ended ChainSync — reconnect. */
    DONE
  }

  /**
   * A {@link SelectView} any real candidate beats — used as our tip before any local chain exists.
   */
  private static final SelectView GENESIS_FLOOR =
      new SelectView(-1L, -1L, new byte[0], -1L, new byte[0]);

  private final CandidateFragment fragment;
  private final ChainSelection selection;
  private final Supplier<Optional<SelectView>> ourTipView;

  public HeaderFirstFollow(
      CandidateFragment fragment,
      ChainSelection selection,
      Supplier<Optional<SelectView>> ourTipView) {
    this.fragment = fragment;
    this.selection = selection;
    this.ourTipView = ourTipView;
  }

  /** Process one ChainSync message and report the resulting {@link Step}. */
  public Step onMessage(ChainSyncMessage message) {
    return switch (message) {
      case ChainSyncMessage.AwaitReply ignored -> Step.AT_TIP;
      case ChainSyncMessage.Done ignored -> Step.DONE;
      case ChainSyncMessage.IntersectFound ignored -> Step.IDLE; // anchor set by the caller's setup
      case ChainSyncMessage.IntersectNotFound ignored -> Step.NEEDS_REINTERSECT;
      case ChainSyncMessage.RollForward rollForward -> onRollForward(rollForward);
      case ChainSyncMessage.RollBackward rollBackward -> onRollBackward(rollBackward);
    };
  }

  private Step onRollForward(ChainSyncMessage.RollForward rollForward) {
    BlockHeader header = BlockHeader.decode(rollForward.header());
    if (!header.isConway()) {
      return Step.IDLE; // only the Conway tip is followed
    }
    if (!fragment.extend(header)) {
      // The header does not link to the candidate tip, or failed Praos validation — the peer is
      // offering an invalid or forked-off-thin-air candidate.
      return Step.PEER_MISBEHAVED;
    }
    // Bean's own fork choice: adopt the candidate only if it is genuinely preferred. Before any
    // local chain exists, compare against a floor the candidate always beats (bootstrap adopt).
    SelectView ours = ourTipView.get().orElse(GENESIS_FLOOR);
    return switch (selection.consider(ours, fragment)) {
      case KEPT -> Step.KEPT;
      case SWITCHED -> Step.ADOPTED;
      case CANNOT_FETCH -> Step.IDLE; // bodies not available yet; retry on the next event
      case REJECTED_TOO_DEEP -> Step.PEER_MISBEHAVED; // a >k fork honest Praos never requires
    };
  }

  private Step onRollBackward(ChainSyncMessage.RollBackward rollBackward) {
    if (rollBackward.point().isOrigin()) {
      return Step.NEEDS_REINTERSECT; // a reorg below everything — re-anchor from a known point
    }
    return fragment.rollback(rollBackward.point().hash())
        ? Step.IDLE
        : Step.NEEDS_REINTERSECT; // below our fragment anchor — re-intersect
  }
}
