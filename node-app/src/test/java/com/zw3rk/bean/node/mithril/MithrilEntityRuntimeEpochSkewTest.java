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

import static com.zw3rk.bean.node.mithril.MithrilSignerLoop.TickOutcome.NO_OPEN_MESSAGE;
import static com.zw3rk.bean.node.mithril.MithrilSignerLoop.TickOutcome.SIGNED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.mithril.MithrilEntityFlags.Mode;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The signer set and seed parts of an epoch are only fixed once the aggregator itself advertises
 * that epoch ({@code /epoch-settings.epoch}). Upstream waits that window out (mithril-signer
 * src/runtime/state_machine.rs:237-259 @3f6cb73f, "its epoch is behind the known epoch, waiting");
 * the advertised epoch is {@code epoch_of_current_data} (mithril-aggregator
 * src/services/message.rs:177). Without the gate a set read while the aggregator still lists the
 * previous epoch (bean's key of the new epoch is not in it) stays memoised for the whole epoch.
 */
final class MithrilEntityRuntimeEpochSkewTest {

  private static final MithrilEntityFlags CTX_SIGN =
      new MithrilEntityFlags(Mode.SIGN, Mode.OFF, Mode.OFF, Mode.SIGN);

  @TempDir Path dir;

  @Test
  void skewThenHealSignsOnTheNextRunAndPostsNothingMeanwhile() throws IOException {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    h.ctx(14_022_599);
    var p = h.runtime(CTX_SIGN);
    h.aggregator.settingsEpoch = EntityRuntimeHarness.EPOCH - 1; // the aggregator lags

    assertEquals(NO_OPEN_MESSAGE, p.runtime().run(true), "waiting, not NOT_ELIGIBLE");
    assertTrue(h.aggregator.posts.isEmpty(), "nothing is posted while the aggregator lags");
    assertEquals(0, h.signerSetCalls, "the signer set is not read during the skew");
    assertEquals(1L, p.runtime().counters().get("epoch_skew_waits"));

    h.aggregator.settingsEpoch = EntityRuntimeHarness.EPOCH; // the aggregator caught up
    h.nanos[0] += Duration.ofSeconds(31).toNanos();
    assertEquals(SIGNED, p.runtime().run(true), "the next run after the heal signs");
    assertEquals(1, h.aggregator.posts.size());
  }

  @Test
  void steadyStateReadsTheSignerSetOncePerEpoch() throws IOException {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    h.ctx(14_022_599);
    var p = h.runtime(CTX_SIGN);

    assertEquals(SIGNED, p.runtime().run(true));
    h.nanos[0] += Duration.ofMinutes(10).toNanos();
    h.csd(); // a second kind in the same epoch must reuse the set
    p.runtime().run(true);
    assertEquals(1, h.signerSetCalls, "one registeredSignerSet read for the epoch");
    assertTrue(p.runtime().counters().getOrDefault("epoch_skew_waits", 0L) == 0L);
  }

  @Test
  void anAggregatorBehindBeanPostsNothing() throws IOException {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    h.ctx(14_022_599);
    var p = h.runtime(CTX_SIGN);
    h.aggregator.settingsEpoch = EntityRuntimeHarness.EPOCH - 1;

    for (int i = 0; i < 3; i++) {
      assertEquals(NO_OPEN_MESSAGE, p.runtime().run(true));
      h.nanos[0] += Duration.ofSeconds(31).toNanos();
    }
    assertTrue(h.aggregator.posts.isEmpty());
    assertEquals(3L, p.runtime().counters().get("epoch_skew_waits"));
  }
}
