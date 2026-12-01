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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.ForgeSyncGate;
import com.zw3rk.bean.node.ForgeSyncGate.LegacySkip;
import com.zw3rk.bean.node.NodeConfig.ForgeVetoMode;
import org.junit.jupiter.api.Test;

/**
 * Regression for #142: {@code --forge-veto monitor} must KEEP the forge-on-fork guard live.
 *
 * <p>The producer's {@code mayForge} chain-level gate (in {@code ProducerWiring}) wrapped BOTH the
 * caught-up skip and the #101 {@code onBestValidatedChain} fork-choice skip in {@code if
 * (forgeVetoMode == OFF)}. The event-driven veto's MONITOR branch, meanwhile, only LOGS its
 * FORGE/SKIP decision and then forges anyway (the de-risk telemetry deploy). So {@code --forge-veto
 * monitor} — the LIVE default on preview+preprod — was STRICTLY WEAKER than OFF: the fork-on-fork
 * guard was switched off in production, so bean forged born-orphans on stale/worse forks with no
 * guard, exactly during the enforce-calibration window.
 *
 * <p>The fix makes the three modes: OFF = the legacy caught-up + fork-choice skips only; MONITOR =
 * those SAME legacy skips <b>plus</b> logging the event-driven decision as calibration telemetry;
 * ENFORCE = the event-driven bounded-spin veto (which owns the stale-tip / fork-choice decision, so
 * the legacy chain-level skips step aside there). This pins that {@code
 * ForgeSyncGate.legacyForgeSkip} / {@code legacySkipsActive} applies the guard in MONITOR —
 * matching OFF and differing from the pre-fix MONITOR (which returned {@link LegacySkip#NONE} =
 * forged through).
 *
 * <p>RED against the shipped code (MONITOR forged through: {@code legacySkipsActive(MONITOR)} was
 * false ⇒ {@code legacyForgeSkip} returned {@link LegacySkip#NONE}); GREEN after the fix.
 */
final class Regression_142_forge_veto_monitor_keeps_guard {

  // A concrete slot geometry. Wall-clock is at WALL; the network sits at wall-clock.
  private static final long WALL = 1_000_000L;
  private static final long NET_TIP = WALL; // best peer-announced tip = wall-clock
  private static final boolean FRESH = true; // a fresh peer announcement (not a frozen running-max)

  // "behind" — bean's adopted tip trails the network by 200 slots (≫ MAX_SLOTS_BEHIND=50 and
  // ≫ MAX_SLOTS_BEHIND_WALLCLOCK=90): the caught-up gate must fire.
  private static final long BEAN_BEHIND_SLOT = WALL - 200;
  // "level" — within the healthy follow gap (5 ≪ 50): the caught-up gate must pass.
  private static final long BEAN_LEVEL_SLOT = WALL - 5;

  private static LegacySkip skip(
      ForgeVetoMode mode, long beanTipSlot, long ourBlockNo, long bestCandidateBlockNo) {
    return ForgeSyncGate.legacyForgeSkip(
        mode, beanTipSlot, NET_TIP, WALL, FRESH, ourBlockNo, bestCandidateBlockNo);
  }

  // ---- the mode contract (the exact bug locus)
  // ---------------------------------------------------

  @Test
  void legacySkipsAreActiveInOffAndMonitor_butNotEnforce() {
    // OFF and MONITOR both rely on the legacy chain-level guard; ENFORCE hands the decision to the
    // event-driven bounded spin. The pre-fix code had MONITOR == false here (the whole regression).
    assertTrue(ForgeSyncGate.legacySkipsActive(ForgeVetoMode.OFF), "OFF keeps the legacy guard");
    assertTrue(
        ForgeSyncGate.legacySkipsActive(ForgeVetoMode.MONITOR),
        "MONITOR must keep the legacy guard (the #142 fix) — not forge through");
    assertFalse(
        ForgeSyncGate.legacySkipsActive(ForgeVetoMode.ENFORCE),
        "ENFORCE hands the stale-tip / fork-choice decision to the event-driven veto");
  }

  // ---- caught-up guard: negative (behind ⇒ skip)
  // --------------------------------------------------

  @Test
  void monitorSkipsWhenBehindNetwork_matchingOff() {
    // The crux: when bean is behind, MONITOR must SKIP (BEHIND_NETWORK), exactly as OFF does — not
    // forge a born-orphan. bestCand = MIN_VALUE isolates the caught-up gate (fork gate fails open).
    LegacySkip off = skip(ForgeVetoMode.OFF, BEAN_BEHIND_SLOT, /* ourBlk= */ 500, Long.MIN_VALUE);
    LegacySkip monitor =
        skip(ForgeVetoMode.MONITOR, BEAN_BEHIND_SLOT, /* ourBlk= */ 500, Long.MIN_VALUE);
    assertEquals(LegacySkip.BEHIND_NETWORK, off, "OFF skips a tip 200 behind the network");
    assertEquals(
        LegacySkip.BEHIND_NETWORK,
        monitor,
        "MONITOR must skip a tip 200 behind — matching OFF, NOT forging through (#142)");
    assertEquals(monitor, off, "MONITOR now matches OFF's caught-up skip behaviour");
  }

  @Test
  void monitorForgedThroughWhenBehind_isTheRegressionBeingFixed() {
    // The pre-fix MONITOR returned NONE (forged through) even 200 slots behind. Assert the fixed
    // behaviour is the opposite — this assertion is exactly what flips RED→GREEN.
    LegacySkip monitor =
        skip(ForgeVetoMode.MONITOR, BEAN_BEHIND_SLOT, /* ourBlk= */ 500, Long.MIN_VALUE);
    assertEquals(
        LegacySkip.BEHIND_NETWORK,
        monitor,
        "the fixed MONITOR skips (does NOT return NONE / forge through) when behind");
  }

  // ---- fork-choice guard: negative (worse fork ⇒ skip)
  // --------------------------------------------

  @Test
  void monitorSkipsOnWorseValidatedFork_matchingOff() {
    // Level on slot (caught-up passes) but a validated peer chain is two blocks higher (502 >
    // 500): bean is on a worse fork. OFF and MONITOR must both skip (ON_WORSE_FORK) rather than
    // forge a height-battle born-orphan.
    LegacySkip off =
        skip(ForgeVetoMode.OFF, BEAN_LEVEL_SLOT, /* ourBlk= */ 500, /* bestCand= */ 502);
    LegacySkip monitor =
        skip(ForgeVetoMode.MONITOR, BEAN_LEVEL_SLOT, /* ourBlk= */ 500, /* bestCand= */ 502);
    assertEquals(
        LegacySkip.ON_WORSE_FORK, off, "OFF skips when a validated peer chain is two higher");
    assertEquals(
        LegacySkip.ON_WORSE_FORK,
        monitor,
        "MONITOR must skip a worse fork — matching OFF, NOT forging a born-orphan (#142)");
    assertEquals(monitor, off, "MONITOR now matches OFF's fork-choice skip behaviour");
  }

  @Test
  void monitorForgesAFairSlotBattleOneBehind_matchingOff() {
    // vetoge2 (peer ≥2 ahead): exactly one block higher (501 > 500) is a fair slot battle — our
    // forged block reaches the peer's height (Leios slot 3819712) — so OFF and MONITOR both forge
    // (NONE), never ON_WORSE_FORK.
    LegacySkip off =
        skip(ForgeVetoMode.OFF, BEAN_LEVEL_SLOT, /* ourBlk= */ 500, /* bestCand= */ 501);
    LegacySkip monitor =
        skip(ForgeVetoMode.MONITOR, BEAN_LEVEL_SLOT, /* ourBlk= */ 500, /* bestCand= */ 501);
    assertEquals(LegacySkip.NONE, off, "OFF forges one behind (fair slot battle)");
    assertEquals(
        LegacySkip.NONE, monitor, "MONITOR forges one behind — matching OFF (#142 + vetoge2)");
    assertEquals(monitor, off, "MONITOR still matches OFF one behind");
  }

  // ---- positive: forge when caught up + on the best chain
  // -----------------------------------------

  @Test
  void monitorForgesWhenLevelAndOnBestChain_matchingOff() {
    // The happy path: bean is level (5 behind ≪ 50) and on the best validated chain (501 >= 501).
    // No skip in either mode — the guard must not spuriously suppress a legitimate forge.
    LegacySkip off =
        skip(ForgeVetoMode.OFF, BEAN_LEVEL_SLOT, /* ourBlk= */ 501, /* bestCand= */ 501);
    LegacySkip monitor =
        skip(ForgeVetoMode.MONITOR, BEAN_LEVEL_SLOT, /* ourBlk= */ 501, /* bestCand= */ 501);
    assertEquals(LegacySkip.NONE, off, "OFF forges a level, on-best tip");
    assertEquals(
        LegacySkip.NONE, monitor, "MONITOR forges a level, on-best tip (no spurious skip)");
  }

  // ---- ENFORCE defers, and fail-open liveness holds in every mode
  // ---------------------------------

  @Test
  void enforceNeverSkipsHere_theEventDrivenVetoOwnsIt() {
    // In ENFORCE the legacy chain-level gate steps aside (NONE) even 200 behind on a worse fork —
    // the bounded late-spin (LateForgeSpinner) makes the decision instead.
    assertEquals(
        LegacySkip.NONE,
        skip(ForgeVetoMode.ENFORCE, BEAN_BEHIND_SLOT, /* ourBlk= */ 500, /* bestCand= */ 501),
        "ENFORCE hands the decision to the event-driven veto, not this chain-level gate");
  }

  @Test
  void soleProducerFailOpen_monitorStillForgesWithNoNetworkSignal() {
    // Liveness: with no peer-announced tip (networkTipSlot = MIN_VALUE) and no validated candidate,
    // both sub-gates fail open — a sole producer / single-peer devnet must still forge even in
    // MONITOR, far behind wall-clock. This guards against the fix over-suppressing production.
    LegacySkip monitor =
        ForgeSyncGate.legacyForgeSkip(
            ForgeVetoMode.MONITOR,
            /* beanTipSlot= */ WALL - 200,
            /* networkTipSlot= */ Long.MIN_VALUE,
            /* wallClockSlot= */ WALL,
            /* networkTipFresh= */ true,
            /* ourBlockNo= */ 500,
            /* bestCandidateBlockNo= */ Long.MIN_VALUE);
    assertEquals(
        LegacySkip.NONE, monitor, "sole producer fails open — MONITOR forges (M3.5 liveness)");
  }
}
