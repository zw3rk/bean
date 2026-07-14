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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/** Slot → POSIX-millisecond conversion for the ScriptContext validity interval. */
final class SlotTimeTest {

  @Test
  void noByronPrefixIsLinearInSlotLength() {
    // Preview / the cardano-ledger translation golden: no Byron, 1s slots.
    SlotTime t = SlotTime.of(1000, 0);
    assertEquals(1000, t.posixMillis(0));
    assertEquals(6000, t.posixMillis(5));
  }

  @Test
  void matchesTheTranslationGoldenSystemStart() {
    // Verified vs cardano-ledger's translation golden: system-start 1684445839s, 1s slots, no Byron.
    SlotTime t = SlotTime.of(1684445839000000L, 0);
    assertEquals(1684445839002000L, t.posixMillis(2));
    assertEquals(1684445839003000L, t.posixMillis(3));
    assertEquals(1684445839004000L, t.posixMillis(4));
  }

  @Test
  void byronPrefixUses20sSlotsThen1s() {
    // A network with a Byron prefix (e.g. Preprod/Mainnet): Byron slots are 20s, Shelley-onward 1s.
    SlotTime t = SlotTime.of(1000, 100); // shelleyFirstSlot = 100
    // A slot inside the Byron prefix: only 20s slots elapsed.
    assertEquals(1000 + 50L * 20_000, t.posixMillis(50));
    // The transition slot: all 100 Byron slots, no Shelley yet.
    assertEquals(1000 + 100L * 20_000, t.posixMillis(100));
    // A Plutus-era slot past the transition: 100 Byron (20s) + 50 Shelley (1s).
    assertEquals(1000 + 100L * 20_000 + 50L * 1_000, t.posixMillis(150));
  }

  @org.junit.jupiter.api.Test
  void leiosIsTheRespunChainStart() {
    // The Musashi respin restarted magic-164 at 2026-07-01T00:00:00Z (1s slots, no Byron prefix);
    // the old 2026-05-29 chain is dead — a stale epoch here shifts every phase-2 validRange by 33
    // days. lode/research/leios/respin-wire-2026-07.md.
    SlotTime leios = SlotTime.forNetwork("leios");
    org.junit.jupiter.api.Assertions.assertEquals(1_782_864_000_000L, leios.posixMillis(0));
    org.junit.jupiter.api.Assertions.assertEquals(1_782_864_001_000L, leios.posixMillis(1));
  }
}
