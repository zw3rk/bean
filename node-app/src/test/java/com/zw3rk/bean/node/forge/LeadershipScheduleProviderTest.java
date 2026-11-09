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
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongFunction;
import org.junit.jupiter.api.Test;

/**
 * The stateful {@link LeadershipScheduleProvider}: it may only build a schedule when the epoch's η
 * is <b>frozen and available</b> and every pool's σ has <b>settled</b> — otherwise it defers, and
 * the forge loop falls back to the live per-slot check (never a missed forge). Boundary handling
 * and the fall-back-then-use flow are exercised here through the synchronous build seam ({@code
 * buildFor}/{@code install}/{@code etaReady}); the background build is glue over those.
 */
final class LeadershipScheduleProviderTest {

  // A tiny 50-slot epoch schedule from genesis (no Byron prefix), so a full-epoch sweep is instant.
  private static final EpochSchedule EPOCHS = new EpochSchedule(50, 0, 0, 50);
  private static final long STABILITY_WINDOW = 10; // small ⇒ a future epoch's η freezes late
  private static final Ratio F =
      Ratio.ONE; // f=1 ⇒ any staked pool leads every slot (deterministic)

  private static byte[] seed(int b) {
    byte[] s = new byte[Vrf.SEED_SIZE];
    for (int i = 0; i < s.length; i++) {
      s[i] = (byte) (b + i);
    }
    return s;
  }

  private static byte[] eta(int b) {
    byte[] n = new byte[32];
    for (int i = 0; i < n.length; i++) {
      n[i] = (byte) (b + i);
    }
    return n;
  }

  /** A mutable per-epoch map exposed as a null-on-miss LongFunction (η or σ source double). */
  private static <T> LongFunction<T> fromMap(Map<Long, T> m) {
    return e -> m.get(e);
  }

  @Test
  void buildsAScheduleWhenEtaAndAllSigmasAreReady() {
    Map<Long, byte[]> etaByEpoch = new HashMap<>();
    etaByEpoch.put(3L, eta(1));
    Map<Long, Ratio> s0 = new HashMap<>();
    Map<Long, Ratio> s1 = new HashMap<>();
    s0.put(3L, Ratio.of(1, 1)); // pool 0 staked
    s1.put(3L, Ratio.of(1, 1)); // pool 1 staked
    LeadershipScheduleProvider p =
        new LeadershipScheduleProvider(
            EPOCHS,
            F,
            STABILITY_WINDOW,
            fromMap(etaByEpoch),
            List.of(
                Vrf.keypairFromSeed(seed(10)).secretKey(),
                Vrf.keypairFromSeed(seed(20)).secretKey()),
            List.of(fromMap(s0), fromMap(s1)));

    long liveSlot = 155; // epoch 3 (slots 150..199)
    Optional<LeadershipSchedule> built = p.buildFor(3, liveSlot);
    assertTrue(built.isPresent(), "all inputs ready ⇒ a schedule is built");
    LeadershipSchedule sc = built.get();
    assertEquals(3, sc.epoch());
    for (long slot = 150; slot < 200; slot++) {
      assertArrayEquals(
          new int[] {0, 1}, sc.leadersAt(slot), "both staked pools lead every slot at f=1");
    }
  }

  @Test
  void defersWhenEtaIsUnavailable() {
    Map<Long, Ratio> s0 = new HashMap<>();
    s0.put(3L, Ratio.of(1, 1));
    LeadershipScheduleProvider p =
        new LeadershipScheduleProvider(
            EPOCHS,
            F,
            STABILITY_WINDOW,
            fromMap(new HashMap<>()), // η never available
            List.of(Vrf.keypairFromSeed(seed(10)).secretKey()),
            List.of(fromMap(s0)));
    assertFalse(p.etaReady(3, 155), "η unavailable ⇒ not ready");
    assertTrue(p.buildFor(3, 155).isEmpty(), "η unavailable ⇒ defer (no schedule)");
  }

  @Test
  void defersForAFutureEpochWhoseEtaIsNotYetFrozen() {
    Map<Long, byte[]> etaByEpoch = new HashMap<>();
    etaByEpoch.put(4L, eta(2)); // η bytes present…
    Map<Long, Ratio> s0 = new HashMap<>();
    s0.put(4L, Ratio.of(1, 1));
    LeadershipScheduleProvider p =
        new LeadershipScheduleProvider(
            EPOCHS,
            F,
            STABILITY_WINDOW,
            fromMap(etaByEpoch),
            List.of(Vrf.keypairFromSeed(seed(10)).secretKey()),
            List.of(fromMap(s0)));
    // liveSlot 155 (epoch 3); epoch 4 starts at slot 200. 155 + 10 < 200 ⇒ η not frozen yet.
    assertFalse(p.etaReady(4, 155), "a future epoch's η is not frozen until within the window");
    assertTrue(p.buildFor(4, 155).isEmpty(), "…but a premature future epoch is refused");
    // Once the live slot is within the stabilisation window of the boundary, it freezes.
    assertTrue(
        p.etaReady(4, 195), "within 10 slots of the boundary the future epoch's η is frozen");
    assertTrue(p.buildFor(4, 195).isPresent(), "and then it builds");
  }

  @Test
  void defersWhenAnyPoolSigmaHasNotSettled() {
    Map<Long, byte[]> etaByEpoch = new HashMap<>();
    etaByEpoch.put(3L, eta(1));
    Map<Long, Ratio> s0 = new HashMap<>();
    Map<Long, Ratio> s1 = new HashMap<>();
    s0.put(3L, Ratio.of(1, 1)); // pool 0 settled
    // pool 1's σ is NOT settled yet (map returns null) — must defer, never bake a σ=0 skip.
    LeadershipScheduleProvider p =
        new LeadershipScheduleProvider(
            EPOCHS,
            F,
            STABILITY_WINDOW,
            fromMap(etaByEpoch),
            List.of(
                Vrf.keypairFromSeed(seed(10)).secretKey(),
                Vrf.keypairFromSeed(seed(20)).secretKey()),
            List.of(fromMap(s0), fromMap(s1)));
    assertTrue(p.etaReady(3, 155), "η is ready…");
    assertTrue(p.buildFor(3, 155).isEmpty(), "…but a pool's unsettled σ defers the build");
    // Once it settles (even to a genuine 0), the schedule builds.
    s1.put(3L, Ratio.ZERO);
    assertTrue(p.buildFor(3, 155).isPresent(), "a settled σ (incl. genuine 0) lets it build");
  }

  @Test
  void perEpochSigmaGivesPerEpochLeaderSets() {
    Map<Long, byte[]> etaByEpoch = new HashMap<>();
    etaByEpoch.put(3L, eta(1));
    etaByEpoch.put(4L, eta(2));
    Map<Long, Ratio> s0 = new HashMap<>();
    Map<Long, Ratio> s1 = new HashMap<>();
    s0.put(3L, Ratio.of(1, 1));
    s1.put(3L, Ratio.of(1, 1)); // epoch 3: both staked
    s0.put(4L, Ratio.of(1, 1));
    s1.put(4L, Ratio.ZERO); // epoch 4: pool 1 unstaked, absent from the distribution
    // At f=1 a present zero-stake member still leads (a832fe4a2); an unstaked pool is absent.
    LongFunction<Boolean> member0 = e -> true;
    LongFunction<Boolean> member1 = e -> e != 4L;
    LeadershipScheduleProvider p =
        new LeadershipScheduleProvider(
            EPOCHS,
            F,
            STABILITY_WINDOW,
            fromMap(etaByEpoch),
            List.of(
                Vrf.keypairFromSeed(seed(10)).secretKey(),
                Vrf.keypairFromSeed(seed(20)).secretKey()),
            List.of(fromMap(s0), fromMap(s1)),
            null,
            List.of(member0, member1));
    LeadershipSchedule e3 = p.buildFor(3, 155).orElseThrow();
    LeadershipSchedule e4 = p.buildFor(4, 195).orElseThrow();
    assertArrayEquals(new int[] {0, 1}, e3.leadersAt(150), "epoch 3: both pools lead");
    assertArrayEquals(
        new int[] {0}, e4.leadersAt(200), "epoch 4: only the still-staked pool leads");
  }

  @Test
  void leadersAtFallsBackUntilAScheduleIsInstalledThenUsesIt() {
    // η unavailable initially ⇒ no async build spawned ⇒ leadersAt deterministically returns empty.
    Map<Long, byte[]> etaByEpoch = new HashMap<>();
    Map<Long, Ratio> s0 = new HashMap<>();
    s0.put(3L, Ratio.of(1, 1));
    LeadershipScheduleProvider p =
        new LeadershipScheduleProvider(
            EPOCHS,
            F,
            STABILITY_WINDOW,
            fromMap(etaByEpoch),
            List.of(Vrf.keypairFromSeed(seed(10)).secretKey()),
            List.of(fromMap(s0)));
    long slot = 160; // epoch 3
    assertTrue(p.leadersAt(slot).isEmpty(), "no schedule yet ⇒ fall back to the live check");

    // Inputs become available; build + install synchronously (the async wrapper does the same).
    etaByEpoch.put(3L, eta(1));
    p.install(3, p.buildFor(3, slot).orElseThrow());
    Optional<int[]> leaders = p.leadersAt(slot);
    assertTrue(leaders.isPresent(), "with a schedule installed, leadersAt is authoritative");
    assertArrayEquals(new int[] {0}, leaders.get(), "the staked pool leads this slot at f=1");
  }

  @Test
  void installPrunesStaleEpochs() {
    LeadershipScheduleProvider p =
        new LeadershipScheduleProvider(
            EPOCHS,
            F,
            STABILITY_WINDOW,
            e -> eta(1),
            List.of(Vrf.keypairFromSeed(seed(10)).secretKey()),
            List.of(e -> Ratio.of(1, 1)));
    p.install(5, p.buildFor(5, 255).orElseThrow());
    p.install(6, p.buildFor(6, 305).orElseThrow());
    assertTrue(p.scheduleFor(5).isPresent(), "epoch 5 is kept as the previous neighbour of 6");
    assertTrue(p.scheduleFor(6).isPresent(), "epoch 6 is current");
    p.install(10, p.buildFor(10, 505).orElseThrow());
    assertTrue(p.scheduleFor(5).isEmpty(), "epoch 5 is pruned once far behind");
    assertTrue(p.scheduleFor(6).isEmpty(), "epoch 6 is pruned once far behind");
    assertTrue(p.scheduleFor(10).isPresent(), "epoch 10 is kept");
  }

  @Test
  void etaReadyIsTrueForTheCurrentEpochAndGuardsPrematureFutureEpochs() {
    LeadershipScheduleProvider p =
        new LeadershipScheduleProvider(
            EPOCHS,
            F,
            STABILITY_WINDOW,
            e -> e == 3 ? eta(1) : null, // only epoch 3's η is available
            List.of(Vrf.keypairFromSeed(seed(10)).secretKey()),
            List.of(e -> Ratio.of(1, 1)));
    assertTrue(p.etaReady(3, 150), "the current epoch's η is always frozen (we are inside it)");
    assertTrue(p.etaReady(3, 199), "…at every slot of it");
    assertFalse(
        p.etaReady(4, 150), "a far future epoch is not frozen (and η is unavailable anyway)");
  }

  // --- certFor: the forge-path cert lookup (schedule reuse + the VRF-key guard) ---

  @Test
  void certForFallsBackUntilAScheduleIsInstalledThenServesTheProvedCert() {
    Map<Long, byte[]> etaByEpoch = new HashMap<>();
    etaByEpoch.put(3L, eta(1));
    Map<Long, Ratio> s0 = new HashMap<>();
    s0.put(3L, Ratio.of(1, 1));
    byte[] key = Vrf.keypairFromSeed(seed(10)).secretKey();
    LeadershipScheduleProvider p =
        new LeadershipScheduleProvider(
            EPOCHS, F, STABILITY_WINDOW, fromMap(etaByEpoch), List.of(key), List.of(fromMap(s0)));
    long slot = 160; // epoch 3
    // No schedule installed yet ⇒ certFor is a deterministic MISS (recompute) and — unlike
    // leadersAt
    // — never kicks a build (it is on the forge's critical path).
    assertTrue(
        p.certFor(0, slot, eta(1), key).isEmpty(),
        "no schedule ⇒ certFor misses so the forge recomputes (no build kicked)");
    p.install(3, p.buildFor(3, slot).orElseThrow());
    Optional<BlockForge.VrfCert> cached = p.certFor(0, slot, eta(1), key);
    assertTrue(cached.isPresent(), "once installed, certFor serves the schedule's proved cert");
    BlockForge.VrfCert fresh = BlockForge.evaluateVrf(slot, eta(1), key);
    assertArrayEquals(fresh.output(), cached.get().output(), "…byte-identical to a fresh prove");
    assertArrayEquals(fresh.proof(), cached.get().proof(), "…proof too");
  }

  @Test
  void certForGuardsWrongKeyOutOfRangeIndexAndStaleEta() {
    Map<Long, byte[]> etaByEpoch = new HashMap<>();
    etaByEpoch.put(3L, eta(1));
    Map<Long, Ratio> s0 = new HashMap<>();
    s0.put(3L, Ratio.of(1, 1));
    byte[] key = Vrf.keypairFromSeed(seed(10)).secretKey();
    byte[] wrongKey = Vrf.keypairFromSeed(seed(20)).secretKey();
    LeadershipScheduleProvider p =
        new LeadershipScheduleProvider(
            EPOCHS, F, STABILITY_WINDOW, fromMap(etaByEpoch), List.of(key), List.of(fromMap(s0)));
    p.install(3, p.buildFor(3, 160).orElseThrow());
    assertTrue(p.certFor(0, 160, eta(1), key).isPresent(), "the right key + η + index hits");
    assertTrue(
        p.certFor(0, 160, eta(1), wrongKey).isEmpty(),
        "a mismatched VRF key ⇒ miss (defends the pool index↔key alignment)");
    assertTrue(
        p.certFor(5, 160, eta(1), key).isEmpty(), "an out-of-range pool index ⇒ empty (recompute)");
    assertTrue(
        p.certFor(0, 160, eta(2), key).isEmpty(),
        "a stale η ⇒ empty (the delegated schedule guard)");
  }
}
