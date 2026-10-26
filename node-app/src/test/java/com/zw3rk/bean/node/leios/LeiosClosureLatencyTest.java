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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.perf.MetricsSections;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** W43-2: the closure-latency timers are inert when off and record when on. */
final class LeiosClosureLatencyTest {

  @AfterEach
  void clean() {
    System.clearProperty(LeiosClosureLatency.PROPERTY);
    new LeiosClosureLatency(false).register(); // drops any registration of the test
  }

  @Test
  void theDefaultIsOff() {
    System.clearProperty(LeiosClosureLatency.PROPERTY);
    assertFalse(new LeiosClosureLatency().enabled());
    System.setProperty(LeiosClosureLatency.PROPERTY, "true");
    assertTrue(new LeiosClosureLatency().enabled());
  }

  @Test
  void offIsInert() {
    LeiosClosureLatency off = new LeiosClosureLatency(false);
    off.closureComplete(1_500, 12_000, 1_900_000);
    off.closureValidated(1_400_000);
    off.voteMargin(2);
    assertEquals(0, off.completeCount());
    assertEquals(0, off.validationCount());
    assertEquals(0, off.marginCount());
    assertEquals(0, off.sizeCount());
    assertEquals("", off.prometheus());
    off.register();
    assertFalse(off.registered(), "nothing is registered while off");
    assertFalse(MetricsSections.shared().render().contains("bean_leios_closure_"));
  }

  @Test
  void onRecordsHistogramsAndExportsThem() {
    LeiosClosureLatency on = new LeiosClosureLatency(true);
    on.closureComplete(1_500, 12_000, 1_900_000);
    on.closureComplete(-1, 3, 900); // unknown sighting: size only
    on.closureValidated(1_400_000);
    on.voteMargin(2);
    on.voteMargin(-3); // clamped, not a negative bucket
    assertEquals(1, on.completeCount());
    assertEquals(1, on.validationCount());
    assertEquals(2, on.marginCount());
    String text = on.prometheus();
    assertTrue(text.contains("bean_leios_closure_complete_millis_bucket{le=\"1000\"} 0"), text);
    assertTrue(text.contains("bean_leios_closure_complete_millis_bucket{le=\"2000\"} 1"), text);
    assertTrue(text.contains("bean_leios_closure_validation_micros_sum 1400000"), text);
    assertTrue(text.contains("bean_leios_vote_deadline_margin_slots_bucket{le=\"0\"} 1"), text);
    assertTrue(text.contains("bean_leios_vote_deadline_margin_slots_bucket{le=\"2\"} 2"), text);
    assertTrue(text.contains("bean_leios_closure_txs_bucket{le=\"15000\"} 2"), text);
    assertTrue(text.contains("bean_leios_closure_bytes_count 2"), text);
    on.register();
    assertTrue(MetricsSections.shared().render().contains("bean_leios_closure_bytes_count 2"));
  }
}
