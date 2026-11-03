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

import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.forge.ProducerService.PoolProducer;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * The adaptive pre-build lead (OWNER 2026-11-03) at the trigger: each variant starts at its OWN
 * lead (the certifying one never moves the plain build), every lead is capped below one slot, the
 * late-pass skip keeps the configured {@code prebuildMs / 2}, and one slow build (a GC pause) does
 * not move the lead at all.
 */
final class ProducerServiceAdaptiveLeadTest {

  private static final com.zw3rk.bean.consensus.runtime.EpochSchedule EPOCHS =
      new com.zw3rk.bean.consensus.runtime.EpochSchedule(50, 0, 0, 50);

  private static final long SLOT_MS = 1000L;

  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

  private static LeadershipScheduleProvider provider() {
    Map<Long, byte[]> eta = new HashMap<>();
    byte[] n = new byte[32];
    Arrays.fill(n, (byte) 7);
    eta.put(3L, n);
    Map<Long, Ratio> s = new HashMap<>();
    s.put(3L, Ratio.of(1, 1));
    LeadershipScheduleProvider p =
        new LeadershipScheduleProvider(
            EPOCHS,
            Ratio.ONE,
            10,
            eta::get,
            List.of(Vrf.keypairFromSeed(new byte[Vrf.SEED_SIZE]).secretKey()),
            List.of(s::get));
    p.install(3, p.buildFor(3, 155).orElseThrow());
    return p;
  }

  /** A pre-build whose plain build and certifying arm record the simulated instant they ran. */
  private static final class Rig {
    final SimulatedLoopClock clock = new SimulatedLoopClock(T0, (start, ms) -> 0L);
    final AtomicReference<Instant> plainAt = new AtomicReference<>();
    final AtomicReference<Instant> certAt = new AtomicReference<>();
    final ForgeBodyPrebuild pb;
    final ForgePrebuildLead certLead = new ForgePrebuildLead(400, 1000, true);

    Rig(boolean certifying) {
      pb =
          new ForgeBodyPrebuild(
              400L,
              s -> {
                plainAt.set(clock.now());
                return null;
              },
              s -> null,
              new ForgeBodyPrebuild.Stats(),
              Runnable::run);
      pb.useLeadForTest(new ForgePrebuildLead(400, 1000, true));
      if (certifying) {
        pb.onCertifyingArm((slot, start, c) -> certAt.set(clock.now()), certLead::leadMs);
      }
    }

    /** Run the trigger for a slot whose boundary is {@code untilMs} after the start of time. */
    void trigger(long untilMs) throws InterruptedException {
      ProducerService.prebuildNextLeaderSlot(
          List.of(new PoolProducer(null, null, "ab", null, null, pb)),
          provider(),
          160L,
          T0.plusMillis(untilMs),
          clock,
          SLOT_MS);
    }

    long msBefore(Instant at, long untilMs) {
      return Duration.between(at, T0.plusMillis(untilMs)).toMillis();
    }
  }

  private static void record(ForgePrebuildLead lead, long ms, int times) {
    for (int i = 0; i < times; i++) {
      lead.record(ms * 1_000_000L);
    }
  }

  /**
   * (+) One 1.2 s outlier among ordinary builds leaves the lead where the ordinary builds put it,
   * and the next slots' plain pre-build starts at that lead.
   */
  @Test
  void aSingleOutlierDoesNotMoveTheLead() throws Exception {
    ForgePrebuildLead lead = new ForgePrebuildLead(400, 1000, true);
    record(lead, 330, 3);
    assertEquals(400, lead.leadMs(), "fewer than four builds keep the base");
    record(lead, 330, 1);
    long ordinary = lead.leadMs();
    assertEquals(330 + 66 + 50, ordinary);
    lead.record(1_200_000_000L);
    assertEquals(ordinary, lead.leadMs(), "the GC-pause build is ignored");
    record(lead, 330, 3);
    assertEquals(ordinary, lead.leadMs(), "and stays ignored while it is in the window");

    Rig r = new Rig(false);
    record(r.pb.plainLead(), 330, 7);
    r.pb.plainLead().record(1_200_000_000L);
    r.trigger(900);
    assertEquals(ordinary, r.msBefore(r.plainAt.get(), 900), "the plain build starts at 446 ms");
    r.trigger(1900);
    assertEquals(ordinary, r.msBefore(r.plainAt.get(), 1900), "and on the next slot");
  }

  /** (+) Slow builds that persist do raise the lead, up to the cap. */
  @Test
  void persistentlySlowBuildsRaiseTheLeadToTheCap() {
    ForgePrebuildLead lead = new ForgePrebuildLead(400, 1000, true);
    record(lead, 600, 8);
    assertEquals(600 + 120 + 50, lead.leadMs());
    record(lead, 900, 8);
    assertEquals(1000, lead.leadMs(), "capped");
    ForgePrebuildLead off = new ForgePrebuildLead(400, 1000, false);
    record(off, 900, 8);
    assertEquals(400, off.leadMs(), "adaptivity off: the base");
  }

  /**
   * (+) A slow certifying lead starts only the certifying variant earlier: the plain build still
   * starts at its own lead.
   */
  @Test
  void theCertifyingLeadNeverMovesThePlainBuild() throws Exception {
    Rig r = new Rig(true);
    record(r.certLead, 600, 8); // 770 ms
    r.trigger(900);
    assertEquals(400, r.msBefore(r.plainAt.get(), 900), "plain at its own 400 ms");
    assertEquals(750, r.msBefore(r.certAt.get(), 900), "certifying at 770, capped to 750");
    assertEquals(400, r.pb.leadMs(), "the plain lead is the plain variant's alone");
  }

  /** (+) A certifying lead shorter than the plain one arms it after the plain build started. */
  @Test
  void aShorterCertifyingLeadArmsAfterThePlainBuild() throws Exception {
    Rig r = new Rig(true);
    record(r.pb.plainLead(), 400, 8); // 530 ms
    r.trigger(900);
    assertEquals(530, r.msBefore(r.plainAt.get(), 900));
    assertEquals(400, r.msBefore(r.certAt.get(), 900));
  }

  /**
   * (+) A cap far above the slot never disables pre-building: the lead stops one margin short of
   * the slot, and a pass that reaches the slot late (a back-to-back leader slot) still pre-builds
   * as long as it has half the CONFIGURED lead left; with less, nothing starts.
   */
  @Test
  void aCapAboveTheSlotNeverDisablesPrebuilding() throws Exception {
    Rig r = new Rig(false);
    r.pb.useLeadForTest(new ForgePrebuildLead(400, 2000, true));
    record(r.pb.plainLead(), 1500, 8); // asks for 1850 ms
    r.trigger(900);
    assertEquals(
        SLOT_MS - ProducerService.SLOT_LEAD_MARGIN_MS,
        r.msBefore(r.plainAt.get(), 900),
        "capped below one slot");

    Rig late = new Rig(false);
    late.pb.useLeadForTest(new ForgePrebuildLead(400, 2000, true));
    record(late.pb.plainLead(), 1500, 8);
    late.trigger(300); // 300 ms left, lead 750: starts at once (300 >= 400 / 2)
    assertEquals(300, late.msBefore(late.plainAt.get(), 300));

    Rig tooLate = new Rig(false);
    tooLate.trigger(150); // less than half the configured lead left
    assertNull(tooLate.plainAt.get(), "a pass this late races the boundary: nothing starts");
  }
}
