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
 *
 * <p><b>Wall-clock liveness backstop (#68).</b> The announced network tip is a <em>running max</em>
 * ({@link LiveEpochNonce#observeNetworkTip}); when the follow stalls, no fresh RollForward arrives
 * and that max <em>freezes</em> — at the BEAN6 4400466 wedge it froze at bean's own tip, so {@code
 * networkTip - beanTip = 0} read as "caught up" and bean forged on a 404-slot-stale tip (an instant
 * orphan that then wedged the node). A frozen max is indistinguishable from "level with the
 * network" on the announced-tip axis alone. So the gate adds a second, independent axis: if the
 * announcement is <em>stale</em> (no fresh RollForward — the follow is blind) <b>and</b> bean's tip
 * trails <em>wall-clock</em> by more than {@link #MAX_SLOTS_BEHIND_WALLCLOCK}, we refuse to lead.
 * A <em>fresh</em> signal at the same tip means the network genuinely is there (a real quiet
 * stretch, follow alive) and we still lead — so the backstop only fires when we are provably blind.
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

  /**
   * The liveness backstop tolerance: when the network-tip signal is stale, a pool may lead only if
   * its tip is within this many slots of <em>wall-clock</em>. Larger than {@link #MAX_SLOTS_BEHIND}
   * — a healthy tip already trails wall-clock by roughly one block interval (~20–40 slots on
   * Preview) plus reorg jitter, so this must clear that to avoid spurious skips — yet far below a
   * stall (the BEAN6 wedge sat 404 slots behind wall-clock). A genuine network-wide quiet stretch
   * longer than this with no peer announcement yields a skipped slot, never a born-orphan.
   */
  static final long MAX_SLOTS_BEHIND_WALLCLOCK = 90;

  private ForgeSyncGate() {}

  /**
   * Whether bean is synced enough to lead a slot, on two independent axes: not behind the best
   * announced network tip, and — when that announcement is stale — not behind wall-clock (the
   * blind-follow backstop, see the class doc).
   *
   * @param beanTipSlot bean's adopted ChainDb tip slot, or a negative value if there is no tip yet
   * @param networkTipSlot the best peer-announced tip slot (already clamped to wall-clock), or a
   *     negative value if no peer has announced a tip yet
   * @param wallClockSlot the current wall-clock slot, or a negative value if unknown
   * @param networkTipFresh whether a peer announcement was observed recently enough to trust the
   *     announced tip as live (false ⇒ the follow may be stalled/blind)
   * @param maxSlotsBehind the announced-tip tolerance (see {@link #MAX_SLOTS_BEHIND})
   * @param maxSlotsBehindWallClock the backstop tolerance (see {@link #MAX_SLOTS_BEHIND_WALLCLOCK})
   */
  static boolean caughtUp(
      long beanTipSlot,
      long networkTipSlot,
      long wallClockSlot,
      boolean networkTipFresh,
      long maxSlotsBehind,
      long maxSlotsBehindWallClock) {
    if (networkTipSlot < 0 && wallClockSlot < 0) {
      return true; // nothing known at all ⇒ no evidence we are behind (fail-open)
    }
    if (beanTipSlot < 0) {
      return false; // we have no adopted tip but the world has advanced ⇒ behind
    }
    if (networkTipSlot >= 0 && networkTipSlot - beanTipSlot > maxSlotsBehind) {
      return false; // behind the best announced network tip (both ≥ 0: no overflow)
    }
    if (!networkTipFresh
        && wallClockSlot >= 0
        && wallClockSlot - beanTipSlot > maxSlotsBehindWallClock) {
      return false; // stale signal + trailing wall-clock ⇒ blind/stalled follow, do not forge
    }
    return true;
  }
}
