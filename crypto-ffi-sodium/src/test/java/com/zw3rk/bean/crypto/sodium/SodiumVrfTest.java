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
package com.zw3rk.bean.crypto.sodium;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Vrf;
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
    Vrf.KeyPair keys = SodiumVrf.keypairFromSeed(seed(3));
    assertEquals(SodiumVrf.PUBLIC_KEY_SIZE, keys.verificationKey().length);
    assertEquals(SodiumVrf.SECRET_KEY_SIZE, keys.secretKey().length);

    byte[] message = "praos vrf input".getBytes();
    byte[] proof = SodiumVrf.prove(keys.secretKey(), message);
    assertEquals(SodiumVrf.PROOF_SIZE, proof.length);

    Optional<byte[]> output = SodiumVrf.verify(keys.verificationKey(), message, proof);
    assertTrue(output.isPresent(), "a valid proof verifies");
    assertEquals(SodiumVrf.OUTPUT_SIZE, output.get().length);
    assertArrayEquals(
        output.get(),
        SodiumVrf.proofToHash(proof).orElseThrow(),
        "proof_to_hash matches verify's output");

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

  @Test
  void keypairFromSeedRejectsWrongSizeSeed() {
    assertThrows(IllegalArgumentException.class, () -> SodiumVrf.keypairFromSeed(new byte[16]));
    assertThrows(IllegalArgumentException.class, () -> SodiumVrf.keypairFromSeed(new byte[64]));
  }

  @Test
  void proveRejectsWrongSizeSecretKey() {
    byte[] msg = "test".getBytes();
    assertThrows(IllegalArgumentException.class, () -> SodiumVrf.prove(new byte[32], msg));
    assertThrows(IllegalArgumentException.class, () -> SodiumVrf.prove(new byte[128], msg));
  }

  @Test
  void verifyRejectsWrongSizeProof() {
    Vrf.KeyPair keys = SodiumVrf.keypairFromSeed(seed(3));
    byte[] msg = "test".getBytes();
    assertTrue(
        SodiumVrf.verify(keys.verificationKey(), msg, new byte[79]).isEmpty(),
        "wrong-size proof rejected");
    assertTrue(
        SodiumVrf.verify(keys.verificationKey(), msg, new byte[81]).isEmpty(),
        "wrong-size proof rejected");
  }

  @Test
  void verifyRejectsWrongSizeVerificationKey() {
    byte[] proof = new byte[SodiumVrf.PROOF_SIZE];
    byte[] msg = "test".getBytes();
    assertTrue(
        SodiumVrf.verify(new byte[31], msg, proof).isEmpty(),
        "wrong-size verification key rejected");
  }

  @Test
  void verifyAcceptsEmptyMessage() {
    Vrf.KeyPair keys = SodiumVrf.keypairFromSeed(seed(7));
    byte[] proof = SodiumVrf.prove(keys.secretKey(), new byte[0]);
    Optional<byte[]> output = SodiumVrf.verify(keys.verificationKey(), new byte[0], proof);
    assertTrue(output.isPresent(), "empty message proof verifies");
    assertEquals(SodiumVrf.OUTPUT_SIZE, output.get().length);
  }

  @Test
  void zeroizingSecretBuffersLeavesResultsByteIdentical() {
    // LOWLVL-10 characterization: keypairFromSeed/prove now wipe their native secret buffers before
    // the confined arena frees them. That must NOT change any result — the returned key/proof come
    // from independent heap copies read out before the wipe. Hammer both across many iterations so
    // the fill() runs every time, and assert byte-for-byte determinism + a still-valid proof.
    byte[] message = "leader-value input".getBytes();
    Vrf.KeyPair first = SodiumVrf.keypairFromSeed(seed(21));
    byte[] firstProof = SodiumVrf.prove(first.secretKey(), message);
    for (int i = 0; i < 64; i++) {
      Vrf.KeyPair k = SodiumVrf.keypairFromSeed(seed(21));
      assertArrayEquals(first.verificationKey(), k.verificationKey(), "vk deterministic at " + i);
      assertArrayEquals(first.secretKey(), k.secretKey(), "sk deterministic at " + i);
      byte[] proof = SodiumVrf.prove(k.secretKey(), message);
      assertArrayEquals(firstProof, proof, "proof deterministic at " + i);
      assertTrue(
          SodiumVrf.verify(k.verificationKey(), message, proof).isPresent(),
          "proof still verifies at " + i);
    }
  }

  @Test
  void proveAndVerifyLargeMessage() {
    // Message > 4KB
    byte[] largeMsg = new byte[5000];
    for (int i = 0; i < largeMsg.length; i++) {
      largeMsg[i] = (byte) (i & 0xFF);
    }
    Vrf.KeyPair keys = SodiumVrf.keypairFromSeed(seed(9));
    byte[] proof = SodiumVrf.prove(keys.secretKey(), largeMsg);
    assertEquals(SodiumVrf.PROOF_SIZE, proof.length);
    assertTrue(SodiumVrf.verify(keys.verificationKey(), largeMsg, proof).isPresent());
  }
}
