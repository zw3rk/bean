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

import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.SelectView;
import com.zw3rk.bean.node.ForgeSyncGate;
import com.zw3rk.bean.node.ForgeSyncGate.BestCandidateTip;
import com.zw3rk.bean.node.ForgeSyncGate.LegacySkip;
import com.zw3rk.bean.node.NodeConfig.ForgeVetoMode;
import org.junit.jupiter.api.Test;

/**
 * Regression for #177 — the leios (magic-164) FOLLOW-STALL → STALE-FORGE gate, <b>after
 * the peer-ahead-by-height recalibration</b> (the first #177 fix used a raw wall-clock slot floor
 * that MISCALIBRATED for the low-density net and was actively WEDGING the producer).
 *
 * <p><b>Why the original wall-clock floor was wrong.</b> leios runs {@code --forge-veto off}, so
 * {@code ForgeSyncGate.legacyForgeSkip} governs. The first #177 fix added an UNCONDITIONAL floor:
 * skip when bean's tip is &gt; {@code --forge-max-slots-behind} (45) slots behind wall-clock. But
 * on magic-164 (f=0.05, 1 s slots ⇒ 70-180 s block gaps) a <b>current head</b> is legitimately 45+
 * slots behind wall-clock between EVERY normal block — even when it IS the true tip. So the floor
 * skipped <em>legitimate</em> forges every gap (fewer blocks = worse), the exact symptom of the
 * wedge.
 *
 * <p><b>The recalibration.</b> Bean is "behind" not when the clock has moved on but when a PEER
 * has a higher block it is not receiving. The floor now gates on {@link
 * ForgeSyncGate#behindNetworkByHeight}: skip ({@link LegacySkip#TIP_TOO_STALE}) only when a
 * <em>validated</em> cross-peer candidate chain is at least two blocks above bean's adopted tip
 * (vetoge2: exactly one above is a fair slot battle our forge can still win — Leios slot
 * 3819712). When no peer is ≥2 ahead — the "network 0" state, a frozen tip with the running-max
 * peer height level with ours, or a single pending peer block — the frozen tip is a normal
 * inter-block gap and bean MUST still forge on it. It fails open when bean is not following a
 * network (sole producer / devnet).
 *
 * <p>This pins the corrected decision: a tip 150 slots behind wall-clock with NO peer ahead FORGES
 * (the miscalibration is gone — including exactly one above, the fair slot battle); a validated
 * peer two or more ahead by height SKIPs; the sole-producer
 * path is never blocked; ENFORCE defers to the event-driven veto.
 */
final class Regression_177_leios_follow_stall_stale_forge {

  private static final ChainOrder ORDER = ChainOrder.conway();

  // The live freeze: bean's frozen tip slot, and wall-clock 150 slots past it (behind wall-clock
  // ~150 s — the incident). On a low-density net this is a NORMAL inter-block gap, not staleness.
  private static final long FROZEN_TIP_SLOT = 3_248_616L;
  private static final long WALL_STALLED = FROZEN_TIP_SLOT + 150;
  private static final long BEAN_BLOCK = 900_000L; // bean's adopted tip block number

  private static SelectView view(long blockNo, long slot) {
    return new SelectView(blockNo, slot, new byte[0], 0, new byte[0]);
  }

  private static BestCandidateTip cand(long blockNo, long slot) {
    return new BestCandidateTip(view(blockNo, slot), new byte[32]);
  }

  /**
   * The exact composite {@code mayForge} evaluates. {@code networkTipFresh=true} and the
   * running-max network tip == our frozen tip slot ("network 0"), so the caught-up gate passes and
   * ONLY the peer-ahead-by-height floor + the equal-height VRF fork gate decide.
   */
  private static LegacySkip skip(
      ForgeVetoMode mode, SelectView ourTip, BestCandidateTip bestCandidate, boolean following) {
    return ForgeSyncGate.legacyForgeSkip(
        mode,
        /* beanTipSlot= */ ourTip.slot(),
        /* networkTipSlot= */ ourTip.slot(), // running max froze at our own tip ("network 0")
        WALL_STALLED,
        /* networkTipFresh= */ true, // keepalive-masked stall keeps the signal "fresh"
        ourTip,
        bestCandidate,
        /* abandonOwnForkAtEqualHeight= */ true,
        ORDER,
        following);
  }

  /** As {@link #skip} with {@code forgeOnPendingCandidate} on, as ProducerWiring passes it. */
  private static LegacySkip skipWired(SelectView ourTip, BestCandidateTip bestCandidate) {
    return ForgeSyncGate.legacyForgeSkip(
        ForgeVetoMode.OFF,
        ourTip.slot(),
        ourTip.slot(),
        WALL_STALLED,
        true,
        ourTip,
        bestCandidate,
        true,
        ORDER,
        true,
        /* forgeOnPendingCandidate= */ true);
  }

  @Test
  void lowDensityFrozenTipWithNoPeerAheadStillForges() {
    // THE KEY FIX: the tip is 150 slots behind wall-clock (a normal low-density gap) and NO peer is
    // ahead by height — the candidate is level with our tip (network 0). The old wall-clock floor
    // SKIPPED this (the wedge); the recalibrated gate FORGES it. A peer serving our own block back
    // (byte-identical candidate) is not "ahead", so the equal-height VRF gate also passes.
    SelectView ourTip = view(BEAN_BLOCK, FROZEN_TIP_SLOT);
    BestCandidateTip level = cand(BEAN_BLOCK, FROZEN_TIP_SLOT); // same height ⇒ no peer ahead
    assertEquals(
        LegacySkip.NONE,
        skip(ForgeVetoMode.OFF, ourTip, level, /* following= */ true),
        "OFF (the live leios mode): a current head far behind wall-clock but with no peer ahead"
            + " FORGES — no more mis-skipping legitimate low-density forges");
    assertEquals(
        LegacySkip.NONE,
        skip(ForgeVetoMode.MONITOR, ourTip, level, /* following= */ true),
        "MONITOR matches — the peer-ahead floor governs OFF and MONITOR alike");
  }

  @Test
  void aValidatedPeerStrictlyAheadByHeightSkips() {
    // The genuine "behind the network" case: a validated peer chain is at least two blocks above
    // bean's tip (vetoge2: one above is a fair slot battle our forge can still win) — forging from
    // two behind builds a strictly shorter chain, a guaranteed born-orphan. This is the signal
    // that replaces wall-clock lag; it fires in both live modes.
    SelectView ourTip = view(BEAN_BLOCK, FROZEN_TIP_SLOT);
    BestCandidateTip ahead =
        cand(BEAN_BLOCK + 3, FROZEN_TIP_SLOT + 3); // a peer holds 3 blocks more
    assertEquals(
        LegacySkip.TIP_TOO_STALE,
        skip(ForgeVetoMode.OFF, ourTip, ahead, /* following= */ true),
        "OFF skips when a validated peer chain is strictly higher by block number");
    assertEquals(
        LegacySkip.TIP_TOO_STALE,
        skip(ForgeVetoMode.MONITOR, ourTip, ahead, /* following= */ true),
        "MONITOR matches — provably behind the network by height ⇒ skip");
    // vetoge2: a gap of one never skips (fair slot battle), with or without the pending-block
    // wait — the ≥2-ahead rule subsumes the wait's adjacent-block carve-out (the flag is retained
    // for wiring compatibility but no longer changes the verdict). A gap of two or more cannot be
    // caught up by waiting, so it still skips.
    assertEquals(
        LegacySkip.NONE,
        skipWired(ourTip, cand(BEAN_BLOCK + 1, FROZEN_TIP_SLOT + 3)),
        "wait ON: exactly one block above forges (fair slot battle, Leios slot 3819712)");
    assertEquals(
        LegacySkip.NONE,
        skip(ForgeVetoMode.OFF, ourTip, cand(BEAN_BLOCK + 1, FROZEN_TIP_SLOT + 3),
            /* following= */ true),
        "wait OFF: one above forges too — the ≥2-ahead rule, not the wait, decides");
    for (long gap : new long[] {2, 3}) {
      assertEquals(
          LegacySkip.TIP_TOO_STALE,
          skipWired(ourTip, cand(BEAN_BLOCK + gap, FROZEN_TIP_SLOT + 3)),
          "wait ON: a gap of " + gap + " still skips");
    }
  }

  @Test
  void soleProducerIsNeverBlocked() {
    // A sole producer / devnet (never observed a peer tip) IS the chain: it has no validated
    // cross-peer candidate, so both the floor and the #101 fork gate fail open (protects M3.5
    // liveness), even with its tip far behind wall-clock.
    SelectView ourTip = view(BEAN_BLOCK, FROZEN_TIP_SLOT);
    assertEquals(
        LegacySkip.NONE,
        skip(ForgeVetoMode.OFF, ourTip, /* bestCandidate= */ null, /* following= */ false),
        "a sole producer (no candidate, not following a network) forges (fail-open)");
  }

  @Test
  void noValidatedCandidateFailsOpen() {
    // Single-peer bootstrap / a decode hiccup: no validated candidate snapshot ⇒ the floor fails
    // open (never blocks a devnet's only forger, exactly as the #101 fork gate does).
    SelectView ourTip = view(BEAN_BLOCK, FROZEN_TIP_SLOT);
    assertEquals(
        LegacySkip.NONE,
        skip(ForgeVetoMode.OFF, ourTip, /* bestCandidate= */ null, /* following= */ true),
        "no validated candidate ⇒ fail-open (forge)");
  }

  @Test
  void behindNetworkByHeightFloorPredicate() {
    // The pure floor predicate in isolation: it fires ONLY on a validated candidate at least two
    // blocks higher than our tip AND while following a network (vetoge2: one above is a fair slot
    // battle — Leios slot 3819712 — not evidence of a stall); a level candidate ("network 0"), a
    // not-following sole producer, and a null candidate/own-tip all fail open.
    SelectView ourTip = view(BEAN_BLOCK, FROZEN_TIP_SLOT);
    BestCandidateTip oneAbove = cand(BEAN_BLOCK + 1, FROZEN_TIP_SLOT + 1);
    BestCandidateTip twoAbove = cand(BEAN_BLOCK + 2, FROZEN_TIP_SLOT + 2);
    BestCandidateTip level = cand(BEAN_BLOCK, FROZEN_TIP_SLOT);
    assertFalse(
        ForgeSyncGate.behindNetworkByHeight(ourTip, oneAbove, /* following= */ true),
        "exactly one above while following ⇒ fair slot battle, NOT behind the network");
    assertTrue(
        ForgeSyncGate.behindNetworkByHeight(ourTip, twoAbove, /* following= */ true),
        "a validated peer two blocks higher while following ⇒ behind the network by height");
    assertFalse(
        ForgeSyncGate.behindNetworkByHeight(ourTip, level, /* following= */ true),
        "a candidate LEVEL with our tip (network 0) is not ahead ⇒ forge the current head");
    assertFalse(
        ForgeSyncGate.behindNetworkByHeight(ourTip, twoAbove, /* following= */ false),
        "not following a network (sole producer) ⇒ fail-open even with a higher candidate");
    assertFalse(
        ForgeSyncGate.behindNetworkByHeight(ourTip, null, /* following= */ true),
        "no validated candidate ⇒ fail-open");
  }

  @Test
  void enforceDefersToTheEventDrivenVeto() {
    // ENFORCE hands the stale-tip decision to the LateForgeSpinner, so the composite steps aside.
    SelectView ourTip = view(BEAN_BLOCK, FROZEN_TIP_SLOT);
    BestCandidateTip ahead = cand(BEAN_BLOCK + 3, FROZEN_TIP_SLOT + 3);
    assertEquals(
        LegacySkip.NONE,
        skip(ForgeVetoMode.ENFORCE, ourTip, ahead, /* following= */ true),
        "ENFORCE defers the stale-tip decision to the bounded late-spin (legacy gate off)");
  }
}
