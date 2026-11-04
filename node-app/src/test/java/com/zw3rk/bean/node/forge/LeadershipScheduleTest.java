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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.BlockForge;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.forge.LeadershipSchedule.PoolLeadershipInputs;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The precomputed per-epoch leadership schedule (#75). The safety-critical property is
 * <b>equivalence with the live leadership verdict</b>: for every pool and slot, the schedule must
 * agree bit-for-bit with {@link BlockForge#leadsSlot} (the exact {@code isLeader(evaluateVrf(...))}
 * the forge decides with). It is built with real VRF keys and the real crypto path, so a divergence
 * would surface here as a local assertion failure rather than a live orphaned/missed block.
 */
final class LeadershipScheduleTest {

  private static final Ratio F = Ratio.of(1, 20); // realistic active-slot coefficient

  private static byte[] seed(int b) {
    byte[] s = new byte[Vrf.SEED_SIZE];
    for (int i = 0; i < s.length; i++) {
      s[i] = (byte) (b + i);
    }
    return s;
  }

  private static byte[] nonce(int b) {
    byte[] n = new byte[32];
    for (int i = 0; i < n.length; i++) {
      n[i] = (byte) (b + 7 * i);
    }
    return n;
  }

  /** The pool indices (ascending) that live-lead {@code slot} — the oracle for the schedule. */
  private static int[] liveLeaders(
      long slot, byte[] eta, List<byte[]> vrfKeys, List<Ratio> sigmas) {
    List<Integer> out = new ArrayList<>();
    for (int p = 0; p < vrfKeys.size(); p++) {
      if (BlockForge.leadsSlot(slot, eta, vrfKeys.get(p), sigmas.get(p), F)) {
        out.add(p);
      }
    }
    int[] a = new int[out.size()];
    for (int i = 0; i < a.length; i++) {
      a[i] = out.get(i);
    }
    return a;
  }

  @Test
  void scheduleAgreesWithTheLiveLeadershipVerdictForEveryPoolAndSlot() {
    byte[] eta = nonce(3);
    // Pool 1 has σ=0 (must lead nothing); pools 0 and 2 lead sparsely — a mix that exercises
    // no-leader slots, single-leader slots, and (occasionally) two-leader slots.
    List<byte[]> vrfKeys =
        List.of(
            Vrf.keypairFromSeed(seed(10)).secretKey(),
            Vrf.keypairFromSeed(seed(40)).secretKey(),
            Vrf.keypairFromSeed(seed(90)).secretKey());
    List<Ratio> sigmas = List.of(Ratio.of(1, 3), Ratio.ZERO, Ratio.of(1, 4));
    List<PoolLeadershipInputs> inputs = new ArrayList<>();
    for (int p = 0; p < vrfKeys.size(); p++) {
      inputs.add(new PoolLeadershipInputs(vrfKeys.get(p), sigmas.get(p)));
    }

    long from = 700; // epoch 7 (arbitrary; the schedule is a pure function of the range + η/σ)
    long to = 1300;
    LeadershipSchedule schedule = LeadershipSchedule.compute(7, from, to, eta, F, inputs);

    int totalLeaderPairs = 0;
    for (long slot = from; slot < to; slot++) {
      int[] expected = liveLeaders(slot, eta, vrfKeys, sigmas);
      assertArrayEquals(
          expected,
          schedule.leadersAt(slot),
          "schedule.leadersAt must equal the live leadership verdict at slot " + slot);
      assertEquals(expected.length > 0, schedule.anyLeadsAt(slot), "anyLeadsAt at slot " + slot);
      totalLeaderPairs += expected.length;
      // The σ=0 pool (index 1) must never appear.
      for (int idx : schedule.leadersAt(slot)) {
        assertTrue(idx != 1, "the σ=0 pool must never be scheduled to lead (slot " + slot + ")");
      }
    }
    assertTrue(totalLeaderPairs > 0, "the sweep must produce at least some leader slots");
    assertTrue(schedule.leaderSlotCount() > 0, "leaderSlotCount tracks the non-empty slots");
    // (The multiple-pools-lead-the-same-slot path is exercised deterministically by
    // everyPoolLeadsEverySlotAtFullStakeAndFEqualsOne, where every slot is led by both pools.)
  }

  @Test
  void everyPoolLeadsEverySlotAtFullStakeAndFEqualsOne() {
    byte[] eta = nonce(9);
    List<byte[]> keys =
        List.of(Vrf.keypairFromSeed(seed(1)).secretKey(), Vrf.keypairFromSeed(seed(2)).secretKey());
    List<PoolLeadershipInputs> inputs =
        List.of(
            new PoolLeadershipInputs(keys.get(0), Ratio.of(1, 1)),
            new PoolLeadershipInputs(keys.get(1), Ratio.of(1, 1)));
    LeadershipSchedule schedule = LeadershipSchedule.compute(0, 0, 50, eta, Ratio.ONE, inputs);
    for (long slot = 0; slot < 50; slot++) {
      // f=1 with positive stake ⇒ every pool leads every slot; indices ascending.
      assertArrayEquals(new int[] {0, 1}, schedule.leadersAt(slot), "both pools lead slot " + slot);
    }
  }

  @Test
  void zeroStakePoolLeadsAndItsCertIsCachedWhenFEqualsOne() {
    byte[] eta = nonce(17);
    byte[] key = Vrf.keypairFromSeed(seed(23)).secretKey();
    LeadershipSchedule schedule =
        LeadershipSchedule.compute(
            4, 200, 210, eta, Ratio.ONE, List.of(new PoolLeadershipInputs(key, Ratio.ZERO)));

    for (long slot = 200; slot < 210; slot++) {
      assertArrayEquals(
          new int[] {0},
          schedule.leadersAt(slot),
          "ledger f=1 rule schedules zero-stake pool at slot " + slot);
      assertTrue(
          BlockForge.leadsSlot(slot, eta, key, Ratio.ZERO, Ratio.ONE),
          "schedule agrees with live f=1 verdict at slot " + slot);
      BlockForge.VrfCert cached =
          schedule
              .certFor(0, slot, eta)
              .orElseThrow(() -> new AssertionError("missing cached cert"));
      BlockForge.VrfCert fresh = BlockForge.evaluateVrf(slot, eta, key);
      assertArrayEquals(fresh.output(), cached.output());
      assertArrayEquals(fresh.proof(), cached.proof());
    }
  }

  @Test
  void absentPoolNeverEntersFOneSchedule() {
    byte[] eta = nonce(19);
    byte[] key = Vrf.keypairFromSeed(seed(29)).secretKey();
    LeadershipSchedule schedule =
        LeadershipSchedule.compute(
            4, 200, 210, eta, Ratio.ONE, List.of(new PoolLeadershipInputs(key, Ratio.ZERO, false)));
    for (long slot = 200; slot < 210; slot++) {
      assertEquals(0, schedule.leadersAt(slot).length, "absent pool excluded at slot " + slot);
      assertTrue(schedule.certFor(0, slot, eta).isEmpty(), "absent pool has no cached cert");
    }
  }

  @Test
  void aZeroStakePoolProducesAnEmptySchedule() {
    byte[] eta = nonce(5);
    byte[] key = Vrf.keypairFromSeed(seed(3)).secretKey();
    LeadershipSchedule schedule =
        LeadershipSchedule.compute(
            2, 200, 260, eta, F, List.of(new PoolLeadershipInputs(key, Ratio.ZERO)));
    for (long slot = 200; slot < 260; slot++) {
      assertEquals(0, schedule.leadersAt(slot).length, "a σ=0 pool leads no slot");
      assertFalse(schedule.anyLeadsAt(slot), "no leader at slot " + slot);
    }
    assertEquals(0, schedule.leaderSlotCount(), "an all-σ=0 schedule has no leader slots");
  }

  @Test
  void coversDelimitsTheEpochRangeAndSlotsOutsideItReturnEmpty() {
    byte[] eta = nonce(2);
    byte[] key = Vrf.keypairFromSeed(seed(4)).secretKey();
    LeadershipSchedule schedule =
        LeadershipSchedule.compute(
            1, 100, 200, eta, Ratio.ONE, List.of(new PoolLeadershipInputs(key, Ratio.of(1, 1))));
    assertTrue(schedule.covers(100), "first slot of the epoch is covered");
    assertTrue(schedule.covers(199), "last slot of the epoch is covered");
    assertFalse(schedule.covers(99), "the slot before the epoch is not covered");
    assertFalse(schedule.covers(200), "the first slot of the next epoch is not covered");
    // Outside the built range there is simply no entry (leadersAt is empty), so a caller keyed by
    // covers() knows to defer to the neighbouring epoch's schedule.
    assertEquals(0, schedule.leadersAt(200).length, "no leaders recorded outside the range");
    assertEquals(1, schedule.epoch());
    assertEquals(1, schedule.poolCount());
  }

  // --- certFor: the cert reuse the forge relies on (the sweep already proved it) ---

  @Test
  void certForServesTheProvedCertForALedSlotByteIdenticalToAFreshProve() {
    // The whole point of the optimization: the cert the sweep proved to decide leadership is
    // exactly
    // what the forge needs, so certFor must return a cert byte-identical to a fresh evaluateVrf.
    byte[] eta = nonce(9);
    byte[] key = Vrf.keypairFromSeed(seed(1)).secretKey();
    LeadershipSchedule schedule =
        LeadershipSchedule.compute(
            0, 0, 50, eta, Ratio.ONE, List.of(new PoolLeadershipInputs(key, Ratio.of(1, 1))));
    for (long slot = 0; slot < 50; slot++) {
      Optional<BlockForge.VrfCert> cached = schedule.certFor(0, slot, eta);
      assertTrue(cached.isPresent(), "a led slot (f=1) has a cached cert at slot " + slot);
      BlockForge.VrfCert fresh = BlockForge.evaluateVrf(slot, eta, key);
      assertArrayEquals(fresh.output(), cached.get().output(), "cached output == a fresh prove");
      assertArrayEquals(fresh.proof(), cached.get().proof(), "cached proof == a fresh prove");
    }
  }

  @Test
  void certForRejectsAStaleEpochNonceSoTheForgeRecomputes() {
    // η guard: a cert proved under one η is WRONG for another. If η ever rolled between build and
    // forge (it shouldn't — η is frozen for the epoch), certFor must miss so the forge recomputes.
    byte[] eta = nonce(9);
    byte[] staleEta = nonce(11);
    byte[] key = Vrf.keypairFromSeed(seed(1)).secretKey();
    LeadershipSchedule schedule =
        LeadershipSchedule.compute(
            0, 0, 50, eta, Ratio.ONE, List.of(new PoolLeadershipInputs(key, Ratio.of(1, 1))));
    assertTrue(schedule.certFor(0, 10, eta).isPresent(), "the built η hits");
    assertTrue(
        schedule.certFor(0, 10, staleEta).isEmpty(),
        "a different η ⇒ miss ⇒ the forge recomputes (never a stale cert)");
  }

  @Test
  void certForIsEmptyForNonLedUncoveredAndZeroStakePools() {
    byte[] eta = nonce(3);
    byte[] k0 = Vrf.keypairFromSeed(seed(10)).secretKey(); // sparse leader
    byte[] k1 = Vrf.keypairFromSeed(seed(40)).secretKey(); // σ=0 ⇒ leads nothing
    LeadershipSchedule schedule =
        LeadershipSchedule.compute(
            7,
            700,
            1300,
            eta,
            F,
            List.of(
                new PoolLeadershipInputs(k0, Ratio.of(1, 3)),
                new PoolLeadershipInputs(k1, Ratio.ZERO)));
    long led = -1;
    long nonLed = -1;
    for (long slot = 700; slot < 1300 && (led < 0 || nonLed < 0); slot++) {
      boolean leads0 = BlockForge.leadsSlot(slot, eta, k0, Ratio.of(1, 3), F);
      if (leads0 && led < 0) {
        led = slot;
      } else if (!leads0 && nonLed < 0) {
        nonLed = slot;
      }
    }
    assertTrue(led >= 0 && nonLed >= 0, "the sweep must contain both a led and a non-led slot");
    assertTrue(schedule.certFor(0, led, eta).isPresent(), "pool 0's led slot has a cached cert");
    assertTrue(schedule.certFor(0, nonLed, eta).isEmpty(), "a non-led slot ⇒ empty (recompute)");
    assertTrue(schedule.certFor(1, led, eta).isEmpty(), "the σ=0 pool never has a cached cert");
    assertTrue(schedule.certFor(0, 699, eta).isEmpty(), "a slot before the epoch ⇒ empty");
    assertTrue(schedule.certFor(0, 1300, eta).isEmpty(), "a slot after the epoch ⇒ empty");
  }
}
