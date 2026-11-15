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

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.storage.ChainDb;
import java.util.HashMap;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression for finding <b>A1</b> of the 2026-09-08 adversarial review, pinning the gate's
 * <b>policy</b>: what {@link MultiPeerBranchLedgerGate} does when it cannot judge a branch, and
 * what monitor versus enforce mean.
 *
 * <p>The central property is the one the review is emphatic about: <b>enforce must not adopt what
 * it could not check</b>. A branch forking below our tip needs its ancestor UTxO, reward accounts,
 * certificate and governance state, and the protocol version historically enacted at that ancestor.
 * None of that is reconstructible at this seam, and a cloned copy of the currently-enacted major is
 * expressly not a substitute for it. So such a branch is reported {@code STATE_UNAVAILABLE} — never
 * silently judged against live-tip state, and never quietly passed off as validated.
 */
final class Regression_a1_branch_gate_policy {

  private static ReorgCoordinator.ForkBlock forkBlock(long slot, byte[] raw) {
    byte[] hash = new byte[32];
    hash[31] = (byte) slot;
    return new ReorgCoordinator.ForkBlock(
        new ChainDb.Block(slot, slot, hash, new byte[32], new byte[0], raw),
        new LedgerPoint(slot, hash),
        raw);
  }

  private static MultiPeerBranchLedgerGate gate(MultiPeerBranchLedgerGate.Mode mode) {
    return new MultiPeerBranchLedgerGate(
        new BlockValidator(new HashMap<>(), null, -1), mode, /* strictWireEnforce= */ false);
  }

  // ── A branch forking below our tip cannot be judged here ─────────────────────────────────────

  @Test
  void aBranchThatIsNotAForwardExtensionIsReportedUnavailableNotValid() {
    MultiPeerBranchLedgerGate g = gate(MultiPeerBranchLedgerGate.Mode.MONITOR);
    var verdict = g.validate(/* forwardExtend= */ false, List.of(forkBlock(7, new byte[] {1})));
    assertEquals(
        ChainDbReorgExecutor.BranchLedgerValidator.Decision.STATE_UNAVAILABLE,
        verdict.decision(),
        "ancestor state for a competing branch is not reconstructible here — say so, do not "
            + "judge it against the live tip and do not call it valid");
    assertEquals(1, g.unavailableBranches());
    assertEquals(0, g.validatedBranches());
  }

  @Test
  void enforceRefusesABranchItCouldNotCheck() {
    MultiPeerBranchLedgerGate g = gate(MultiPeerBranchLedgerGate.Mode.ENFORCE);
    var verdict = g.validate(false, List.of(forkBlock(7, new byte[] {1})));
    assertTrue(verdict.refuse(), "enforce must not adopt what it could not check");
    assertEquals(1, g.refusedBranches());
  }

  @Test
  void monitorReportsTheSameThingButDoesNotRefuse() {
    MultiPeerBranchLedgerGate g = gate(MultiPeerBranchLedgerGate.Mode.MONITOR);
    var verdict = g.validate(false, List.of(forkBlock(7, new byte[] {1})));
    assertEquals(
        ChainDbReorgExecutor.BranchLedgerValidator.Decision.STATE_UNAVAILABLE, verdict.decision());
    assertFalse(verdict.refuse(), "monitor is persist-only: it observes, it does not reject");
    assertEquals(0, g.refusedBranches());
  }

  // ── An undecodable block is "cannot judge", never "no divergences" ───────────────────────────

  @Test
  void anUndecodableBlockIsUnavailableRatherThanSilentlyValid() {
    // The failure mode this guards: treating "we could not form the question" as "the answer is
    // yes". A Dijkstra/Leios-EB candidate or a corrupt payload must not read as validated.
    MultiPeerBranchLedgerGate g = gate(MultiPeerBranchLedgerGate.Mode.MONITOR);
    var verdict = g.validate(/* forwardExtend= */ true, List.of(forkBlock(9, new byte[] {(byte) 0xFF, 0x00})));
    assertEquals(
        ChainDbReorgExecutor.BranchLedgerValidator.Decision.STATE_UNAVAILABLE, verdict.decision());
    assertEquals(0, g.validatedBranches(), "nothing was validated");
  }

  // ── Inert configurations ─────────────────────────────────────────────────────────────────────

  @Test
  void offIsCompletelyInert() {
    MultiPeerBranchLedgerGate g = gate(MultiPeerBranchLedgerGate.Mode.OFF);
    var verdict = g.validate(false, List.of(forkBlock(7, new byte[] {1})));
    assertEquals(ChainDbReorgExecutor.BranchLedgerValidator.Decision.VALID, verdict.decision());
    assertFalse(verdict.refuse());
    assertEquals(0, g.unavailableBranches(), "OFF does not even count");
  }

  @Test
  void anEmptyBranchIsTriviallyValid() {
    MultiPeerBranchLedgerGate g = gate(MultiPeerBranchLedgerGate.Mode.ENFORCE);
    assertFalse(g.validate(true, List.of()).refuse());
  }

  // ── Mode parsing ─────────────────────────────────────────────────────────────────────────────

  @Test
  void modeDefaultsToEnforceAndParsesTheThreeSettings() {
    // C5 (owner decision 2026-11-14): the default is ENFORCE — judge before adopting. It was MONITOR
    // until then, which adopted a branch that fails phase-1 and judged it afterwards.
    assertEquals(MultiPeerBranchLedgerGate.Mode.ENFORCE, MultiPeerBranchLedgerGate.Mode.parse(null));
    assertEquals(MultiPeerBranchLedgerGate.Mode.ENFORCE, MultiPeerBranchLedgerGate.Mode.parse(""));
    assertEquals(MultiPeerBranchLedgerGate.Mode.OFF, MultiPeerBranchLedgerGate.Mode.parse("off"));
    assertEquals(
        MultiPeerBranchLedgerGate.Mode.MONITOR, MultiPeerBranchLedgerGate.Mode.parse(" MONITOR "));
    assertEquals(
        MultiPeerBranchLedgerGate.Mode.ENFORCE, MultiPeerBranchLedgerGate.Mode.parse(" ENFORCE "));
    assertEquals(
        MultiPeerBranchLedgerGate.Mode.ENFORCE,
        MultiPeerBranchLedgerGate.Mode.parse("nonsense"),
        "an unrecognised setting falls back to the safe default, which is now enforce");
  }
}
