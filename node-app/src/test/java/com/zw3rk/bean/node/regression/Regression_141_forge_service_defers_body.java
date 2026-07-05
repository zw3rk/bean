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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.SlotClock;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.sodium.SodiumVrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.node.forge.ForgeService;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongFunction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for P0.3 / task #141 — announce-first, part (c): {@link ForgeService} must draw the
 * block body <b>lazily</b>, evaluating its {@code pendingTxs} source only after leadership is
 * confirmed. Before the fix {@code tick} called {@code pendingTxs.apply(slot)} <em>eagerly</em>,
 * <b>before</b> {@code forgeSlot}, so the mempool snapshot (and the block packing it drives) ran on
 * every slot — including the ~19/20 the pool does not lead — coupling body construction to the
 * leadership check.
 *
 * <p>RED before the fix: {@link #bodySourceIsNotConsultedOnANonLeaderSlot} sees the counter at 1
 * (eager). GREEN after: 0 — the source is untouched on a non-leader slot. See
 * lode/plan/forge-adoption-diffusion-improvement-plan.md §P0.3.
 */
final class Regression_141_forge_service_defers_body {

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
  void bodySourceIsNotConsultedOnANonLeaderSlot(@TempDir Path dir) throws IOException {
    ForgeLoop loop = freshLoop(dir);
    AtomicInteger consulted = new AtomicInteger();
    LongFunction<List<RawTx>> counting =
        slot -> {
          consulted.incrementAndGet();
          return List.of();
        };
    ForgeService service = new ForgeService(loop, SLOT_CLOCK, counting, /* logLeaps= */ false);

    // Zero relative stake never leads: tick must not consult the body source at all.
    assertFalse(
        service.tick(at(9), bytes(4, 32), Ratio.ZERO, Ratio.of(1, 1)).isPresent(),
        "a zero-stake pool does not forge");
    assertEquals(
        0,
        consulted.get(),
        "the body source (mempool snapshot) must NOT be evaluated on a non-leader slot");
    assertTrue(loop.chainDb().tip().isEmpty(), "no block forged");
  }

  @Test
  void bodySourceIsConsultedExactlyOnceOnALeaderSlot(@TempDir Path dir) throws IOException {
    ForgeLoop loop = freshLoop(dir);
    AtomicInteger consulted = new AtomicInteger();
    LongFunction<List<RawTx>> counting =
        slot -> {
          consulted.incrementAndGet();
          return List.of();
        };
    ForgeService service = new ForgeService(loop, SLOT_CLOCK, counting, /* logLeaps= */ false);

    Ratio one = Ratio.of(1, 1); // always leads
    assertTrue(
        service.tick(at(5), bytes(4, 32), one, one).isPresent(),
        "an always-leading pool forges the slot");
    assertEquals(
        1,
        consulted.get(),
        "the body source is consulted exactly once, after leadership is proved");
  }
}
