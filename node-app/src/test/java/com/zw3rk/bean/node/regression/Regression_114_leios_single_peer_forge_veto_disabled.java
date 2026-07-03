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
 * Regression for task #114 — the magic-164 "Musashi" Leios producer forged blocks that ORPHANED,
 * and the {@code --forge-veto} that was supposed to catch exactly this shape <b>fails open on the
 * single-peer {@code --target} follow</b> so it never fires.
 *
 * <p><b>The live incident (2026-07-03, bundle fa64ea1c5).</b> bean forged block 130850 @ slot
 * 3044585 on a ChainDb tip frozen at slot 3043966 — <b>619 slots behind</b> the leader slot, and
 * {@code tip 3043966 (behind wall-clock 599s)} in the log — while the network it was following had
 * already raced ~45 blocks ahead (it followed network blocks 130871..130904 without adopting them).
 * The block was born on a private fork; 0 peers block-fetched its body (n_pulls=0); it orphaned.
 *
 * <p><b>Why the veto did not catch it.</b> {@link ForgeSyncGate#tipTooStaleToForge} deliberately
 * fails open when {@code followingNetwork == false} (a sole-producer devnet IS the chain — M3.5
 * liveness). But the leios node runs {@code --target …:164} with no {@code --peers}, so it takes the
 * single-peer {@code NodeFollower} path where {@code liveEpochNonce == null}; the producer's {@code
 * networkTipObservedAtMillis} supplier is therefore {@code () -> Long.MIN_VALUE}, so {@code
 * following = networkTipObservedAtMillis != MIN_VALUE} is <b>false</b> — even though the node is
 * plainly following a real, taller network via {@code --target}. The wall-clock veto — the one
 * signal that needs no peer-tip observation, only our tip vs wall-clock — is switched off on exactly
 * the topology that produced the orphans.
 *
 * <p>This pins both halves so the fix (feed the single-peer {@code --target} follow's observed
 * upstream tip so {@code following} becomes true) can be verified and can never silently regress:
 * with {@code following=true} the veto SKIPs the 619-behind tip; with the buggy {@code
 * following=false} wiring the same tip FORGEs a born-orphan.
 */
final class Regression_114_leios_single_peer_forge_veto_disabled {

  private static final long K = 45; // --forge-max-slots-behind default
  // The live magic-164 incident: block 130850 forged @ 3044585 on a parent frozen at 3043966.
  private static final long FROZEN_TIP_SLOT = 3_043_966L;
  private static final long FROZEN_TIP_BLOCK = 130_849L; // bean's own previous forge (the fork)
  private static final long LEADER_SLOT = 3_044_585L; // where 130850 was forged
  private static final long SLOTS_BEHIND = LEADER_SLOT - FROZEN_TIP_SLOT; // = 619

  private static ForgeAction decideNow(boolean following) {
    return ForgeSyncGate.forgeAction(
        FROZEN_TIP_SLOT,
        FROZEN_TIP_BLOCK,
        LEADER_SLOT,
        /* wallClockSlot= */ LEADER_SLOT, // the forge was ~10s behind wall-clock; slot≈wall-clock
        /* nowMillis= */ 0,
        /* deadlineMillis= */ 0, // no late-spin window ⇒ the instantaneous FORGE/SKIP
        K,
        /* bestCandidateBlockNo= */ Long.MIN_VALUE, // single-peer ⇒ no validated cross-peer candidate
        following);
  }

  @Test
  void theOrphanTipIs619SlotsBehind() {
    assertEquals(619, SLOTS_BEHIND, "the incident's frozen-tip lag vs the leader slot");
  }

  @Test
  void theVetoWouldCatchTheOrphanWhenCorrectlyFollowing() {
    // The fix: a node following a real network via --target must set following=true. Then the
    // wall-clock veto alone (no peer-tip signal — bestCandidate is MIN_VALUE here) SKIPs the
    // 619-behind tip, never forging the born-orphan.
    assertEquals(
        ForgeAction.SKIP,
        decideNow(/* following= */ true),
        "a 619-behind tip must be vetoed (SKIP) once the --target follow is treated as following");
  }

  @Test
  void theSinglePeerWiringDisablesTheVetoAndForgesTheOrphan() {
    // The BUG as deployed (fa64ea1c5): the single-peer --target producer passes following=false, so
    // the veto fails open and FORGES the 619-behind tip — the exact orphan the incident produced.
    // --forge-veto monitor on this path would log "would FORGE", not "would SKIP".
    assertEquals(
        ForgeAction.FORGE,
        decideNow(/* following= */ false),
        "the single-peer --target wiring (following=false) disables the veto — this is the bug");
  }
}
