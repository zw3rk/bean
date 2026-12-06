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

import com.zw3rk.bean.consensus.SlotClock;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

/**
 * AD136: the CON-2 header wall-clock ceiling is built from the genesis slot length in
 * milliseconds. The whole-seconds view truncated a fractional {@code slotLength} (0.2) to a
 * zero-length slot.
 */
final class Regression_ad136_header_clock_keeps_fractional_slot_length {

  private static String preview() throws IOException {
    try (InputStream in =
        Regression_ad136_header_clock_keeps_fractional_slot_length.class.getResourceAsStream(
            "/genesis/preview-shelley-genesis.json")) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  /** (-) a 0.2 s genesis slot length gives a 200 ms clock (the defect gave a zero duration). */
  @Test
  void fractionalSlotLengthYieldsANonZeroClock() throws IOException {
    ShelleyGenesis g = ShelleyGenesis.parse(preview().replace("\"slotLength\": 1,", "\"slotLength\": 0.2,"));
    Duration slot = SnapshotBoot.headerClockSlotLength(g);
    assertEquals(Duration.ofMillis(200), slot);
    SlotClock clock = new SlotClock(Instant.EPOCH, slot);
    assertEquals(5L, clock.currentSlot(Clock.fixed(Instant.ofEpochSecond(1), ZoneOffset.UTC)));
  }

  /** (+) a whole-second genesis, and no genesis clock, keep one second. */
  @Test
  void wholeSecondSlotLengthIsUnchanged() throws IOException {
    assertEquals(
        Duration.ofSeconds(1), SnapshotBoot.headerClockSlotLength(ShelleyGenesis.parse(preview())));
    assertEquals(Duration.ofSeconds(1), SnapshotBoot.headerClockSlotLength(null));
  }
}
