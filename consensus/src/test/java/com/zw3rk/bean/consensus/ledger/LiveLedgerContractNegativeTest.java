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
package com.zw3rk.bean.consensus.ledger;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * The kit must fail a broken implementation. Each test runs one contract test against a fake with
 * one deliberate defect and expects an {@link AssertionError}; the same test passes on the correct
 * fake ({@link FakeLiveLedgerContractTest}).
 */
final class LiveLedgerContractNegativeTest {

  /** Runs {@code test}, requires an AssertionError, and pins that its message names {@code why}. */
  private static void failsBecause(String why, org.junit.jupiter.api.function.Executable test) {
    AssertionError e = assertThrows(AssertionError.class, test);
    assertTrue(
        e.getMessage() != null && e.getMessage().contains(why),
        "failed for another reason than '" + why + "': " + e.getMessage());
  }

  private static LiveLedgerContract over(FakeLiveLedger.Mode mode) {
    return new LiveLedgerContract() {
      @Override
      public Fixture fixture(int k) {
        return FakeFixtures.of(mode, k);
      }
    };
  }

  @Test
  void aFakeThatTearsAViewFailsTheConsistencyTest() {
    failsBecause(
        "answers for another point",
        () ->
            over(FakeLiveLedger.Mode.TORN).concurrentViewsAnswerForTheirPointWhileTheWriterMoves());
  }

  @Test
  void aTornViewAlsoFailsTheSequentialChecks() {
    failsBecause(
        "answers for another point",
        () -> over(FakeLiveLedger.Mode.TORN).aViewKeepsItsPointWhileTheLedgerMovesOn());
  }

  @Test
  void aFakeWhoseAtTipTakesTheOrderingLockFailsM1() {
    failsBecause(
        "(M1)", () -> over(FakeLiveLedger.Mode.LOCKING_AT_TIP).tipAndAtTipDoNotWaitForTheWriter());
  }

  @Test
  void aPartialRollbackFailsTheCheckFirstRule() {
    failsBecause(
        "a refused rollback changes nothing",
        () ->
            over(FakeLiveLedger.Mode.PARTIAL_ROLLBACK).rollbackPastTheFloorLeavesTheTipUnchanged());
  }

  @Test
  void theCorrectFakePassesTheSameTests() throws Exception {
    LiveLedgerContract ok = over(FakeLiveLedger.Mode.CORRECT);
    ok.concurrentViewsAnswerForTheirPointWhileTheWriterMoves();
    ok.aViewKeepsItsPointWhileTheLedgerMovesOn();
    ok.tipAndAtTipDoNotWaitForTheWriter();
    ok.rollbackPastTheFloorLeavesTheTipUnchanged();
  }
}
