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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.relay.LoadSheddable;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * The relay memory governor keeps the JVM's RSS under a fly 256 MB microVM's kernel kill line by
 * actively CAPPING + SHEDDING inbound fan-out connections (each connection's native socket + mux
 * direct buffers are the dominant off-heap driver). This is the port of the sentry's MemoryGovernor
 * shed math to the relay's inbound actuator. These tests pin: (1) the RSS→target mapping (full
 * below the shed-start fraction, linear down to the floor, min above), (2) the down-fast/up-slow
 * hysteresis, and (3) that a governance tick applies the target to every sheddable (sets the cap
 * AND sheds the excess) so it takes effect immediately, not only on the next accept.
 */
final class RelayMemoryGovernorTest {

  /** A fake sheddable recording the last effective cap set + the last shed target requested. */
  static final class FakeSheddable implements LoadSheddable {
    final int max;
    volatile int active;
    volatile int effectiveCap;
    volatile int lastShedTarget = -1;

    FakeSheddable(int max, int active) {
      this.max = max;
      this.active = active;
      this.effectiveCap = max;
    }

    @Override
    public int maxConnections() {
      return max;
    }

    @Override
    public int activeConnections() {
      return active;
    }

    @Override
    public void setEffectiveMaxConnections(int n) {
      this.effectiveCap = n;
    }

    @Override
    public int shedExcess(int target) {
      this.lastShedTarget = target;
      int shed = Math.max(0, active - target);
      active -= shed; // model the close: active drops to target
      return shed;
    }
  }

  @Test
  void targetIsFullBelowShedStartFloorAboveAndLinearInBetween() {
    long limit = 200_000_000L; // ~200 MiB, like a fly 256mb box's MemTotal
    int max = 256;
    int min = 24;
    // Well below the shed-start fraction (0.62) → full ceiling.
    assertEquals(max, RelayMemoryGovernor.targetForRss((long) (limit * 0.40), limit, max, min));
    assertEquals(max, RelayMemoryGovernor.targetForRss((long) (limit * 0.62), limit, max, min));
    // At/above the floor fraction (0.70) → minimum.
    assertEquals(min, RelayMemoryGovernor.targetForRss((long) (limit * 0.70), limit, max, min));
    assertEquals(min, RelayMemoryGovernor.targetForRss((long) (limit * 0.85), limit, max, min));
    // Mid-band (0.66, halfway across 0.62..0.70) → roughly halfway between min and max, monotone.
    int midHigh = RelayMemoryGovernor.targetForRss((long) (limit * 0.64), limit, max, min);
    int midLow = RelayMemoryGovernor.targetForRss((long) (limit * 0.68), limit, max, min);
    assertTrue(midHigh < max && midHigh > min, "0.64 band target between min and max: " + midHigh);
    assertTrue(midLow < midHigh, "target decreases as RSS rises: " + midLow + " !< " + midHigh);
    // Unknown RSS/limit → do not shed (full).
    assertEquals(max, RelayMemoryGovernor.targetForRss(-1, limit, max, min));
    assertEquals(max, RelayMemoryGovernor.targetForRss(1000, 0, max, min));
  }

  @Test
  void hysteresisShedsImmediatelyButRestoresOnlyWhenComfortablyLow() {
    long limit = 200_000_000L;
    long restore = (long) (limit * 0.56);
    // Pressure rising (ideal < applied) → cut now regardless of the restore band.
    assertEquals(40, RelayMemoryGovernor.next(200, 40, (long) (limit * 0.68), restore));
    // ideal > applied but RSS still high (>= restore) → HOLD (don't flap back up).
    assertEquals(40, RelayMemoryGovernor.next(40, 200, (long) (limit * 0.60), restore));
    // ideal > applied AND RSS comfortably low (< restore) → allow growth back up.
    assertEquals(200, RelayMemoryGovernor.next(40, 200, (long) (limit * 0.50), restore));
  }

  @Test
  void tickAppliesTheTargetToEverySheddableSettingTheCapAndSheddingExcess() {
    long limit = 200_000_000L;
    // Two nets (preview+preprod), each at the full ceiling of 256 active.
    FakeSheddable preview = new FakeSheddable(256, 256);
    FakeSheddable preprod = new FakeSheddable(256, 256);
    AtomicLong rss = new AtomicLong((long) (limit * 0.40)); // start comfortably low
    RelayMemoryGovernor gov =
        new RelayMemoryGovernor(limit, 24, List.of(preview, preprod), rss::get);

    // Comfortable: no shed, cap stays at the ceiling.
    gov.tick();
    assertEquals(256, preview.effectiveCap);
    assertEquals(256, preview.active);

    // Spike above the floor (0.70) → drop to the minimum on BOTH nets, and actively shed to it now.
    rss.set((long) (limit * 0.72));
    gov.tick();
    assertEquals(24, preview.effectiveCap, "cap lowered to floor");
    assertEquals(24, preprod.effectiveCap);
    assertEquals(24, preview.active, "excess actively shed this tick, not deferred");
    assertEquals(24, preview.lastShedTarget);

    // Recover comfortably low → cap restored toward the ceiling (up-slow permits it here).
    rss.set((long) (limit * 0.50));
    gov.tick();
    assertEquals(256, preview.effectiveCap, "cap restored once RSS is comfortably low");
  }

  @Test
  void tickIsANoOpWhenNoLimitIsKnown() {
    FakeSheddable s = new FakeSheddable(256, 256);
    AtomicInteger ticks = new AtomicInteger();
    RelayMemoryGovernor gov =
        new RelayMemoryGovernor(
            0, 24, List.of(s), () -> ticks.incrementAndGet()); // limit 0 → disabled
    gov.tick();
    assertEquals(256, s.effectiveCap, "no limit → never sheds");
    assertEquals(256, s.active);
  }

  @Test
  void reclaimsHeapOnlyOnAShedNotOnRestoreOrNoOp() {
    long limit = 200_000_000L;
    FakeSheddable s = new FakeSheddable(256, 256);
    AtomicLong rss = new AtomicLong((long) (limit * 0.40)); // comfortable
    AtomicInteger reclaims = new AtomicInteger();
    RelayMemoryGovernor gov =
        new RelayMemoryGovernor(limit, 24, List.of(s), rss::get, () -> reclaims.incrementAndGet());

    gov.tick(); // no change → no reclaim
    assertEquals(0, reclaims.get());

    rss.set((long) (limit * 0.72)); // spike above the floor → shed → force one heap-return
    gov.tick();
    assertEquals(1, reclaims.get(), "a shed forces exactly one heap-return so RSS actually drops");

    rss.set((long) (limit * 0.50)); // recover → cap RESTORED (raised) → no GC on the way up
    gov.tick();
    assertEquals(256, s.effectiveCap, "cap restored");
    assertEquals(1, reclaims.get(), "restoring the cap must not force a GC (down-fast, up-slow)");
  }
}
