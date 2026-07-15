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
package com.zw3rk.bean.wallet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import org.junit.jupiter.api.Test;

/**
 * Regression (WALLET-9 / F5): the {@code send} command hard-coded network magic 2 (ignoring {@code
 * --magic}) and set the transaction TTL from {@code System.currentTimeMillis()/1000 + 7200} — an
 * epoch-seconds value (~1.78e9) placed in a field that is a SLOT number. That put the TTL ~1.78
 * billion slots ahead of the tip, so the 2-hour TTL was a no-op and a stuck tx never expired.
 *
 * <p>The fix uses {@link App#argMagic} (as query-balance/query-utxo already do) and computes the
 * TTL as {@code tipSlot + TTL_SLOTS} from the queried chain point. These pure computations are unit
 * tested here; the socket wiring in {@code send} is a direct call into them.
 */
final class Regression_send_magic_and_slot_ttl {

  @Test
  void magicHonoursTheFlagAndDefaultsToPreview() {
    assertEquals(2L, App.argMagic(new String[] {}), "default magic is Preview (2)");
    assertEquals(2L, App.argMagic(new String[] {"--socket", "x"}), "default when --magic absent");
    assertEquals(164L, App.argMagic(new String[] {"--magic", "164"}), "Leios magic-164 honoured");
    assertEquals(1L, App.argMagic(new String[] {"--magic", "1", "--to", "y"}), "preprod honoured");
  }

  @Test
  void ttlIsARealFutureSlotDerivedFromTheTip() {
    // A plausible live tip slot (well into a testnet). The TTL must be exactly this slot + the
    // window, NOT a ~1.78e9 wall-clock value.
    long tipSlot = 50_000_000L;
    long ttl = App.ttlForTip(tipSlot);

    assertEquals(tipSlot + App.TTL_SLOTS, ttl, "TTL = tip slot + window");
    assertTrue(ttl > tipSlot, "TTL is in the future relative to the tip");
    // The window is a bounded ~2h (7200 slots), not an unbounded jump — the old epoch-seconds value
    // would sit ~1.7 billion slots past the tip.
    assertEquals(App.TTL_SLOTS, ttl - tipSlot, "the TTL window is exactly TTL_SLOTS ahead of tip");
    assertTrue(ttl - tipSlot < 100_000L, "the TTL window is bounded, not wall-clock epoch-seconds");
  }

  @Test
  void parseTipSlotReadsTheChainPoint() {
    // point = [slot, hash]
    byte[] point =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(50_000_000L)
            .writeBytes(new byte[32])
            .toByteArray();
    assertEquals(50_000_000L, App.parseTipSlot(point), "slot is read from a [slot, hash] point");

    // origin point = [] and unavailable → 0
    byte[] origin = new CborWriter().writeArrayHeader(0).toByteArray();
    assertEquals(0L, App.parseTipSlot(origin), "origin point yields slot 0");
    assertEquals(0L, App.parseTipSlot(new byte[0]), "empty result yields slot 0");
  }
}
