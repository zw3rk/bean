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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProtocolVersion;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.RatifyRules.Purpose;
import java.util.Arrays;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The exact RATIFY guards — {@code delayingAction}, expiry, and {@code prevActionAsExpected} —
 * ported verbatim from upstream {@code ratifyTransition}/{@code delayingAction}/{@code
 * prevActionAsExpected} (cardano-ledger {@code Conway/Rules/Ratify.hs}).
 */
final class RatifyRulesTest {

  private static GovActionId id(int b, int idx) {
    byte[] t = new byte[32];
    Arrays.fill(t, (byte) b);
    return new GovActionId(t, idx);
  }

  @Test
  void delayingActions() {
    assertTrue(RatifyRules.delayingAction(new GovAction.NoConfidence(Optional.empty())));
    assertTrue(
        RatifyRules.delayingAction(
            new GovAction.HardForkInitiation(Optional.empty(), new ProtocolVersion(11, 0))));
    assertTrue(RatifyRules.delayingAction(new GovAction.UpdateCommittee(Optional.empty())));
    assertTrue(RatifyRules.delayingAction(new GovAction.NewConstitution(Optional.empty())));
    assertFalse(RatifyRules.delayingAction(new GovAction.TreasuryWithdrawals()));
    assertFalse(
        RatifyRules.delayingAction(
            new GovAction.ParameterChange(
                Optional.empty(), new byte[] {(byte) 0xA0}, Optional.empty())));
    assertFalse(RatifyRules.delayingAction(new GovAction.InfoAction()));
  }

  @Test
  void expiry() {
    // gasExpiresAfter < currentEpoch ⇒ expired.
    assertTrue(RatifyRules.isExpired(99, 100));
    assertFalse(RatifyRules.isExpired(100, 100)); // boundary: not yet expired
    assertFalse(RatifyRules.isExpired(101, 100));
  }

  @Test
  void purposes() {
    assertEquals(
        Optional.of(Purpose.HARD_FORK),
        RatifyRules.purposeOf(
            new GovAction.HardForkInitiation(Optional.empty(), new ProtocolVersion(11, 0))));
    assertEquals(
        Optional.of(Purpose.COMMITTEE),
        RatifyRules.purposeOf(new GovAction.NoConfidence(Optional.empty())));
    assertEquals(
        Optional.of(Purpose.COMMITTEE),
        RatifyRules.purposeOf(new GovAction.UpdateCommittee(Optional.empty())));
    assertEquals(
        Optional.of(Purpose.CONSTITUTION),
        RatifyRules.purposeOf(new GovAction.NewConstitution(Optional.empty())));
    // No chain for InfoAction / TreasuryWithdrawals.
    assertEquals(Optional.empty(), RatifyRules.purposeOf(new GovAction.InfoAction()));
    assertEquals(Optional.empty(), RatifyRules.purposeOf(new GovAction.TreasuryWithdrawals()));
  }

  @Test
  void prevActionMustMatchEnactedParentForPurpose() {
    GovActionId hf0 = id(0xAA, 0);
    GovRelation enacted =
        new GovRelation(Optional.empty(), Optional.empty(), Optional.of(hf0), Optional.empty());

    // A hard fork chaining onto the enacted hard fork hf0 — as expected.
    assertTrue(
        RatifyRules.prevActionAsExpected(
            new GovAction.HardForkInitiation(Optional.of(hf0), new ProtocolVersion(11, 0)),
            enacted));
    // A hard fork chaining onto the wrong id — not as expected.
    assertFalse(
        RatifyRules.prevActionAsExpected(
            new GovAction.HardForkInitiation(Optional.of(id(0xBB, 0)), new ProtocolVersion(11, 0)),
            enacted));
    // A hard fork with no prev while one is enacted — not as expected.
    assertFalse(
        RatifyRules.prevActionAsExpected(
            new GovAction.HardForkInitiation(Optional.empty(), new ProtocolVersion(11, 0)),
            enacted));
  }

  @Test
  void prevActionAtRootAndUnchainedActions() {
    // No pparams action enacted yet (root): a ParameterChange with no prev is as expected.
    assertTrue(
        RatifyRules.prevActionAsExpected(
            new GovAction.ParameterChange(
                Optional.empty(), new byte[] {(byte) 0xA0}, Optional.empty()),
            GovRelation.ROOT));
    // InfoAction / TreasuryWithdrawals never chain → always "as expected".
    assertTrue(RatifyRules.prevActionAsExpected(new GovAction.InfoAction(), GovRelation.ROOT));
    assertTrue(
        RatifyRules.prevActionAsExpected(new GovAction.TreasuryWithdrawals(), GovRelation.ROOT));
  }
}
