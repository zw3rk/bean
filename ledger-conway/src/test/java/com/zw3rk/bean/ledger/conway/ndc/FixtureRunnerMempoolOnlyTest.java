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
package com.zw3rk.bean.ledger.conway.ndc;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * NDC-B5: the adapter judges LEDGER-rule fixtures the way the reference harness does and drops the
 * failure only the MEMPOOL rule raises (amaru {@code ValidatePhaseOne/Run.hs:345-356}). The
 * recognition is by the structured error (and upstream's text prefix), never by a fixture id.
 */
final class FixtureRunnerMempoolOnlyTest {

  /** (+) The unelected-committee-voters mempool refusal is mempool-only. */
  @Test
  void theUnelectedVotersPolicyIsMempoolOnly() {
    assertTrue(
        FixtureRunner.isMempoolOnly(
            Optional.of(
                new ConwayApplyTxErr.MempoolFailure(
                    ConwayApplyTxErr.MempoolFailure.UNELECTED_VOTERS_PREFIX + "[...]"))));
  }

  /** (-) Any other mempool text is not dropped by this rule (and a reject stays a reject). */
  @Test
  void anotherMempoolTextIsNotDropped() {
    assertFalse(
        FixtureRunner.isMempoolOnly(
            Optional.of(
                new ConwayApplyTxErr.MempoolFailure(
                    "All inputs are spent. Transaction has probably already been included"))));
  }

  /** (-) A LEDGER-rule failure of the same subject is never mempool-only. */
  @Test
  void theLedgerRulesOwnFailureIsNotDropped() {
    assertFalse(
        FixtureRunner.isMempoolOnly(
            Optional.of(new ConwayApplyTxErr.UnelectedCommitteeVoters(List.of()))));
    assertFalse(FixtureRunner.isMempoolOnly(Optional.empty()));
  }
}
