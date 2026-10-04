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

import com.zw3rk.bean.diagnostics.mithril.ProtocolMessage;
import com.zw3rk.bean.node.mithril.MithrilEntityFlags.Mode;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.EnumMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * M7 across a restart. The aggregator buffers a 202 with insert-or-replace per (type, party)
 * (mithril-aggregator src/database/query/buffered_single_signature/
 * insert_or_replace_buffered_single_signature.rs @3f6cb73f), so after a restart a new beacon must
 * not replace a beacon that is still buffered: the hold is persisted.
 */
final class MithrilEntityRuntimeHeldRestartTest {

  private static final MithrilEntityFlags CTX_SIGN =
      new MithrilEntityFlags(Mode.SIGN, Mode.OFF, Mode.OFF, Mode.SIGN);

  @TempDir Path dir;

  private static Map<ProtocolMessage.PartKey, String> parts(long block) {
    return new EnumMap<>(EntityRuntimeHarness.ctxParts(block));
  }

  @Test
  void aRestartedRuntimeStillHoldsADifferentBeaconUntilTheWindowPasses() throws IOException {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    var first = h.ctx(14_022_599);
    h.aggregator.postStatuses.add(202);
    assertEquals(SIGNED, h.runtime(CTX_SIGN).runtime().run(true));

    // Restart: a new runtime over the same files, and a newer beacon is now open.
    first.beacon =
        () ->
            java.util.Optional.of(
                new Beacon.CardanoTransactions(EntityRuntimeHarness.EPOCH, 14_022_999));
    first.partsFor = b -> parts(14_022_999);
    var restarted = h.runtime(CTX_SIGN);
    assertEquals(NO_OPEN_MESSAGE, restarted.runtime().run(true), "still buffered: held");
    assertEquals(1, h.aggregator.posts.size(), "the buffered 202 is not replaced");

    h.nanos[0] += Duration.ofMinutes(11).toNanos();
    h.policyClock.advanceSeconds(11 * 60);
    assertEquals(SIGNED, restarted.runtime().run(true), "after the window the new beacon posts");
    assertEquals(2, h.aggregator.posts.size());
  }
}
