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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.mithril.MithrilEntityFlags.Mode;
import com.zw3rk.bean.node.perf.MetricsSections;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Plan section 10 item 3: the runtime registers itself on {@code /metrics} while it runs. */
final class MithrilEntityRuntimeMetricsExportTest {

  @TempDir Path dir;

  @Test
  void startRegistersTheEntityMetricsAndStopRemovesThem() throws Exception {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    h.ctx(14_022_599);
    var p = h.runtime(new MithrilEntityFlags(Mode.SIGN, Mode.OFF, Mode.OFF, Mode.SIGN));
    assertFalse(MetricsSections.shared().render().contains("bean_mithril_"));

    p.runtime().start();
    p.runtime().run(true);
    String text = MetricsSections.shared().render();
    assertTrue(text.contains("bean_mithril_entity_events_total{name=\"runs_full\"} 1"), text);
    assertTrue(text.contains("bean_mithril_entity_enabled{kind=\"CardanoTransactions\"} 1"), text);

    p.runtime().stopAndJoin(Duration.ofSeconds(2));
    assertFalse(MetricsSections.shared().render().contains("bean_mithril_"));
  }
}
