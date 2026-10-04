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

import com.zw3rk.bean.node.mithril.MithrilEntityFlags.Mode;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A sealed artifact that cannot be compared is remembered, not re-fetched on every poll. */
final class MithrilEntityRuntimeShadowMemoTest {

  @TempDir Path dir;

  @Test
  void aNonComparableSealedArtifactIsFetchedOnceNotOnEveryPoll() throws IOException {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    var ctx = h.ctx(14_022_599);
    ctx.partsFor =
        b -> {
          throw new IllegalStateException("the mark of that epoch is gone");
        };
    h.sealedCtx(14_022_599, "hash-old");
    var p = h.runtime(new MithrilEntityFlags(Mode.SIGN, Mode.OFF, Mode.OFF, Mode.SHADOW));

    for (int i = 0; i < 4; i++) {
      p.runtime().run(true);
      h.nanos[0] += Duration.ofSeconds(31).toNanos();
    }

    assertEquals(1, h.aggregator.certificatesAsked.size(), "asked once, then remembered");
    assertEquals(
        0,
        h.metrics.shadowCount(
            SignedEntityKind.CARDANO_TRANSACTIONS, ShadowComparator.Verdict.MATCH));
  }
}
