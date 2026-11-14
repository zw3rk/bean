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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.Vrf;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Regression test for {@code Z-VRFTHROW}:
 *
 * <ol>
 *   <li>{@link SodiumEd25519#verify} must guard {@code publicKey}, {@code message}, and {@code
 *       signature} against {@code null} and wrong lengths before copying into thread-local {@code
 *       Scratch} native buffers (otherwise a short {@code publicKey} or {@code signature} after a
 *       valid verification reuses the residual bytes in {@code Scratch} and falsely returns {@code
 *       true}), and {@link SodiumEd25519} must call {@code sodium_init()} during static
 *       initialization.
 *   <li>{@link SodiumVrf#verify} must fail closed ({@code Optional.empty()}) and never rethrow via
 *       {@code asUnchecked}, and {@link SodiumVrf#proofToHash} must validate {@code
 *       Objects.requireNonNull(proof, "proof must not be null")}.
 * </ol>
 */
final class Regression_z_vrfthrow_sodium_verify_and_bounds {

  @Test
  void sodiumEd25519RejectsShortAndOversizedInputsEvenAfterScratchWarmup() throws Exception {
    SodiumEd25519 backend = new SodiumEd25519();
    byte[] seed = new byte[Ed25519.SECRET_KEY_SIZE];
    Arrays.fill(seed, (byte) 0x42);
    byte[] pk = Ed25519.derivePublicKey(seed);
    byte[] msg = "cardano-bean-z-vrfthrow".getBytes();
    byte[] sig = Ed25519.sign(seed, msg);

    // Warm up the platform thread's Scratch buffer with a valid signature.
    assertTrue(backend.verify(pk, msg, sig), "valid signature must verify");

    // A short or empty signature/publicKey must be rejected, not inherit residual Scratch bytes.
    assertFalse(
        backend.verify(new byte[0], msg, new byte[0]),
        "empty pk and sig must not verify via residual Scratch bytes");
    assertFalse(
        backend.verify(Arrays.copyOf(pk, 16), msg, Arrays.copyOf(sig, 32)),
        "truncated pk and sig must not verify via residual Scratch bytes");
    assertFalse(
        backend.verify(pk, msg, Arrays.copyOf(sig, 63)),
        "63-byte sig must not verify via residual Scratch byte 63");
    assertFalse(
        backend.verify(Arrays.copyOf(pk, 31), msg, sig),
        "31-byte pk must not verify via residual Scratch byte 31");

    // Oversized and null inputs must also return false cleanly.
    assertFalse(backend.verify(new byte[33], msg, sig));
    assertFalse(backend.verify(pk, msg, new byte[65]));
    assertFalse(backend.verify(null, msg, sig));
    assertFalse(backend.verify(pk, null, sig));
    assertFalse(backend.verify(pk, msg, null));

    // Virtual thread path must also reject short/oversized/null inputs.
    Thread vt =
        Thread.ofVirtual()
            .start(
                () -> {
                  assertTrue(backend.verify(pk, msg, sig));
                  assertFalse(backend.verify(new byte[0], msg, new byte[0]));
                  assertFalse(backend.verify(pk, msg, Arrays.copyOf(sig, 63)));
                  assertFalse(backend.verify(Arrays.copyOf(pk, 31), msg, sig));
                });
    vt.join();
  }

  @Test
  void sodiumVrfVerifyFailsClosedAndProofToHashRequiresNonNullProof() {
    NullPointerException npe =
        assertThrows(NullPointerException.class, () -> SodiumVrf.proofToHash(null));
    assertEquals("proof must not be null", npe.getMessage());

    byte[] seed = new byte[Vrf.SEED_SIZE];
    Arrays.fill(seed, (byte) 7);
    Vrf.KeyPair kp = SodiumVrf.keypairFromSeed(seed);
    byte[] msg = "vrf-msg".getBytes();
    byte[] proof = SodiumVrf.prove(kp.secretKey(), msg);

    assertTrue(SodiumVrf.verify(kp.verificationKey(), msg, proof).isPresent());
    assertTrue(SodiumVrf.verify(null, msg, proof).isEmpty());
    assertTrue(SodiumVrf.verify(kp.verificationKey(), null, proof).isEmpty());
    assertTrue(SodiumVrf.verify(kp.verificationKey(), msg, null).isEmpty());
    assertTrue(SodiumVrf.verify(new byte[0], msg, proof).isEmpty());
    assertTrue(SodiumVrf.verify(kp.verificationKey(), msg, new byte[0]).isEmpty());
  }

  @Test
  void hc78AnUndecodableProofHasNoOutputInsteadOfThrowing() {
    // HC78: upstream's outputFromProof is `Proof -> Maybe Output`. An 80-byte proof whose gamma is
    // not a curve point (y = 2^256 - 1 >= p) used to throw IllegalStateException.
    byte[] garbage = new byte[SodiumVrf.PROOF_SIZE];
    Arrays.fill(garbage, (byte) 0xFF);
    assertTrue(SodiumVrf.proofToHash(garbage).isEmpty());
    assertTrue(Vrf.proofToHash(garbage).isEmpty(), "and through the facade");

    byte[] seed = new byte[Vrf.SEED_SIZE];
    Arrays.fill(seed, (byte) 7);
    Vrf.KeyPair kp = SodiumVrf.keypairFromSeed(seed);
    byte[] proof = SodiumVrf.prove(kp.secretKey(), "vrf-msg".getBytes());
    assertTrue(SodiumVrf.proofToHash(proof).isPresent(), "control: a real proof has an output");
  }
}
