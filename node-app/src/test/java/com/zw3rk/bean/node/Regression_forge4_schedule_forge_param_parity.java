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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.sodium.SodiumVrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.forge.LeadershipSchedule.PoolLeadershipInputs;
import com.zw3rk.bean.node.forge.LeadershipSchedule;
import com.zw3rk.bean.node.forge.LeadershipScheduleProvider;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongFunction;
import org.junit.jupiter.api.Test;

/**
 * Regression for FORGE-4 (2026-07-13 deep review §FORGE-4) — the #129 "a schedule cache HIT is
 * proof of leadership" optimization rests on the {@link LeadershipScheduleProvider} being built
 * with the <em>exact same</em> consensus parameters (η/σ/f/epoch-schedule/stability-window) the
 * forge signs with.
 *
 * <p><b>The latent bug.</b> {@link ProducerWiring} built the provider from per-magic constants
 * ({@code EpochSchedule.forNetwork(network)}, {@link HeaderMonitor#MAINNET_ACTIVE_SLOT_COEFF},
 * {@code randomnessStabilisationWindow(securityParam(magic))}) while the forge was driven by the
 * genesis-derived {@code forgeEpochs}/{@code forgeActiveSlotCoeff}/{@code forgeStabilityWindow}.
 * The ":MUST match exactly" invariant was a <em>comment</em>, not code. Today the values coincide
 * on the named nets, but a from-genesis devnet with {@code f != 1/20} would have the schedule elect
 * with the wrong f — and because a cache HIT skips the live {@code isLeader} re-check, the forge
 * would KES-sign an invalid-leadership block (a network reject, a burned slot); the per-magic
 * derivation also threw on {@code forNetwork(<unknown>)}, which wedged a from-genesis producer
 * once.
 *
 * <p>This pins two things: (a) the schedule's leadership verdict is <b>governed by f</b> — the same
 * inputs elect a different slot set under a different f, so the invariant is load-bearing; and (b)
 * {@link ProducerWiring#assertLeadershipScheduleMatchesForge} now <b>enforces the invariant in
 * code</b>: it throws when the provider's parameters diverge from the forge's, passes when they
 * match, so the fixed wiring (provider built from the forge's own values) is self-checking.
 */
final class Regression_forge4_schedule_forge_param_parity {

  private static final EpochSchedule EPOCHS = new EpochSchedule(50, 0, 0, 50);
  private static final long STABILITY_WINDOW = 10;
  private static final long EPOCH = 3;
  private static final long FROM = 150; // epoch 3 slots [150, 200)
  private static final long TO = 200;

  private static byte[] seed(int b) {
    byte[] s = new byte[SodiumVrf.SEED_SIZE];
    for (int i = 0; i < s.length; i++) {
      s[i] = (byte) (b + i);
    }
    return s;
  }

  private static byte[] eta() {
    byte[] n = new byte[32];
    for (int i = 0; i < n.length; i++) {
      n[i] = (byte) (7 + i);
    }
    return n;
  }

  private static <T> LongFunction<T> fromMap(Map<Long, T> m) {
    return e -> m.get(e);
  }

  /** The one staked pool, whose leader count under a given f is what we compare. */
  private static PoolLeadershipInputs pool() {
    return new PoolLeadershipInputs(
        SodiumVrf.keypairFromSeed(seed(10)).secretKey(), Ratio.of(1, 1));
  }

  private static LeadershipScheduleProvider providerWithF(Ratio f) {
    Map<Long, byte[]> etaByEpoch = new HashMap<>();
    etaByEpoch.put(EPOCH, eta());
    Map<Long, Ratio> sigma = new HashMap<>();
    sigma.put(EPOCH, Ratio.of(1, 1));
    return new LeadershipScheduleProvider(
        EPOCHS,
        f,
        STABILITY_WINDOW,
        fromMap(etaByEpoch),
        List.of(SodiumVrf.keypairFromSeed(seed(10)).secretKey()),
        List.of(fromMap(sigma)));
  }

  @Test
  void scheduleLeaderVerdictIsGovernedByF() {
    // The schedule elects leadership via the SAME BlockForge.isLeader the forge uses, over f. f=1
    // with full stake leads every slot; f=1/1000 leads essentially none. So a provider built with a
    // different f than the forge (the latent bug) elects a different set — the #129 "HIT is proof
    // of
    // leadership" premise would be false, and a HIT would KES-sign a block the pool did not lead.
    int fullLeaders =
        LeadershipSchedule.compute(EPOCH, FROM, TO, eta(), Ratio.ONE, List.of(pool()))
            .leaderSlotCount();
    int sparseLeaders =
        LeadershipSchedule.compute(EPOCH, FROM, TO, eta(), Ratio.of(1, 1000), List.of(pool()))
            .leaderSlotCount();
    assertEquals(50, fullLeaders, "f=1 with full stake ⇒ leads every slot of the epoch");
    assertTrue(
        fullLeaders > sparseLeaders,
        "the elected slot set depends on f ("
            + fullLeaders
            + " vs "
            + sparseLeaders
            + ") — a mismatched f mis-elects, so the provider's f MUST equal the forge's");
  }

  @Test
  void parityGuardThrowsOnFMismatchAndPassesOnAMatch() {
    // The old wiring: the provider built with the per-magic f (1/20) while the forge runs a genesis
    // f of 1/10. The guard must reject it (the invariant, now in code).
    Ratio genesisF = Ratio.of(1, 10);
    LeadershipScheduleProvider mismatched = providerWithF(HeaderMonitor.MAINNET_ACTIVE_SLOT_COEFF);
    assertThrows(
        IllegalStateException.class,
        () ->
            ProducerWiring.assertLeadershipScheduleMatchesForge(
                mismatched, genesisF, STABILITY_WINDOW, EPOCHS),
        "a provider f (1/20) != the forge f (1/10) is a leadership hazard ⇒ throw");

    // The fixed wiring: the provider is built with the forge's own genesis-derived values.
    LeadershipScheduleProvider matched = providerWithF(genesisF);
    assertDoesNotThrow(
        () ->
            ProducerWiring.assertLeadershipScheduleMatchesForge(
                matched, genesisF, STABILITY_WINDOW, EPOCHS),
        "matched provider/forge parameters pass the guard");
  }

  @Test
  void parityGuardAlsoCatchesEpochScheduleAndStabilityWindowDrift() {
    LeadershipScheduleProvider p = providerWithF(HeaderMonitor.MAINNET_ACTIVE_SLOT_COEFF);
    assertThrows(
        IllegalStateException.class,
        () ->
            ProducerWiring.assertLeadershipScheduleMatchesForge(
                p,
                HeaderMonitor.MAINNET_ACTIVE_SLOT_COEFF,
                STABILITY_WINDOW,
                new EpochSchedule(86_400, 0, 0, 86_400)),
        "an epoch-schedule mismatch (per-magic forNetwork vs genesis length) ⇒ throw");
    assertThrows(
        IllegalStateException.class,
        () ->
            ProducerWiring.assertLeadershipScheduleMatchesForge(
                p, HeaderMonitor.MAINNET_ACTIVE_SLOT_COEFF, STABILITY_WINDOW + 1, EPOCHS),
        "a stability-window mismatch (per-magic 80·k vs genesis ⌈4k/f⌉) ⇒ throw");
  }
}
