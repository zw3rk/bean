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

import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.node.ForgeSyncGate;
import com.zw3rk.bean.node.ForgeSyncGate.LegacySkip;
import com.zw3rk.bean.node.NodeConfig.ForgeVetoMode;
import org.junit.jupiter.api.Test;

/**
 * Regression for #177 — the live leios (magic-164 "Musashi") FOLLOW-STALL → STALE-FORGE orphan
 * (diagnosed 2026-07-05, bundle cardano-bean-25716fe6b).
 *
 * <p><b>The live incident.</b> bean's adopted tip FROZE (e.g. slot 3248616) for ~150-385 s, falling
 * further behind wall-clock each 30 s {@code 📊 lat} sample ({@code behind wall-clock 22s → 82s → …
 * → 385s}), while {@code network 0} — no peer surfaced a higher tip during the freeze (the
 * candidate fragments froze with the keepalive-masked ChainSync). During the freeze bean was a slot
 * leader, so it forged on the STALE tip and the network — which had moved on — orphaned it (0/3
 * post-restart adopted).
 *
 * <p><b>Why the existing gate missed it.</b> leios runs {@code --forge-veto off}, so {@code
 * ForgeSyncGate.legacyForgeSkip} governs. Its {@link ForgeSyncGate#caughtUp} #68 wall-clock
 * backstop only engages when the announced-tip signal is <em>stale</em> ({@code !networkTipFresh}).
 * But a keepalive-masked stall keeps peers announcing their (frozen) tips over ChainSync, so {@code
 * networkTipObservedAtMillis} keeps refreshing and {@code networkTipFresh} stays TRUE — the
 * backstop never fires — while the running-max network tip equals bean's own frozen tip ({@code
 * network 0}), so the announced-tip axis also passes. Both axes read "caught up" and bean forges
 * the stale tip.
 *
 * <p><b>The fix (#177).</b> An UNCONDITIONAL wall-clock staleness floor ({@link
 * ForgeSyncGate#tipTooStaleToForge}) is now applied in the OFF/MONITOR composite too (not just the
 * ENFORCE late-spin): a tip more than {@code --forge-max-slots-behind} (default 45) slots behind
 * wall-clock is {@link LegacySkip#TIP_TOO_STALE} regardless of the peer "fresh" signal, so bean
 * skips the leader slot instead of forging a guaranteed born-orphan. It fails open when bean is not
 * following a network (sole producer / devnet), preserving M3.5 liveness.
 *
 * <p>This pins the decision so it can never silently regress: the pre-#177 gate (no floor) FORGES
 * the 150-behind frozen tip; the #177 gate SKIPs it; a fresh tip still forges; and the
 * sole-producer path is never blocked.
 */
final class Regression_177_leios_follow_stall_stale_forge {

  private static final ChainOrder ORDER = ChainOrder.conway();
  private static final long K = 45; // --forge-max-slots-behind default

  // The live freeze: bean's frozen tip, and wall-clock 150 slots past it (behind wall-clock ~150s).
  private static final long FROZEN_TIP = 3_248_616L;
  private static final long WALL_STALLED =
      FROZEN_TIP + 150; // 150 slots behind — deep in the freeze

  /**
   * The exact composite {@code mayForge} evaluates, with the WALL-CLOCK FLOOR — null tip/candidate
   * views so the #101 fork sub-gate fails open and ONLY the caught-up gate + the #177 floor decide.
   * The crux: {@code networkTipFresh=true} (peers keep announcing) and the running-max network tip
   * == our frozen tip (the {@code network 0} symptom), so the caught-up gate passes.
   */
  private static LegacySkip skipWithFloor(
      ForgeVetoMode mode, long beanTip, long wallClock, boolean following) {
    return ForgeSyncGate.legacyForgeSkip(
        mode,
        beanTip,
        /* networkTipSlot= */ beanTip, // running max froze at our own tip ("network 0")
        wallClock,
        /* networkTipFresh= */ true, // keepalive-masked stall keeps the signal "fresh"
        /* ourTipView= */ null,
        /* bestCandidate= */ null,
        /* abandonOwnForkAtEqualHeight= */ true,
        ORDER,
        K,
        following);
  }

  /** The pre-#177 gate (no wall-clock floor) — the buggy behaviour that forged the born-orphan. */
  private static LegacySkip skipNoFloor(ForgeVetoMode mode, long beanTip, long wallClock) {
    return ForgeSyncGate.legacyForgeSkip(
        mode,
        beanTip,
        /* networkTipSlot= */ beanTip,
        wallClock,
        /* networkTipFresh= */ true,
        /* ourTipView= */ null,
        /* bestCandidate= */ null,
        /* abandonOwnForkAtEqualHeight= */ true,
        ORDER);
  }

  @Test
  void preFixGateForgesTheFrozenStaleTip() {
    // The bug as deployed: with a fresh peer signal at our own frozen tip, the pre-#177 gate reads
    // "caught up" and returns NONE (forge) — the exact stale forge the incident produced.
    assertEquals(
        LegacySkip.NONE,
        skipNoFloor(ForgeVetoMode.OFF, FROZEN_TIP, WALL_STALLED),
        "pre-#177: a 150-slot-behind frozen tip FORGES (no wall-clock floor) — the born-orphan");
  }

  @Test
  void fixSkipsTheFrozenStaleTipInOffAndMonitor() {
    // The #177 floor catches it in BOTH live modes: 150 slots behind wall-clock > K=45 ⇒
    // TIP_TOO_STALE.
    assertEquals(
        LegacySkip.TIP_TOO_STALE,
        skipWithFloor(ForgeVetoMode.OFF, FROZEN_TIP, WALL_STALLED, /* following= */ true),
        "OFF (the live leios mode) skips a tip 150 slots behind wall-clock");
    assertEquals(
        LegacySkip.TIP_TOO_STALE,
        skipWithFloor(ForgeVetoMode.MONITOR, FROZEN_TIP, WALL_STALLED, /* following= */ true),
        "MONITOR matches — the wall-clock floor governs OFF and MONITOR alike");
  }

  @Test
  void aFreshTipStillForges() {
    // A briefly-behind-but-live node (a few slots behind, ≤ K) must still forge — the floor must
    // not
    // suppress a healthy producer.
    assertEquals(
        LegacySkip.NONE,
        skipWithFloor(ForgeVetoMode.OFF, FROZEN_TIP, FROZEN_TIP + 5, /* following= */ true),
        "a tip only 5 slots behind wall-clock is fresh ⇒ forge");
    assertEquals(
        LegacySkip.NONE,
        skipWithFloor(ForgeVetoMode.OFF, FROZEN_TIP, FROZEN_TIP + K, /* following= */ true),
        "exactly K behind is still forgeable (the floor is strict >)");
  }

  @Test
  void enforceDefersToTheEventDrivenVeto() {
    // ENFORCE hands the stale-tip decision to the LateForgeSpinner, so the composite steps aside.
    assertEquals(
        LegacySkip.NONE,
        skipWithFloor(ForgeVetoMode.ENFORCE, FROZEN_TIP, WALL_STALLED, /* following= */ true),
        "ENFORCE defers the stale-tip decision to the bounded late-spin (legacy gate off)");
  }

  @Test
  void soleProducerIsNeverBlocked() {
    // A sole producer / devnet (never observed a peer tip) IS the chain — its own tip is never "too
    // stale". following=false ⇒ the floor fails open (protects M3.5 liveness).
    assertEquals(
        LegacySkip.NONE,
        skipWithFloor(ForgeVetoMode.OFF, FROZEN_TIP, FROZEN_TIP + 100_000, /* following= */ false),
        "a sole producer is never wall-clock-vetoed, even 100k slots behind (fail-open)");
  }
}
