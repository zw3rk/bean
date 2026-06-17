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
package com.zw3rk.bean.ledger.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** The three bootstrap modes of ADR-0018 (snapshot / genesis / verify) and their flag parsing. */
final class BootstrapModeTest {

  @Test
  void defaultIsSnapshotSoTurbodaedalusStaysTheDefault() {
    // ADR-0018: full genesis sync is additive; the verified Mithril snapshot path stays the
    // default.
    assertEquals(BootstrapMode.SNAPSHOT, BootstrapMode.defaultMode());
  }

  @Test
  void parsesEachFlagCaseInsensitivelyAndTrimmed() {
    assertEquals(BootstrapMode.SNAPSHOT, BootstrapMode.fromFlag("snapshot"));
    assertEquals(BootstrapMode.GENESIS, BootstrapMode.fromFlag("genesis"));
    assertEquals(BootstrapMode.VERIFY, BootstrapMode.fromFlag("verify"));
    assertEquals(BootstrapMode.GENESIS, BootstrapMode.fromFlag("GENESIS"));
    assertEquals(BootstrapMode.VERIFY, BootstrapMode.fromFlag("  Verify  "));
  }

  @Test
  void flagRoundTrips() {
    for (BootstrapMode m : BootstrapMode.values()) {
      assertEquals(m, BootstrapMode.fromFlag(m.flag()), m.name());
      assertNotNull(m.description());
      assertFalse(m.description().isBlank(), m.name());
    }
  }

  @Test
  void rejectsUnknownFlagWithAHelpfulMessage() {
    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> BootstrapMode.fromFlag("turbo"));
    // The message must enumerate the valid flags so a mistyped --bootstrap is self-correcting.
    assertTrue(e.getMessage().contains("snapshot"), e.getMessage());
    assertTrue(e.getMessage().contains("genesis"), e.getMessage());
    assertTrue(e.getMessage().contains("verify"), e.getMessage());
  }

  @Test
  void rejectsNullFlag() {
    assertThrows(NullPointerException.class, () -> BootstrapMode.fromFlag(null));
  }
}
