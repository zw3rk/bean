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
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.SelectView;
import com.zw3rk.bean.node.ForgeSyncGate;
import com.zw3rk.bean.node.ForgeSyncGate.BestCandidateTip;
import com.zw3rk.bean.node.ForgeSyncGate.LegacySkip;
import com.zw3rk.bean.node.NodeConfig.ForgeVetoMode;
import org.junit.jupiter.api.Test;

/**
 * Regression for FORGE-3 (2026-07-13 deep review §FORGE-3) — the {@code caughtUp} wall-clock
 * backstop skipped winnable slots on a low-density net.
 *
 * <p><b>The bug.</b> In OFF/MONITOR the caught-up gate ({@link ForgeSyncGate#caughtUp}) adds a
 * second, wall-clock axis: when the network-tip signal is <em>stale</em> ({@code networkTipFresh ==
 * false} — no ChainSync message for &gt; {@code NETWORK_TIP_FRESH_MILLIS}, exactly what happens on
 * a low-density net where peers sit silent in {@code await-reply} through a 70-180 s block gap)
 * <b>and</b> bean's tip trails wall-clock by more than {@link
 * ForgeSyncGate#MAX_SLOTS_BEHIND_WALLCLOCK} (90), it refused to lead. But on magic-164 (f=0.05, 1 s
 * slots) a leader slot landing &gt; 90 s into a <em>normal</em> gap satisfies both while bean IS at
 * the true tip — no peer holds a higher block — so a winnable forge was skipped every long gap.
 * #177 fixed exactly this class for the {@code TIP_TOO_STALE} floor (it now gates on {@link
 * ForgeSyncGate#behindNetworkByHeight}, not the clock) but left the caught-up backstop
 * slot/wall-clock-based.
 *
 * <p><b>The fix.</b> The wall-clock backstop now also gates on {@link
 * ForgeSyncGate#behindNetworkByHeight}: it fires only when a <em>validated</em> cross-peer
 * candidate chain is strictly higher than bean's tip — the same peer-ahead-by-height signal #177
 * adopted. A frozen tip with the running-max peer height level with ours (the "network 0" state) is
 * a normal inter-block gap and bean MUST still forge on it.
 *
 * <p>This is the {@code networkTipFresh == false} sibling of {@link
 * Regression_177_leios_follow_stall_stale_forge} (which pins the same decision when the signal is
 * still fresh): a stale signal alone, with no peer ahead, is not evidence bean is behind.
 */
final class Regression_forge3_lowdensity_stale_signal_forges {

  private static final ChainOrder ORDER = ChainOrder.conway();

  // Bean's frozen tip and wall-clock 120 slots past it (> MAX_SLOTS_BEHIND_WALLCLOCK = 90). On a
  // low-density net this is a NORMAL inter-block gap, not a stall.
  private static final long FROZEN_TIP_SLOT = 3_248_616L;
  private static final long WALL_STALLED = FROZEN_TIP_SLOT + 120;
  private static final long BEAN_BLOCK = 900_000L;

  private static SelectView view(long blockNo, long slot) {
    return new SelectView(blockNo, slot, new byte[0], 0, new byte[0]);
  }

  private static BestCandidateTip cand(long blockNo, long slot) {
    return new BestCandidateTip(view(blockNo, slot), new byte[32]);
  }

  /**
   * The exact composite {@code mayForge} evaluates on the low-density stale-signal path: the
   * running-max network tip froze at our own tip ("network 0"), the signal has gone STALE (peers
   * silent through the gap), and wall-clock has advanced past the backstop tolerance.
   */
  private static LegacySkip skip(
      ForgeVetoMode mode, SelectView ourTip, BestCandidateTip bestCandidate, boolean following) {
    return ForgeSyncGate.legacyForgeSkip(
        mode,
        /* beanTipSlot= */ ourTip.slot(),
        /* networkTipSlot= */ ourTip.slot(), // running max froze at our own tip ("network 0")
        WALL_STALLED,
        /* networkTipFresh= */ false, // peers silent in await-reply through the low-density gap
        ourTip,
        bestCandidate,
        /* abandonOwnForkAtEqualHeight= */ true,
        ORDER,
        following);
  }

  @Test
  void staleSignalWithNoPeerAheadStillForges() {
    // THE KEY FIX: the signal is stale AND bean's tip is 120 slots behind wall-clock (a normal
    // low-density gap), but NO peer is ahead by height — the candidate is level with our tip. The
    // old wall-clock backstop SKIPPED this (BEHIND_NETWORK); the height-gated backstop FORGES it.
    SelectView ourTip = view(BEAN_BLOCK, FROZEN_TIP_SLOT);
    BestCandidateTip level = cand(BEAN_BLOCK, FROZEN_TIP_SLOT); // same height ⇒ no peer ahead
    assertEquals(
        LegacySkip.NONE,
        skip(ForgeVetoMode.OFF, ourTip, level, /* following= */ true),
        "OFF: a current head far behind wall-clock with a STALE signal but no peer ahead FORGES");
    assertEquals(
        LegacySkip.NONE,
        skip(ForgeVetoMode.MONITOR, ourTip, level, /* following= */ true),
        "MONITOR matches — a stale signal alone is not evidence bean is behind");
  }

  @Test
  void staleSignalWithAPeerStrictlyAheadStillSkips() {
    // The genuine "behind the network" case is preserved: a validated peer chain strictly higher by
    // block number is still a skip (a born-orphan if forged), so the fix only removes the FALSE
    // skips, never the true ones.
    SelectView ourTip = view(BEAN_BLOCK, FROZEN_TIP_SLOT);
    BestCandidateTip ahead = cand(BEAN_BLOCK + 3, FROZEN_TIP_SLOT + 3);
    assertNotEquals(
        LegacySkip.NONE,
        skip(ForgeVetoMode.OFF, ourTip, ahead, /* following= */ true),
        "a validated peer strictly ahead by height is still skipped even on a stale signal");
  }

  @Test
  void soleProducerIsNeverBlockedOnAStaleSignal() {
    // A sole producer / devnet (not following a network) has no validated candidate, so the
    // height-gated backstop fails open — M3.5 liveness is preserved even with a stale signal far
    // behind wall-clock.
    SelectView ourTip = view(BEAN_BLOCK, FROZEN_TIP_SLOT);
    assertEquals(
        LegacySkip.NONE,
        skip(ForgeVetoMode.OFF, ourTip, /* bestCandidate= */ null, /* following= */ false),
        "sole producer on a stale signal still forges (fail-open)");
  }
}
