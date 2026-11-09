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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.consensus.SlotClock;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ZD74: {@code ForgeServeMain} hard-coded a 1 s slot length while reading every other chain
 * constant from the same shelley-genesis. ZD177: its sleep-to-boundary was measured from the start
 * of the iteration, so every slot was entered one forge tick late.
 */
final class Regression_zd74_zd177_forge_serve_clock {

  private static Path genesisWithSlotLength(Path root, String slotLength) throws IOException {
    String json;
    try (InputStream in =
        Regression_zd74_zd177_forge_serve_clock.class.getResourceAsStream(
            "/genesis/leios-164-shelley-genesis.json")) {
      assertNotNull(in, "magic-164 genesis fixture");
      json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
    json = json.replaceAll("\"slotLength\"\\s*:\\s*[0-9.]+", "\"slotLength\": " + slotLength);
    Path file = root.resolve("shelley-genesis.json");
    Files.writeString(file, json);
    return file;
  }

  /** (-) a 2 s devnet gets 2 s slots, not the old hard-coded 1 s. */
  @Test
  void theSlotLengthComesFromTheGenesis(@TempDir Path root) throws IOException {
    assertEquals(
        Duration.ofSeconds(2),
        ForgeServeMain.slotLengthFromGenesis(genesisWithSlotLength(root, "2")));
  }

  /** (+) a fractional slot length is kept to the millisecond. */
  @Test
  void aFractionalSlotLengthIsKept(@TempDir Path root) throws IOException {
    assertEquals(
        Duration.ofMillis(200),
        ForgeServeMain.slotLengthFromGenesis(genesisWithSlotLength(root, "0.2")));
  }

  /** (-) no genesis, no slot length. */
  @Test
  void aMissingGenesisRefuses(@TempDir Path root) {
    assertThrows(
        IOException.class,
        () -> ForgeServeMain.slotLengthFromGenesis(root.resolve("shelley-genesis.json")));
  }

  private static final SlotClock CLOCK =
      new SlotClock(Instant.parse("2026-01-01T00:00:00Z"), Duration.ofSeconds(1));

  /** (-) a 300 ms tick leaves 700 ms of the slot, not a whole second. */
  @Test
  void theSleepIsMeasuredFromTheEndOfTheTick() {
    Instant afterTick = CLOCK.startOf(10).plusMillis(300);
    assertEquals(700L, ForgeServeMain.sleepMillisToNextSlot(CLOCK, 10, afterTick));
  }

  /** (-) a tick longer than the slot does not sleep a further whole slot. */
  @Test
  void aTickLongerThanTheSlotSleepsTheMinimum() {
    Instant afterTick = CLOCK.startOf(10).plusMillis(1_400);
    assertEquals(1L, ForgeServeMain.sleepMillisToNextSlot(CLOCK, 10, afterTick));
  }

  /** (+) with no tick time the sleep is the whole slot. */
  @Test
  void anInstantTickSleepsTheWholeSlot() {
    assertEquals(1_000L, ForgeServeMain.sleepMillisToNextSlot(CLOCK, 10, CLOCK.startOf(10)));
  }
}
