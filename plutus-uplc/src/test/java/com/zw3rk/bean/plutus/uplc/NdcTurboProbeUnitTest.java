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
package com.zw3rk.bean.plutus.uplc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.plutus.uplc.NdcTurboProbe.Sample;
import com.zw3rk.bean.plutus.uplc.NdcTurboProbe.Share;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Unit tests of the pure aggregation behind the turbo probe ({@link NdcTurboProbe}). */
@Tag("ndc")
@Tag("ndc-turbo")
class NdcTurboProbeUnitTest {

  private static final String SITE_A = "com.zw3rk.bean.plutus.uplc.CekMachine.step:10";
  private static final String SITE_B = "com.zw3rk.bean.plutus.uplc.CostModel.charge:5";

  @Test
  void firstBeanFrameSkipsJdkFramesAndIsNullWithoutOne() {
    assertEquals(
        SITE_A,
        NdcTurboProbe.firstBeanFrame(List.of("java.math.BigInteger.add:5", SITE_A, SITE_B)));
    assertNull(NdcTurboProbe.firstBeanFrame(List.of("java.util.ArrayList.add:1")));
    assertNull(NdcTurboProbe.firstBeanFrame(List.of()));
  }

  @Test
  void sharesAreWeightedSortedAndSumToOne() {
    List<Sample> samples =
        List.of(
            new Sample("java.math.BigInteger", SITE_A, 300),
            new Sample("java.math.BigInteger", SITE_B, 100),
            new Sample("[B", SITE_A, 600));
    List<Share> byClass = NdcTurboProbe.topShares(samples, Sample::objectClass, 10);
    assertEquals(List.of("[B", "java.math.BigInteger"), byClass.stream().map(Share::key).toList());
    assertEquals(600, byClass.get(0).weight());
    assertEquals(0.6, byClass.get(0).fraction(), 1e-12);
    assertEquals(1.0, byClass.stream().mapToDouble(Share::fraction).sum(), 1e-12);
    List<Share> bySite = NdcTurboProbe.topShares(samples, Sample::beanSite, 1);
    assertEquals(1, bySite.size());
    assertEquals(SITE_A, bySite.get(0).key());
    assertEquals(0.9, bySite.get(0).fraction(), 1e-12);
  }

  @Test
  void aSampleWithoutABeanFrameIsGroupedAndTiesBreakByKey() {
    List<Sample> samples = List.of(new Sample("X", null, 5), new Sample("Y", SITE_A, 5));
    List<Share> shares = NdcTurboProbe.topShares(samples, Sample::beanSite, 10);
    assertEquals("(none)", shares.get(0).key());
    assertTrue(shares.get(0).key().compareTo(shares.get(1).key()) < 0);
    assertEquals(List.of(), NdcTurboProbe.topShares(List.of(), Sample::objectClass, 3));
  }
}
