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

import java.util.HashMap;
import org.junit.jupiter.api.Test;

/**
 * Regression for Astra B2 of the WB-11 review: {@code BlockValidator.forkFor} produced an isolated
 * candidate validator that had silently lost the birth-era floor.
 *
 * <p><b>The defect.</b> {@code forkFor} carried the enacted protocol major (A4) but never the era
 * floor, so every leg it opened judged with floor 0. On a Conway-born chain at ledger major 8 the
 * fork therefore judged blocks as Babbage — the list-form script-data-hash default, the skipped
 * withdrawals-delegated rule and ref-script cap, the first-equal certificate index, refused V1/V2
 * reference inputs, the inclusive upper bound — while the root judged them as Conway. In enforce
 * mode a valid competing block is refused (or an invalid one accepted); in monitor mode the
 * reported verdicts disagree, and fork choice follows the wrong one on a multi-producer net.
 *
 * <p><b>Why propagation, not a verdict test.</b> The fork path differs from the root path only by
 * this field: the leg configuration reads the fork's own floor, and every era-indexed rule below it
 * is covered by ledger-level differentials (the SDH default, the cert index, the withdrawals floor)
 * plus the end-to-end major-8 boot harness on the root path. Asserting the fork inherits the floor
 * therefore asserts verdict equality. The floor is boot-time-once, so the fork snapshots the value
 * — there is no live source to track, unlike the enacted major.
 */
final class Regression_wb11_fork_loses_era_floor {

  private static BlockValidator live() {
    return new BlockValidator(new HashMap<>(), null, -1, true);
  }

  @Test
  void theForkInheritsTheEraFloor() {
    BlockValidator v = live();
    v.setEraFloorMajor(9);
    assertEquals(9, v.eraFloorMajor(), "precondition: live is floored");

    BlockValidator fork = v.forkFor(new HashMap<>(), null, null, null);

    assertEquals(
        9,
        fork.eraFloorMajor(),
        "the isolated candidate validator must judge under the SAME era floor as the live "
            + "one it was forked from, not 0");
  }

  @Test
  void anUnflooredValidatorStillForksToZero() {
    // POSITIVE control: paths with no birth era keep the historical behaviour exactly.
    BlockValidator v = live();
    BlockValidator fork = v.forkFor(new HashMap<>(), null, null, null);
    assertEquals(0, fork.eraFloorMajor());
  }

  @Test
  void theForkIsIndependentOfTheLiveValidator() {
    // The fork carries the floor by value, not by reference: re-arming one side leaves the
    // other untouched. (The birth-era floor itself never changes after boot; this is the
    // isolation mechanism, not a floor transition.)
    BlockValidator v = live();
    v.setEraFloorMajor(9);
    BlockValidator fork = v.forkFor(new HashMap<>(), null, null, null);

    fork.setEraFloorMajor(12);

    assertEquals(12, fork.eraFloorMajor());
    assertEquals(9, v.eraFloorMajor(), "the live validator is untouched");
  }
}
