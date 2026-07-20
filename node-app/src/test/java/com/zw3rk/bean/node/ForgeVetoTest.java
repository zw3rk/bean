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
  void behindBestValidatedChainWaitsThenSkips() {
    assertEquals(
        ForgeAction.WAIT, action(S - 5, 499, 500, true), "fresh but a peer chain is higher");
    assertEquals(ForgeAction.SKIP, action(S - 5, 499, 500, false), "still behind + window expired");
  }

  @Test
  void soleProducerForgesEvenWhenFarBehindWallClock() {
    long now = 1_000, deadline = 2_000;
    assertEquals(
        ForgeAction.FORGE,
        ForgeSyncGate.forgeAction(S - 100_000, 500, S, S, now, deadline, K, Long.MIN_VALUE, SOLE),
        "sole producer: veto disabled + no candidate ⇒ FORGE");
  }

  // ---- partitionVeto (feat/partition-forge-veto) --------------------------

  /** Guardrail 1: the flag OFF (default) never vetoes — even when a partition is CONFIRMED. */
  @Test
  void partitionVeto_disabledNeverVetoes() {
    assertFalse(
        ForgeSyncGate.partitionVeto(/* enabled= */ false, /* partitionConfirmed= */ true),
        "flag OFF ⇒ never veto (byte-identical to today), even under a confirmed partition");
    assertFalse(ForgeSyncGate.partitionVeto(false, false), "flag OFF + not confirmed ⇒ never veto");
  }

  /** GREEN: enabled AND a CONFIRMED partition ⇒ VETO (skip the elected slot). */
  @Test
  void partitionVeto_enabledAndConfirmedVetoes() {
    assertTrue(
        ForgeSyncGate.partitionVeto(/* enabled= */ true, /* partitionConfirmed= */ true),
        "flag ON + CONFIRMED partition ⇒ veto the elected slot");
  }

  /**
   * Guardrails 2–5: enabled but NOT confirmed (healthy delivering net / sole-producer devnet /
   * unconfigured density / single-peer / first-suspicion) ⇒ never veto — the predicate is false on
   * all those paths, so the producer keeps forging.
   */
  @Test
  void partitionVeto_enabledButNotConfirmedForges() {
    assertFalse(
        ForgeSyncGate.partitionVeto(/* enabled= */ true, /* partitionConfirmed= */ false),
        "flag ON but partition NOT confirmed ⇒ never veto (keep forging)");
  }
}
