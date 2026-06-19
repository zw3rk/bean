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

/**
 * The producer's <b>caught-up gate</b>: a pool may lead a slot only when bean's adopted ChainDb tip
 * is level with the network. Forging on a tip that lags the network produces a block that is born a
 * height-tie and loses the fork-choice race — exactly the orphans seen while the node was still
 * catching up after a re-fold. cardano-node has the same rule: it does not lead unless it is at the
 * chain tip.
 *
 * <p>The network tip is the best tip a peer has announced over ChainSync ({@code
 * rollForward.tip()}, observed by {@link MultiPeerFollower} and published on {@link
 * LiveEpochNonce}). The caller clamps it to the wall-clock slot before calling here, so a peer that
 * lies with a future-slot tip cannot suppress our forging beyond "we are behind wall-clock". On an
 * <em>active</em> chain bean's honest tip is itself within a few slots of wall-clock, so the clamp
 * already neutralises a liar there. The residual exposure is narrow: a peer that
 * <em>continuously</em> announces a tip near wall-clock during a genuine quiet stretch (when bean's
 * honest tip is legitimately &gt; {@link #MAX_SLOTS_BEHIND} behind wall-clock) could suppress a
 * gap-ending forge — a missed slot, never a bad block. The robust refinement (follow-up) is to gate
 * on the best <em>validated</em> candidate-chain tip ({@code MultiPeerSelection} / {@code
 * registry.candidateTips()}), which a liar's unvalidatable headers can't inflate, rather than any
 * announced tip.
 *
 * <p><b>Fail-open.</b> An unknown network tip (no announcement yet) never blocks forging — the gate
 * only adds a skip when there is positive evidence bean is behind. So a broken/empty tip signal
 * degrades to today's always-forge behaviour rather than stalling production.
 */
final class ForgeSyncGate {

  /**
   * A pool may lead only when its adopted tip is within this many slots of the network tip. Chosen
   * well above the steady-state follow gap (bean adopts an announced block within ~1–2 slots, so
   * the healthy gap is ~0) and well below a catch-up / multi-block-behind hole (the observed orphan
   * was 142 slots behind), while tolerating the rare reorg that leaves the running-max network tip
   * briefly stale. Package-visible so tests and the producer share one value.
   */
  static final long MAX_SLOTS_BEHIND = 50;

  private ForgeSyncGate() {}

  /**
   * Whether bean is synced enough to the network tip to lead a slot.
   *
   * @param beanTipSlot bean's adopted ChainDb tip slot, or a negative value if there is no tip yet
   * @param networkTipSlot the best peer-announced tip slot (already clamped to wall-clock), or a
   *     negative value if no peer has announced a tip yet
   * @param maxSlotsBehind the tolerance (see {@link #MAX_SLOTS_BEHIND})
   */
  static boolean caughtUp(long beanTipSlot, long networkTipSlot, long maxSlotsBehind) {
    if (networkTipSlot < 0) {
      return true; // network tip unknown ⇒ no evidence we are behind (fail-open)
    }
    if (beanTipSlot < 0) {
      return false; // we have no tip but the network has one ⇒ we are behind
    }
    return networkTipSlot - beanTipSlot <= maxSlotsBehind; // both ≥ 0: no overflow
  }
}
