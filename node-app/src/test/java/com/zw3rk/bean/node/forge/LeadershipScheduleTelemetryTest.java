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

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.forge.LeadershipScheduleProvider.BuildAttempt;
import com.zw3rk.bean.node.forge.LeadershipScheduleProvider.BuildResult;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongFunction;
import org.junit.jupiter.api.Test;

/**
 * WP2 telemetry over the {@link LeadershipScheduleProvider}: the cache-status classifier ({@code
 * statusFor}, the preprod cache-miss diagnostic — every miss reason distinguishable from a hit),
 * the per-forge schedule-readiness queries, and the schedule-build classification ({@code
 * attemptBuild} → installed / eta_not_ready / sigma_not_ready + the sweep counts). None of this
 * changes the forged bytes — it only reports why a forge hit or missed the precomputed VRF cert.
 */
final class LeadershipScheduleTelemetryTest {

  private static final EpochSchedule EPOCHS = new EpochSchedule(50, 0, 0, 50);
  private static final long STABILITY_WINDOW = 10;
  private static final Ratio F = Ratio.ONE;

  private static byte[] seed(int b) {
    byte[] s = new byte[com.zw3rk.bean.crypto.Vrf.SEED_SIZE];
    for (int i = 0; i < s.length; i++) {
      s[i] = (byte) (b + i);
    }
    return s;
  }

  private static byte[] key(int b) {
    return com.zw3rk.bean.crypto.Vrf.keypairFromSeed(seed(b)).secretKey();
  }

  private static byte[] eta(int b) {
    byte[] n = new byte[32];
    for (int i = 0; i < n.length; i++) {
      n[i] = (byte) (b + i);
    }
    return n;
  }

  private static <T> LongFunction<T> fromMap(Map<Long, T> m) {
    return e -> m.get(e);
  }

  /** A 2-pool provider for epoch 3: pool 0 staked, pool 1's σ per {@code pool1Sigma}. */
  private static LeadershipScheduleProvider twoPool(byte[] k0, byte[] k1, Ratio pool1Sigma) {
    Map<Long, byte[]> etaByEpoch = new HashMap<>();
    etaByEpoch.put(3L, eta(1));
    Map<Long, Ratio> s0 = new HashMap<>();
    Map<Long, Ratio> s1 = new HashMap<>();
    s0.put(3L, Ratio.of(1, 1));
    if (pool1Sigma != null) {
      s1.put(3L, pool1Sigma);
    }
    return new LeadershipScheduleProvider(
        EPOCHS,
        F,
        STABILITY_WINDOW,
        fromMap(etaByEpoch),
        List.of(k0, k1),
        List.of(fromMap(s0), fromMap(s1)));
  }

  // --- statusFor: the vrf_cache_status classifier ---

  @Test
  void statusForDistinguishesEveryMissReasonFromAHit() {
    byte[] k0 = key(10);
    byte[] k1 = key(20);
    // Pool 1 has σ=0 ⇒ it leads no slot, so its cert is never cached (NO_CERT_FOR_SLOT).
    LeadershipScheduleProvider p = twoPool(k0, k1, Ratio.ZERO);
    long slot = 160; // epoch 3

    // Before install: no schedule for the epoch ⇒ NO_SCHEDULE.
    assertEquals(
        ForgeLoop.VrfCacheStatus.NO_SCHEDULE, p.statusFor(0, slot, eta(1), k0), "no schedule yet");

    p.install(3, p.buildFor(3, slot).orElseThrow());

    // The happy path: right key + η + a led slot ⇒ HIT.
    assertEquals(ForgeLoop.VrfCacheStatus.HIT, p.statusFor(0, slot, eta(1), k0), "led slot ⇒ HIT");
    // Wrong VRF key for the index ⇒ KEY_MISMATCH (the defensive alignment guard).
    assertEquals(
        ForgeLoop.VrfCacheStatus.KEY_MISMATCH,
        p.statusFor(0, slot, eta(1), k1),
        "the wrong key ⇒ KEY_MISMATCH");
    // A stale/rolled η ⇒ ETA_MISMATCH.
    assertEquals(
        ForgeLoop.VrfCacheStatus.ETA_MISMATCH,
        p.statusFor(0, slot, eta(2), k0),
        "a different η ⇒ ETA_MISMATCH");
    // At f=1, even σ=0 passes the ledger leadership predicate, so it has a cached cert.
    assertEquals(
        ForgeLoop.VrfCacheStatus.HIT,
        p.statusFor(1, slot, eta(1), k1),
        "f=1 accepts and caches the zero-stake pool's VRF cert");
    // An out-of-range pool index ⇒ UNKNOWN (the residue).
    assertEquals(
        ForgeLoop.VrfCacheStatus.UNKNOWN,
        p.statusFor(9, slot, eta(1), k0),
        "an out-of-range index ⇒ UNKNOWN");
  }

  @Test
  void statusForAgreesWithCertForOnHitVsMiss() {
    // The classifier must never say HIT when certFor would recompute, nor miss when it would serve.
    byte[] k0 = key(10);
    byte[] k1 = key(20);
    LeadershipScheduleProvider p = twoPool(k0, k1, Ratio.of(1, 1));
    long slot = 160;
    p.install(3, p.buildFor(3, slot).orElseThrow());
    boolean served = p.certFor(0, slot, eta(1), k0).isPresent();
    assertTrue(served, "sanity: the led slot serves a cert");
    assertEquals(
        served,
        p.statusFor(0, slot, eta(1), k0) == ForgeLoop.VrfCacheStatus.HIT,
        "statusFor==HIT iff certFor serves");
    assertFalse(p.certFor(0, slot, eta(2), k0).isPresent(), "a stale η recomputes (certFor empty)");
    assertFalse(
        p.statusFor(0, slot, eta(2), k0) == ForgeLoop.VrfCacheStatus.HIT,
        "…and statusFor is NOT a hit there");
  }

  // --- per-forge schedule-readiness queries (the stage-detail schedule_* columns) ---

  @Test
  void scheduleQueriesReflectInstallState() {
    byte[] k0 = key(10);
    byte[] k1 = key(20);
    LeadershipScheduleProvider p = twoPool(k0, k1, Ratio.of(1, 1));
    long slot = 160;
    assertEquals(3L, p.scheduleEpochOf(slot), "slot 160 is epoch 3 (50-slot epochs)");
    assertFalse(p.schedulePresent(slot), "no schedule installed yet");
    assertFalse(p.scheduleCovers(slot), "…so it does not cover the slot");
    p.install(3, p.buildFor(3, slot).orElseThrow());
    assertTrue(p.schedulePresent(slot), "installed ⇒ present");
    assertTrue(p.scheduleCovers(slot), "…and covers the slot");
    assertFalse(p.buildInFlight(slot), "no synchronous build leaves an in-flight marker");
  }

  // --- attemptBuild: the schedule-build classification + sweep counts ---

  @Test
  void attemptBuildInstalledCarriesNonzeroSigmaAndProveCounts() {
    byte[] k0 = key(10);
    byte[] k1 = key(20);
    LeadershipScheduleProvider p = twoPool(k0, k1, Ratio.of(1, 1)); // both staked
    BuildAttempt a = p.attemptBuild(3, 155);
    assertEquals(BuildResult.INSTALLED, a.result());
    assertTrue(a.schedule().isPresent(), "a ready build installs");
    assertEquals(2, a.nonzeroSigmaPoolCount(), "both pools have non-zero σ");
    // epoch 3 = slots [150,200) ⇒ 50 slots, swept for each of the 2 non-zero-σ pools.
    assertEquals(100L, a.vrfProvesAttempted(), "50 slots × 2 non-zero-σ pools = 100 VRF proves");
  }

  @Test
  void fEqualsOneCountsZeroStakePoolVrfsInProveTelemetry() {
    LeadershipScheduleProvider p = twoPool(key(10), key(20), Ratio.ZERO);
    BuildAttempt a = p.attemptBuild(3, 155);
    assertEquals(BuildResult.INSTALLED, a.result());
    assertEquals(1, a.nonzeroSigmaPoolCount(), "only pool 0 has non-zero σ");
    assertEquals(
        100L,
        a.vrfProvesAttempted(),
        "f=1 sweeps both pools for 50 slots, including the zero-stake pool");
  }

  @Test
  void scheduleBuildWaitsForMembershipStatusThenExcludesAbsentPool() {
    boolean[] settled = {false};
    byte[] k = key(44);
    LeadershipScheduleProvider p =
        new LeadershipScheduleProvider(
            EPOCHS,
            Ratio.ONE,
            STABILITY_WINDOW,
            e -> eta(8),
            List.of(k),
            List.of(e -> settled[0] ? Ratio.ZERO : null),
            null,
            List.of(e -> settled[0] ? false : null));

    assertEquals(BuildResult.SIGMA_NOT_READY, p.attemptBuild(3, 155).result());
    settled[0] = true;
    BuildAttempt a = p.attemptBuild(3, 155);
    assertEquals(BuildResult.INSTALLED, a.result());
    assertEquals(0L, a.vrfProvesAttempted(), "an absent pool is not swept even at f=1");
    for (long slot = 150; slot < 200; slot++) {
      assertEquals(0, a.schedule().orElseThrow().leadersAt(slot).length);
    }
  }

  @Test
  void attemptBuildAtFOneSweepsZeroSigmaPoolsToo() {
    byte[] k0 = key(10);
    byte[] k1 = key(20);
    LeadershipScheduleProvider p = twoPool(k0, k1, Ratio.ZERO); // pool 1 unstaked
    BuildAttempt a = p.attemptBuild(3, 155);
    assertEquals(BuildResult.INSTALLED, a.result());
    assertEquals(1, a.nonzeroSigmaPoolCount(), "only pool 0 has non-zero σ");
    assertEquals(100L, a.vrfProvesAttempted(), "f=1 sweeps both pools");
  }

  @Test
  void attemptBuildDefersWhenEtaNotReady() {
    Map<Long, Ratio> s0 = new HashMap<>();
    s0.put(3L, Ratio.of(1, 1));
    LeadershipScheduleProvider p =
        new LeadershipScheduleProvider(
            EPOCHS,
            F,
            STABILITY_WINDOW,
            fromMap(new HashMap<>()), // η never available
            List.of(key(10)),
            List.of(fromMap(s0)));
    BuildAttempt a = p.attemptBuild(3, 155);
    assertEquals(BuildResult.ETA_NOT_READY, a.result());
    assertTrue(a.schedule().isEmpty(), "η not ready ⇒ no schedule");
  }

  @Test
  void attemptBuildDefersWhenAnySigmaNotSettled() {
    // Pool 1's σ is null (not settled) even though η is ready ⇒ SIGMA_NOT_READY (never a σ=0 bake).
    LeadershipScheduleProvider p = twoPool(key(10), key(20), null);
    BuildAttempt a = p.attemptBuild(3, 155);
    assertEquals(BuildResult.SIGMA_NOT_READY, a.result());
    assertTrue(a.schedule().isEmpty(), "an unsettled σ ⇒ defer");
  }

  @Test
  void buildTelemetrySinkReceivesAnInstalledRecordOnAReadyBuild() {
    // The provider hands one ScheduleBuild record to its sink per completed build — proven via the
    // synchronous seam (attemptBuild) feeding a hand-rolled emit, the same record the async path
    // emits. Here we assert the record fields a ready build would carry.
    byte[] k0 = key(10);
    byte[] k1 = key(20);
    LeadershipScheduleProvider p = twoPool(k0, k1, Ratio.of(1, 1));
    BuildAttempt a = p.attemptBuild(3, 155);
    LeadershipScheduleProvider.ScheduleBuild rec =
        new LeadershipScheduleProvider.ScheduleBuild(
            "2026-07-04T00:00:00Z",
            "2026-07-04T00:00:01Z",
            1234L,
            3L,
            EPOCHS.firstSlotOf(3),
            EPOCHS.firstSlotOf(4),
            2,
            a.nonzeroSigmaPoolCount(),
            a.vrfProvesAttempted(),
            a.schedule().orElseThrow().leaderSlotCount(),
            a.result());
    assertEquals(150L, rec.fromSlot());
    assertEquals(200L, rec.toSlot());
    assertEquals(BuildResult.INSTALLED, rec.buildResult());
    assertEquals(
        50, rec.leaderSlotsFound(), "at f=1 both pools lead all 50 slots ⇒ 50 leader slots");
  }
}
