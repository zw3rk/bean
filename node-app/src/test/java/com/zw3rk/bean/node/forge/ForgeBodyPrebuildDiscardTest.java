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
package com.zw3rk.bean.node.forge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.zw3rk.bean.ledger.conway.Mempool;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * E18 (g): a pre-build whose body was computed and then discarded because its key moved while it
 * computed is reported as {@code miss(discarded)}, apart from a slot that was never pre-built
 * ({@code miss(none)}).
 */
final class ForgeBodyPrebuildDiscardTest {

  private static ForgeBodyKey key(long slot, long publishGeneration) {
    return new ForgeBodyKey(
        slot,
        "t",
        "none",
        publishGeneration,
        0,
        0,
        0,
        0,
        10,
        null,
        null,
        0,
        0,
        new ForgeBodyKey.Ident(null),
        0);
  }

  private static ForgeBodyPrebuild.Built built() {
    return new ForgeBodyPrebuild.Built(
        List.of(), List.of(), List.of(), new Mempool.RegistrationRefusals());
  }

  @Test
  void aPublishGenerationChangeDuringComputeIsADiscardedMiss() {
    AtomicLong generation = new AtomicLong();
    ForgeBodyPrebuild.Stats stats = new ForgeBodyPrebuild.Stats();
    ForgeBodyPrebuild pb =
        new ForgeBodyPrebuild(
            400L,
            slot -> key(slot, generation.get()),
            slot -> {
              generation.incrementAndGet(); // the mempool republished while we computed
              return built();
            },
            stats,
            Runnable::run);

    pb.prebuildNow(10L);
    ForgeBodyPrebuild.Take take = pb.take(10L);

    assertNull(take.built());
    assertEquals("miss(discarded)", take.status());
    assertEquals(1L, stats.misses("discarded"));
    assertEquals(0L, stats.misses("none"));
    assertEquals("miss(none)", pb.take(10L).status(), "the discard is reported once");
  }

  @Test
  void aSlotThatWasNeverPrebuiltStaysMissNone() {
    ForgeBodyPrebuild.Stats stats = new ForgeBodyPrebuild.Stats();
    ForgeBodyPrebuild pb =
        new ForgeBodyPrebuild(400L, slot -> key(slot, 0), slot -> built(), stats, Runnable::run);

    assertEquals("miss(none)", pb.take(10L).status());
    assertEquals(1L, stats.misses("none"));
    assertEquals(0L, stats.misses("discarded"));
  }

  @Test
  void aDiscardForAnotherSlotDoesNotRelabelThisSlot() {
    AtomicLong generation = new AtomicLong();
    ForgeBodyPrebuild pb =
        new ForgeBodyPrebuild(
            400L,
            slot -> key(slot, generation.get()),
            slot -> {
              generation.incrementAndGet();
              return built();
            },
            null,
            Runnable::run);

    pb.prebuildNow(10L);
    assertEquals("miss(none)", pb.take(11L).status());
  }
}
