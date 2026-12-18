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
package com.zw3rk.bean.crypto.pq;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Vrf;
import java.util.Arrays;
import java.util.Optional;
import org.bouncycastle.crypto.digests.Blake2bDigest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * {@code PaddedVRF} over the classical Praos VRF (IOG Run D shapes: 0-byte and 6,000-byte
 * padding): prove/verify round-trips, and corrupt or mis-sized padding is rejected.
 *
 * <p>:crypto is pure-JVM with no ECVRF backend, so a deterministic fake backend (the {@code
 * VrfAndBlsBackendLatchTest} pattern) stands in: the padding behaviour under test is
 * backend-independent, and the real Praos VRF is exercised through {@code PaddedVrf} by the
 * consensus IOG validator tests, whose classpath carries the sodium backend.
 */
final class PaddedVrfTest {

    /** Deterministic toy VRF: proof = output(64) || tag(16), tag = Blake2b-256(vk‖msg‖out)[0..16]. */
    private static final class FakeVrf implements Vrf.Backend {
        @Override
        public Vrf.KeyPair keypairFromSeed(byte[] seed) {
            byte[] vk = Blake2b.hash256(seed);
            byte[] sk = new byte[64];
            System.arraycopy(seed, 0, sk, 0, 32);
            System.arraycopy(vk, 0, sk, 32, 32);
            return new Vrf.KeyPair(vk, sk);
        }

        @Override
        public byte[] prove(byte[] secretKey, byte[] message) {
            byte[] vk = Arrays.copyOfRange(secretKey, 32, 64);
            byte[] output = blake512(vk, message);
            byte[] tag = blake256(vk, message, output);
            byte[] proof = new byte[80];
            System.arraycopy(output, 0, proof, 0, 64);
            System.arraycopy(tag, 0, proof, 64, 16);
            return proof;
        }

        @Override
        public Optional<byte[]> verify(byte[] verificationKey, byte[] message, byte[] proof) {
            if (proof.length != 80) {
                return Optional.empty();
            }
            byte[] output = Arrays.copyOf(proof, 64);
            byte[] expected = blake256(verificationKey, message, output);
            if (!Arrays.equals(Arrays.copyOf(expected, 16), Arrays.copyOfRange(proof, 64, 80))) {
                return Optional.empty();
            }
            return Optional.of(output);
        }

        @Override
        public Optional<byte[]> proofToHash(byte[] proof) {
            return proof.length == 80 ? Optional.of(Arrays.copyOf(proof, 64)) : Optional.empty();
        }

        private static byte[] blake256(byte[]... parts) {
            Blake2bDigest d = new Blake2bDigest(256);
            for (byte[] p : parts) {
                d.update(p, 0, p.length);
            }
            byte[] out = new byte[32];
            d.doFinal(out, 0);
            return out;
        }

        private static byte[] blake512(byte[]... parts) {
            Blake2bDigest d = new Blake2bDigest(512);
            for (byte[] p : parts) {
                d.update(p, 0, p.length);
            }
            byte[] out = new byte[64];
            d.doFinal(out, 0);
            return out;
        }
    }

    @BeforeAll
    static void installFakeBackend() {
        Vrf.setBackend(new FakeVrf());
    }

    private static final byte[] MSG = new byte[32];

    static {
        Arrays.fill(MSG, (byte) 0x2a);
    }

    private static Vrf.KeyPair keys() {
        return Vrf.keypairFromSeed(MSG.clone());
    }

    @Test
    void zeroPaddingIsTheClassicalProof() {
        Vrf.KeyPair kp = keys();
        PaddedVrf.Result result = PaddedVrf.prove(kp.secretKey(), MSG, 0);
        assertEquals(Vrf.PROOF_SIZE, result.proof().length);
        assertEquals(Vrf.OUTPUT_SIZE, result.output().length);
        assertArrayEquals(Vrf.prove(kp.secretKey(), MSG), result.proof());
        Optional<byte[]> verified = PaddedVrf.verify(kp.verificationKey(), MSG, result.proof(), 0);
        assertTrue(verified.isPresent());
        assertArrayEquals(result.output(), verified.get());
    }

    @Test
    void sixThousandBytePaddingRoundTrips() {
        Vrf.KeyPair kp = keys();
        PaddedVrf.Result result = PaddedVrf.prove(kp.secretKey(), MSG, 6000);
        assertEquals(6080, result.proof().length);
        assertArrayEquals(Vrf.prove(kp.secretKey(), MSG), Arrays.copyOf(result.proof(), 80));
        for (int i = 80; i < result.proof().length; i++) {
            assertEquals(0, result.proof()[i], "padding byte " + i + " must be zero");
        }
        Optional<byte[]> verified =
                PaddedVrf.verify(kp.verificationKey(), MSG, result.proof(), 6000);
        assertTrue(verified.isPresent());
        assertArrayEquals(result.output(), verified.get());
        assertTrue(PaddedVrf.hasValidPadding(result.proof(), 6000));
        assertArrayEquals(Arrays.copyOf(result.proof(), 80), PaddedVrf.stripPadding(result.proof(), 6000));
    }

    @Test
    void corruptPaddingIsRejected() {
        Vrf.KeyPair kp = keys();
        byte[] proof = PaddedVrf.prove(kp.secretKey(), MSG, 6000).proof();
        proof[6080 - 1] = 1;
        assertFalse(PaddedVrf.hasValidPadding(proof, 6000));
        assertThrows(IllegalArgumentException.class, () -> PaddedVrf.stripPadding(proof, 6000));
        assertTrue(PaddedVrf.verify(kp.verificationKey(), MSG, proof, 6000).isEmpty());
    }

    @Test
    void wrongLengthOrWrongPaddingIsRejected() {
        Vrf.KeyPair kp = keys();
        byte[] padded = PaddedVrf.prove(kp.secretKey(), MSG, 6000).proof();
        byte[] plain = PaddedVrf.prove(kp.secretKey(), MSG, 0).proof();
        assertTrue(PaddedVrf.verify(kp.verificationKey(), MSG, padded, 0).isEmpty());
        assertTrue(PaddedVrf.verify(kp.verificationKey(), MSG, plain, 6000).isEmpty());
        assertTrue(PaddedVrf.verify(kp.verificationKey(), MSG, Arrays.copyOf(padded, 79), 6000).isEmpty());
        assertTrue(PaddedVrf.verify(kp.verificationKey(), MSG, Arrays.copyOf(padded, 6081), 6000).isEmpty());
        assertThrows(
                IllegalArgumentException.class, () -> PaddedVrf.prove(kp.secretKey(), MSG, -1));
        assertThrows(
                IllegalArgumentException.class, () -> PaddedVrf.stripPadding(plain, -1));
    }

    @Test
    void wrongKeyOrMessageFails() {
        Vrf.KeyPair kp = keys();
        Vrf.KeyPair other = Vrf.keypairFromSeed(new byte[32]);
        byte[] proof = PaddedVrf.prove(kp.secretKey(), MSG, 16).proof();
        assertTrue(PaddedVrf.verify(other.verificationKey(), MSG, proof, 16).isEmpty());
        byte[] wrongMsg = MSG.clone();
        wrongMsg[0] ^= 1;
        assertTrue(PaddedVrf.verify(kp.verificationKey(), wrongMsg, proof, 16).isEmpty());
    }
}
