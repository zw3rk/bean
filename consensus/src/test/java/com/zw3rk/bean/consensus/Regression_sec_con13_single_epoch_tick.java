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
package com.zw3rk.bean.consensus;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import org.junit.jupiter.api.Test;

/**
 * CON-13 — the epoch tick is a single transition per block, however many epoch numbers the slot
 * jumps. Upstream {@code tickChainDepState} (ouroboros-consensus {@code Protocol/Praos.hs}) ticks
 * on the boolean {@code isNewEpoch} transition, not once per skipped epoch number: iterating {@code
 * tickEpoch()} per skipped epoch diverges from {@code cardano-node} whenever an entire epoch
 * contains zero blocks (on the second iteration {@code lastEpochBlock} is already the ticked {@code
 * lab}, so the evolving/epoch nonces fold from the wrong preimage).
 *
 * <p>The oracle is the public {@link PraosNonces} transition itself — one {@link
 * PraosNonces#tickEpoch} between the two block folds — not the implementation under test.
 */
final class Regression_sec_con13_single_epoch_tick {

  private static final long EPOCH_LENGTH = 100;
  private static final long SECURITY_PARAM = 5;
  private static final double ACTIVE_SLOT_COEFF = 0.5;
  // Conway candidate-freeze window: ceil(4k/f) = ceil(4*5/0.5) = 40.
  private static final long CONWAY_WINDOW = 40;

  @Test
  void anEmptyEpochBetweenBlocksTicksExactlyOnce() {
    byte[] eta0 = new byte[32];
    EpochBoundaries epochs = EpochBoundaries.uniform(EPOCH_LENGTH);
    GenesisVrfReplay replay = new GenesisVrfReplay(eta0, epochs, SECURITY_PARAM, ACTIVE_SLOT_COEFF);

    byte[] vrfA = new byte[64];
    vrfA[0] = 1;
    byte[] prevA = new byte[32];
    byte[] vrfB = new byte[64];
    vrfB[0] = 2;
    byte[] prevB = new byte[32];
    prevB[0] = 7;

    replay.advanceTrustedPraos(6, 10, prevA, vrfA); // epoch 0
    replay.advanceTrustedPraos(6, 250, prevB, vrfB); // epoch 2 — epoch 1 held zero blocks

    assertEquals(2, replay.currentEpoch(), "the fold still lands on the block's epoch");

    Nonce e0 = new Nonce(eta0);
    PraosNonces seed = new PraosNonces(e0, e0, e0, Nonce.NEUTRAL, Nonce.NEUTRAL);
    PraosNonces afterA = seed.applyBlock(vrfA, new Nonce(prevA), 10, 100, CONWAY_WINDOW);
    PraosNonces tickedOnce = afterA.tickEpoch();
    PraosNonces expected = tickedOnce.applyBlock(vrfB, new Nonce(prevB), 250, 300, CONWAY_WINDOW);

    assertEquals(
        expected,
        replay.nonces(),
        "one boundary transition across the empty epoch (upstream tickChainDepState)"
            + " — a second tick would fold candidate/lab from the already-ticked preimage");
    assertEquals(
        expected.epoch(), replay.epochNonce(), "the epoch-2 nonce matches the single-tick value");
  }

  @Test
  void adjacentEpochsFoldIdenticallyToBefore() {
    // The common case (no empty epoch) is byte-identical: a single boundary was always one tick.
    byte[] eta0 = new byte[32];
    EpochBoundaries epochs = EpochBoundaries.uniform(EPOCH_LENGTH);
    GenesisVrfReplay replay = new GenesisVrfReplay(eta0, epochs, SECURITY_PARAM, ACTIVE_SLOT_COEFF);

    byte[] vrfA = new byte[64];
    vrfA[0] = 1;
    byte[] vrfB = new byte[64];
    vrfB[0] = 2;
    replay.advanceTrustedPraos(6, 10, new byte[32], vrfA); // epoch 0
    replay.advanceTrustedPraos(6, 150, new byte[32], vrfB); // epoch 1

    Nonce e0 = new Nonce(eta0);
    PraosNonces seed = new PraosNonces(e0, e0, e0, Nonce.NEUTRAL, Nonce.NEUTRAL);
    PraosNonces afterA = seed.applyBlock(vrfA, new Nonce(new byte[32]), 10, 100, CONWAY_WINDOW);
    PraosNonces expected =
        afterA.tickEpoch().applyBlock(vrfB, new Nonce(new byte[32]), 150, 200, CONWAY_WINDOW);

    assertEquals(expected, replay.nonces(), "adjacent-epoch folds are unchanged");
  }
}
