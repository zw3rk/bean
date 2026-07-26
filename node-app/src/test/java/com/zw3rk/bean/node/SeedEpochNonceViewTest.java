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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Nonce;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * The single-peer from-genesis η view the leadership-schedule emitter reads when there is no
 * snapshot (no {@link HeaderMonitor}) and no multi-peer {@link LiveEpochNonce}: bean's block
 * producer self-maintains the <em>genesis seed</em> epoch nonce (the neutral nonce on a
 * from-genesis devnet), so the emitter must compute leader slots with that <em>same</em> η to
 * faithfully mirror what the producer forges. The view derives the current epoch from the live
 * chain-tip slot and only yields the seed η for that epoch (matching the {@link
 * LiveEpochNonce#forEpoch} contract).
 */
final class SeedEpochNonceViewTest {

  // A from-genesis schedule: 86400-slot epochs (the magic-164 Leios testnet shape), Shelley at 0.
  private static final EpochSchedule EPOCHS = EpochSchedule.fromGenesis(86_400);

  @Test
  void currentEpochTracksTheTipSlot() {
    AtomicLong tip = new AtomicLong(2_779_416L); // epoch 32 (2_779_416 / 86_400 = 32)
    SeedEpochNonceView view = new SeedEpochNonceView(Nonce.NEUTRAL.value(), EPOCHS, tip::get);
    assertEquals(32L, view.currentEpoch(), "epoch of tip 2_779_416 with 86_400-slot epochs");
    assertEquals(2_779_416L, view.networkTipSlot(), "the live tip slot is reported verbatim");

    tip.set(2_851_200L); // first slot of epoch 33
    assertEquals(33L, view.currentEpoch(), "the view advances as the chain crosses a boundary");
  }

  @Test
  void seedNonceIsYieldedOnlyForTheCurrentEpoch() {
    AtomicLong tip = new AtomicLong(2_779_416L); // epoch 32
    byte[] seed = Nonce.NEUTRAL.value();
    SeedEpochNonceView view = new SeedEpochNonceView(seed, EPOCHS, tip::get);

    assertArrayEquals(seed, view.forEpoch(32L), "the seed η is returned for the current epoch");
    assertNull(view.forEpoch(31L), "no η for a past epoch");
    assertNull(view.forEpoch(33L), "no η for a not-yet-reached epoch");
    // nextEpochNonce is the seed too on a from-genesis devnet (the emitter withholds it until the
    // next epoch's randomness window has frozen, so the value is only a placeholder here).
    assertArrayEquals(seed, view.nextEpochNonce(), "next-epoch η placeholder is the seed");
  }

  @Test
  void originTipMeansUnknownEpoch() {
    SeedEpochNonceView view =
        new SeedEpochNonceView(Nonce.NEUTRAL.value(), EPOCHS, () -> -1L); // Point.ORIGIN slot
    assertEquals(Long.MIN_VALUE, view.currentEpoch(), "no block yet ⇒ unknown epoch");
    assertEquals(Long.MIN_VALUE, view.networkTipSlot(), "no block yet ⇒ unknown tip");
    assertNull(view.forEpoch(0L), "no η before the first block");
  }

  @Test
  void theSeedBytesAreDefensivelyCopied() {
    byte[] seed = new byte[] {1, 2, 3, 4};
    SeedEpochNonceView view = new SeedEpochNonceView(seed, EPOCHS, () -> 0L);
    seed[0] = 99; // mutate the caller's array after construction
    assertEquals(1, view.forEpoch(0L)[0], "the view keeps its own copy of the seed η");
  }
}
