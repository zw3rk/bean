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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Ed25519;
import java.security.SecureRandom;
import org.junit.jupiter.api.Test;

/**
 * CRY-1: the libsodium-backed verifier must agree with BouncyCastle on every honestly-produced
 * signature (so installing it is a no-op for normal traffic) while being the exact routine
 * cardano-node uses. A binding bug would surface here as the libsodium backend rejecting a
 * signature BouncyCastle accepts — the catastrophic "node halts on valid txs" failure — so this is
 * the safety gate for the backend swap.
 */
final class SodiumEd25519Test {

  private final SodiumEd25519 sodium = new SodiumEd25519();
  private final SecureRandom rng = new SecureRandom();

  @Test
  void agreesWithBouncyCastleOnManyHonestSignatures() {
    for (int i = 0; i < 200; i++) {
      byte[] seed = new byte[Ed25519.SECRET_KEY_SIZE];
      rng.nextBytes(seed);
      byte[] vkey = Ed25519.derivePublicKey(seed);
      byte[] msg = new byte[1 + rng.nextInt(96)]; // varied lengths (txids are 32B)
      rng.nextBytes(msg);
      byte[] sig = Ed25519.sign(seed, msg);

      assertTrue(
          Ed25519.BOUNCY_CASTLE.verify(vkey, msg, sig), "BouncyCastle accepts its own signature");
      assertTrue(
          sodium.verify(vkey, msg, sig),
          "libsodium MUST accept every honestly-produced signature (else the node halts on valid"
              + " txs)");
    }
  }

  @Test
  void rejectsACorruptedSignature() {
    byte[] seed = new byte[Ed25519.SECRET_KEY_SIZE];
    rng.nextBytes(seed);
    byte[] vkey = Ed25519.derivePublicKey(seed);
    byte[] msg = "the quick brown fox".getBytes();
    byte[] sig = Ed25519.sign(seed, msg);
    sig[0] ^= 0x01; // flip a bit
    assertFalse(sodium.verify(vkey, msg, sig), "a corrupted signature does not verify");
  }

  @Test
  void rejectsAWrongMessage() {
    byte[] seed = new byte[Ed25519.SECRET_KEY_SIZE];
    rng.nextBytes(seed);
    byte[] vkey = Ed25519.derivePublicKey(seed);
    byte[] sig = Ed25519.sign(seed, "message A".getBytes());
    assertFalse(sodium.verify(vkey, "message B".getBytes(), sig), "wrong message does not verify");
  }
}
