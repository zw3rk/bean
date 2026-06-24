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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.node.ForgeSyncGate;
import com.zw3rk.bean.node.ForgeSyncGate.ForgeAction;
import org.junit.jupiter.api.Test;

/**
 * Regression for the forge-on-fork orphans (#137; RCA:
 * lode/research/consensus/forge-fragility-rca.md). bean forged block <b>4410509</b> on parent
 * 4410508 @ slot 115555859 — a tip frozen <b>87 slots behind wall-clock</b> by a bean-side follow
 * stall (peers were +35 ahead: bean-local lag, the network was fine). It diffused to 0 pulls, lost
 * fork choice, and orphaned (reorg depth 87; the same shape at depths 23/34/70). The other orphans
 * had the same root: a block built on a stale tip whose parent was 62–87 slots behind. The landings
 * (4410579/4410594) were forged in a fresh crest of the sawtooth, ≈3–17 slots behind.
 *
 * <p>The trap was that <em>every</em> forge gate was peer-derived, so they all went blind together
 * in the freeze: the running-max "network tip" froze at bean's own tip (read as "caught up") and
 * the cross-peer best-candidate signal stalled too. The #137 fix adds the one signal a freeze
 * cannot corrupt — <b>wall-clock</b>: at a leader slot, a tip more than {@code K} slots behind
 * wall-clock is provably not the real chain tip, so forging on it is a guaranteed orphan. This pins
 * that decision against the exact incident numbers so the wall-clock veto can never silently
 * regress back to a peer-only gate.
 */
final class Regression_137_forge_on_fork_stale_tip {

  private static final long K = 45; // the deployed default --forge-max-slots-behind
  // The live incident (forge-fragility-rca.md): block 4410509 on parent 4410508 @ 115555859.
  private static final long ORPHAN_PARENT_SLOT = 115_555_859L;
  private static final long ORPHAN_PARENT_BLOCK = 4_410_508L;
  private static final long SLOTS_BEHIND = 87; // the parent's lag vs wall-clock at the forge
  private static final long LEADER_SLOT = ORPHAN_PARENT_SLOT + SLOTS_BEHIND; // = wall-clock then

  /** No late-spin window (deadline = now) ⇒ the decision is the instantaneous FORGE/SKIP. */
  private static ForgeAction decideNow(
      long tipSlot, long tipBlock, long bestCandidateBlock, boolean following) {
    return ForgeSyncGate.forgeAction(
        tipSlot,
        tipBlock,
        LEADER_SLOT,
        /* wallClockSlot= */ LEADER_SLOT,
        /* nowMillis= */ 0,
        /* deadlineMillis= */ 0, // no window ⇒ FORGE or SKIP, never WAIT
        K,
        bestCandidateBlock,
        following);
  }

  @Test
  void theDeepFreezeOrphanIsVetoedEvenWhenEveryPeerSignalFailsOpen() {
    // The crux of the RCA: in a freeze the peer-derived gates go blind together, so the
    // best-candidate signal fails OPEN (Long.MIN_VALUE — "no peer looks higher"). The wall-clock
    // veto must catch the 87-behind tip on its own, with no help from any peer signal.
    ForgeAction a =
        decideNow(ORPHAN_PARENT_SLOT, ORPHAN_PARENT_BLOCK, Long.MIN_VALUE, /* following= */ true);
    assertEquals(
        ForgeAction.SKIP,
        a,
        "block 4410509's 87-behind parent must be vetoed by wall-clock alone (no peer signal)");
  }

  @Test
  void theDeepFreezeOrphanWaitsRatherThanForgesWhenAWindowIsOpen() {
    // With a late-spin window open, the stale tip is not forged — it WAITs for a fresh tip (and
    // would forge late on recovery, or skip on expiry). The one outcome that must never happen is
    // FORGE: that is exactly the born-orphan the incident produced.
    ForgeAction a =
        ForgeSyncGate.forgeAction(
            ORPHAN_PARENT_SLOT,
            ORPHAN_PARENT_BLOCK,
            LEADER_SLOT,
            /* wallClockSlot= */ LEADER_SLOT,
            /* nowMillis= */ 0,
            /* deadlineMillis= */ 2_000, // a 2s window is open
            K,
            Long.MIN_VALUE,
            /* following= */ true);
    assertEquals(
        ForgeAction.WAIT,
        a,
        "a stale tip waits for a fresh one — it is never forged into an orphan");
  }

  @Test
  void aFreshCrestTipLands() {
    // The landings (4410579/4410594) were forged on a tip ~10 slots behind, on the best chain.
    long freshTipSlot = LEADER_SLOT - 10;
    ForgeAction a =
        decideNow(freshTipSlot, 4_410_593L, /* bestCand= */ 4_410_593L, /* following= */ true);
    assertEquals(
        ForgeAction.FORGE, a, "a fresh, on-best tip (~10 behind) forges — the landing case");
  }

  @Test
  void theVetoBoundaryIsExactlyK() {
    // Exactly K behind is still forgeable (the honest tip can legitimately trail by ~K); one slot
    // further is the guaranteed-orphan zone. This locks the empirical K that separates the live
    // landings (3–17 behind) from the orphans (62–87 behind).
    assertEquals(
        ForgeAction.FORGE,
        decideNow(LEADER_SLOT - K, 4_410_600L, 4_410_600L, true),
        "exactly K=" + K + " slots behind is still forgeable");
    assertEquals(
        ForgeAction.SKIP,
        decideNow(LEADER_SLOT - (K + 1), 4_410_600L, 4_410_600L, true),
        "K+1 slots behind is vetoed");
  }

  @Test
  void aSoleProducerForgesEvenAt87Behind() {
    // Devnet/sole-producer liveness (M3.5): with no real network to follow, bean's own tip IS the
    // tip — the wall-clock veto must fail OPEN, or a single-producer devnet could never make a
    // block after any gap. following=false disables the veto.
    ForgeAction a =
        decideNow(ORPHAN_PARENT_SLOT, ORPHAN_PARENT_BLOCK, Long.MIN_VALUE, /* following= */ false);
    assertEquals(
        ForgeAction.FORGE, a, "a sole producer forges even far behind wall-clock (veto fail-open)");
  }
}
