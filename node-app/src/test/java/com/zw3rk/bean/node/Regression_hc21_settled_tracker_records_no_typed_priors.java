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

import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import java.nio.file.Path;
import java.util.OptionalInt;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * HC21 re-check R1: the settled σ+gov checkpointer ({@code -Dcardano.bean.ledger.checkpoint}) owns
 * its own ledger tracker, which nothing ever pins; arming it switches that tracker's typed priors
 * off, so it does not pay HC21's prior cost (a mainnet boundary frame included). The live tracker
 * is left to {@code PastPointWiring}.
 */
final class Regression_hc21_settled_tracker_records_no_typed_priors {

  @Test
  void armingTheSettledPairSwitchesItsTypedPriorsOff(@TempDir Path dir) {
    LedgerStateTracker liveSigma = Ws39SettledFixtures.sigma();
    LedgerStateTracker settledSigma = Ws39SettledFixtures.sigma();
    assertTrue(settledSigma.recordsTypedPriors(), "the library default records priors");

    LedgerStage.armSettledPair(
        liveSigma,
        new GovernanceTracker(),
        settledSigma,
        new GovernanceTracker(),
        OptionalInt.empty(),
        dir,
        Ws39SettledFixtures.SEED);

    assertFalse(settledSigma.recordsTypedPriors(), "the settled tracker records none");
    assertTrue(settledSigma.retainedPoints().isEmpty(), "nothing on it is pinnable");
    assertTrue(liveSigma.recordsTypedPriors(), "the live tracker is PastPointWiring's to decide");
  }
}
