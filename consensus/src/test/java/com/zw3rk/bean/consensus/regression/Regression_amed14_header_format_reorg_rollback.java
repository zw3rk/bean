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
package com.zw3rk.bean.consensus.regression;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.LeiosHeaderFormatDetector;
import org.junit.jupiter.api.Test;

/**
 * A-MED-14 (2026-08-17 pre-publication review) — <b>the header-format detector must un-observe
 * reorged adopts.</b>
 *
 * <p>{@code observe} mutated a shared rolling window forward-only, with no rollback hook, while
 * the class doc claimed "only adopted canonical headers are observed". Adoption is not final under
 * Praos: {@code K} adopted-then-reorged 12-field headers latched {@link
 * LeiosHeaderFormatDetector#shouldForgeV2()} true, and an {@code AUTO}-mode producer then forged
 * born-orphan 12-field headers that a still-10-field canonical chain rejects — until unrelated
 * adopts happened to scroll the window clear.
 */
final class Regression_amed14_header_format_reorg_rollback {

  /**
   * (−) The defect: K 12-field adopts latch v2, the reorg drops exactly those headers, and the
   * verdict must revert to the conservative v1 form.
   */
  @Test
  void aReorgOfTheLatchingRunRevertsTheVerdict() {
    LeiosHeaderFormatDetector det = new LeiosHeaderFormatDetector(3);
    for (int i = 0; i < 3; i++) {
      det.observe(true);
    }
    assertTrue(det.shouldForgeV2(), "precondition: K consecutive 12-field adopts latch v2");

    det.rollback(3); // the reorg drops all three
    assertFalse(
        det.shouldForgeV2(),
        "a rolled-back 12-field run must not keep the producer forging v2 headers");
  }

  /** (−) A partial reorg is enough to unlatch: the window is no longer K consecutive 12-field. */
  @Test
  void aPartialReorgAlsoUnlatchesTheVerdict() {
    LeiosHeaderFormatDetector det = new LeiosHeaderFormatDetector(3);
    det.observe(true);
    det.observe(true);
    det.observe(true);
    assertTrue(det.shouldForgeV2());
    det.rollback(1);
    assertFalse(det.shouldForgeV2(), "two confirmed 12-field adopts are below the K=3 threshold");
  }

  /**
   * (+) The replacement fork re-confirms: after the rollback, K genuinely canonical 12-field adopts
   * latch v2 again — the rollback must not wedge the detector on v1 forever.
   */
  @Test
  void theReplacementForkCanRelatchV2() {
    LeiosHeaderFormatDetector det = new LeiosHeaderFormatDetector(3);
    for (int i = 0; i < 3; i++) {
      det.observe(true);
    }
    det.rollback(3);
    assertFalse(det.shouldForgeV2());
    for (int i = 0; i < 2; i++) {
      det.observe(true);
    }
    assertFalse(det.shouldForgeV2(), "two of the three needed adopts");
    det.observe(true);
    assertTrue(det.shouldForgeV2(), "the K-th canonical 12-field adopt latches v2 again");
  }

  /**
   * (+) Rolling back does not resurrect older 12-field history: zeros (the conservative 10-field
   * form) shift in behind the dropped bits, so a run that was only ever K-long stays unlatched even
   * after a fresh adopt tops the window back up.
   */
  @Test
  void rollbackShiftsInTheConservativeFormNotForgottenHistory() {
    LeiosHeaderFormatDetector det = new LeiosHeaderFormatDetector(3);
    for (int i = 0; i < 3; i++) {
      det.observe(true);
    }
    det.rollback(2); // two dropped; one confirmed 12-field remains
    det.observe(true); // one honest 12-field adopt on the replacement fork
    assertFalse(
        det.shouldForgeV2(),
        "the window holds one dropped-and-zeroed slot, so it is not K consecutive 12-field");
    det.observe(true);
    assertTrue(det.shouldForgeV2(), "and it latches only once the run is genuinely K long again");
  }

  /** (+) A no-op rollback (nothing to drop) leaves an honest verdict alone. */
  @Test
  void aZeroRollbackIsANoOp() {
    LeiosHeaderFormatDetector det = new LeiosHeaderFormatDetector(3);
    for (int i = 0; i < 3; i++) {
      det.observe(true);
    }
    det.rollback(0);
    assertTrue(det.shouldForgeV2(), "rolling back nothing changes nothing");
  }

  /** (+) An over-long rollback is a full reset, never a negative observed count. */
  @Test
  void anOverLongRollbackIsAFullReset() {
    LeiosHeaderFormatDetector det = new LeiosHeaderFormatDetector(3);
    for (int i = 0; i < 3; i++) {
      det.observe(true);
    }
    det.rollback(99);
    assertFalse(det.shouldForgeV2());
    for (int i = 0; i < 3; i++) {
      det.observe(true);
    }
    assertTrue(det.shouldForgeV2(), "and the detector still re-latches from a clean window");
  }
}
