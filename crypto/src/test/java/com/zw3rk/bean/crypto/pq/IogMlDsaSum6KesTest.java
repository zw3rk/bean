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

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * {@code HashedCompactSum6KES(ML-DSA-44)} against the IOG pq-kes spec: the upstream {@code
 * testSigSizes} table (32-byte root key, 3,924-byte signature), sign/verify across the period
 * tree (including both half-boundary regenerations), evolution with erasure, and stored-bytes
 * rebuild.
 */
final class IogMlDsaSum6KesTest {

    private static byte[] seed(int fill) {
        byte[] s = new byte[32];
        Arrays.fill(s, (byte) fill);
        return s;
    }

    private static final byte[] MSG = "iog-kes-message".getBytes(StandardCharsets.UTF_8);

    @Test
    void sizesMatchUpstreamTestSigSizes() {
        IogMlDsaSum6Kes key = IogMlDsaSum6Kes.keyGen(seed(0x01));
        assertEquals(32, key.publicKey().length);
        assertEquals(3924, key.signatureSize());
        assertEquals(3924, IogMlDsaSum6Kes.SIGNATURE_SIZE);
        assertEquals(608, key.secretKeySize());
        assertEquals(608, key.storedBytes().length);
        assertEquals(64, IogMlDsaSum6Kes.maxPeriod());
        assertEquals(PqAlgId.HASHED_COMPACT_SUM6_KES_ML_DSA_44, key.alg());
    }

    @Test
    void keyGenIsDeterministicAndSeedSensitive() {
        IogMlDsaSum6Kes a = IogMlDsaSum6Kes.keyGen(seed(0x02));
        IogMlDsaSum6Kes b = IogMlDsaSum6Kes.keyGen(seed(0x02));
        IogMlDsaSum6Kes c = IogMlDsaSum6Kes.keyGen(seed(0x03));
        assertArrayEquals(a.publicKey(), b.publicKey());
        assertArrayEquals(a.storedBytes(), b.storedBytes());
        assertFalse(Arrays.equals(a.publicKey(), c.publicKey()));
        assertThrows(IllegalArgumentException.class, () -> IogMlDsaSum6Kes.keyGen(new byte[31]));
    }

    @Test
    void signVerifyAcrossPeriodsIncludingHalfBoundaries() {
        IogMlDsaSum6Kes key = IogMlDsaSum6Kes.keyGen(seed(0x04));
        byte[] vk = key.publicKey();
        // Evolve through every period; verify at the tree's structural points: both halves,
        // the depth-5 boundary (32) and the last period (63).
        for (long period = 0; period < 64; period++) {
            byte[] sig = key.sign(period, MSG);
            assertEquals(3924, sig.length);
            assertTrue(
                    IogMlDsaSum6Kes.verify(vk, period, MSG, sig),
                    "verify failed at period " + period);
            assertFalse(
                    IogMlDsaSum6Kes.verify(vk, period, "other".getBytes(StandardCharsets.UTF_8), sig),
                    "wrong message verified at period " + period);
            int wrongPeriod = (int) ((period + 1) % 64);
            assertFalse(
                    IogMlDsaSum6Kes.verify(vk, wrongPeriod, MSG, sig),
                    "wrong period verified for signature at period " + period);
            if (period < 63) {
                key = key.evolve();
                assertArrayEquals(vk, key.publicKey(), "root key is period-invariant");
            }
        }
    }

    @Test
    void corruptSignatureAndSubstitutedLeafKeyFail() {
        IogMlDsaSum6Kes key = IogMlDsaSum6Kes.keyGen(seed(0x05));
        byte[] sig = key.sign(0, MSG);
        byte[] vk = key.publicKey();

        byte[] corruptedLeaf = sig.clone();
        corruptedLeaf[0] ^= 1;
        assertFalse(IogMlDsaSum6Kes.verify(vk, 0, MSG, corruptedLeaf));

        byte[] corruptedSibling = sig.clone();
        corruptedSibling[corruptedSibling.length - 1] ^= 1;
        assertFalse(IogMlDsaSum6Kes.verify(vk, 0, MSG, corruptedSibling));

        // Substitute another key's ML-DSA public key into the leaf slot: the leaf signature no
        // longer verifies (and the commitment would differ too).
        IogMlDsaSum6Kes other = IogMlDsaSum6Kes.keyGen(seed(0x06));
        byte[] otherSig = other.sign(0, MSG);
        byte[] swapped = sig.clone();
        System.arraycopy(
                otherSig, IogMlDsaSum6Kes.LEAF_SIG_SIZE, swapped, IogMlDsaSum6Kes.LEAF_SIG_SIZE,
                IogMlDsaSum6Kes.LEAF_VK_SIZE);
        assertFalse(IogMlDsaSum6Kes.verify(vk, 0, MSG, swapped));

        assertFalse(IogMlDsaSum6Kes.verify(vk, 64, MSG, sig), "period 64 is out of range");
        assertFalse(IogMlDsaSum6Kes.verify(vk, 0, MSG, Arrays.copyOf(sig, 3923)));
        assertFalse(IogMlDsaSum6Kes.verify(new byte[31], 0, MSG, sig));
        assertFalse(IogMlDsaSum6Kes.verify(other.publicKey(), 0, MSG, sig));
    }

    @Test
    void storedBytesRoundTripAndErasure() {
        IogMlDsaSum6Kes key = IogMlDsaSum6Kes.keyGen(seed(0x07));
        for (int i = 0; i < 5; i++) {
            key = key.evolve();
        }
        IogMlDsaSum6Kes rebuilt = IogMlDsaSum6Kes.fromStoredBytes(5, key.storedBytes());
        assertArrayEquals(key.publicKey(), rebuilt.publicKey());
        assertEquals(5, rebuilt.period());
        byte[] sig = rebuilt.sign(5, MSG);
        assertTrue(IogMlDsaSum6Kes.verify(key.publicKey(), 5, MSG, sig));

        IogMlDsaSum6Kes consumed = key;
        key.erase();
        assertThrows(IllegalStateException.class, () -> consumed.sign(5, MSG));
        assertThrows(IllegalStateException.class, consumed::storedBytes);
        assertThrows(
                IllegalArgumentException.class,
                () -> IogMlDsaSum6Kes.fromStoredBytes(5, new byte[607]));
        assertThrows(
                IllegalArgumentException.class,
                () -> IogMlDsaSum6Kes.fromStoredBytes(64, new byte[608]));
    }

    @Test
    void signAtWrongPeriodRefuses() {
        IogMlDsaSum6Kes key = IogMlDsaSum6Kes.keyGen(seed(0x08));
        assertThrows(IllegalArgumentException.class, () -> key.sign(1, MSG));
    }
}
