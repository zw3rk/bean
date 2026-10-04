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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * {@link MithrilMetrics} (plan {@code lode/plan/2026-10-04-mithril-full-signer-implementation.md}
 * §5 MW1 row): per-entity response counters (201/202/410/400/404/5xx), shadow MATCH/MISMATCH
 * counters, and per-attempt timers (tail build, map root, digest, mark read, beacon-visible→POST)
 * behind a default-off flag (REVIEW §7.6 "M0 timers"; H3 names the specific timers this
 * instruments).
 */
final class MithrilMetricsTest {

  @Test
  void responseCountsStartAtZeroForEveryBucket() {
    MithrilMetrics metrics = new MithrilMetrics(false);
    for (SignedEntityKind kind : SignedEntityKind.values()) {
      for (MithrilMetrics.ResponseBucket bucket : MithrilMetrics.ResponseBucket.values()) {
        assertEquals(0, metrics.responseCount(kind, bucket));
      }
    }
  }

  @Test
  void recordResponseBucketsByExactStatusCodeFirst() {
    MithrilMetrics metrics = new MithrilMetrics(false);
    metrics.recordResponse(SignedEntityKind.CARDANO_TRANSACTIONS, 201);
    metrics.recordResponse(SignedEntityKind.CARDANO_TRANSACTIONS, 202);
    metrics.recordResponse(SignedEntityKind.CARDANO_TRANSACTIONS, 410);
    metrics.recordResponse(SignedEntityKind.CARDANO_TRANSACTIONS, 400);
    metrics.recordResponse(SignedEntityKind.CARDANO_TRANSACTIONS, 404);
    assertEquals(
        1,
        metrics.responseCount(
            SignedEntityKind.CARDANO_TRANSACTIONS, MithrilMetrics.ResponseBucket.ACCEPTED_201));
    assertEquals(
        1,
        metrics.responseCount(
            SignedEntityKind.CARDANO_TRANSACTIONS, MithrilMetrics.ResponseBucket.QUEUED_202));
    assertEquals(
        1,
        metrics.responseCount(
            SignedEntityKind.CARDANO_TRANSACTIONS,
            MithrilMetrics.ResponseBucket.ALREADY_CERTIFIED_410));
    assertEquals(
        1,
        metrics.responseCount(
            SignedEntityKind.CARDANO_TRANSACTIONS, MithrilMetrics.ResponseBucket.BAD_REQUEST_400));
    assertEquals(
        1,
        metrics.responseCount(
            SignedEntityKind.CARDANO_TRANSACTIONS, MithrilMetrics.ResponseBucket.NOT_FOUND_404));
  }

  @Test
  void anyFiveHundredRangeStatusBucketsAsServerError5xx() {
    MithrilMetrics metrics = new MithrilMetrics(false);
    metrics.recordResponse(SignedEntityKind.CARDANO_DATABASE, 500);
    metrics.recordResponse(SignedEntityKind.CARDANO_DATABASE, 503);
    metrics.recordResponse(SignedEntityKind.CARDANO_DATABASE, 599);
    assertEquals(
        3,
        metrics.responseCount(
            SignedEntityKind.CARDANO_DATABASE, MithrilMetrics.ResponseBucket.SERVER_ERROR_5XX));
  }

  @Test
  void anUnrecognisedStatusBucketsAsOtherRatherThanThrowing() {
    MithrilMetrics metrics = new MithrilMetrics(false);
    metrics.recordResponse(SignedEntityKind.CARDANO_DATABASE, 301);
    assertEquals(
        1,
        metrics.responseCount(
            SignedEntityKind.CARDANO_DATABASE, MithrilMetrics.ResponseBucket.OTHER));
  }

  @Test
  void countersAreIndependentPerEntity() {
    MithrilMetrics metrics = new MithrilMetrics(false);
    metrics.recordResponse(SignedEntityKind.CARDANO_TRANSACTIONS, 201);
    assertEquals(
        1,
        metrics.responseCount(
            SignedEntityKind.CARDANO_TRANSACTIONS, MithrilMetrics.ResponseBucket.ACCEPTED_201));
    assertEquals(
        0,
        metrics.responseCount(
            SignedEntityKind.MITHRIL_STAKE_DISTRIBUTION,
            MithrilMetrics.ResponseBucket.ACCEPTED_201));
  }

  @Test
  void shadowCountersTrackMatchAndMismatchIndependently() {
    MithrilMetrics metrics = new MithrilMetrics(false);
    metrics.recordShadowResult(
        SignedEntityKind.CARDANO_STAKE_DISTRIBUTION, ShadowComparator.Verdict.MATCH);
    metrics.recordShadowResult(
        SignedEntityKind.CARDANO_STAKE_DISTRIBUTION, ShadowComparator.Verdict.MATCH);
    metrics.recordShadowResult(
        SignedEntityKind.CARDANO_STAKE_DISTRIBUTION, ShadowComparator.Verdict.MISMATCH);
    assertEquals(
        2,
        metrics.shadowCount(
            SignedEntityKind.CARDANO_STAKE_DISTRIBUTION, ShadowComparator.Verdict.MATCH));
    assertEquals(
        1,
        metrics.shadowCount(
            SignedEntityKind.CARDANO_STAKE_DISTRIBUTION, ShadowComparator.Verdict.MISMATCH));
  }

  @Test
  void timersAreNoOpsWhenDisabled() {
    MithrilMetrics metrics = new MithrilMetrics(false);
    MithrilMetrics.Timing timing =
        metrics.startTimer(SignedEntityKind.CARDANO_DATABASE, MithrilMetrics.TimerName.DIGEST);
    timing.stop();
    assertEquals(
        0,
        metrics
            .timerSnapshot(SignedEntityKind.CARDANO_DATABASE, MithrilMetrics.TimerName.DIGEST)
            .count());
  }

  @Test
  void timersRecordSamplesWhenEnabled() throws InterruptedException {
    MithrilMetrics metrics = new MithrilMetrics(true);
    MithrilMetrics.Timing timing =
        metrics.startTimer(SignedEntityKind.CARDANO_DATABASE, MithrilMetrics.TimerName.DIGEST);
    Thread.sleep(1);
    timing.stop();
    var snapshot =
        metrics.timerSnapshot(SignedEntityKind.CARDANO_DATABASE, MithrilMetrics.TimerName.DIGEST);
    assertEquals(1, snapshot.count());
    assertTrue(snapshot.max() > 0, "a real elapsed duration must be positive");
  }

  @Test
  void eachTimerNameAndEntityIsTrackedIndependently() {
    MithrilMetrics metrics = new MithrilMetrics(true);
    metrics.recordDurationNanos(
        SignedEntityKind.CARDANO_TRANSACTIONS, MithrilMetrics.TimerName.TAIL_BUILD, 100);
    metrics.recordDurationNanos(
        SignedEntityKind.CARDANO_TRANSACTIONS, MithrilMetrics.TimerName.MAP_ROOT, 200);
    metrics.recordDurationNanos(
        SignedEntityKind.CARDANO_DATABASE, MithrilMetrics.TimerName.TAIL_BUILD, 300);
    assertEquals(
        1,
        metrics
            .timerSnapshot(
                SignedEntityKind.CARDANO_TRANSACTIONS, MithrilMetrics.TimerName.TAIL_BUILD)
            .count());
    assertEquals(
        100.0,
        metrics
            .timerSnapshot(
                SignedEntityKind.CARDANO_TRANSACTIONS, MithrilMetrics.TimerName.TAIL_BUILD)
            .mean());
    assertEquals(
        1,
        metrics
            .timerSnapshot(SignedEntityKind.CARDANO_TRANSACTIONS, MithrilMetrics.TimerName.MAP_ROOT)
            .count());
    assertEquals(
        1,
        metrics
            .timerSnapshot(SignedEntityKind.CARDANO_DATABASE, MithrilMetrics.TimerName.TAIL_BUILD)
            .count());
  }

  @Test
  void defaultConstructorIsOffUnlessThePropertyIsSetToTrue() {
    Map<String, String> noProperty = new HashMap<>();
    assertFalse(MithrilMetrics.resolveTimersEnabled(noProperty::get));
    Map<String, String> explicitFalse = Map.of(MithrilMetrics.TIMERS_ENABLED_PROPERTY, "false");
    assertFalse(MithrilMetrics.resolveTimersEnabled(explicitFalse::get));
    Map<String, String> explicitTrue = Map.of(MithrilMetrics.TIMERS_ENABLED_PROPERTY, "true");
    assertTrue(MithrilMetrics.resolveTimersEnabled(explicitTrue::get));
  }
}
