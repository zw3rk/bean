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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** The producer caught-up gate ({@link ForgeSyncGate}) — lead only when level with the network. */
final class ForgeSyncGateTest {

  private static final long MAX = ForgeSyncGate.MAX_SLOTS_BEHIND;
  private static final long MAXW = ForgeSyncGate.MAX_SLOTS_BEHIND_WALLCLOCK;

  /** Shorthand: the gate with the package tolerances, naming the fresh-signal flag. */
  private static boolean caughtUp(long beanTip, long netTip, long wallClock, boolean netFresh) {
    return ForgeSyncGate.caughtUp(beanTip, netTip, wallClock, netFresh, MAX, MAXW);
  }

  @Test
  void caughtUpWhenLevelWithTheNetworkTip() {
    assertTrue(caughtUp(115_194_538L, 115_194_538L, 115_194_538L, true), "tip == network == wall");
    assertTrue(
        caughtUp(200L, 100L, 200L, true), "ahead of the announced tip, level with wall-clock");
  }

  @Test
  void caughtUpWithinTheNetworkToleranceButNotBeyond() {
    assertTrue(
        caughtUp(100L, 100L + MAX, 100L + MAX, true), "exactly MAX behind network still leads");
    assertFalse(
        caughtUp(100L, 100L + MAX + 1, 100L + MAX + 1, true), "one past MAX network ⇒ skip");
  }

  @Test
  void behindNetworkTipSkips_theObservedOrphanScenario() {
    // The redeploy orphan: bean forged at slot 115194538 on a tip of 115194396 — 142 slots behind.
    assertFalse(
        caughtUp(115_194_396L, 115_194_538L, 115_194_538L, true),
        "142 slots behind the network tip must not lead (the catch-up orphan)");
  }

  @Test
  void unknownNetworkTipFailsOpenWhenLevelWithWallClock() {
    // No peer announcement yet (Long.MIN_VALUE) but our tip is level with wall-clock ⇒ caught up.
    assertTrue(
        caughtUp(115_194_538L, Long.MIN_VALUE, 115_194_538L, false),
        "unknown network tip + level vs wall-clock ⇒ caught up");
  }

  @Test
  void noLocalTipButKnownNetworkIsBehind() {
    // Genesis / no adopted tip while the network is at slot 100 ⇒ we are behind (and must not
    // underflow the subtraction into a false "caught up").
    assertFalse(caughtUp(Long.MIN_VALUE, 100L, 100L, true), "no tip vs a live network ⇒ behind");
  }

  @Test
  void soleGenesisProducerWithNoTipAndNoNetworkLeads() {
    // T1.6 from-genesis bootstrap: a snapshot-less devnet's only producer has NO adopted tip
    // (beanTip = MIN_VALUE) and NO known network tip (netTip = MIN_VALUE — the sole-producer
    // supplier), but its systemStart is in the past so wall-clock has advanced (e.g. slot 4180).
    // It IS the genesis producer — nothing to catch up to — so it must lead, else the deadlock:
    // no tip ⇒ "behind" ⇒ never forge ⇒ no tip. (Regression: this returned false before the fix.)
    assertTrue(
        caughtUp(Long.MIN_VALUE, Long.MIN_VALUE, 4180L, true),
        "no tip + no known network (sole genesis producer) ⇒ lead, even with wall-clock advanced");
    assertTrue(
        caughtUp(Long.MIN_VALUE, Long.MIN_VALUE, 4180L, false),
        "stale signal does not change the sole-producer verdict (no network to be behind of)");
    // Guard the boundary with the known-network case (noLocalTipButKnownNetworkIsBehind): the
    // moment a peer tip IS known, no-tip-bean is genuinely behind and must wait.
    assertFalse(
        caughtUp(Long.MIN_VALUE, 0L, 4180L, true),
        "no tip but a network tip IS known (even slot 0) ⇒ behind, must catch up");
  }

  // ---- #68: wall-clock liveness backstop (the 4400466 frozen-running-max wedge) -----------

  @Test
  void frozenRunningMaxTipWhileFarBehindWallClockMustSkip() {
    // The wedge: the follow stalled, so the running-max network tip FROZE at our own tip (gap 0).
    // The old gate read networkTip - beanTip = 0 ⇒ "caught up" ⇒ forged on a 404-slot-stale tip.
    long beanTip = 115_285_913L;
    long frozenNet = 115_285_913L; // running max frozen at our tip
    long wall = 115_286_317L; // wall-clock advanced 404 slots past it
    assertFalse(
        caughtUp(beanTip, frozenNet, wall, false),
        "frozen tip + 404 behind wall-clock + no fresh signal ⇒ blind follow, must NOT forge");
    // …but the SAME numbers with a FRESH announcement mean the network really is at that tip
    // (a genuine quiet stretch, follow alive) ⇒ lead to end the gap.
    assertTrue(
        caughtUp(beanTip, frozenNet, wall, true),
        "a fresh announcement at that tip proves the follow is live ⇒ may lead");
  }

  @Test
  void freshSignalLeadsEvenWhenBehindWallClock_quietNetwork() {
    // Level with a FRESH network tip, both >MAXW behind wall-clock (a genuine network-wide quiet
    // stretch). A fresh signal proves we are at the real tip ⇒ forge, do not over-suppress.
    assertTrue(
        caughtUp(115_000_000L, 115_000_000L, 115_000_000L + MAXW + 50, true),
        "fresh + level with network, only behind wall-clock ⇒ still leads (ends the quiet gap)");
  }

  @Test
  void wallClockBackstopBoundary_whenSignalStale() {
    assertTrue(
        caughtUp(100L, Long.MIN_VALUE, 100L + MAXW, false), "exactly MAXW behind wall ⇒ leads");
    assertFalse(
        caughtUp(100L, Long.MIN_VALUE, 100L + MAXW + 1, false),
        "one past MAXW behind wall-clock with no fresh signal ⇒ blind, skip");
  }

  // ── onBestValidatedChain: the fork-choice gate (#101) — by block HEIGHT, validated candidates ──

  @Test
  void onBestValidatedChain_levelOrAheadMayLead() {
    assertTrue(
        ForgeSyncGate.onBestValidatedChain(100L, 100L), "level with the best validated chain");
    assertTrue(
        ForgeSyncGate.onBestValidatedChain(101L, 100L), "ahead of every validated candidate");
  }

  @Test
  void onBestValidatedChain_oneBehindForges_twoOrMoreBehindSkips() {
    // vetoge2 (peer ≥2 ahead): exactly one behind is a fair slot battle — our forged block
    // reaches the peer's height and may win the Praos tiebreak (Leios slot 3819712) — so only a
    // gap of two or more skips.
    assertTrue(
        ForgeSyncGate.onBestValidatedChain(100L, 101L),
        "one block behind a validated peer chain ⇒ fair slot battle, forge");
    assertFalse(
        ForgeSyncGate.onBestValidatedChain(100L, 102L),
        "two blocks behind a validated peer chain ⇒ our forge builds a shorter chain, skip");
    assertFalse(
        ForgeSyncGate.onBestValidatedChain(100L, 134L), "well behind a validated chain ⇒ skip");
  }

  @Test
  void onBestValidatedChain_noCandidateKnownFailsOpen() {
    assertTrue(
        ForgeSyncGate.onBestValidatedChain(100L, Long.MIN_VALUE),
        "no validated peer candidate (single-peer / sole producer) ⇒ fail-open, may lead");
    assertTrue(
        ForgeSyncGate.onBestValidatedChain(-1L, Long.MIN_VALUE),
        "genesis sole producer (no tip, no candidate) ⇒ fail-open");
  }

  @Test
  void onBestValidatedChain_noTipButPeersHaveChainSkips() {
    assertFalse(
        ForgeSyncGate.onBestValidatedChain(-1L, 5L),
        "we have no adopted tip but a peer has a validated chain ⇒ behind, skip");
  }
}
