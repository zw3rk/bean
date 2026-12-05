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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.ForgeSyncGate.ForgeAction;
import org.junit.jupiter.api.Test;

/**
 * The wall-clock forge veto + the bounded late-spin decision (event-driven-forge-veto.md). Pure
 * decisions: {@link ForgeSyncGate#tipTooStaleToForge} (a tip more than K slots behind wall-clock is
 * a guaranteed-orphan parent) and {@link ForgeSyncGate#forgeAction} (FORGE the fresh/best/valid
 * parent now, WAIT within the late-spin window for the follow to deliver a fresh tip, else SKIP).
 */
final class ForgeVetoTest {

  private static final long K = 45; // max slots behind wall-clock (a sensible Preview default)
  private static final long S = 115_565_000L; // a leader slot
  private static final boolean FOLLOWING = true;
  private static final boolean SOLE = false; // sole producer / devnet — no real network to lag

  // ---- tipTooStaleToForge -------------------------------------------------

  @Test
  void freshTipIsNotTooStale() {
    assertFalse(ForgeSyncGate.tipTooStaleToForge(S - 5, S, K, FOLLOWING), "5 behind ≪ K");
  }

  @Test
  void tipBeyondKBehindWallClockIsTooStale() {
    assertTrue(ForgeSyncGate.tipTooStaleToForge(S - 70, S, K, FOLLOWING), "70 behind > K=45");
  }

  @Test
  void exactlyKBehindStillForges_oneBeyondIsStale() {
    assertFalse(ForgeSyncGate.tipTooStaleToForge(S - K, S, K, FOLLOWING), "exactly K is fine");
    assertTrue(ForgeSyncGate.tipTooStaleToForge(S - K - 1, S, K, FOLLOWING), "one past K is stale");
  }

  @Test
  void soleProducerIsNeverTooStale_devnetLiveness() {
    // No real network ⇒ bean's own tip IS the tip ⇒ never veto (protects M3.5 sole-producer
    // forging).
    assertFalse(
        ForgeSyncGate.tipTooStaleToForge(S - 100_000, S, K, SOLE), "sole producer never vetoed");
  }

  @Test
  void noTipWhileFollowingIsTooStale() {
    assertTrue(
        ForgeSyncGate.tipTooStaleToForge(Long.MIN_VALUE, S, K, FOLLOWING), "no tip + behind");
  }

  // ---- forgeAction (FORGE / WAIT / SKIP) ----------------------------------

  /** now < deadline ⇒ inside the late-spin window. */
  private static ForgeAction action(
      long tipSlot, long tipBlockNo, long bestCand, boolean inWindow) {
    long now = 1_000, deadline = inWindow ? 2_000 : 1_000; // now>=deadline ⇒ window expired
    return ForgeSyncGate.forgeAction(
        tipSlot, tipBlockNo, S, S, now, deadline, K, bestCand, FOLLOWING);
  }

  @Test
  void freshBestValidParentForgesNow() {
    assertEquals(
        ForgeAction.FORGE, action(S - 5, 500, 500, true), "fresh + on-best + slot<S ⇒ FORGE");
  }

  @Test
  void staleTipWithinWindowWaits() {
    assertEquals(ForgeAction.WAIT, action(S - 70, 500, 500, true), "stale, but window open ⇒ WAIT");
  }

  @Test
  void staleTipPastWindowSkips() {
    assertEquals(
        ForgeAction.SKIP, action(S - 70, 500, 500, false), "stale + window expired ⇒ SKIP");
  }

  @Test
  void tipAtOrPastOurSlotSkips_slotIsGone() {
    assertEquals(ForgeAction.SKIP, action(S, 500, 500, true), "tip.slot == S ⇒ slot taken ⇒ SKIP");
    assertEquals(ForgeAction.SKIP, action(S + 1, 500, 500, true), "tip.slot > S ⇒ SKIP");
  }

  @Test
  void oneBehindIsAFairSlotBattle_twoBehindWaitsThenSkips() {
    // vetoge2 (peer ≥2 ahead): one behind forges at once (Leios slot 3819712); two behind waits
    // for the follow within the window, else skips.
    assertEquals(
        ForgeAction.FORGE, action(S - 5, 499, 500, true), "one behind ⇒ fair battle, forge");
    assertEquals(
        ForgeAction.FORGE, action(S - 5, 499, 500, false), "one behind ⇒ forge, window or not");
    assertEquals(
        ForgeAction.WAIT, action(S - 5, 498, 500, true), "two behind + window open ⇒ WAIT");
    assertEquals(
        ForgeAction.SKIP, action(S - 5, 498, 500, false), "two behind + window expired ⇒ SKIP");
  }

  @Test
  void soleProducerForgesEvenWhenFarBehindWallClock() {
    long now = 1_000, deadline = 2_000;
    assertEquals(
        ForgeAction.FORGE,
        ForgeSyncGate.forgeAction(S - 100_000, 500, S, S, now, deadline, K, Long.MIN_VALUE, SOLE),
        "sole producer: veto disabled + no candidate ⇒ FORGE");
  }

  // ---- partitionVetoDecision + mode grammar (feat/partition-forge-veto) ---

  private static final boolean CONFIRMED = true;
  private static final boolean NOT_CONFIRMED = false;

  /** Guardrail 1: mode OFF (default) never vetoes — even when a partition is CONFIRMED. */
  @Test
  void partitionVeto_offNeverVetoes() {
    assertEquals(
        ForgeSyncGate.PartitionVetoDecision.FORGE,
        ForgeSyncGate.partitionVetoDecision(ForgeSyncGate.PartitionVetoMode.OFF, CONFIRMED),
        "OFF ⇒ FORGE (byte-identical to today), even under a confirmed partition");
    assertEquals(
        ForgeSyncGate.PartitionVetoDecision.FORGE,
        ForgeSyncGate.partitionVetoDecision(ForgeSyncGate.PartitionVetoMode.OFF, NOT_CONFIRMED));
  }

  /** ENFORCE + confirmed ⇒ VETO (skip the elected slot). */
  @Test
  void partitionVeto_enforceConfirmedVetoes() {
    assertEquals(
        ForgeSyncGate.PartitionVetoDecision.VETO,
        ForgeSyncGate.partitionVetoDecision(ForgeSyncGate.PartitionVetoMode.ENFORCE, CONFIRMED),
        "ENFORCE + CONFIRMED ⇒ veto the elected slot");
  }

  /** MONITOR + confirmed ⇒ MONITOR_LOG (log a would-veto line, but the block is still forged). */
  @Test
  void partitionVeto_monitorConfirmedLogsButForges() {
    assertEquals(
        ForgeSyncGate.PartitionVetoDecision.MONITOR_LOG,
        ForgeSyncGate.partitionVetoDecision(ForgeSyncGate.PartitionVetoMode.MONITOR, CONFIRMED),
        "MONITOR + CONFIRMED ⇒ would-veto log, then forge (soak-then-enforce)");
  }

  /**
   * Guardrails 2–5: NOT confirmed (healthy delivering net / sole-producer devnet / unconfigured
   * density / single-peer / first-suspicion) ⇒ FORGE in EVERY mode — the predicate is false on all
   * those paths, so the producer keeps forging.
   */
  @Test
  void partitionVeto_notConfirmedForgesInEveryMode() {
    for (ForgeSyncGate.PartitionVetoMode mode : ForgeSyncGate.PartitionVetoMode.values()) {
      assertEquals(
          ForgeSyncGate.PartitionVetoDecision.FORGE,
          ForgeSyncGate.partitionVetoDecision(mode, NOT_CONFIRMED),
          "not confirmed ⇒ FORGE regardless of mode (" + mode + ")");
    }
  }

  /**
   * The exact flag grammar: {@code off|monitor|enforce} plus the legacy boolean ({@code
   * true→ENFORCE}, {@code false→OFF}); unset / blank / unknown ⇒ OFF (the safe default).
   */
  @Test
  void partitionVetoMode_parseGrammar() {
    assertEquals(ForgeSyncGate.PartitionVetoMode.OFF, ForgeSyncGate.PartitionVetoMode.parse(null));
    assertEquals(ForgeSyncGate.PartitionVetoMode.OFF, ForgeSyncGate.PartitionVetoMode.parse(""));
    assertEquals(ForgeSyncGate.PartitionVetoMode.OFF, ForgeSyncGate.PartitionVetoMode.parse("off"));
    assertEquals(
        ForgeSyncGate.PartitionVetoMode.MONITOR, ForgeSyncGate.PartitionVetoMode.parse("monitor"));
    assertEquals(
        ForgeSyncGate.PartitionVetoMode.MONITOR,
        ForgeSyncGate.PartitionVetoMode.parse("  MONITOR  "),
        "case-insensitive + trimmed");
    assertEquals(
        ForgeSyncGate.PartitionVetoMode.ENFORCE, ForgeSyncGate.PartitionVetoMode.parse("enforce"));
    // Legacy boolean grammar (back-compat with the first boolean flag).
    assertEquals(
        ForgeSyncGate.PartitionVetoMode.ENFORCE,
        ForgeSyncGate.PartitionVetoMode.parse("true"),
        "legacy true ⇒ ENFORCE");
    assertEquals(
        ForgeSyncGate.PartitionVetoMode.OFF,
        ForgeSyncGate.PartitionVetoMode.parse("false"),
        "legacy false ⇒ OFF");
    assertEquals(
        ForgeSyncGate.PartitionVetoMode.OFF,
        ForgeSyncGate.PartitionVetoMode.parse("bogus"),
        "unknown ⇒ OFF (a mis-configured flag never changes forging)");
  }
}
