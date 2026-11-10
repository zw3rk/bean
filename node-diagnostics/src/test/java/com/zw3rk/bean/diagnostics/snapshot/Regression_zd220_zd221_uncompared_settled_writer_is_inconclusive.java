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
package com.zw3rk.bean.diagnostics.snapshot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.zw3rk.bean.diagnostics.CheckpointDiagnostics.RealDbSoakResult;
import com.zw3rk.bean.diagnostics.CheckpointDiagnostics.RealDbSoakStatus;
import com.zw3rk.bean.diagnostics.snapshot.RealDbSoakRunner.SettledWriterResult;
import org.junit.jupiter.api.Test;

/**
 * ZD220/ZD221: a settled-writer arm that could not compare is INCONCLUSIVE (exit 3), not a pass and
 * not a divergence. "No remaining scan budget" used to be booked as a mismatch (DIVERGED, exit 1)
 * and "no checkpoint written" as a match (CLEAN, exit 0).
 */
final class Regression_zd220_zd221_uncompared_settled_writer_is_inconclusive {

  @Test
  void anArmThatCouldNotCompareIsInconclusiveWhateverTheReason() {
    // ZD220 (no budget) and ZD221 (nothing written) both land here.
    assertEquals(
        RealDbSoakStatus.INCONCLUSIVE,
        RealDbSoakRunner.classify(true, SettledWriterResult.couldNotCompare(0, 0)));
  }

  @Test
  void aComparedArmIsCleanOrDivergedAsBefore() {
    assertEquals(
        RealDbSoakStatus.CLEAN,
        RealDbSoakRunner.classify(true, new SettledWriterResult(true, true, 1, 1)));
    assertEquals(
        RealDbSoakStatus.DIVERGED,
        RealDbSoakRunner.classify(true, new SettledWriterResult(true, false, 1, 1)));
    assertEquals(
        RealDbSoakStatus.CLEAN,
        RealDbSoakRunner.classify(true, SettledWriterResult.notRequested()));
  }

  @Test
  void aCheckpointDivergenceStaysDivergedEvenWhenTheOtherArmCouldNotCompare() {
    assertEquals(
        RealDbSoakStatus.DIVERGED,
        RealDbSoakRunner.classify(false, SettledWriterResult.couldNotCompare(0, 0)));
  }

  @Test
  void exitCodeThreeIsInconclusiveAndNotClean() {
    var result =
        new RealDbSoakResult(
            RealDbSoakStatus.INCONCLUSIVE, "x", -1, -1, 0, 0, 0, 0, 0, 0, 0, 0, false, false);
    assertEquals(3, result.legacyExitCode());
    assertFalse(result.clean());
  }
}
