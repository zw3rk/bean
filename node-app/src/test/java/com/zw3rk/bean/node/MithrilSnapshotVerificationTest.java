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

import org.junit.jupiter.api.Test;

/**
 * Regression for the beacon-binding off-by-one found by the live snapshot E2E (2026-06-15): the
 * ancillary archive carries the last/still-being-created immutable file ({@code beacon + 1}), not
 * the certified beacon's own immutable file. So the binding must be {@code ancillary == beacon +
 * 1}, not equality — observed on real preview snapshots (beacon 26577 ↔ ancillary 26578; 26580 ↔
 * 26581).
 */
final class MithrilSnapshotVerificationTest {

  @Test
  void ancillaryImmutableIsBeaconPlusOne() {
    assertTrue(MithrilSnapshotVerification.ancillaryImmutableMatchesBeacon(26578, 26577));
    assertTrue(MithrilSnapshotVerification.ancillaryImmutableMatchesBeacon(26581, 26580));
    assertFalse(
        MithrilSnapshotVerification.ancillaryImmutableMatchesBeacon(26580, 26580),
        "equality (the original off-by-one) must NOT match");
    assertFalse(MithrilSnapshotVerification.ancillaryImmutableMatchesBeacon(26583, 26580));
  }
}
