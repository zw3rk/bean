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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Mempool;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * Plan item 3, M1: the speculative shadow shares the pre-build executor, so shadow mode adds no
 * concurrent load to the pre-build window and the plain pre-build always wins. Time is a simulated
 * clock that each task advances by its own cost; the executor is a FIFO the test drains.
 */
final class ForgeBodyPrebuildSpeculativeTest {

  private static final long SLOT = 500L;
  private static final long PLAIN_COST_MS = 150L;
  private static final long SPEC_COST_MS = 150L;
  private static final Instant START = Instant.parse("2026-01-01T00:08:20Z");

  /** A simulated world: the clock, a FIFO executor, and a pre-build whose compute costs time. */
  private static final class Sim {
    final AtomicLong nowMs = new AtomicLong(-400); // ms relative to the slot boundary
    final ArrayDeque<Runnable> queue = new ArrayDeque<>();
    final List<String> log = new ArrayList<>();
    final List<Long> plainDoneAt = new ArrayList<>();
    final ForgeBodyPrebuild prebuild;

    Sim() {
      ForgeBodyKey key =
          new ForgeBodyKey(
              SLOT,
              "tip",
              "1:tip",
              1,
              2,
              1,
              7,
              7,
              10,
              "pp",
              "limits",
              0,
              1,
              new ForgeBodyKey.Ident(this),
              0);
      prebuild =
          new ForgeBodyPrebuild(
              400L,
              slot -> key,
              slot -> {
                nowMs.addAndGet(PLAIN_COST_MS);
                plainDoneAt.add(nowMs.get());
                log.add("plain@" + nowMs.get());
                return new ForgeBodyPrebuild.Built(
                    List.of(), List.of(), List.of(), new Mempool.RegistrationRefusals());
              },
              new ForgeBodyPrebuild.Stats(),
              queue::add);
    }

    void drain() {
      while (!queue.isEmpty()) {
        queue.poll().run();
      }
    }

    /** The speculative task: it costs {@link #SPEC_COST_MS} of simulated time. */
    Runnable specTask() {
      return () -> {
        nowMs.addAndGet(SPEC_COST_MS);
        log.add("spec@" + nowMs.get());
      };
    }

    void trigger() {
      prebuild.prebuild(SLOT, START, () -> START.plusMillis(nowMs.get()));
    }
  }

  @Test
  void theArmHookRunsAfterThePlainRequest_soSpeculationQueuesBehindThePlainBuild() {
    Sim off = new Sim();
    off.trigger();
    off.drain();

    Sim on = new Sim();
    on.prebuild.onArm((slot, start, clock) -> on.prebuild.submitSpeculative(on.specTask()));
    on.trigger();
    on.drain();

    assertEquals(1, off.plainDoneAt.size());
    assertEquals(
        off.plainDoneAt, on.plainDoneAt, "the plain pre-build completes at the same instant");
    assertEquals(-250L, (long) on.plainDoneAt.get(0));
    assertEquals(List.of("plain@-250", "spec@-100"), on.log, "speculation runs after it");
  }

  @Test
  void anOfferThatArrivedBeforeTheArmStartsNothingUntilTheArm() {
    Sim on = new Sim();
    // (the shadow only submits from arm(); nothing is queued before the plain request)
    assertTrue(on.queue.isEmpty());
    on.prebuild.onArm((slot, start, clock) -> on.prebuild.submitSpeculative(on.specTask()));
    on.trigger();
    assertEquals(2, on.queue.size(), "plain first, speculative second");
    on.drain();
    assertEquals("plain@-250", on.log.get(0));
  }

  @Test
  void aPlainRequestDuringSpeculativeWorkQueuesBehindItAndIsNeverDropped() {
    Sim on = new Sim();
    on.prebuild.onArm((slot, start, clock) -> {});
    on.prebuild.submitSpeculative(
        () -> {
          on.nowMs.addAndGet(SPEC_COST_MS);
          on.log.add("spec@" + on.nowMs.get());
          // A plain pre-build is requested while the speculative task is running.
          on.prebuild.prebuild(SLOT);
          on.log.add("requested");
        });
    on.drain();
    assertEquals(
        List.of("spec@-250", "requested", "plain@-100"),
        on.log,
        "the plain build is kept, never dropped, and runs as soon as the speculative task ends");
    assertEquals(1, on.plainDoneAt.size());
  }
}
