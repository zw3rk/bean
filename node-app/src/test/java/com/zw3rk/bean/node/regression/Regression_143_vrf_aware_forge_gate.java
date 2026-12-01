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
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Regression for P1.1 / #143: the producer forge gate must be <b>VRF-aware</b> at equal height, not
 * height-only.
 *
 * <p>{@code ForgeSyncGate.onBestValidatedChain} was HEIGHT-ONLY ({@code ourBlockNo >=
 * bestCandidateBlockNo}) — decoupled from the VRF-correct cross-peer selector ({@code
 * MultiPeerFollower.selectAndMaybeSwitch}, which folds the Praos {@link ChainOrder}). At equal
 * height the gate therefore PASSED on a sibling fork the selector would (correctly) reject on the
 * VRF tiebreak, so bean forged a same-height sibling that loses fork choice the instant the
 * selector runs — a born-orphan at reorg-depth 1–3 (the "465–1301 BlockFetch pulls, still orphaned"
 * class: the block diffused fine, it was on the losing side of the tie).
 *
 * <p>The fix adds a VRF-aware overload whose equal-height branch consults the SAME shipped {@link
 * ChainOrder#preferCandidate} the selector uses — gated behind the {@code
 * NodeConfig.abandonOwnForkAtEqualHeight()} policy — so the forge gate and fork choice can never
 * disagree: bean keeps forging when its own VRF <em>wins</em> the tie and abandons only when it
 * <em>loses</em>.
 *
 * <p><b>Synthetic ground truth</b> (no oracle): over a corpus of equal-height fork
 * pairs with hand-chosen VRF/opcert/slot geometry, the gate's skip/forge decision is asserted
 * <em>byte-exact against {@code ChainOrder.preferCandidate}</em> — the winner is known by
 * construction, no external oracle. RED against the height-only gate (which forges through the
 * lost-VRF tie); GREEN once the equal-height VRF branch lands.
 */
final class Regression_143_vrf_aware_forge_gate {

  private static final ChainOrder ORDER = ChainOrder.conway(); // RestrictedVRFTiebreaker 5
  private static final boolean ABANDON = true; // the no-relay multi-peer producer policy (leios)

  private static final byte[] ISSUER_A = filled(28, 0xA1);
  private static final byte[] ISSUER_B = filled(28, 0xB2);
  private static final byte[] HASH = filled(32, 0xCC); // an arbitrary candidate identity hash

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A tip view whose 64-byte VRF output is a single byte value repeated (for easy ordering). */
  private static SelectView view(
      long blockNo, long slot, byte[] issuer, long issueNo, int vrfByte) {
    return new SelectView(blockNo, slot, issuer, issueNo, filled(64, vrfByte));
  }

  private static BestCandidateTip cand(SelectView view) {
    return new BestCandidateTip(view, HASH);
  }

  private static boolean forge(SelectView ourTip, SelectView candidate, boolean abandon) {
    return ForgeSyncGate.onBestValidatedChain(ourTip, cand(candidate), abandon, ORDER);
  }

  // ── the crux: at equal height the gate must match ChainOrder.preferCandidate byte-exact
  // ─────────

  @Test
  void equalHeight_beanVrfLoses_skips() {
    // Same height, same-slot different-issuer fork; the candidate has the SMALLER VRF (0x40 <
    // 0x80),
    // so the candidate wins the Praos tiebreak → bean is on the LOSING fork → the gate must SKIP.
    // The height-only gate forged through here (100 >= 100) — a born-orphan. This is the RED locus.
    SelectView ours = view(100, 50, ISSUER_A, 0, 0x80);
    SelectView candidate = view(100, 52, ISSUER_B, 0, 0x40);
    assertTrue(ORDER.preferCandidate(ours, candidate), "sanity: the candidate wins the VRF tie");
    assertFalse(
        forge(ours, candidate, ABANDON),
        "bean's VRF LOSES the equal-height tie ⇒ SKIP (do not forge a born-orphan)");
  }

  @Test
  void equalHeight_beanVrfWins_forges() {
    // Same geometry but bean has the SMALLER VRF (0x40 < 0x80) ⇒ bean WINS the tie ⇒ keep forging.
    // A legitimately-won equal-height tie must NEVER be surrendered (the anti-strand guard).
    SelectView ours = view(100, 50, ISSUER_A, 0, 0x40);
    SelectView candidate = view(100, 52, ISSUER_B, 0, 0x80);
    assertFalse(ORDER.preferCandidate(ours, candidate), "sanity: our VRF wins the tie");
    assertTrue(
        forge(ours, candidate, ABANDON), "bean's VRF WINS the equal-height tie ⇒ keep forging");
  }

  @Test
  void equalHeight_gateMatchesPreferCandidateByteExact_overTheCorpus() {
    // The acceptance predicate: forge == !preferCandidate(ourTip, candidate) on EVERY equal-height
    // pair. Each pair's winner is known by construction (synthetic ground truth), so this pins the
    // gate to the shipped comparator with no external oracle.
    SelectView[] fixtures = {
      view(100, 50, ISSUER_A, 0, 0x80), // reference own tip
      view(100, 52, ISSUER_B, 0, 0x40), // candidate: smaller VRF within window ⇒ candidate wins
      view(100, 50, ISSUER_B, 0, 0xC0), // candidate: larger VRF within window ⇒ ours wins
      view(100, 51, ISSUER_B, 0, 0x80), // candidate: equal VRF ⇒ neither preferred (keep ours)
      view(100, 57, ISSUER_B, 0, 0x01), // candidate: smaller VRF but slotDist 7 > 5 ⇒ incomparable
      view(100, 50, ISSUER_A, 3, 0x80), // candidate: same slot+issuer, higher opcert ⇒ candidate
      view(100, 50, ISSUER_A, 0, 0x80), // candidate: byte-identical to ours (peer serving us back)
    };
    SelectView ours = fixtures[0];
    for (SelectView candidate : fixtures) {
      boolean expectedForge = !ORDER.preferCandidate(ours, candidate);
      assertEquals(
          expectedForge,
          forge(ours, candidate, ABANDON),
          "equal-height forge decision must equal !preferCandidate for candidate VRF/opcert "
              + candidate.issueNo()
              + "/slot "
              + candidate.slot());
    }
  }

  @Test
  void equalHeight_higherOpcertCandidateSkips() {
    // Clause 2a: same slot + issuer, the candidate carries a higher operational-cert counter ⇒ it
    // wins fork choice (opcert rotation / self-issue) ⇒ bean must SKIP its own lower-counter tip.
    SelectView ours = view(100, 50, ISSUER_A, 3, 0x80);
    SelectView candidate = view(100, 50, ISSUER_A, 4, 0x80);
    assertTrue(ORDER.preferCandidate(ours, candidate), "sanity: higher opcert wins");
    assertFalse(forge(ours, candidate, ABANDON), "a higher-opcert equal-height candidate ⇒ SKIP");
  }

  // ── the policy gate: OFF keeps the strict height-only forge (relayed producer / preview+preprod)
  // ─

  @Test
  void equalHeight_policyOff_forgesEvenWhenBeanVrfLoses() {
    // With the abandon policy OFF (a relayed producer whose forge reaches the network), the strict
    // equal-height behaviour is preserved: bean keeps forging on the tie it holds — byte-identical
    // to the height-only gate. Only the no-relay producer arms the VRF-aware abandon.
    SelectView ours = view(100, 50, ISSUER_A, 0, 0x80); // our VRF loses to the candidate below
    SelectView candidate = view(100, 52, ISSUER_B, 0, 0x40);
    assertTrue(ORDER.preferCandidate(ours, candidate), "sanity: the candidate wins the VRF tie");
    assertTrue(
        forge(ours, candidate, /* abandon= */ false),
        "policy OFF ⇒ equal-height stays height-only (relayed producer keeps forging the tie)");
  }

  // ── height clauses unchanged (independent of the VRF branch + the policy)
  // ────────────────────────

  @Test
  void higherCandidateSkips_lowerCandidateForges() {
    SelectView ours = view(100, 50, ISSUER_A, 0, 0x80);
    SelectView oneAbove = view(101, 51, ISSUER_B, 0, 0x01); // fair slot battle, not a skip
    SelectView twoAbove = view(102, 52, ISSUER_B, 0, 0x01); // longer chain: worse VRF is irrelevant
    SelectView lower = view(99, 49, ISSUER_B, 0, 0x01);
    for (boolean abandon : new boolean[] {true, false}) {
      // vetoge2 (peer ≥2 ahead): exactly one behind forges (Leios slot 3819712); two or more
      // behind skips.
      assertTrue(forge(ours, oneAbove, abandon), "one behind a validated chain ⇒ forge");
      assertFalse(forge(ours, twoAbove, abandon), "two behind a validated chain ⇒ SKIP");
      assertTrue(forge(ours, lower, abandon), "strictly ahead of every candidate ⇒ forge");
    }
  }

  // ── fail-open liveness (single-peer / sole-producer / no tip)
  // ────────────────────────────────────

  @Test
  void noCandidateSnapshot_failsOpen() {
    SelectView ours = view(100, 50, ISSUER_A, 0, 0x80);
    assertTrue(
        ForgeSyncGate.onBestValidatedChain(ours, /* best= */ null, ABANDON, ORDER),
        "no validated candidate (single-peer / sole producer) ⇒ fail-open, may lead");
  }

  @Test
  void noOwnTip_failsOpen() {
    SelectView candidate = view(5, 5, ISSUER_B, 0, 0x01);
    assertTrue(
        ForgeSyncGate.onBestValidatedChain(/* ourTip= */ null, cand(candidate), ABANDON, ORDER),
        "no adopted tip (bootstrap) ⇒ fail-open (the caught-up gate governs the no-tip case)");
  }

  // ── the composite mayForge gate (legacyForgeSkip) is VRF-aware in OFF + MONITOR
  // ──────────────────

  private static final long WALL = 1_000_000L;

  private static LegacySkip skip(
      ForgeVetoMode mode, SelectView ourTip, BestCandidateTip best, boolean abandon) {
    // Level with the network on slot (caught-up passes) so the fork-choice sub-gate is exercised.
    return ForgeSyncGate.legacyForgeSkip(
        mode,
        /* beanTipSlot= */ ourTip.slot(),
        /* networkTipSlot= */ WALL,
        /* wallClockSlot= */ WALL,
        /* networkTipFresh= */ true,
        ourTip,
        best,
        abandon,
        ORDER);
  }

  @Test
  void composite_monitorSkipsEqualHeightLostVrfFork() {
    // The live locus: on preview/preprod's MONITOR default, an equal-height fork bean LOSES on the
    // VRF must be skipped by mayForge — not forged as a born-orphan. OFF matches.
    SelectView ours = view(100, WALL - 3, ISSUER_A, 0, 0x80);
    BestCandidateTip lostVrf = cand(view(100, WALL - 1, ISSUER_B, 0, 0x40));
    assertEquals(
        LegacySkip.ON_WORSE_FORK,
        skip(ForgeVetoMode.MONITOR, ours, lostVrf, ABANDON),
        "MONITOR skips an equal-height fork bean loses on the VRF tiebreak (#143)");
    assertEquals(
        LegacySkip.ON_WORSE_FORK,
        skip(ForgeVetoMode.OFF, ours, lostVrf, ABANDON),
        "OFF matches — the VRF-aware fork gate governs both");
  }

  @Test
  void composite_monitorForgesEqualHeightWonVrfFork() {
    // Bean WINS the equal-height VRF tie ⇒ no skip (never surrender a legitimately-won tie).
    SelectView ours = view(100, WALL - 3, ISSUER_A, 0, 0x40);
    BestCandidateTip wonVrf = cand(view(100, WALL - 1, ISSUER_B, 0, 0x80));
    assertEquals(
        LegacySkip.NONE,
        skip(ForgeVetoMode.MONITOR, ours, wonVrf, ABANDON),
        "MONITOR forges an equal-height fork bean wins on the VRF tiebreak");
  }

  @Test
  void composite_enforceDefersToEventDrivenVeto() {
    // ENFORCE hands the stale-tip / fork-choice decision to the bounded late-spin, so the composite
    // chain-level gate steps aside even on a lost-VRF equal-height fork.
    SelectView ours = view(100, WALL - 3, ISSUER_A, 0, 0x80);
    BestCandidateTip lostVrf = cand(view(100, WALL - 1, ISSUER_B, 0, 0x40));
    assertEquals(
        LegacySkip.NONE,
        skip(ForgeVetoMode.ENFORCE, ours, lostVrf, ABANDON),
        "ENFORCE defers the fork-choice decision to the event-driven veto");
  }
}
