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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The refold marker is how a recovered closure survives the restart that repairs it. A plain
 * restart is NOT a repair — it reloads the same tainted overlay, which is exactly why 2026-08-25
 * needed a human to wipe {@code db/leios} by hand.
 */
final class LeiosRefoldMarkerTest {

  @Test
  @DisplayName("(-) absent by default — an ordinary boot must never be turned into a rebuild")
  void absentByDefault(@TempDir Path db) {
    assertFalse(LeiosRefoldMarker.present(db));
  }

  @Test
  @DisplayName("(+) requesting a refold leaves a marker that survives the process")
  void requestLeavesADurableMarker(@TempDir Path db) throws IOException {
    LeiosRefoldMarker.request(db, "EB 9db9c96f625f recovered at announce slot 1581003");

    assertTrue(LeiosRefoldMarker.present(db));
    String body = Files.readString(LeiosRefoldMarker.path(db));
    assertTrue(body.contains("9db9c96f625f"), "the reason is recorded for the operator: " + body);
  }

  @Test
  @DisplayName("(+) clearing it makes the NEXT boot ordinary again — no rebuild loop")
  void clearedMarkerDoesNotRebuildForever(@TempDir Path db) {
    LeiosRefoldMarker.request(db, "why");
    assertTrue(LeiosRefoldMarker.present(db));

    LeiosRefoldMarker.clear(db);

    assertFalse(
        LeiosRefoldMarker.present(db),
        "a marker left behind would rebuild from genesis on every single boot");
  }

  @Test
  @DisplayName("(+) requesting twice is idempotent and truncates the prior reason")
  void requestIsIdempotent(@TempDir Path db) throws IOException {
    LeiosRefoldMarker.request(db, "first-longer-reason");
    assertDoesNotThrow(() -> LeiosRefoldMarker.request(db, "second"));
    assertTrue(LeiosRefoldMarker.present(db));
    assertEquals("second" + System.lineSeparator(), Files.readString(LeiosRefoldMarker.path(db)));
  }

  @Test
  @DisplayName("(-) an unwritable db dir must not throw — the fold path calls this")
  void unwritableDirectoryIsContained(@TempDir Path db) {
    Path missing = db.resolve("does").resolve("not").resolve("exist");
    assertDoesNotThrow(() -> LeiosRefoldMarker.request(missing, "why"));
    assertDoesNotThrow(() -> LeiosRefoldMarker.clear(missing));
    assertDoesNotThrow(() -> LeiosRefoldMarker.present(missing));
  }

  @Test
  @DisplayName("(-) a null db dir is safe (non-leios nets have no marker at all)")
  void nullDbDirIsSafe() {
    assertFalse(LeiosRefoldMarker.present(null));
    assertDoesNotThrow(() -> LeiosRefoldMarker.request(null, "why"));
    assertDoesNotThrow(() -> LeiosRefoldMarker.clear(null));
  }

  @Test
  @DisplayName("(+) the marker forces RESET_TO_GENESIS even when the overlay looks perfectly fine")
  void markerForcesTheRebuildAction() {
    com.zw3rk.bean.ledger.conway.LedgerPoint point =
        new com.zw3rk.bean.ledger.conway.LedgerPoint(1581015L, new byte[32]);

    // Without the marker this is the benign resume case — the overlay is ON the chain.
    assertEquals(
        com.zw3rk.bean.node.GenesisOverlayResume.Action.RESUME,
        com.zw3rk.bean.node.GenesisOverlayResume.decide(
            java.util.Optional.of(point), java.util.Optional.of(point), p -> true, false));

    // A diverged overlay looks IDENTICAL to a healthy one — nothing about the points reveals a
    // body-only fold. Only the marker can tell the boot to rebuild.
    assertEquals(
        com.zw3rk.bean.node.GenesisOverlayResume.Action.RESET_TO_GENESIS,
        com.zw3rk.bean.node.GenesisOverlayResume.decide(
            java.util.Optional.of(point), java.util.Optional.of(point), p -> true, true));
  }
}
