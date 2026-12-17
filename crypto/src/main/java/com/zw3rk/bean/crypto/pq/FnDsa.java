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

import java.security.SecureRandom;
import java.util.Arrays;
import org.bouncycastle.crypto.digests.SHAKEDigest;

/**
 * FN-DSA-512 (logn = 9, q = 12289) as implemented by go-fn-dsa v0.3.0
 * (public domain, Thomas Pornin), which tracks the FIPS 206 draft. This is
 * a clean-room Java port of the public-domain reference algorithms:
 * deterministic seed-based key generation, message-representative hashing,
 * compressed signature codec, and verification follow the reference
 * exactly; signing follows the reference's FFT-domain Gaussian sampler
 * structure over IEEE doubles.
 */
final class FnDsa {
    static final int LOGN = 9;
    static final int N = 1 << LOGN;
    static final int Q = 12289;
    static final int B_INF = 840;
    static final int VERIFYING_KEY_SIZE = 897;
    static final int SIGNING_KEY_SIZE = 1345;
    static final int SIGNATURE_SIZE = 666;
    static final int SEED_SIZE = 32;

    private FnDsa() {
    }

    // ---- SHAKE256 helpers -------------------------------------------------

    static byte[] shake256(byte[] input, int outLen) {
        SHAKEDigest d = new SHAKEDigest(256);
        d.update(input, 0, input.length);
        byte[] out = new byte[outLen];
        d.doOutput(out, 0, outLen);
        return out;
    }

    static byte[] hashedVerifyingKey(byte[] verifyingKey) {
        return shake256(verifyingKey, 64);
    }

    /** Message representative for the pure variant (empty context, no pre-hash). */
    static byte[] computeMu(byte[] hashedVk, byte[] msg) {
        SHAKEDigest d = new SHAKEDigest(256);
        d.update(hashedVk, 0, hashedVk.length);
        d.update(new byte[] {0x00, 0x00}, 0, 2);
        // oid_NONE is the empty byte string.
        d.update(msg, 0, msg.length);
        byte[] mu = new byte[64];
        d.doOutput(mu, 0, 64);
        return mu;
    }

    /** Hash nonce and mu into a polynomial with coefficients in [0, q). */
    static int[] hashToPoint(byte[] nonce, byte[] mu) {
        SHAKEDigest d = new SHAKEDigest(256);
        d.update(nonce, 0, nonce.length);
        d.update(mu, 0, mu.length);
        int[] c = new int[N];
        byte[] two = new byte[2];
        int i = 0;
        while (i < N) {
            d.doOutput(two, 0, 2);
            int w = (two[0] & 0xff) | ((two[1] & 0xff) << 8);
            if (w < 61445) {
                while (w >= Q) {
                    w -= Q;
                }
                c[i++] = w;
            }
        }
        return c;
    }

    // ---- trim_i8 codec ----------------------------------------------------

    static int nbitsFg() {
        return 6;
    }

    static int trimI8Encode(byte[] f, int nbits, byte[] dst, int off) {
        int acc = 0;
        int accLen = 0;
        int mask = (1 << nbits) - 1;
        int j = off;
        for (int i = 0; i < N; i++) {
            acc |= (f[i] & mask) << accLen;
            accLen += nbits;
            while (accLen >= 8) {
                dst[j++] = (byte) acc;
                acc >>>= 8;
                accLen -= 8;
            }
        }
        return j - off;
    }

    /** Decodes into f (signed bytes widened to int); returns bytes consumed or -1. */
    static int trimI8Decode(byte[] src, int off, int[] f, int nbits) {
        int needed = ((nbits << LOGN) + 7) >>> 3;
        if (src.length - off < needed) {
            return -1;
        }
        int mask1 = (1 << nbits) - 1;
        int mask2 = 1 << (nbits - 1);
        int acc = 0;
        int accLen = 0;
        int j = off;
        int idx = 0;
        for (int i = 0; i < needed; i++) {
            acc |= (src[j++] & 0xff) << accLen;
            accLen += 8;
            while (accLen >= nbits) {
                int w = acc & mask1;
                acc >>>= nbits;
                accLen -= nbits;
                w |= -(w & mask2);
                if (w == -mask2) {
                    return -1;
                }
                f[idx++] = (byte) w;
            }
        }
        return needed;
    }

    // ---- modq codec (14 bits per coefficient) -----------------------------

    static void modqEncode(int[] h, byte[] dst, int off) {
        int j = off;
        for (int i = 0; i < N; i += 4) {
            long x = ((long) h[i + 3] << 42) | ((long) h[i + 2] << 28)
                    | ((long) h[i + 1] << 14) | (long) h[i];
            for (int k = 0; k < 7; k++) {
                dst[j++] = (byte) x;
                x >>>= 8;
            }
        }
    }

    /** Returns false on truncation or out-of-range coefficient. */
    static boolean modqDecode(byte[] src, int off, int[] h) {
        int needed = 7 << (LOGN - 2);
        if (src.length - off < needed) {
            return false;
        }
        int idx = off;
        for (int j = 0; j < N; j += 4) {
            long x = 0;
            for (int k = 0; k < 7; k++) {
                x |= (long) (src[idx + k] & 0xff) << (8 * k);
            }
            idx += 7;
            int h0 = (int) (x & 0x3FFF);
            int h1 = (int) ((x >>> 14) & 0x3FFF);
            int h2 = (int) ((x >>> 28) & 0x3FFF);
            int h3 = (int) ((x >>> 42) & 0x3FFF);
            if (h0 >= Q || h1 >= Q || h2 >= Q || h3 >= Q) {
                return false;
            }
            h[j] = h0;
            h[j + 1] = h1;
            h[j + 2] = h2;
            h[j + 3] = h3;
        }
        return true;
    }

    // ---- compressed signature codec (Golomb-Rice) -------------------------

    static boolean compEncode(int[] s, byte[] dst, int off) {
        long acc = 0;
        int accLen = 0;
        int j = off;
        int end = off + dst.length - off;
        for (int i = 0; i < N; i++) {
            int x = s[i];
            int sw = x >> 31;
            int w = (x ^ sw) - sw;
            if (w > B_INF) {
                return false;
            }
            acc |= (long) ((sw & 1) | ((w & 0x7F) << 1)) << accLen;
            accLen += 8;
            w >>= 7;
            acc |= 1L << (accLen + w);
            accLen += w + 1;
            while (accLen >= 8) {
                if (j >= end) {
                    return false;
                }
                dst[j++] = (byte) acc;
                acc >>>= 8;
                accLen -= 8;
            }
        }
        if (accLen > 0) {
            if (j >= end) {
                return false;
            }
            dst[j++] = (byte) acc;
        }
        while (j < end) {
            dst[j++] = 0;
        }
        return true;
    }

    static boolean compDecode(byte[] src, int off, int len, int[] f) {
        int acc = 0;
        int accLen = 0;
        int j = off;
        int end = off + len;
        for (int i = 0; i < N; i++) {
            if (j >= end) {
                return false;
            }
            acc |= (src[j++] & 0xff) << accLen;
            int s = acc & 1;
            int m = (acc >>> 1) & 0x7F;
            acc >>>= 8;
            // accLen still counts the bits remaining in acc (as in
            // go-fn-dsa comp_decode); it is only adjusted on refill
            // (+8) and on consuming the unary part (-(tz+1)).
            if (acc == 0) {
                if (j >= end) {
                    return false;
                }
                acc |= (src[j++] & 0xff) << accLen;
                accLen += 8;
                if (acc == 0) {
                    return false;
                }
            }
            int tz = Integer.numberOfTrailingZeros(acc);
            m += tz << 7;
            if (m > B_INF) {
                return false;
            }
            acc >>>= tz + 1;
            accLen -= tz + 1;
            if ((s & ((m - 1) >> 31)) != 0) {
                return false;
            }
            f[i] = (m ^ -s) + s;
        }
        if (acc != 0) {
            return false;
        }
        while (j < end) {
            if (src[j++] != 0) {
                return false;
            }
        }
        return true;
    }

    // ---- polynomial arithmetic mod (X^n + 1, q) ---------------------------

    /** Multiplies a (mod q) by b (signed), negacyclic, result mod q in [0,q). */
    static int[] mulModQ(int[] a, int[] bSigned) {
        long[] coeff = new long[2 * N];
        for (int i = 0; i < N; i++) {
            if (a[i] == 0) {
                continue;
            }
            for (int j = 0; j < N; j++) {
                coeff[i + j] += (long) a[i] * bSigned[j];
            }
        }
        int[] out = new int[N];
        for (int i = 0; i < N; i++) {
            long v = coeff[i] - coeff[i + N];
            int r = (int) (v % Q);
            if (r < 0) {
                r += Q;
            }
            out[i] = r;
        }
        return out;
    }

    /** Multiplies signed polys, negacyclic, over the integers (no reduction). */
    static long[] mulInt(int[] a, int[] b) {
        long[] coeff = new long[2 * N];
        for (int i = 0; i < N; i++) {
            if (a[i] == 0) {
                continue;
            }
            for (int j = 0; j < N; j++) {
                coeff[i + j] += (long) a[i] * b[j];
            }
        }
        long[] out = new long[N];
        for (int i = 0; i < N; i++) {
            out[i] = coeff[i] - coeff[i + N];
        }
        return out;
    }

    static long sqnormBound() {
        return 34034726L;
    }

    static long sqnormCentered(int[] a) {
        long s = 0;
        for (int x : a) {
            int y = x;
            if (y > (Q - 1) / 2) {
                y -= Q;
            }
            s += (long) y * y;
        }
        return s;
    }

    static long sqnormSigned(int[] a) {
        long s = 0;
        for (int x : a) {
            s += (long) x * x;
        }
        return s;
    }

    /** mqpoly_sqnorm_binf: centered sqnorm, or saturation on overflow / binf. */
    static long sqnormBinf(int[] a) {
        long s = 0;
        boolean sat = false;
        for (int x : a) {
            int m = (((Q - 1) >> 1) - x) >> 16;
            int y = x - (m & Q);
            s += (long) y * y;
            if (s > 0x7fffffffL) {
                sat = true;
            }
            if (B_INF - y < 0 || B_INF + y < 0) {
                // Go checks (b_inf - y) and (b_inf + y) as uint32 sign bits.
                if (y > B_INF || y < -B_INF) {
                    sat = true;
                }
            }
        }
        return sat ? 0xffffffffL : s;
    }

    // ---- key encodings ----------------------------------------------------

    static byte[] encodeVerifyingKey(int[] hModQ) {
        byte[] vk = new byte[VERIFYING_KEY_SIZE];
        vk[0] = (byte) LOGN;
        modqEncode(hModQ, vk, 1);
        return vk;
    }

    static byte[] encodeSigningKey(byte[] f, byte[] g, byte[] bigF) {
        byte[] sk = new byte[SIGNING_KEY_SIZE];
        sk[0] = (byte) (0x50 + LOGN);
        int j = 1;
        j += trimI8Encode(f, nbitsFg(), sk, j);
        j += trimI8Encode(g, nbitsFg(), sk, j);
        j += trimI8Encode(bigF, 8, sk, j);
        return sk;
    }

    static void appendHashedVk(byte[] sk, byte[] vk) {
        byte[] hvk = hashedVerifyingKey(vk);
        System.arraycopy(hvk, 0, sk, sk.length - 64, 64);
    }

    static final class DecodedKey {
        int[] f;
        int[] g;
        int[] bigF;
        int[] bigG;
    }

    /** Decodes signing key components (without G, which sign recomputes). */
    static DecodedKey decodeSigningKey(byte[] sk) {
        if (sk.length != SIGNING_KEY_SIZE || (sk[0] & 0xF0) != 0x50 || (sk[0] & 0x0F) != LOGN) {
            return null;
        }
        DecodedKey dk = new DecodedKey();
        dk.f = new int[N];
        dk.g = new int[N];
        dk.bigF = new int[N];
        int off = 1;
        int j = trimI8Decode(sk, off, dk.f, nbitsFg());
        if (j < 0) return null;
        off += j;
        j = trimI8Decode(sk, off, dk.g, nbitsFg());
        if (j < 0) return null;
        off += j;
        j = trimI8Decode(sk, off, dk.bigF, 8);
        if (j < 0) return null;
        return dk;
    }

    // ---- verify -----------------------------------------------------------

    static boolean verify(byte[] vk, byte[] msg, byte[] sig) {
        if (vk.length != VERIFYING_KEY_SIZE || sig.length != SIGNATURE_SIZE) {
            return false;
        }
        if ((vk[0] & 0xF0) != 0x00 || (vk[0] & 0x0F) != LOGN) {
            return false;
        }
        if ((sig[0] & 0xF0) != 0x30 || (sig[0] & 0x0F) != LOGN) {
            return false;
        }
        int[] hStored = new int[N];
        if (!modqDecode(vk, 1, hStored)) {
            return false;
        }
        // Verifying keys store h in NTT representation (go-fn-dsa);
        // convert back to coefficients for the multiplication below.
        int[] h = FnKeyGen.coefficientsFromStored(hStored);
        int[] s2 = new int[N];
        if (!compDecode(sig, 41, SIGNATURE_SIZE - 41, s2)) {
            return false;
        }
        byte[] nonce = Arrays.copyOfRange(sig, 1, 41);
        byte[] mu = computeMu(hashedVerifyingKey(vk), msg);
        long norm2 = sqnormSigned(s2);
        int[] s2h = mulModQ(h, s2);
        int[] c = hashToPoint(nonce, mu);
        int[] s1 = new int[N];
        for (int i = 0; i < N; i++) {
            int v = (c[i] - s2h[i]) % Q;
            if (v < 0) {
                v += Q;
            }
            s1[i] = v;
        }
        long norm1 = sqnormBinf(s1);
        long total = norm1 + norm2;
        // Go compares in uint32: norm1 < -norm2 (wrapping). In signed
        // longs that is norm1 < 2^32 - norm2 (when norm2 != 0).
        return norm1 < ((-norm2) & 0xffffffffL) && total <= sqnormBound()
                && norm1 != 0xffffffffL;
    }

    // ---- key generation ---------------------------------------------------

    static final class KeyPair {
        byte[] signingKey;
        byte[] verifyingKey;
    }

    static KeyPair keyGen(byte[] seed32) {
        if (seed32.length != SEED_SIZE) {
            throw new IllegalArgumentException("FN-DSA seed must be 32 bytes");
        }
        return FnKeyGen.keyGen(seed32);
    }

    static byte[] publicKey(byte[] seed32) {
        return keyGen(seed32).verifyingKey;
    }

    // ---- sign -------------------------------------------------------------

    static byte[] sign(byte[] signingKey, byte[] msg) {
        return sign(signingKey, msg, new SecureRandom());
    }

    static byte[] sign(byte[] signingKey, byte[] msg, SecureRandom random) {
        DecodedKey dk = decodeSigningKey(signingKey);
        if (dk == null) {
            throw new IllegalArgumentException("invalid FN-DSA signing key");
        }
        byte[] hashedVk = Arrays.copyOfRange(signingKey, signingKey.length - 64, signingKey.length);
        byte[] mu = computeMu(hashedVk, msg);
        // Hedged seed derivation identical to go-fn-dsa sign_inner:
        // seed0 = SHAKE256(f||g enc)[0:40]; seed = SHAKE256(seed0||mu||rand40)[0:40]
        int fgLen = (nbitsFg() << (LOGN - 2));
        SHAKEDigest d1 = new SHAKEDigest(256);
        d1.update(signingKey, 1, fgLen);
        byte[] seed0 = new byte[40];
        d1.doOutput(seed0, 0, 40);
        byte[] entropy = new byte[40];
        random.nextBytes(entropy);
        SHAKEDigest d2 = new SHAKEDigest(256);
        d2.update(seed0, 0, 40);
        d2.update(mu, 0, mu.length);
        d2.update(entropy, 0, 40);
        byte[] seed = new byte[40];
        d2.doOutput(seed, 0, 40);
        return FnSign.signCore(dk.f, dk.g, dk.bigF, mu, seed);
    }

    /** Signs and also returns the verifying key of the same derivation. */
    static final class SignedWithKey {
        byte[] verifyingKey;
        byte[] signature;
    }

    static SignedWithKey signWithSeed(byte[] seed32, byte[] msg) {
        KeyPair kp = keyGen(seed32);
        SignedWithKey out = new SignedWithKey();
        out.verifyingKey = kp.verifyingKey;
        out.signature = sign(kp.signingKey, msg);
        return out;
    }
}
