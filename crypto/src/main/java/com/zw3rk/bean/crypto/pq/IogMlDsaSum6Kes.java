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

import java.security.MessageDigest;
import java.util.Arrays;
import org.bouncycastle.crypto.digests.Blake2bDigest;

/**
 * {@code HashedCompactSum6KES} over an ML-DSA-44 leaf (depth 6, 64 periods), the IOG pq-kes
 * KES scheme ({@code dkaidalov/cardano-base} {@code Cardano.Crypto.KES.HashedSingle} +
 * {@code CompactSum}, selected in {@code cardano-ledger} {@code c616b12e}/{@code d2ddf248}):
 *
 * <ul>
 *   <li>leaf: a single-period KES whose verification key is {@code Blake2b-256(dsignVk)} and
 *       whose signature is {@code dsignSig || dsignVk} (2,420 + 1,312 bytes);
 *   <li>branch: {@code CompactSumKES} — the node key is {@code Blake2b-256(vk0 || vk1)} (no
 *       domain prefix, unlike the Dingo/gouroboros hashed variant), the signature carries the
 *       off-side sibling key only, and seed expansion is {@code Blake2b-256(0x01 || seed)} /
 *       {@code Blake2b-256(0x02 || seed)} ({@code expandHashWith});
 *   <li>signing/evolution follow the compact-sum recursion: the stored child key is always
 *       the current half's key, crossing a half boundary regenerates it from the stored right
 *       seed and erases that seed, and a leaf's seed is erased once its period is spent.
 * </ul>
 *
 * <p>Sizes match the upstream unit test ({@code testSigSizes}): 32-byte root verification
 * key, 3,924-byte signature ({@code 2420 + 1312 + 6×32}), 608-byte stored secret key
 * ({@code 32 × 32-byte material slots…} — precisely, one 32-byte seed per node plus the two
 * 32-byte child keys per level). Verification recomputes the root from the signature's
 * embedded ML-DSA key and compares it against the caller's root key, exactly as {@code
 * verifyOptimizedKES} does; a substituted leaf key therefore fails the commitment check even
 * before its signature is judged.
 *
 * <p>All keys and signatures are raw bytes: the IOG profile never wraps them in CIP-0206
 * objects.
 */
public final class IogMlDsaSum6Kes {

    public static final int DEPTH = 6;
    public static final int SEED_SIZE = 32;
    /** ML-DSA-44 public key size (FIPS 204). */
    public static final int LEAF_VK_SIZE = 1312;
    /** ML-DSA-44 signature size (FIPS 204). */
    public static final int LEAF_SIG_SIZE = 2420;
    private static final int HASH_SIZE = 32;

    /** The 32-byte root verification key size. */
    public static final int VERIFICATION_KEY_SIZE = HASH_SIZE;
    /** The {@code HashedCompactSum6KES(ML-DSA-44)} signature size: 3,924 bytes. */
    public static final int SIGNATURE_SIZE = LEAF_SIG_SIZE + LEAF_VK_SIZE + DEPTH * HASH_SIZE;
    /** The stored secret-key size: 608 bytes (32 + 6 × (32-byte seed + 2 × 32-byte child key)). */
    public static final int SECRET_KEY_SIZE = 32 + DEPTH * (SEED_SIZE + 2 * HASH_SIZE);

    private long period;
    private byte[] data;
    private byte[] publicKey;
    private boolean erased;

    private IogMlDsaSum6Kes(long period, byte[] data, byte[] publicKey) {
        this.period = period;
        this.data = data;
        this.publicKey = publicKey;
    }

    private static int skSize(int depth) {
        int size = SEED_SIZE;
        for (int d = 1; d <= depth; d++) {
            size += SEED_SIZE + 2 * HASH_SIZE;
        }
        return size;
    }

    private static int sigSize(int depth) {
        return LEAF_SIG_SIZE + LEAF_VK_SIZE + depth * HASH_SIZE;
    }

    /** The algorithm identifier naming this scheme ({@code HashedCompactSum6KES-ML-DSA-44}). */
    public PqAlgId alg() {
        return PqAlgId.HASHED_COMPACT_SUM6_KES_ML_DSA_44;
    }

    public long period() {
        return period;
    }

    /** The 32-byte root verification key. */
    public byte[] publicKey() {
        return publicKey == null ? null : publicKey.clone();
    }

    public int signatureSize() {
        return SIGNATURE_SIZE;
    }

    public int secretKeySize() {
        return SECRET_KEY_SIZE;
    }

    public static long maxPeriod() {
        return 1L << DEPTH;
    }

    // ---- hashes -------------------------------------------------------------

    private static byte[] blake2b256(byte[]... parts) {
        Blake2bDigest d = new Blake2bDigest(256);
        for (byte[] part : parts) {
            d.update(part, 0, part.length);
        }
        byte[] out = new byte[HASH_SIZE];
        d.doFinal(out, 0);
        return out;
    }

    private static byte[] expandSeed(byte[] seed, byte separator) {
        return blake2b256(new byte[] {separator}, seed);
    }

    /** The hashed leaf verification key: {@code Blake2b-256(dsignVk)} (no prefix). */
    private static byte[] leafNode(byte[] dsignVk) {
        return blake2b256(dsignVk);
    }

    /** The branch node key: {@code Blake2b-256(vk0 || vk1)} (no prefix). */
    private static byte[] hashPair(byte[] left, byte[] right) {
        return blake2b256(left, right);
    }

    private static byte[] leafVk(byte[] seed) {
        return PqSignatures.publicKey(PqAlgId.ML_DSA_44, seed);
    }

    // ---- key generation -----------------------------------------------------

    /** Derives a key pair from a 32-byte seed; the key is at period 0. */
    public static IogMlDsaSum6Kes keyGen(byte[] seed) {
        if (seed.length != SEED_SIZE) {
            throw new IllegalArgumentException(
                    "kes: seed must be " + SEED_SIZE + " bytes, got " + seed.length);
        }
        byte[] data = new byte[skSize(DEPTH)];
        byte[] vk;
        try {
            vk = keyGenRec(DEPTH, seed, data, 0);
        } catch (RuntimeException e) {
            Arrays.fill(data, (byte) 0);
            throw e;
        }
        return new IogMlDsaSum6Kes(0, data, vk);
    }

    private static byte[] keyGenRec(int depth, byte[] seed, byte[] data, int off) {
        if (depth == 0) {
            System.arraycopy(seed, 0, data, off, SEED_SIZE);
            return leafNode(leafVk(seed));
        }
        byte[] leftSeed = expandSeed(seed, (byte) 0x01);
        byte[] rightSeed = expandSeed(seed, (byte) 0x02);
        try {
            int childSize = skSize(depth - 1);
            byte[] leftVk = keyGenRec(depth - 1, leftSeed, data, off);
            byte[] rightVk = publicKeyFromSeed(depth - 1, rightSeed);
            int o = off + childSize;
            System.arraycopy(rightSeed, 0, data, o, SEED_SIZE);
            o += SEED_SIZE;
            System.arraycopy(leftVk, 0, data, o, HASH_SIZE);
            o += HASH_SIZE;
            System.arraycopy(rightVk, 0, data, o, HASH_SIZE);
            return hashPair(leftVk, rightVk);
        } finally {
            Arrays.fill(leftSeed, (byte) 0);
            Arrays.fill(rightSeed, (byte) 0);
        }
    }

    private static byte[] publicKeyFromSeed(int depth, byte[] seed) {
        if (depth == 0) {
            return leafNode(leafVk(seed));
        }
        byte[] leftSeed = expandSeed(seed, (byte) 0x01);
        byte[] rightSeed = expandSeed(seed, (byte) 0x02);
        try {
            byte[] leftVk = publicKeyFromSeed(depth - 1, leftSeed);
            byte[] rightVk = publicKeyFromSeed(depth - 1, rightSeed);
            return hashPair(leftVk, rightVk);
        } finally {
            Arrays.fill(leftSeed, (byte) 0);
            Arrays.fill(rightSeed, (byte) 0);
        }
    }

    // ---- sign -----------------------------------------------------------------

    private void checkUsable() {
        if (erased || data == null) {
            throw new IllegalStateException("kes: secret key has been erased");
        }
    }

    /** Signs msg at the key's current period. Period must equal {@link #period()}. */
    public byte[] sign(long period, byte[] msg) {
        checkUsable();
        if (period != this.period) {
            throw new IllegalArgumentException(
                    "kes: key is at period " + this.period + ", cannot sign at period " + period);
        }
        byte[] sig = new byte[sigSize(DEPTH)];
        signRec(DEPTH, period, data, 0, msg, sig, 0);
        return sig;
    }

    private void signRec(int depth, long period, byte[] data, int off, byte[] msg,
            byte[] sig, int sigOff) {
        if (depth == 0) {
            signLeaf(Arrays.copyOfRange(data, off, off + SEED_SIZE), msg, sig, sigOff);
            return;
        }
        int childSize = skSize(depth - 1);
        int childSig = sigSize(depth - 1);
        int o = off + childSize + SEED_SIZE;
        long half = 1L << (depth - 1);
        // The off-side sibling key (vk_1 when signing in the left half, vk_0 otherwise).
        int sibling = (period >= half) ? o : o + HASH_SIZE;
        System.arraycopy(data, sibling, sig, sigOff + childSig, HASH_SIZE);
        long nextPeriod = period >= half ? period - half : period;
        signRec(depth - 1, nextPeriod, data, off, msg, sig, sigOff);
    }

    private void signLeaf(byte[] seed, byte[] msg, byte[] sig, int sigOff) {
        byte[] signature = PqSignatures.sign(PqAlgId.ML_DSA_44, seed, msg);
        if (signature.length != LEAF_SIG_SIZE) {
            throw new IllegalStateException("kes: leaf signature has wrong size");
        }
        System.arraycopy(signature, 0, sig, sigOff, LEAF_SIG_SIZE);
        byte[] pk = leafVk(seed);
        System.arraycopy(pk, 0, sig, sigOff + LEAF_SIG_SIZE, LEAF_VK_SIZE);
    }

    // ---- evolve ---------------------------------------------------------------

    /** Evolves the key to the next period, consuming (erasing) this key. */
    public IogMlDsaSum6Kes evolve() {
        checkUsable();
        if (period + 1 >= maxPeriod()) {
            throw new IllegalStateException(
                    "kes: key is exhausted at period " + period + " (max " + (maxPeriod() - 1) + ")");
        }
        byte[] newData = data.clone();
        try {
            updateRec(newData, DEPTH, period, 0);
        } catch (RuntimeException e) {
            Arrays.fill(newData, (byte) 0);
            throw e;
        }
        IogMlDsaSum6Kes evolved = new IogMlDsaSum6Kes(period + 1, newData, publicKey);
        erase();
        return evolved;
    }

    private void updateRec(byte[] data, int depth, long period, int off) {
        if (depth == 0) {
            Arrays.fill(data, off, off + SEED_SIZE, (byte) 0);
            return;
        }
        int childSize = skSize(depth - 1);
        long half = 1L << (depth - 1);
        if (period + 1 < half) {
            updateRec(data, depth - 1, period, off);
        } else if (period + 1 == half) {
            byte[] seed = Arrays.copyOfRange(data, off + childSize, off + childSize + SEED_SIZE);
            try {
                keyGenRec(depth - 1, seed, data, off);
            } finally {
                Arrays.fill(seed, (byte) 0);
                Arrays.fill(data, off + childSize, off + childSize + SEED_SIZE, (byte) 0);
            }
        } else {
            updateRec(data, depth - 1, period - half, off);
        }
    }

    /** Erases the secret material held by this key. The public key is retained. */
    public void erase() {
        if (data != null) {
            Arrays.fill(data, (byte) 0);
            data = null;
        }
        period = 0;
        erased = true;
    }

    // ---- stored bytes -----------------------------------------------------------

    /** Returns a copy of the stored secret key bytes (period via {@link #period()}). */
    public byte[] storedBytes() {
        checkUsable();
        return data.clone();
    }

    /** Rebuilds a secret key from stored bytes and period, recomputing the root key. */
    public static IogMlDsaSum6Kes fromStoredBytes(long period, byte[] data) {
        if (period >= maxPeriod()) {
            throw new IllegalArgumentException(
                    "kes: period " + period + " exceeds maximum " + (maxPeriod() - 1));
        }
        if (data.length != SECRET_KEY_SIZE) {
            throw new IllegalArgumentException(
                    "kes: secret key must be " + SECRET_KEY_SIZE + " bytes, got " + data.length);
        }
        byte[] copy = data.clone();
        byte[] vk;
        try {
            vk = rootKeyRec(DEPTH, copy, 0);
        } catch (RuntimeException e) {
            Arrays.fill(copy, (byte) 0);
            throw e;
        }
        return new IogMlDsaSum6Kes(period, copy, vk);
    }

    private static byte[] rootKeyRec(int depth, byte[] data, int off) {
        if (depth == 0) {
            return leafNode(leafVk(Arrays.copyOfRange(data, off, off + SEED_SIZE)));
        }
        int childSize = skSize(depth - 1);
        int o = off + childSize + SEED_SIZE;
        byte[] left = Arrays.copyOfRange(data, o, o + HASH_SIZE);
        byte[] right = Arrays.copyOfRange(data, o + HASH_SIZE, o + 2 * HASH_SIZE);
        return hashPair(left, right);
    }

    // ---- verify -------------------------------------------------------------------

    /**
     * Verifies a raw 3,924-byte signature under the 32-byte root verification key at {@code
     * period}. Returns false for an out-of-range period, a wrong-sized key or signature, a root
     * commitment mismatch, or a leaf signature that does not verify.
     */
    public static boolean verify(byte[] vk, long period, byte[] msg, byte[] sig) {
        if (vk == null || vk.length != VERIFICATION_KEY_SIZE) {
            return false;
        }
        if (period < 0 || period >= maxPeriod() || sig.length != SIGNATURE_SIZE) {
            return false;
        }
        int leafPkStart = LEAF_SIG_SIZE;
        int leafPkEnd = leafPkStart + LEAF_VK_SIZE;
        byte[] leafSig = Arrays.copyOfRange(sig, 0, leafPkStart);
        byte[] leafPk = Arrays.copyOfRange(sig, leafPkStart, leafPkEnd);
        if (!PqSignatures.verify(PqAlgId.ML_DSA_44, leafPk, msg, leafSig)) {
            return false;
        }
        byte[] node = leafNode(leafPk);
        for (int level = 0; level < DEPTH; level++) {
            int off = leafPkEnd + level * HASH_SIZE;
            byte[] sibling = Arrays.copyOfRange(sig, off, off + HASH_SIZE);
            if (((period >>> level) & 1L) == 1L) {
                node = hashPair(sibling, node);
            } else {
                node = hashPair(node, sibling);
            }
        }
        return MessageDigest.isEqual(node, vk);
    }

    @Override
    public String toString() {
        return "IogMlDsaSum6Kes[period=" + period + ", vk=" + publicKey.length + "B, sig="
                + SIGNATURE_SIZE + "B]";
    }
}
