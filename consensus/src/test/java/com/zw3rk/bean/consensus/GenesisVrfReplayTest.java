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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import org.junit.jupiter.api.Test;

/**
 * {@link GenesisVrfReplay} on the real Preview epoch-0 Alonzo blocks: starting from η₀ = {@code
 * Blake2b256(shelley-genesis bytes)}, the first two blocks' VRFs verify against the reconstructed
 * epoch nonce. (Multi-epoch + the TPraos→Praos boundary are exercised end-to-end over the real DB
 * by {@code PreviewGenesisVrfIT}; this is the fast, self-contained unit check.)
 */
final class GenesisVrfReplayTest {

  // Preview shelley-genesis consensus params.
  private static final long EPOCH_LENGTH = 86_400;
  private static final long SECURITY_PARAM = 432;
  private static final double ACTIVE_SLOT_COEFF = 0.05;

  private static byte[] resource(String path) throws IOException {
    try (InputStream in = GenesisVrfReplayTest.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IllegalStateException("fixture not found: " + path);
      }
      return in.readAllBytes();
    }
  }

  private static SegwitBlock block(String name) throws IOException {
    return SegwitBlock.decode(resource("/block/" + name));
  }

  private static byte[] eta0() throws IOException {
    return TPraosVrf.initialNonce(resource("/genesis/preview-shelley-genesis.json"));
  }

  @Test
  void verifiesEpoch0AlonzoBlocksFromGenesisNonce() throws IOException {
    GenesisVrfReplay replay =
        new GenesisVrfReplay(
            eta0(), EpochBoundaries.uniform(EPOCH_LENGTH), SECURITY_PARAM, ACTIVE_SLOT_COEFF);

    assertTrue(
        replay.verifyAndAdvance(block("preview-alonzo-fullblock-slot0.cbor")),
        "the slot-0 Alonzo block's VRF verifies against η₀");
    assertEquals(0, replay.currentEpoch(), "still in epoch 0");

    assertTrue(
        replay.verifyAndAdvance(block("preview-alonzo-fullblock-slot20.cbor")),
        "the slot-20 Alonzo block's VRF verifies after advancing the nonce");
    assertEquals(0, replay.currentEpoch());
  }

  @Test
  void advanceTrustedFoldsTheSameNonceStateAsVerify() throws IOException {
    // The fold-only path (#119: driving the from-genesis nonce chain off the trusted local store)
    // must evolve the nonce IDENTICALLY to the verify path — it is the same epoch-tick +
    // contribution
    // fold, only skipping the VRF crypto. Fold the same two real blocks both ways and compare the
    // full maintained nonce state.
    GenesisVrfReplay verified =
        new GenesisVrfReplay(
            eta0(), EpochBoundaries.uniform(EPOCH_LENGTH), SECURITY_PARAM, ACTIVE_SLOT_COEFF);
    GenesisVrfReplay trusted =
        new GenesisVrfReplay(
            eta0(), EpochBoundaries.uniform(EPOCH_LENGTH), SECURITY_PARAM, ACTIVE_SLOT_COEFF);

    for (String b :
        new String[] {
          "preview-alonzo-fullblock-slot0.cbor", "preview-alonzo-fullblock-slot20.cbor"
        }) {
      assertTrue(verified.verifyAndAdvance(block(b)), "the real block verifies");
      trusted.advanceTrusted(block(b)); // never throws — fold only
    }

    assertEquals(verified.currentEpoch(), trusted.currentEpoch(), "same epoch after the fold");
    assertEquals(
        verified.epochNonce(), trusted.epochNonce(), "fold-only yields the same epoch nonce");
    assertEquals(
        verified.nonces(), trusted.nonces(), "the full nonce state matches (evolving/candidate/…)");
  }

  @Test
  void rejectsBlocksUnderAWrongInitialNonce() throws IOException {
    byte[] wrong = eta0();
    wrong[0] ^= 0x01; // perturb η₀
    GenesisVrfReplay replay =
        new GenesisVrfReplay(
            wrong, EpochBoundaries.uniform(EPOCH_LENGTH), SECURITY_PARAM, ACTIVE_SLOT_COEFF);
    assertFalse(
        replay.verifyAndAdvance(block("preview-alonzo-fullblock-slot0.cbor")),
        "a wrong η₀ makes the epoch-0 VRF fail to verify");
  }
}
