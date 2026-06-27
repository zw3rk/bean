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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** The forge→network propagation timer ({@link DiffusionTracker}). */
final class DiffusionTrackerTest {

  private static final byte[] HASH = {0x4b, (byte) 0xb3, 0x1f};
  private static final String HASH_HEX = HexFormat.of().formatHex(HASH); // "4bb31f"

  /** A tracker driven by a mutable nanos clock, capturing rows, with the auto-flush timer off. */
  private static final class Fixture {
    final AtomicLong now = new AtomicLong();
    final List<String> rows = new ArrayList<>();
    final DiffusionTracker tracker =
        new DiffusionTracker(now::get, rows::add, 30_000, /* autoFlush= */ false);
  }

  @Test
  void recordsAnnounceAndPullsForgeRelative() {
    Fixture f = new Fixture();
    f.now.set(0); // forge instant
    f.tracker.register(HASH, 115230955L, 4398374L);
    f.now.set(5_000_000); // +5ms
    f.tracker.onAnnounce(HASH, 115230955L, "peerA");
    f.now.set(12_500_000); // +12.5ms
    f.tracker.onPull(HASH, 115230955L, "peerA");
    f.now.set(20_000_000); // +20ms
    f.tracker.onPull(HASH, 115230955L, "peerB");

    f.tracker.flush(HASH_HEX);

    assertEquals(1, f.rows.size());
    String[] c = f.rows.get(0).trim().split(",", -1);
    // #48: a trailing ready_consumers column was appended (17 cols now, was 16). The default
    // fixture wires no readiness supplier, so the value is blank (an old-format-equivalent row).
    assertEquals(17, c.length, f.rows.get(0));
    assertEquals("115230955", c[1]); // slot
    assertEquals("4398374", c[2]); // block_no
    assertEquals("4bb31f", c[3]); // hash
    assertEquals("5.000", c[4]); // announce_ms (forge-relative)
    assertEquals("2", c[5]); // n_pulls
    assertEquals("12.500", c[6]); // pull1_ms
    assertEquals("20.000", c[7]); // pull2_ms
    assertEquals("", c[8]); // pull3_ms — absent ⇒ blank (R reads NA)
    assertEquals("", c[15]); // pull10_ms
    assertEquals("", c[16]); // ready_consumers — no supplier wired ⇒ blank
  }

  @Test
  void backfillsAnnounceServedBeforeRegister() {
    // #102 regression: ForgeLoop appends the block (making it servable) BEFORE the producer
    // registers it with the tracker, so a tip-following peer's RollForward can fire onAnnounce
    // before the entry exists. The old code dropped it (announce captured for ~1/36 live forges,
    // pulls fine). Now the early announce is stashed by hash and backfilled on register.
    Fixture f = new Fixture();
    f.now.set(3_000_000); // header served (announce) at +3ms — BEFORE register exists
    f.tracker.onAnnounce(
        HASH, 115230955L, "peerA"); // stashed (no entry yet, would be dropped pre-fix)
    f.now.set(5_000_000); // producer registers the forged block at +5ms (forge-instant baseline)
    f.tracker.register(HASH, 115230955L, 4398374L);
    f.now.set(50_000_000); // +50ms
    f.tracker.onPull(HASH, 115230955L, "peerA");

    f.tracker.flush(HASH_HEX);

    String[] c = f.rows.get(0).trim().split(",", -1);
    // The announce arrived 2ms before the register baseline (the race) ⇒ captured, clamped to 0
    // (served essentially at the forge instant), never the blank it used to be.
    assertEquals(
        "0.000", c[4], "announce served before register is now captured (was dropped pre-#102)");
    assertEquals("1", c[5]); // the one pull, still recorded
  }

  @Test
  void announceBlankWhenNeverServedAsHeader() {
    Fixture f = new Fixture();
    f.now.set(0);
    f.tracker.register(HASH, 1L, 1L);
    f.now.set(8_000_000);
    f.tracker.onPull(HASH, 1L, "peer"); // pulled but never announced (no awaitNextHeader serve)
    f.tracker.flush(HASH_HEX);

    String[] c = f.rows.get(0).trim().split(",", -1);
    assertEquals("", c[4], "announce blank when no header was served");
    assertEquals("1", c[5]); // one pull
    assertEquals("8.000", c[6]);
  }

  @Test
  void pullsAreCappedAtTen() {
    Fixture f = new Fixture();
    f.now.set(0);
    f.tracker.register(HASH, 1L, 1L);
    for (int i = 1; i <= 15; i++) { // 15 peers pull; only the first 10 are kept
      f.now.set(i * 1_000_000L);
      f.tracker.onPull(HASH, 1L, "peer" + i);
    }
    f.tracker.flush(HASH_HEX);

    String[] c = f.rows.get(0).trim().split(",", -1);
    assertEquals(String.valueOf(DiffusionTracker.MAX_PULLS), c[5], "n_pulls capped");
    assertEquals("1.000", c[6]); // pull1
    assertEquals("10.000", c[15]); // pull10 (the 10th, not the 15th)
  }

  @Test
  void servesForAnUnregisteredHashAreIgnored() {
    Fixture f = new Fixture();
    byte[] other = {(byte) 0xaa};
    f.tracker.onAnnounce(other, 1L, "peer"); // never registered
    f.tracker.onPull(other, 1L, "peer");
    f.tracker.flush(HexFormat.of().formatHex(other));
    assertTrue(f.rows.isEmpty(), "an unregistered block produces no row");
  }

  @Test
  void flushIsIdempotent() {
    Fixture f = new Fixture();
    f.tracker.register(HASH, 1L, 1L);
    f.tracker.flush(HASH_HEX);
    f.tracker.flush(HASH_HEX); // second flush is a no-op
    assertEquals(1, f.rows.size());
  }

  @Test
  void csvRowFormatsAbsentAnnounceAndPullsAsBlanks() {
    // Pure format: NaN announce ⇒ blank; only 1 of 10 pull slots filled; ready_consumers present.
    String row =
        DiffusionTracker.diffusionCsvRow(
            "2026-06-20T20:00:00Z",
            115230955L,
            4398374L,
            "4bb31f",
            Double.NaN,
            new double[] {7.25},
            4); // ready_consumers
    String[] c = row.trim().split(",", -1);
    assertEquals(17, c.length); // #48: + trailing ready_consumers
    assertEquals("", c[4], "NaN announce ⇒ empty field");
    assertEquals("1", c[5]);
    assertEquals("7.250", c[6]);
    assertEquals("", c[7]); // pull2..pull10 blank
    assertEquals("4", c[16], "ready_consumers is the trailing column");
    assertTrue(row.endsWith("\n"));
  }

  @Test
  void readyConsumersBlankWhenUnknown() {
    // #48: a negative readiness value (the "not wired / unknown" sentinel) renders as a blank
    // trailing field — so the live producer, before this build is deployed, still reads cleanly and
    // older tooling treats it as NA.
    String row =
        DiffusionTracker.diffusionCsvRow(
            "2026-06-20T20:00:00Z", 1L, 1L, "ab", 1.0, new double[] {}, -1);
    String[] c = row.trim().split(",", -1);
    assertEquals(17, c.length);
    assertEquals("", c[16], "unknown readiness ⇒ blank trailing field");
  }

  @Test
  void capturesReadyConsumersAtForgeInstant() {
    // #48: the producer registers the block at the forge instant, so the readiness (parked-at-tip
    // count) is sampled THEN — not at flush, seconds later when peers have moved on. A mutable
    // counter proves the value is read at register time and frozen on the row.
    AtomicLong now = new AtomicLong();
    List<String> rows = new ArrayList<>();
    int[] ready = {3}; // 3 consumers parked at our tip at the forge instant
    DiffusionTracker tracker =
        new DiffusionTracker(now::get, rows::add, 30_000, /* autoFlush= */ false, () -> ready[0]);

    now.set(0);
    tracker.register(HASH, 5L, 9L); // readiness sampled here = 3
    ready[0] = 0; // peers later all leave — must NOT change the captured value
    now.set(10_000_000);
    tracker.onPull(HASH, 5L, "peerA");
    tracker.flush(HASH_HEX);

    String[] c = rows.get(0).trim().split(",", -1);
    assertEquals("3", c[16], "ready_consumers captured at the forge instant, not at flush");
  }
}
