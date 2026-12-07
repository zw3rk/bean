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
package com.zw3rk.bean.diagnostics.phase2;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/** AD156: the segment table must be contiguous and non-overlapping, else it fails to parse. */
final class EpochCostModelTableSegmentsTest {

  private static String seg(long from, long through) {
    return "{\"effectiveFromEpoch\":"
        + from
        + ",\"throughEpoch\":"
        + through
        + ",\"costModels\":{\"PlutusV1\":\"vanRossem-V1\",\"PlutusV2\":\"vanRossem-V2\","
        + "\"PlutusV3\":\"vanRossem-V3\"}}";
  }

  private static String table(String... segs) {
    return "{\"epochCostModels\":[" + String.join(",", segs) + "]}";
  }

  /** (+) a contiguous table parses and the shipped vendored tables still load. */
  @Test
  void ad156_contiguousTableParsesAndShippedTablesLoad() {
    assertNotNull(EpochCostModelTable.parse("preprod", table(seg(7, 12), seg(13, 50))));
    assertNotNull(EpochCostModelTable.forNetwork("preprod"));
    assertNotNull(EpochCostModelTable.forNetwork("preview"));
  }

  /** (-) a gap between segments is refused. */
  @Test
  void ad156_gappedTableIsRefused() {
    assertThrows(
        IllegalArgumentException.class,
        () -> EpochCostModelTable.parse("preprod", table(seg(7, 12), seg(14, 50))));
  }

  /** (-) overlapping segments are refused (regression: previously served the later segment). */
  @Test
  void ad156_overlappingTableIsRefused() {
    assertThrows(
        IllegalArgumentException.class,
        () -> EpochCostModelTable.parse("preprod", table(seg(7, 20), seg(13, 50))));
  }

  /** (-) a segment whose throughEpoch precedes its fromEpoch is refused. */
  @Test
  void ad156_invertedSegmentIsRefused() {
    assertThrows(
        IllegalArgumentException.class,
        () -> EpochCostModelTable.parse("preprod", table(seg(7, 5))));
  }

  /** AD155: the deployed vectors are served as defensive copies, not live arrays. */
  @Test
  void ad155_vanRossemAccessorsReturnDefensiveCopies() {
    long[] a = AuthoritativeCostModels.vanRossemV1();
    long saved = a[0];
    a[0] = saved + 1;
    assertArrayEquals(
        AuthoritativeCostModels.forRef(AuthoritativeCostModels.REF_VAN_ROSSEM_V1, "preprod"),
        AuthoritativeCostModels.vanRossemV1());
    org.junit.jupiter.api.Assertions.assertEquals(saved, AuthoritativeCostModels.vanRossemV1()[0]);
    long[] b = AuthoritativeCostModels.vanRossemV2();
    b[0]++;
    org.junit.jupiter.api.Assertions.assertNotEquals(b[0], AuthoritativeCostModels.vanRossemV2()[0]);
    long[] c = AuthoritativeCostModels.vanRossemV3();
    c[0]++;
    org.junit.jupiter.api.Assertions.assertNotEquals(c[0], AuthoritativeCostModels.vanRossemV3()[0]);
  }
}
