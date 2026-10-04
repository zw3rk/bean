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

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.mithril.MithrilMetrics.ResponseBucket;
import com.zw3rk.bean.node.mithril.MithrilMetrics.TimerName;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Plan section 10 item 3: what the Mithril entities put on {@code /metrics}. */
final class MithrilPrometheusTest {

  private static final SignedEntityKind CTX = SignedEntityKind.CARDANO_TRANSACTIONS;

  @Test
  void rendersCountersResponsesShadowVerdictsTimerQuantilesAndTheEnabledGauge() {
    MithrilMetrics m = new MithrilMetrics(true);
    m.recordResponse(CTX, 202);
    m.recordResponse(CTX, 500);
    m.recordShadowResult(CTX, ShadowComparator.Verdict.MISMATCH);
    m.recordDurationNanos(CTX, TimerName.BEACON_VISIBLE_TO_POST, 2_000_000_000L);
    m.recordDurationNanos(CTX, TimerName.BEACON_VISIBLE_TO_POST, 4_000_000_000L);

    String text =
        MithrilPrometheus.render(
            Map.of("m7_held_CardanoTransactions", 3L, "epoch_skew_waits", 1L),
            m,
            kind -> kind != CTX);

    assertTrue(text.contains("# TYPE bean_mithril_entity_events_total counter"), text);
    assertTrue(
        text.contains("bean_mithril_entity_events_total{name=\"m7_held_CardanoTransactions\"} 3"),
        text);
    assertTrue(
        text.contains(
            "bean_mithril_responses_total{kind=\"CardanoTransactions\",bucket=\""
                + ResponseBucket.QUEUED_202
                + "\"} 1"),
        text);
    assertTrue(
        text.contains(
            "bean_mithril_responses_total{kind=\"CardanoTransactions\",bucket=\""
                + ResponseBucket.SERVER_ERROR_5XX
                + "\"} 1"),
        text);
    assertTrue(
        text.contains(
            "bean_mithril_shadow_total{kind=\"CardanoTransactions\",verdict=\"MISMATCH\"} 1"),
        text);
    assertTrue(
        text.contains(
            "bean_mithril_timer_seconds{kind=\"CardanoTransactions\","
                + "timer=\"BEACON_VISIBLE_TO_POST\",quantile=\"0.95\"}"),
        text);
    assertTrue(
        text.contains(
            "bean_mithril_timer_seconds_count{kind=\"CardanoTransactions\","
                + "timer=\"BEACON_VISIBLE_TO_POST\"} 2"),
        text);
    assertTrue(text.contains("bean_mithril_entity_enabled{kind=\"CardanoTransactions\"} 0"), text);
    assertTrue(text.contains("bean_mithril_entity_enabled{kind=\"CardanoDatabase\"} 1"), text);
  }
}
