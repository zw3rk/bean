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

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import org.bouncycastle.crypto.digests.Blake2bDigest;

/**
 * Sum6KES (depth 6, 64 periods) over an FN-DSA-512 leaf, in both the plain
 * form ({@link PqAlgId#SUM6_KES_FN_DSA_512}) and the hashed compact form
 * ({@link PqAlgId#HASHED_COMPACT_SUM6_KES_FN_DSA_512}), matching gouroboros
 * {@code kes/sum_leaf.go}. The secret key layout, seed expansion
 * (Blake2b-256 of separator byte || seed), signature layout, hashed-leaf
 * prefixes (0x00 leaf, 0x01 inner node), evolution with spent-material
 * erasure, and rebuild-from-stored-bytes all follow the reference.
 */
public final class PqSum6Kes {

    public static final int DEPTH = 6;
    public static final int SEED_SIZE = 32;
    private static final int LEAF_VK_SIZE = 897;
    private static final int LEAF_SIG_SIZE = 666;
    private static final int HASH_SIZE = 32;

    /** Which Sum6KES construction this key belongs to. */
    public enum Variant {
        PLAIN(PqAlgId.SUM6_KES_FN_DSA_512),
        HASHED_COMPACT(PqAlgId.HASHED_COMPACT_SUM6_KES_FN_DSA_512);

        private final PqAlgId alg;

        Variant(PqAlgId alg) {
            this.alg = alg;
        }

        public PqAlgId alg() {
            return alg;
        }

        public static Variant ofAlg(PqAlgId alg) {
            for (Variant v : values()) {
                if (v.alg == alg) {
                    return v;
                }
            }
            return null;
        }
    }

    // ---- sizes (mirroring SumScheme.vkSize/sigSize/skSize) ----------------

    private final Variant variant;
    private long period;
    private byte[] data;
    private byte[] publicKey;
    private boolean erased;

    private PqSum6Kes(Variant variant, long period, byte[] data, byte[] publicKey) {
        this.variant = variant;
        this.period = period;
        this.data = data;
        this.publicKey = publicKey;
    }

    private boolean hashed() {
        return variant == Variant.HASHED_COMPACT;
    }

    private int vkSize(int depth) {
        if (depth == 0 && !hashed()) {
            return LEAF_VK_SIZE;
        }
        return HASH_SIZE;
    }

    private int sigSize(int depth) {
        if (hashed()) {
            return LEAF_SIG_SIZE + LEAF_VK_SIZE + depth * HASH_SIZE;
        }
        int size = LEAF_SIG_SIZE;
        for (int d = 1; d <= depth; d++) {
            size += 2 * vkSize(d - 1);
        }
        return size;
    }

    private int skSize(int depth) {
        int size = SEED_SIZE;
        for (int d = 1; d <= depth; d++) {
            size += SEED_SIZE + 2 * vkSize(d - 1);
        }
        return size;
    }

    public Variant variant() {
        return variant;
    }

    public PqAlgId alg() {
        return variant.alg();
    }

    public long period() {
        return period;
    }

    /** The 32-byte root verification key. */
    public byte[] publicKey() {
        return publicKey == null ? null : publicKey.clone();
    }

    public int signatureSize() {
        return sigSize(DEPTH);
    }

    public int secretKeySize() {
        return skSize(DEPTH);
    }

    public static long maxPeriod() {
        return 1L << DEPTH;
    }

    static boolean isKesAlg(PqAlgId alg) {
        return alg == PqAlgId.SUM6_KES_FN_DSA_512
                || alg == PqAlgId.HASHED_COMPACT_SUM6_KES_FN_DSA_512;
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

    private static byte[] hashPair(byte[] left, byte[] right) {
        return blake2b256(left, right);
    }

    private static byte[] hashLeaf(byte[] vk) {
        return blake2b256(new byte[] {0x00}, vk);
    }

    private static byte[] hashNode(byte[] left, byte[] right) {
        return blake2b256(new byte[] {0x01}, left, right);
    }

    private byte[] hashCombine(byte[] left, byte[] right) {
        return hashed() ? hashNode(left, right) : hashPair(left, right);
    }

    private byte[] leafNode(byte[] seed) {
        byte[] vk = FnDsa.publicKey(seed);
        return hashed() ? hashLeaf(vk) : vk;
    }

    // ---- key generation -----------------------------------------------------

    /** Derives a key pair from a 32-byte seed; the key is at period 0. */
    public static PqSum6Kes keyGen(Variant variant, byte[] seed) {
        if (seed.length != SEED_SIZE) {
            throw new IllegalArgumentException(
                    "kes: seed must be " + SEED_SIZE + " bytes, got " + seed.length);
        }
        PqSum6Kes key = new PqSum6Kes(variant, 0, null, null);
        byte[] data = new byte[key.skSize(DEPTH)];
        byte[] vk;
        try {
            vk = key.keyGenRec(DEPTH, seed, data, 0);
        } catch (RuntimeException e) {
            Arrays.fill(data, (byte) 0);
            throw e;
        }
        key.data = data;
        key.publicKey = vk;
        return key;
    }

    public static PqSum6Kes keyGen(PqAlgId alg, byte[] seed) {
        Variant variant = Variant.ofAlg(alg);
        if (variant == null) {
            throw new PqObject.MalformedObjectException(
                    "pqcrypto: malformed object: " + alg.displayName() + " is not a KES scheme");
        }
        return keyGen(variant, seed);
    }

    private byte[] keyGenRec(int depth, byte[] seed, byte[] data, int off) {
        if (depth == 0) {
            System.arraycopy(seed, 0, data, off, SEED_SIZE);
            return leafNode(seed);
        }
        byte[] leftSeed = expandSeed(seed, (byte) 0x01);
        byte[] rightSeed = expandSeed(seed, (byte) 0x02);
        try {
            int childSize = skSize(depth - 1);
            byte[] leftVk = keyGenRec(depth - 1, leftSeed, data, off);
            byte[] rightVk = publicKeyFromSeed(depth - 1, rightSeed);
            int vkLen = vkSize(depth - 1);
            int o = off + childSize;
            System.arraycopy(rightSeed, 0, data, o, SEED_SIZE);
            o += SEED_SIZE;
            System.arraycopy(leftVk, 0, data, o, vkLen);
            o += vkLen;
            System.arraycopy(rightVk, 0, data, o, vkLen);
            return hashCombine(leftVk, rightVk);
        } finally {
            Arrays.fill(leftSeed, (byte) 0);
            Arrays.fill(rightSeed, (byte) 0);
        }
    }

    private byte[] publicKeyFromSeed(int depth, byte[] seed) {
        if (depth == 0) {
            return leafNode(seed);
        }
        byte[] leftSeed = expandSeed(seed, (byte) 0x01);
        byte[] rightSeed = expandSeed(seed, (byte) 0x02);
        try {
            byte[] leftVk = publicKeyFromSeed(depth - 1, leftSeed);
            byte[] rightVk = publicKeyFromSeed(depth - 1, rightSeed);
            return hashCombine(leftVk, rightVk);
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
        int vkLen = vkSize(depth - 1);
        int o = off + childSize + SEED_SIZE;
        long half = 1L << (depth - 1);
        if (hashed()) {
            int sibling = (period >= half) ? o : o + vkLen;
            System.arraycopy(data, sibling, sig, sigOff + childSig, vkLen);
        } else {
            System.arraycopy(data, o, sig, sigOff + childSig, 2 * vkLen);
        }
        long nextPeriod = period >= half ? period - half : period;
        signRec(depth - 1, nextPeriod, data, off, msg, sig, sigOff);
    }

    private void signLeaf(byte[] seed, byte[] msg, byte[] sig, int sigOff) {
        FnDsa.SignedWithKey signed = FnDsa.signWithSeed(seed, msg);
        if (signed.signature.length != LEAF_SIG_SIZE) {
            throw new IllegalStateException("kes: leaf signature has wrong size");
        }
        System.arraycopy(signed.signature, 0, sig, sigOff, LEAF_SIG_SIZE);
        if (hashed()) {
            System.arraycopy(signed.verifyingKey, 0, sig, sigOff + LEAF_SIG_SIZE, LEAF_VK_SIZE);
        }
    }

    // ---- evolve ---------------------------------------------------------------

    /** Evolves the key to the next period, consuming (erasing) this key. */
    public PqSum6Kes evolve() {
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
        PqSum6Kes evolved = new PqSum6Kes(variant, period + 1, newData, publicKey);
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
    public static PqSum6Kes fromStoredBytes(Variant variant, long period, byte[] data) {
        PqSum6Kes key = new PqSum6Kes(variant, 0, null, null);
        if (period >= maxPeriod()) {
            throw new IllegalArgumentException(
                    "kes: period " + period + " exceeds maximum " + (maxPeriod() - 1));
        }
        if (data.length != key.skSize(DEPTH)) {
            throw new IllegalArgumentException(
                    "kes: secret key must be " + key.skSize(DEPTH) + " bytes, got " + data.length);
        }
        byte[] copy = data.clone();
        byte[] vk;
        try {
            vk = key.rootKeyRec(DEPTH, copy, 0);
        } catch (RuntimeException e) {
            Arrays.fill(copy, (byte) 0);
            throw e;
        }
        return new PqSum6Kes(variant, period, copy, vk);
    }

    public static PqSum6Kes fromStoredBytes(PqAlgId alg, long period, byte[] data) {
        Variant variant = Variant.ofAlg(alg);
        if (variant == null) {
            throw new PqObject.MalformedObjectException(
                    "pqcrypto: malformed object: " + alg.displayName() + " is not a KES scheme");
        }
        return fromStoredBytes(variant, period, data);
    }

    private byte[] rootKeyRec(int depth, byte[] data, int off) {
        if (depth == 0) {
            return leafNode(Arrays.copyOfRange(data, off, off + SEED_SIZE));
        }
        int childSize = skSize(depth - 1);
        int vkLen = vkSize(depth - 1);
        int o = off + childSize + SEED_SIZE;
        byte[] left = Arrays.copyOfRange(data, o, o + vkLen);
        byte[] right = Arrays.copyOfRange(data, o + vkLen, o + 2 * vkLen);
        return hashCombine(left, right);
    }

    // ---- verify -------------------------------------------------------------------

    /** Verifies a raw signature under the 32-byte root verification key. */
    public static boolean verify(PqAlgId alg, byte[] vk, long period, byte[] msg, byte[] sig) {
        Variant variant = Variant.ofAlg(alg);
        if (variant == null) {
            return false;
        }
        return verify(variant, vk, period, msg, sig);
    }

    public static boolean verify(Variant variant, byte[] vk, long period, byte[] msg, byte[] sig) {
        PqSum6Kes scheme = new PqSum6Kes(variant, 0, null, null);
        if (period >= maxPeriod() || sig.length != scheme.sigSize(DEPTH)) {
            return false;
        }
        if (variant == Variant.HASHED_COMPACT) {
            return scheme.verifyHashed(vk, period, msg, sig);
        }
        return scheme.verifyRec(DEPTH, vk, period, msg, sig, 0);
    }

    private boolean verifyHashed(byte[] vk, long period, byte[] msg, byte[] sig) {
        int leafVkEnd = LEAF_SIG_SIZE + LEAF_VK_SIZE;
        byte[] leafVk = Arrays.copyOfRange(sig, LEAF_SIG_SIZE, leafVkEnd);
        byte[] leafSig = Arrays.copyOfRange(sig, 0, LEAF_SIG_SIZE);
        if (!FnDsa.verify(leafVk, msg, leafSig)) {
            return false;
        }
        byte[] node = hashLeaf(leafVk);
        for (int level = 0; level < DEPTH; level++) {
            int off = leafVkEnd + level * HASH_SIZE;
            byte[] sibling = Arrays.copyOfRange(sig, off, off + HASH_SIZE);
            if (((period >>> level) & 1L) == 1L) {
                node = hashNode(sibling, node);
            } else {
                node = hashNode(node, sibling);
            }
        }
        return MessageDigest.isEqual(node, vk);
    }

    private boolean verifyRec(int depth, byte[] vk, long period, byte[] msg, byte[] sig,
            int sigOff) {
        if (depth == 0) {
            byte[] leafSig = Arrays.copyOfRange(sig, sigOff, sigOff + LEAF_SIG_SIZE);
            return FnDsa.verify(vk, msg, leafSig);
        }
        int childSig = sigSize(depth - 1);
        int vkLen = vkSize(depth - 1);
        byte[] left = Arrays.copyOfRange(sig, sigOff + childSig, sigOff + childSig + vkLen);
        byte[] right =
                Arrays.copyOfRange(sig, sigOff + childSig + vkLen, sigOff + childSig + 2 * vkLen);
        if (!MessageDigest.isEqual(hashPair(left, right), vk)) {
            return false;
        }
        long half = 1L << (depth - 1);
        if (period >= half) {
            return verifyRec(depth - 1, right, period - half, msg, sig, sigOff);
        }
        return verifyRec(depth - 1, left, period, msg, sig, sigOff);
    }

    // ---- object wrappers -----------------------------------------------------------

    /** Signs msg at period and returns the signature as a versioned object naming this key's scheme. */
    public byte[] signObject(long period, byte[] msg) {
        byte[] sig = sign(period, msg);
        return PqObject.encode(alg(), PqObject.Kind.SIGNATURE, sig);
    }

    /**
     * Verifies a KES signature object against the raw 32-byte root
     * verification key. Throws MalformedObjectException for malformed
     * objects or a non-KES algId; returns false for a well-formed
     * signature that does not verify.
     */
    public static boolean verifyObject(byte[] vk, long period, byte[] msg, byte[] sigObj) {
        PqObject sig = PqObject.decodeAs(sigObj, PqObject.Kind.SIGNATURE);
        Variant variant = Variant.ofAlg(sig.alg());
        if (variant == null) {
            throw new PqObject.MalformedObjectException(
                    "pqcrypto: malformed object: " + sig.alg().displayName() + " is not a KES scheme");
        }
        return verify(variant, vk, period, msg, sig.body());
    }

    /** Reports whether b is a well-formed signature object of any KES scheme. */
    public static boolean isKesSignatureObject(byte[] b) {
        PqObject obj;
        try {
            obj = PqObject.decodeAs(b, PqObject.Kind.SIGNATURE);
        } catch (PqObject.MalformedObjectException e) {
            return false;
        }
        return Variant.ofAlg(obj.alg()) != null;
    }

    @Override
    public String toString() {
        return "PqSum6Kes[" + alg().displayName() + " period=" + period
                + (erased ? " erased" : "") + "]";
    }

    // Unused-import guard for charset constants in case of future audit strings.
    static final java.nio.charset.Charset UTF8 = StandardCharsets.UTF_8;
}
