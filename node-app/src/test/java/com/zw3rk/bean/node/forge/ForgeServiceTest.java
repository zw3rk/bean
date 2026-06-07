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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.SodiumVrf;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The wall-clock forge driver: each tick forges the current slot, but only once — a second tick in
 * the same slot must not append a second block, and a slot the pool does not lead is still consumed
 * (not retried). Time is supplied through an injected {@link Clock} so the loop is deterministic.
 */
final class ForgeServiceTest {

  private static final Instant START = Instant.parse("2022-10-25T00:00:00Z");
  private static final SlotClock SLOT_CLOCK = new SlotClock(START, Duration.ofSeconds(1));
  private static final long SLOTS_PER_KES_PERIOD = 129_600;

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  private static ForgeLoop freshLoop(Path dir) throws IOException {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    SodiumVrf.KeyPair vrf = SodiumVrf.keypairFromSeed(bytes(3, SodiumVrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    return new ForgeLoop(chainDb, vrf, coldVkey, opcert, kes, SLOTS_PER_KES_PERIOD, 10, 0);
  }

  private static Clock at(long slot) {
    return Clock.fixed(START.plusSeconds(slot), ZoneOffset.UTC);
  }

  @Test
  void forgesEachSlotOnceAsTheClockAdvances(@TempDir Path dir) throws IOException {
    ForgeLoop loop = freshLoop(dir);
    ForgeService service = new ForgeService(loop, SLOT_CLOCK);
    byte[] nonce = bytes(4, 32);
    Ratio f = Ratio.of(1, 1); // always leads
    Ratio sigma = Ratio.of(1, 1);

    // First tick in slot 5: forges block 0.
    Optional<ForgeLoop.Forged> first = service.tick(at(5), nonce, sigma, f);
    assertTrue(first.isPresent(), "the first tick forges the current slot");
    assertEquals(0, first.get().blockNo());
    assertEquals(5, first.get().slot());

    // A second tick still in slot 5: no new block (idempotent within a slot).
    assertFalse(service.tick(at(5), nonce, sigma, f).isPresent(), "the same slot is not re-forged");
    assertEquals(0, loop.chainDb().tip().orElseThrow().blockNo(), "still one block");

    // The clock advances to slot 6: forges block 1, chained onto block 0.
    Optional<ForgeLoop.Forged> second = service.tick(at(6), nonce, sigma, f);
    assertTrue(second.isPresent(), "a new slot forges again");
    assertEquals(1, second.get().blockNo());
    assertEquals(6, second.get().slot());
    assertEquals(1, loop.chainDb().tip().orElseThrow().blockNo());
  }

  @Test
  void consumesButDoesNotRetryASlotItDoesNotLead(@TempDir Path dir) throws IOException {
    ForgeLoop loop = freshLoop(dir);
    ForgeService service = new ForgeService(loop, SLOT_CLOCK);
    byte[] nonce = bytes(4, 32);

    // Zero stake never leads, so slot 9 produces nothing...
    assertFalse(service.tick(at(9), nonce, Ratio.ZERO, Ratio.of(1, 1)).isPresent());
    assertTrue(loop.chainDb().tip().isEmpty(), "no block forged");
    // ...and the slot is consumed: even with stake now, the same slot is not revisited.
    assertFalse(
        service.tick(at(9), nonce, Ratio.of(1, 1), Ratio.of(1, 1)).isPresent(),
        "a consumed slot is not retried");
    assertTrue(loop.chainDb().tip().isEmpty(), "still no block");
  }
}
