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
package com.zw3rk.bean.consensus;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/**
 * WP3b: splitting the broad {@code kes} bucket must not change what the historical {@code kes_ms}
 * column means. {@link ForgeLoop.StageTiming#kesNanos()} is the <b>back-compatibility aggregate</b>
 * — exactly the sum of the seven post-VRF, pre-encode sub-buckets — so the old {@code
 * forge-metrics-<net>.csv} keeps rendering while the new detail CSV carries the split.
 */
final class StageTimingTest {

  @Test
  void kesNanosIsExactlyTheSumOfTheSevenPreSignSubBuckets() {
    // Distinct primes so any dropped/duplicated bucket in the sum is caught.
    long vrf = 3;
    long kesEvolve = 5;
    long forgeGate = 7;
    long tipRead = 11;
    long bodyBuild = 13;
    long bodyHashOrCert = 17;
    long headerBody = 19;
    long kesSign = 23;
    long enc = 29;
    long append = 31;
    ForgeLoop.StageTiming st =
        new ForgeLoop.StageTiming(
            vrf,
            kesEvolve,
            forgeGate,
            tipRead,
            bodyBuild,
            bodyHashOrCert,
            headerBody,
            kesSign,
            enc,
            append);

    assertEquals(
        kesEvolve + forgeGate + tipRead + bodyBuild + bodyHashOrCert + headerBody + kesSign,
        st.kesNanos(),
        "kesNanos() == sum of the seven pre-sign/KES sub-buckets (the old tSign - tVrf)");
    // The three unchanged buckets pass through verbatim.
    assertEquals(vrf, st.vrfNanos());
    assertEquals(enc, st.encNanos());
    assertEquals(append, st.appendNanos());
  }

  @Test
  void theFourArgCompatConstructorKeepsKesAsOneBucket() {
    // The pre-split (vrf, kes, enc, append) form (used by the initial value + old CSV unit tests):
    // the whole KES/pre-sign work lands in one bucket, and kesNanos() returns it verbatim.
    ForgeLoop.StageTiming st =
        new ForgeLoop.StageTiming(800_000L, 15_700_000L, 50_000L, 4_100_000L);
    assertEquals(800_000L, st.vrfNanos());
    assertEquals(
        15_700_000L, st.kesNanos(), "the compat kes bucket round-trips through kesNanos()");
    assertEquals(50_000L, st.encNanos());
    assertEquals(4_100_000L, st.appendNanos());
    // Only kes_sign carries the aggregate; the other six pre-sign sub-buckets are zero.
    assertEquals(15_700_000L, st.kesSignNanos());
    assertEquals(0L, st.kesEvolveNanos());
    assertEquals(0L, st.forgeGateNanos());
    assertEquals(0L, st.tipReadNanos());
    assertEquals(0L, st.bodyBuildNanos());
    assertEquals(0L, st.bodyHashOrCertNanos());
    assertEquals(0L, st.headerBodyNanos());
  }
}
