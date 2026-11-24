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
package com.zw3rk.bean.network.protocols.leios.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Unit contract of {@link ClosureDeferProbe} — the default-off per-EB timing behind the
 * bare-{@code BlockOffer} defer ({@code cardano.bean.leios.closure.deferMillis}).
 */
final class ClosureDeferProbeTest {

  private final List<String> lines = new ArrayList<>();
  private final AtomicLong clock = new AtomicLong(1_000_000L);

  private static DemoPoint point(int seed) {
    byte[] h = new byte[32];
    for (int i = 0; i < 32; i++) {
      h[i] = (byte) (seed + i);
    }
    return new DemoPoint(9_000 + seed, h);
  }

  @BeforeEach
  void arm() {
    ClosureDeferProbe.reset();
    ClosureDeferProbe.setSink(lines::add);
    ClosureDeferProbe.setClock(clock::get);
    ClosureDeferProbe.setEnabled(true);
  }

  @AfterEach
  void disarm() {
    ClosureDeferProbe.setEnabled(false);
    ClosureDeferProbe.reset();
  }

  @Test
  void disabledProbeEmitsNothing() {
    ClosureDeferProbe.setEnabled(false);
    DemoPoint p = point(1);
    ClosureDeferProbe.noteOffer(p, 2_000);
    ClosureDeferProbe.noteTxsOffer(p);
    ClosureDeferProbe.noteAcquired(p, LeiosClosurePuller.PATH_OFFER);
    ClosureDeferProbe.noteExhausted(point(2));
    assertTrue(lines.isEmpty(), "a disabled probe must not emit");
  }

  @Test
  void txsOfferInsideDeferBeatsAndWinsOnStandingLink() {
    DemoPoint p = point(3);
    ClosureDeferProbe.noteOffer(p, 2_000);
    clock.addAndGet(400);
    ClosureDeferProbe.noteTxsOffer(p);
    clock.addAndGet(300);
    ClosureDeferProbe.noteAcquired(p, LeiosClosurePuller.PATH_OFFER);
    assertEquals(1, lines.size());
    assertEquals(
        "⏱️ closure-defer eb=030405060708 slot=9003 txs_d_ms=400 defer_ms=2000"
            + " beat=true winner=OFFER closure_d_ms=700",
        lines.get(0));
  }

  @Test
  void lateTxsOfferLosesToLadderRung() {
    DemoPoint p = point(4);
    ClosureDeferProbe.noteOffer(p, 2_000);
    clock.addAndGet(3_100);
    ClosureDeferProbe.noteTxsOffer(p);
    clock.addAndGet(200);
    ClosureDeferProbe.noteAcquired(p, "OFFERED_1");
    assertEquals(1, lines.size());
    assertEquals(
        "⏱️ closure-defer eb=040506070809 slot=9004 txs_d_ms=3100 defer_ms=2000"
            + " beat=false winner=OFFERED_1 closure_d_ms=3300",
        lines.get(0));
  }

  @Test
  void noTxsOfferAtAllIsBeatFalse() {
    DemoPoint p = point(5);
    ClosureDeferProbe.noteOffer(p, 2_000);
    clock.addAndGet(32_000);
    ClosureDeferProbe.noteAcquired(p, "LADDER_3");
    assertEquals(1, lines.size());
    assertEquals(
        "⏱️ closure-defer eb=05060708090a slot=9005 txs_d_ms=n/a defer_ms=2000"
            + " beat=false winner=LADDER_3 closure_d_ms=32000",
        lines.get(0));
  }

  @Test
  void exhaustedLadderEmitsWithoutClosure() {
    DemoPoint p = point(6);
    ClosureDeferProbe.noteOffer(p, 500);
    clock.addAndGet(32_500);
    ClosureDeferProbe.noteExhausted(p);
    assertEquals(1, lines.size());
    assertEquals(
        "⏱️ closure-defer eb=060708090a0b slot=9006 txs_d_ms=n/a defer_ms=500"
            + " beat=false winner=EXHAUSTED closure_d_ms=n/a",
        lines.get(0));
  }

  @Test
  void reofferKeepsFirstSightAndUnknownPointIsSilent() {
    DemoPoint p = point(7);
    ClosureDeferProbe.noteOffer(p, 2_000);
    clock.addAndGet(5_000);
    ClosureDeferProbe.noteOffer(p, 2_000);
    clock.addAndGet(100);
    ClosureDeferProbe.noteAcquired(p, LeiosClosurePuller.PATH_OFFER);
    ClosureDeferProbe.noteAcquired(point(8), "LADDER_0");
    assertEquals(1, lines.size());
    assertEquals(
        "⏱️ closure-defer eb=0708090a0b0c slot=9007 txs_d_ms=n/a defer_ms=2000"
            + " beat=false winner=OFFER closure_d_ms=5100",
        lines.get(0));
  }
}
