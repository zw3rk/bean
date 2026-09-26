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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.BlockForge;
import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.HeaderValidator;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.forge.LeadershipSchedule;
import com.zw3rk.bean.node.forge.LeadershipSchedule.PoolLeadershipInputs;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for the #75 follow-on: the leader VRF was proved <b>twice</b> per led slot — once in
 * the {@link LeadershipSchedule} sweep (to decide leadership) and again in {@link
 * ForgeLoop#forgeSlot} (for the header), the second on the announce-critical path. The schedule now
 * <em>keeps</em> the cert it proved and the forge reuses it via {@link ForgeLoop.LeaderVrfCache}.
 *
 * <p>This pins the two invariants that make that safe: (1) the forge <b>reuses</b> the schedule's
 * cert (a cache hit, no re-prove) and stamps it into the header, and (2) the produced block is
 * <b>byte-identical</b> to the pre-optimization path (a forge with no cache that re-proves). Driven
 * through the real crypto path, so a divergence surfaces here as a local assertion, never as a live
 * orphaned/invalid block.
 */
final class Regression_75_leader_vrf_cert_reused_not_reproved {

  private static final long SLOTS_PER_KES_PERIOD = 129_600; // Preview
  private static final Ratio F = Ratio.of(1, 20); // realistic active-slot coefficient
  private static final Ratio SIGMA = Ratio.of(1, 3); // moderate stake ⇒ a mix of led/non-led slots

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  /** Deterministic, shared-across-both-loops pool keys, so identical inputs ⇒ identical headers. */
  private record Keys(Vrf.KeyPair vrf, byte[] coldVkey, OperationalCert opcert, byte[] seed) {
    static Keys make() {
      byte[] kesSeed = bytes(1, Sum6Kes.SEED_SIZE);
      Sum6Kes.SignKey kes = Sum6Kes.genKey(kesSeed);
      byte[] kesVkey = Sum6Kes.verificationKey(kes);
      byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
      byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
      Vrf.KeyPair vrf = Vrf.keypairFromSeed(bytes(3, Vrf.SEED_SIZE));
      OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);
      return new Keys(vrf, coldVkey, opcert, kesSeed);
    }
  }

  /** A fresh forge loop over an empty ChainDB, sharing {@code keys} (fresh KES key at period 0). */
  private static ForgeLoop loop(Path dir, Keys keys) throws IOException {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(keys.seed());
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    // 8-arg constructor: (…, slotsPerKesPeriod, protocolMajor, protocolMinor); maxKesEvolutions
    // defaults to Sum6Kes.PERIODS, so any led slot in [0, 3000) is inside the opcert's KES window.
    // Protocol major 9 (Conway): bean refuses to forge at a pre-Conway major (A-ERA-FORGE), and
    // the major plays no part in the leader-VRF cert reuse this test pins.
    return new ForgeLoop(
        chainDb, keys.vrf(), keys.coldVkey(), keys.opcert(), kes, SLOTS_PER_KES_PERIOD, 9, 0);
  }

  @Test
  void forgeReusesTheSchedulesProvedCertAndProducesAByteIdenticalBlock(@TempDir Path dir)
      throws IOException {
    Keys keys = Keys.make();
    byte[] eta = bytes(4, 32);

    // Build the real per-epoch schedule (the sweep proves each led slot's VRF once) and take the
    // first slot it elects for our single pool.
    LeadershipSchedule schedule =
        LeadershipSchedule.compute(
            0, 0, 3000, eta, F, List.of(new PoolLeadershipInputs(keys.vrf().secretKey(), SIGMA)));
    long ledSlot = -1;
    for (long slot = 0; slot < 3000; slot++) {
      if (schedule.anyLeadsAt(slot)) {
        ledSlot = slot;
        break;
      }
    }
    assertTrue(ledSlot >= 0, "the sweep must elect at least one slot for the pool");

    // The forge installs the schedule's cert as its cache (bound to pool index 0), exactly as
    // ProducerWiring does. Count hits/misses so we can prove the schedule's prove was REUSED.
    AtomicInteger hits = new AtomicInteger();
    AtomicInteger misses = new AtomicInteger();
    ForgeLoop cached = loop(dir.resolve("cached"), keys);
    long electedSlot = ledSlot;
    cached.setLeaderVrfCache(
        (slot, epochNonce, vrfSecretKey) -> {
          Optional<BlockForge.VrfCert> c = schedule.certFor(0, slot, epochNonce);
          (c.isPresent() ? hits : misses).incrementAndGet();
          return c;
        });
    ForgeLoop.Forged withCache = cached.forgeSlot(electedSlot, eta, SIGMA, F).orElseThrow();

    assertEquals(1, hits.get(), "the forge reused the schedule's proved cert (a cache hit)");
    assertEquals(0, misses.get(), "…and never fell back to a re-prove for the led slot");

    // The header carries exactly the schedule's cached cert (the reuse is observable end-to-end).
    BlockForge.VrfCert scheduled = schedule.certFor(0, electedSlot, eta).orElseThrow();
    assertArrayEquals(
        scheduled.output(), withCache.vrfOutput(), "header VRF output == schedule cert");
    assertTrue(
        HeaderValidator.verify(withCache.header(), eta, SIGMA, F, SLOTS_PER_KES_PERIOD),
        "the cache-reused header still verifies");

    // Byte-identity: a second forge with NO cache (the pre-optimization re-prove path) must produce
    // the identical block — the optimization changes timing only, never a byte.
    ForgeLoop plain = loop(dir.resolve("plain"), keys);
    ForgeLoop.Forged noCache = plain.forgeSlot(electedSlot, eta, SIGMA, F).orElseThrow();
    assertArrayEquals(
        noCache.header(),
        withCache.header(),
        "cache-reused header is byte-identical to a re-prove");
    assertArrayEquals(
        noCache.block(), withCache.block(), "cache-reused block is byte-identical to a re-prove");
    assertArrayEquals(noCache.hash(), withCache.hash(), "…and so is the block hash");
  }
}
