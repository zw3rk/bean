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
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.io.InputStream;
import org.junit.jupiter.api.Test;

/**
 * ZD113: {@link GenesisVrfReplay#verifyAndAdvance} ticked the epoch before the VRF verdict, so a
 * rejected header that crossed an epoch boundary left the replay in the next epoch. A rejection
 * must leave every piece of chain-dependent state exactly as it was.
 */
final class Regression_zd113_replay_reject_does_not_advance {

  private static final long SECURITY_PARAM = 432;
  private static final double ACTIVE_SLOT_COEFF = 0.05;

  private static byte[] resource(String path) throws IOException {
    try (InputStream in =
        Regression_zd113_replay_reject_does_not_advance.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IllegalStateException("fixture not found: " + path);
      }
      return in.readAllBytes();
    }
  }

  private static SegwitBlock block(String name) throws IOException {
    return SegwitBlock.decode(resource("/block/" + name));
  }

  private static GenesisVrfReplay replay(long epochLength, boolean wrongNonce) throws IOException {
    byte[] eta0 = TPraosVrf.initialNonce(resource("/genesis/preview-shelley-genesis.json"));
    if (wrongNonce) {
      eta0[0] ^= 0x01;
    }
    return new GenesisVrfReplay(
        eta0, EpochBoundaries.uniform(epochLength), SECURITY_PARAM, ACTIVE_SLOT_COEFF);
  }

  @Test
  void aRejectedBlockAcrossAnEpochBoundaryLeavesTheReplayUntouched() throws IOException {
    // Epoch length 10 puts the slot-20 block past the replay's epoch 0; a perturbed η₀ makes its
    // VRF fail, so the block is rejected after the (side) tick.
    GenesisVrfReplay replay = replay(10, true);
    GenesisVrfReplay pristine = replay(10, true);

    assertFalse(replay.verifyAndAdvance(block("preview-alonzo-fullblock-slot20.cbor")));

    assertEquals(pristine.currentEpoch(), replay.currentEpoch(), "epoch must not advance");
    assertEquals(pristine.nonces(), replay.nonces(), "nonce state must not advance");
    assertEquals(pristine.nextEpochNonceFrozen(), replay.nextEpochNonceFrozen());
  }

  @Test
  void anAcceptedBlockStillAdvancesTheReplay() throws IOException {
    GenesisVrfReplay replay = replay(86_400, false);
    GenesisVrfReplay pristine = replay(86_400, false);

    assertEquals(
        true, replay.verifyAndAdvance(block("preview-alonzo-fullblock-slot0.cbor")), "verifies");

    assertEquals(
        false,
        pristine.nonces().equals(replay.nonces()),
        "an accepted block folds its contribution into the nonce state");
  }
}
