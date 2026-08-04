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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.LiveEpochNonce;
import com.zw3rk.bean.node.forge.BlockProducer;
import java.time.Clock;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Regression for the 2-bean from-genesis devnet (magic 42) that forged <b>no</b> block. Root cause:
 * a multi-peer bootstrap η deadlock, NOT broken leadership.
 *
 * <p>On the multi-peer path the producer forges with {@link LiveEpochNonce} as its {@code
 * overrideEpochNonce}; {@code MultiPeerFollower} fills it only on a chain <b>adoption</b>. At
 * genesis no peer has forged yet ⇒ no adoption ⇒ {@link LiveEpochNonce#forEpoch} returns {@code
 * null} for epoch 0 ⇒ {@link BlockProducer#produce} returns empty <em>before it ever evaluates
 * leadership</em> ⇒ every bean skips every slot waiting for the others. A permanent deadlock: the
 * chain never starts. (The offline leadership math is sound — see {@code
 * GenesisLeadershipForgeIT}.)
 *
 * <p>This drives the exact {@link BlockProducer} wiring with a stub {@link BlockProducer.ForgeFn}
 * that records the η it is handed, so no crypto/native VRF is needed. It asserts:
 *
 * <ul>
 *   <li>(−, the bug) an unseeded {@link LiveEpochNonce} override ⇒ {@code produce} returns empty
 *       and the forge is never reached;
 *   <li>(+, the fix) {@link LiveEpochNonce#seedIfUnset} with the genesis neutral η ⇒ {@code
 *       produce} reaches the forge with that exact η, so the producer can forge the genesis block;
 *   <li>{@code seedIfUnset} never clobbers a real adoption's η.
 * </ul>
 */
final class Regression_genesis_multipeer_eta_forge_deadlock {

  private static final long EPOCH_LENGTH = 432_000L; // magic-42 devnet
  private static final EpochSchedule EPOCHS = EpochSchedule.fromGenesis(EPOCH_LENGTH);
  private static final Ratio SIGMA = Ratio.of(1, 2); // each genesis pool holds half the stake
  private static final Ratio F = Ratio.fromDouble(0.05);

  /**
   * A producer over a fixed wall-clock slot, forging with the multi-peer LiveEpochNonce override.
   */
  private static BlockProducer producerAt(
      long slot, LiveEpochNonce override, AtomicReference<byte[]> seenNonce) {
    BlockProducer.ForgeFn recordingForge =
        (wallClock, epochNonce, sigma, f) -> {
          seenNonce.set(epochNonce); // the forge was reached: capture the η it would VRF over
          return Optional.empty(); // do not actually forge (no crypto) — leadership is tested apart
        };
    // Genesis seed: neutral η at epoch 0, the same PraosNonces ProducerWiring builds from genesis.
    PraosNonces seedNonces =
        new PraosNonces(Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL);
    return new BlockProducer(
        recordingForge,
        wallClock -> slot, // fixed slot source
        EPOCHS,
        /* stabilityWindow */ 172_800L,
        F,
        seedNonces,
        /* seedEpoch */ 0L,
        /* sigmaForEpoch */ epoch -> SIGMA,
        override);
  }

  // (−) THE BUG: an unseeded multi-peer override never reaches the forge at genesis — produce()
  // short-circuits on a null forEpoch(0). This is precisely why the devnet forged nothing.
  @Test
  void unseededMultiPeerOverrideNeverForgesAtGenesis() {
    LiveEpochNonce override = new LiveEpochNonce();
    assertEquals(Long.MIN_VALUE, override.currentEpoch(), "nothing published yet");
    assertNull(override.forEpoch(0L), "no adoption ⇒ no η for epoch 0");

    AtomicReference<byte[]> seenNonce = new AtomicReference<>(null);
    Optional<ForgeLoop.Forged> forged =
        producerAt(7L, override, seenNonce).produce(Clock.systemUTC());

    assertTrue(forged.isEmpty(), "produce must return empty when the override has no η yet");
    assertNull(seenNonce.get(), "the forge (and thus leadership) is NEVER reached — the deadlock");
  }

  // (+) THE FIX: seeding the genesis neutral η into the override lets produce() reach the forge
  // with
  // that exact η, so the producer can forge the genesis block and break the bootstrap deadlock.
  @Test
  void seededGenesisEtaReachesTheForgeWithNeutralNonce() {
    LiveEpochNonce override = new LiveEpochNonce();
    boolean seeded = override.seedIfUnset(0L, Nonce.NEUTRAL.value(), Nonce.NEUTRAL.value());
    assertTrue(seeded, "seedIfUnset must seed when nothing has been published");
    assertEquals(0L, override.currentEpoch());
    assertArrayEquals(
        Nonce.NEUTRAL.value(), override.forEpoch(0L), "epoch-0 η is the neutral (empty) nonce");

    AtomicReference<byte[]> seenNonce = new AtomicReference<>(null);
    producerAt(7L, override, seenNonce).produce(Clock.systemUTC());

    assertArrayEquals(
        Nonce.NEUTRAL.value(),
        seenNonce.get(),
        "the forge is reached and handed the genesis neutral η — leadership can now be evaluated");
  }

  // seedIfUnset must never clobber a real adoption's published η (idempotent / live-feed-safe).
  @Test
  void seedIfUnsetNeverClobbersAPublishedEta() {
    LiveEpochNonce override = new LiveEpochNonce();
    byte[] realEta = new byte[32];
    java.util.Arrays.fill(realEta, (byte) 0xAB);
    override.set(5L, realEta, realEta, /* nextNonceFrozen= */ true); // a real adoption publishes epoch 5's η

    boolean seeded = override.seedIfUnset(0L, Nonce.NEUTRAL.value(), Nonce.NEUTRAL.value());
    assertFalse(seeded, "must not seed over a real publish");
    assertEquals(5L, override.currentEpoch(), "the real epoch is untouched");
    assertArrayEquals(realEta, override.forEpoch(5L), "the real η is untouched");
    assertNull(override.forEpoch(0L), "the genesis seed did not leak in");
  }
}
