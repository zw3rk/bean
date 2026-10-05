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

import static com.zw3rk.bean.node.mithril.MithrilSignerLoop.TickOutcome.CARDANO_DATABASE_UNAVAILABLE;
import static com.zw3rk.bean.node.mithril.MithrilSignerLoop.TickOutcome.REGISTERED;
import static com.zw3rk.bean.node.mithril.MithrilSignerLoop.TickOutcome.SHADOW_ONLY;
import static com.zw3rk.bean.node.mithril.MithrilSignerLoop.TickOutcome.SIGNED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.mithril.MithrilEntityFlags.Mode;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The S2b hard requirement: nothing the new entities do can delay MithrilStakeDistribution's tick.
 * A throwing and a hanging entity builder run on the entity worker; the loop's tick still signs MSD
 * and returns promptly, and MSD with every new entity OFF is exactly the pre-S2b behaviour.
 *
 * <p>The harness context cannot digest, so the legacy CardanoDatabase path reports {@code
 * CARDANO_DATABASE_UNAVAILABLE} on every tick after MSD is signed (it outranks {@code
 * ALREADY_SIGNED}); that doubles as proof the legacy path still runs untouched while CDB is OFF.
 */
final class MithrilSignerLoopEntityIsolationTest {

  private static final MithrilEntityFlags CTX_SIGN =
      new MithrilEntityFlags(Mode.SIGN, Mode.OFF, Mode.OFF, Mode.SIGN);

  @TempDir Path dir;

  private MithrilSignerLoop loop(EntityRuntimeHarness h, MithrilEntityRuntime runtime) {
    return new MithrilSignerLoop(
        new EntityRuntimeHarness.FixedObserver(),
        h.aggregator,
        h.custody,
        h.context(),
        new MithrilSignerLoop.Config(Duration.ofSeconds(30), true),
        null,
        runtime);
  }

  private static boolean postedMsd(EntityRuntimeHarness h) {
    return h.aggregator.posts.stream().anyMatch(b -> b.contains("MithrilStakeDistribution"));
  }

  @Test
  void aHangingEntityNeverDelaysMsd() throws Exception {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    CountDownLatch release = new CountDownLatch(1);
    var ctx = h.ctx(14_022_599);
    ctx.beacon =
        () -> {
          try {
            release.await();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          return Optional.empty();
        };
    var parts = h.runtime(CTX_SIGN);
    MithrilEntityRuntime runtime = h.runtime(CTX_SIGN, parts.ledger(), parts.policy(), false);
    MithrilSignerLoop loop = loop(h, runtime);
    runtime.start();
    try {
      assertEquals(REGISTERED, loop.tick());
      assertTimeoutPreemptively(
          Duration.ofSeconds(5),
          () -> assertEquals(SIGNED, loop.tick(), "MSD signs while the entity worker hangs"));
      assertTrue(postedMsd(h));
      // The worker is now stuck inside the builder. Further ticks still return at once.
      for (int i = 0; i < 3; i++) {
        assertTimeoutPreemptively(
            Duration.ofSeconds(5), () -> assertEquals(CARDANO_DATABASE_UNAVAILABLE, loop.tick()));
      }
    } finally {
      release.countDown();
      assertTrue(loop.stopAndJoin(Duration.ofSeconds(5)));
    }
  }

  @Test
  void aThrowingEntityNeverDelaysOrBreaksMsd() throws Exception {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    h.ctx(14_022_599).throwFromBeacon = new IllegalStateException("boom");
    var parts = h.runtime(CTX_SIGN);
    MithrilEntityRuntime runtime = h.runtime(CTX_SIGN, parts.ledger(), parts.policy(), false);
    MithrilSignerLoop loop = loop(h, runtime);
    runtime.start();
    try {
      assertEquals(REGISTERED, loop.tick());
      assertEquals(SIGNED, loop.tick());
      long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
      while (runtime.counters().getOrDefault("kind_errors_CardanoTransactions", 0L) == 0
          && System.nanoTime() < deadline) {
        Thread.sleep(20);
        loop.tick(); // kicks the worker again
      }
      assertTrue(runtime.counters().get("kind_errors_CardanoTransactions") >= 1);
      assertEquals(
          CARDANO_DATABASE_UNAVAILABLE, loop.tick(), "MSD is unaffected by the entity's throw");
      assertEquals(1, h.aggregator.posts.size(), "only the MSD signature was posted");
    } finally {
      assertTrue(loop.stopAndJoin(Duration.ofSeconds(5)));
    }
  }

  @Test
  void anEntityOutcomeIsMergedIntoTheTickWhenItIsTheMostSignificant() throws Exception {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    h.ctx(14_022_599);
    var parts = h.runtime(CTX_SIGN);
    MithrilEntityRuntime runtime = h.runtime(CTX_SIGN, parts.ledger(), parts.policy(), true);
    MithrilSignerLoop loop = loop(h, runtime);

    assertEquals(REGISTERED, loop.tick());
    assertEquals(SIGNED, loop.tick(), "MSD and CTx both sign on the first signing tick");
    assertEquals(2, h.aggregator.posts.size());
    assertEquals(CARDANO_DATABASE_UNAVAILABLE, loop.tick());
  }

  @Test
  void msdInShadowModePostsNothingFromTheLoop() throws Exception {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    var flags = new MithrilEntityFlags(Mode.SHADOW, Mode.OFF, Mode.OFF, Mode.OFF);
    var parts = h.runtime(flags);
    MithrilEntityRuntime runtime = h.runtime(flags, parts.ledger(), parts.policy(), true);
    MithrilSignerLoop loop = loop(h, runtime);

    assertEquals(REGISTERED, loop.tick());
    assertEquals(SHADOW_ONLY, loop.tick());
    assertEquals(0, h.aggregator.posts.size());
  }

  @Test
  void withNoRuntimeMsdIsExactlyThePreS2bBehaviour() {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    MithrilSignerLoop loop = loop(h, null);

    assertEquals(REGISTERED, loop.tick());
    assertEquals(SIGNED, loop.tick());
    assertEquals(CARDANO_DATABASE_UNAVAILABLE, loop.tick());
    assertEquals(1, h.aggregator.posts.size());
  }

  @Test
  void aRegistrationTickStillRunsTheEntityMaintenance() throws Exception {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    h.ctx(14_022_599);
    var parts = h.runtime(CTX_SIGN);
    MithrilEntityRuntime runtime = h.runtime(CTX_SIGN, parts.ledger(), parts.policy(), true);
    MithrilSignerLoop loop = loop(h, runtime);

    assertEquals(REGISTERED, loop.tick());

    assertTrue(
        runtime.counters().getOrDefault("runs_full", 0L) >= 1,
        "store upkeep and shadow evidence do not wait for registration to finish");
  }
}
