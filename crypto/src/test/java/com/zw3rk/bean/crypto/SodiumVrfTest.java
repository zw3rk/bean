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
package com.zw3rk.bean.crypto;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The Praos VRF (IETF draft-03, the 80-byte-proof variant StandardCrypto uses on the wire) bound
 * through FFM to libsodium-vrf: key-from-seed, prove, verify, proof→hash round-trip and negatives.
 * Requires the native library on the loader path (the nix dev shell provides it).
 */
final class SodiumVrfTest {

  private static byte[] seed(int b) {
    byte[] s = new byte[SodiumVrf.SEED_SIZE];
    for (int i = 0; i < s.length; i++) {
      s[i] = (byte) (b + i);
    }
    return s;
  }

  @Test
  void sizesMatchTheDraft03Contract() {
    // Pins the wire ABI (review M-2): a libsodium-vrf with different sizes fails fast at init
    // rather than feeding mis-sized buffers to the draft-03 native ops. Proof is 80B (draft-03),
    // not the 128B draft-13 batch-compat variant.
    assertEquals(32, SodiumVrf.PUBLIC_KEY_SIZE);
    assertEquals(64, SodiumVrf.SECRET_KEY_SIZE);
    assertEquals(32, SodiumVrf.SEED_SIZE);
    assertEquals(80, SodiumVrf.PROOF_SIZE);
    assertEquals(64, SodiumVrf.OUTPUT_SIZE);
  }

  @Test
  void provesVerifiesAndHashesRoundTrip() {
    SodiumVrf.KeyPair keys = SodiumVrf.keypairFromSeed(seed(3));
    assertEquals(SodiumVrf.PUBLIC_KEY_SIZE, keys.verificationKey().length);
    assertEquals(SodiumVrf.SECRET_KEY_SIZE, keys.secretKey().length);

    byte[] message = "praos vrf input".getBytes();
    byte[] proof = SodiumVrf.prove(keys.secretKey(), message);
    assertEquals(SodiumVrf.PROOF_SIZE, proof.length);

    Optional<byte[]> output = SodiumVrf.verify(keys.verificationKey(), message, proof);
    assertTrue(output.isPresent(), "a valid proof verifies");
    assertEquals(SodiumVrf.OUTPUT_SIZE, output.get().length);
    assertArrayEquals(
        output.get(), SodiumVrf.proofToHash(proof), "proof_to_hash matches verify's output");

    // ECVRF prove is deterministic: the same key and message give the same proof.
    assertArrayEquals(proof, SodiumVrf.prove(keys.secretKey(), message));

    // Negatives: a tampered proof, the wrong message, and the wrong key all fail.
    byte[] tampered = proof.clone();
    tampered[0] ^= 0x01;
    assertTrue(
        SodiumVrf.verify(keys.verificationKey(), message, tampered).isEmpty(), "tampered proof");
    assertTrue(
        SodiumVrf.verify(keys.verificationKey(), "other".getBytes(), proof).isEmpty(),
        "wrong message");
    byte[] otherVk = SodiumVrf.keypairFromSeed(seed(99)).verificationKey();
    assertFalse(SodiumVrf.verify(otherVk, message, proof).isPresent(), "wrong key");
  }

  @Test
  void keypairFromSeedIsDeterministic() {
    assertArrayEquals(
        SodiumVrf.keypairFromSeed(seed(5)).verificationKey(),
        SodiumVrf.keypairFromSeed(seed(5)).verificationKey());
  }
}
