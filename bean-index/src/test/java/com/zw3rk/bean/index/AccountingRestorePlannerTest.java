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
package com.zw3rk.bean.index;

import static com.zw3rk.bean.index.AccountingRestorePlanner.Format.PROVIDER_V3;
import static com.zw3rk.bean.index.AccountingRestorePlanner.Position.AT_TIP;
import static com.zw3rk.bean.index.AccountingRestorePlanner.Position.BEHIND;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.index.AccountingRestorePlanner.Decision;
import com.zw3rk.bean.index.AccountingRestorePlanner.Format;
import com.zw3rk.bean.index.AccountingRestorePlanner.Plan;
import com.zw3rk.bean.index.AccountingRestorePlanner.Position;
import com.zw3rk.bean.index.AccountingRestorePlanner.Request;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Exhaustive fail-closed decision table for provider and legacy accounting checkpoints. */
final class AccountingRestorePlannerTest {

  @Test
  void everyPlannerInputMatchesTheFailClosedDecisionTable() {
    for (Format format : Format.values()) {
      for (Position position : Position.values()) {
        for (boolean seed : List.of(false, true)) {
          for (boolean utxo : List.of(false, true)) {
            for (boolean replay : List.of(false, true)) {
              assertPlan(
                  format,
                  position,
                  seed,
                  utxo,
                  replay,
                  expected(format, position, seed, utxo, replay));
            }
          }
        }
      }
    }
  }

  private static Decision expected(
      Format format,
      Position position,
      boolean supplementalSeedComplete,
      boolean fullUtxo,
      boolean replayAvailable) {
    if (format == PROVIDER_V3 && position == AT_TIP) {
      return Decision.RESTORE;
    }
    if (format == PROVIDER_V3 && position == BEHIND) {
      return replayAvailable ? Decision.RESTORE_AND_REPLAY : Decision.FAIL;
    }
    if (format != PROVIDER_V3
        && format != Format.INVALID_OR_MISSING
        && position == AT_TIP
        && supplementalSeedComplete
        && fullUtxo) {
      return Decision.CONVERT;
    }
    return replayAvailable ? Decision.REPLAY : Decision.FAIL;
  }

  private static void assertPlan(
      Format format,
      Position position,
      boolean supplementalSeedComplete,
      boolean fullUtxo,
      boolean replayAvailable,
      Decision expected) {
    Plan actual =
        AccountingRestorePlanner.plan(
            new Request(format, position, supplementalSeedComplete, fullUtxo, replayAvailable));
    assertEquals(
        expected,
        actual.decision(),
        () ->
            "format="
                + format
                + ", position="
                + position
                + ", seed="
                + supplementalSeedComplete
                + ", utxo="
                + fullUtxo
                + ", replay="
                + replayAvailable);
  }
}
