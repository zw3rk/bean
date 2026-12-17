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

import java.util.Arrays;

/**
 * FN-DSA-512 key generation following go-fn-dsa: SHAKE256-stream Gaussian
 * sampling of (f, g) with odd parity, invertibility and norm rejection,
 * an orthogonalized-norm acceptance check evaluated in double precision,
 * and an NTRU solve for (F, G) validated by the exact integer relation
 * f*G - g*F = q (mod X^n + 1). The verifying key depends only on (f, g),
 * so the seed-to-public-key mapping matches the reference exactly whenever
 * the acceptance decisions agree (validated against the Go oracle).
 */
final class FnKeyGen {
    private FnKeyGen() {
    }

    private static final int[] KG_DIST_512 = {
        29543, 23286, 17574, 12669, 8706, 5692, 3535, 2083, 1164,
        615, 308, 146, 65, 28, 11, 4, 1
    };

    /** Ortho-norm threshold on sum_k 1/(|fhat_k|^2+|ghat_k|^2):
     *  go-fn-dsa check_ortho_norm accepts iff the orthogonalized norm
     *  squared is < (0.999*1.17*sqrt(q))^2; by Parseval that norm squared
     *  equals (q^2/n)*sum_k 1/(|fhat_k|^2+|ghat_k|^2), giving this bound
     *  from the reference constant 72107278641426/2^32. */
    static final double ORTHO_THRESHOLD = 0.05691884996963152;

    static FnDsa.KeyPair keyGen(byte[] seed32) {
        FnShake256 pc = new FnShake256(seed32);
        int n = FnDsa.N;
        while (true) {
            int[] f = sampleF(pc);
            if (!invertible(f)) {
                continue;
            }
            int[] g = sampleF(pc);
            long sn = 0;
            for (int i = 0; i < n; i++) {
                sn += (long) f[i] * f[i] + (long) g[i] * g[i];
            }
            if (sn >= 16823) {
                continue;
            }
            if (!orthoAcceptable(f, g)) {
                continue;
            }
            int[][] fg = solveNtru(f, g);
            if (fg == null) {
                continue;
            }
            int[] bigF = fg[0];
            int[] bigG = fg[1];
            byte[] fEnc = new byte[n];
            byte[] gEnc = new byte[n];
            byte[] bigFEnc = new byte[n];
            for (int i = 0; i < n; i++) {
                fEnc[i] = (byte) f[i];
                gEnc[i] = (byte) g[i];
                bigFEnc[i] = (byte) bigF[i];
            }
            // h = g/f mod (X^n+1, q), encoded in NTT representation
            // (go-fn-dsa encode_keypair leaves h after div_ntt in NTT
            // representation and encodes it directly; see vrfy.go note
            // "h is in external but ntt representation").
            int[] h = polyInvMulStored(f, g);
            byte[] vk = FnDsa.encodeVerifyingKey(h);
            byte[] sk = FnDsa.encodeSigningKey(fEnc, gEnc, bigFEnc);
            FnDsa.appendHashedVk(sk, vk);
            FnDsa.KeyPair kp = new FnDsa.KeyPair();
            kp.signingKey = sk;
            kp.verifyingKey = vk;
            return kp;
        }
    }

    static int[] sampleF(FnShake256 pc) {
        int n = FnDsa.N;
        int[] tab = KG_DIST_512;
        int[] f = new int[n];
        int parity = 0;
        int i = 0;
        while (i < n) {
            int u = pc.nextU16();
            int v = u >> 1;
            int a = 0;
            for (int t : tab) {
                a -= (v - t) & 0xFFFF0000;
            }
            a -= (a << 1) & -(u & 1);
            int ai = a >> 16;
            if (ai < -127 || ai > 127) {
                continue;
            }
            f[i] = ai;
            if (i == n - 1) {
                if (((parity ^ ai) & 1) != 1) {
                    continue;
                }
            } else {
                parity ^= ai;
            }
            i++;
        }
        return f;
    }

    // ---- polynomial arithmetic over F_q[X]/(X^n+1) via evaluation DFT -----
    // 49 is a primitive 1024th root of unity modulo q=12289 (49^512 = -1).
    // Roots of X^512+1 are x_k = 49^(2k+1), k = 0..511.

    private static int modq(int x) {
        int r = x % FnDsa.Q;
        return r < 0 ? r + FnDsa.Q : r;
    }

    private static int[] toModQ(int[] a) {
        int[] out = new int[FnDsa.N];
        for (int i = 0; i < FnDsa.N; i++) {
            out[i] = modq(a[i]);
        }
        return out;
    }

    private static int modInv(int a) {
        int v = modq(a);
        int t = 0;
        int newT = 1;
        int r = FnDsa.Q;
        int newR = v;
        while (newR != 0) {
            int quotient = r / newR;
            int tmp = t - quotient * newT;
            t = newT;
            newT = tmp;
            tmp = r - quotient * newR;
            r = newR;
            newR = tmp;
        }
        return modq(t);
    }

    private static final int OMEGA = 49;
    private static final int[] ROOTS = new int[FnDsa.N];
    private static final int[] INV_ROOTS = new int[FnDsa.N];
    private static final int INV_N = modInv(FnDsa.N);

    static {
        for (int k = 0; k < FnDsa.N; k++) {
            ROOTS[k] = powMod(OMEGA, 2 * k + 1);
            INV_ROOTS[k] = powMod(modInv(OMEGA), 2 * k + 1);
        }
    }

    private static int powMod(int base, int exp) {
        long result = 1;
        long b = base;
        int e = exp;
        while (e > 0) {
            if ((e & 1) == 1) result = result * b % FnDsa.Q;
            b = b * b % FnDsa.Q;
            e >>>= 1;
        }
        return (int) result;
    }

    /** Evaluates a (coeffs in [0,q)) at all roots x_k. */
    private static int[] evalAtRoots(int[] a) {
        int n = FnDsa.N;
        int[] out = new int[n];
        for (int k = 0; k < n; k++) {
            long x = ROOTS[k];
            long acc = 0;
            for (int j = n - 1; j >= 0; j--) {
                acc = (acc * x + a[j]) % FnDsa.Q;
            }
            out[k] = (int) acc;
        }
        return out;
    }

    /** Inverse of evalAtRoots (includes the 1/n factor). */
    private static int[] interpolate(int[] values) {
        int n = FnDsa.N;
        int[] out = new int[n];
        for (int j = 0; j < n; j++) {
            long acc = 0;
            for (int k = 0; k < n; k++) {
                long term = (long) values[k] * powMod(INV_ROOTS[k], j) % FnDsa.Q;
                acc += term;
                if (acc >= (1L << 62)) acc %= FnDsa.Q;
            }
            out[j] = (int) ((acc % FnDsa.Q) * INV_N % FnDsa.Q);
        }
        return out;
    }

    static boolean invertible(int[] f) {
        int[] fv = evalAtRoots(toModQ(f));
        for (int v : fv) {
            if (v == 0) return false;
        }
        return true;
    }

    /** Bit-reversal over 9 bits (go-fn-dsa NTT index order). */
    static int bitReverse9(int i) {
        int r = 0;
        for (int b = 0; b < 9; b++) {
            r = (r << 1) | ((i >>> b) & 1);
        }
        return r;
    }

    /**
     * h = g * f^{-1} in the stored verifying-key representation:
     * pointwise quotients of the evaluations at ROOTS[k], permuted so
     * stored[i] is the evaluation at ROOTS[bitReverse9(i)]. This matches
     * go-fn-dsa mqpoly_int_to_ntt order (NTT(e1) root at index i is
     * 49^(2*bitReverse9(i)+1)).
     */
    static int[] polyInvMulStored(int[] f, int[] g) {
        int[] fv = evalAtRoots(toModQ(f));
        int[] gv = evalAtRoots(toModQ(g));
        int[] stored = new int[FnDsa.N];
        for (int i = 0; i < FnDsa.N; i++) {
            int k = bitReverse9(i);
            stored[i] = (int) ((long) gv[k] * modInv(fv[k]) % FnDsa.Q);
        }
        return stored;
    }

    /** Inverse of the stored representation: coefficients in [0,q). */
    static int[] coefficientsFromStored(int[] stored) {
        int[] evalOrder = new int[FnDsa.N];
        for (int k = 0; k < FnDsa.N; k++) {
            evalOrder[k] = stored[bitReverse9(k)];
        }
        return interpolate(evalOrder);
    }

    /** h = g * f^{-1} mod (X^n+1, q), coefficients in [0,q). */
    static int[] polyInvMul(int[] f, int[] g) {
        int[] fv = evalAtRoots(toModQ(f));
        int[] gv = evalAtRoots(toModQ(g));
        int[] hv = new int[FnDsa.N];
        for (int k = 0; k < FnDsa.N; k++) {
            hv[k] = (int) ((long) gv[k] * modInv(fv[k]) % FnDsa.Q);
        }
        return interpolate(hv);
    }

    // ---- complex DFT over doubles at roots of X^n+1 ------------------------
    // Evaluation at exp(i*pi*(2k+1)/n) via a 2n-point FFT.

    private static void fft1024(double[] re, double[] im, boolean inverse) {
        int m = re.length;
        // Bit-reversal permutation.
        for (int i = 1, j = 0; i < m; i++) {
            int bit = m >>> 1;
            for (; (j & bit) != 0; bit >>>= 1) {
                j ^= bit;
            }
            j ^= bit;
            if (i < j) {
                double tr = re[i]; re[i] = re[j]; re[j] = tr;
                double ti = im[i]; im[i] = im[j]; im[j] = ti;
            }
        }
        for (int len = 2; len <= m; len <<= 1) {
            double ang = 2.0 * Math.PI / len * (inverse ? 1.0 : -1.0);
            double wRe = Math.cos(ang);
            double wIm = Math.sin(ang);
            int half = len >>> 1;
            for (int i = 0; i < m; i += len) {
                double curRe = 1.0;
                double curIm = 0.0;
                for (int j = 0; j < half; j++) {
                    int u = i + j;
                    int v = i + j + half;
                    double vRe = re[v] * curRe - im[v] * curIm;
                    double vIm = re[v] * curIm + im[v] * curRe;
                    re[v] = re[u] - vRe;
                    im[v] = im[u] - vIm;
                    re[u] += vRe;
                    im[u] += vIm;
                    double nextRe = curRe * wRe - curIm * wIm;
                    curIm = curRe * wIm + curIm * wRe;
                    curRe = nextRe;
                }
            }
        }
    }

    /** Evaluates real poly a at roots exp(i*pi*(2k+1)/n) via FFT(2n). */
    private static void evalComplex(int[] a, double[] outRe, double[] outIm) {
        int n = FnDsa.N;
        double[] re = new double[2 * n];
        double[] im = new double[2 * n];
        for (int i = 0; i < n; i++) {
            re[i] = a[i];
        }
        fft1024(re, im, false);
        // FFT with twiddle exp(-2pi i /2n): index 2k+1 gives exp(-i*pi*(2k+1)*j/n),
        // i.e. conjugate of eval at exp(+i*pi*(2k+1)/n). Magnitudes |.|^2 are
        // identical under conjugation, which is all the consumers use for
        // orthonormal quantities; for the NTRU solve the same convention is
        // used consistently for forward and inverse transforms.
        for (int k = 0; k < n; k++) {
            outRe[k] = re[2 * k + 1];
            outIm[k] = im[2 * k + 1];
        }
    }

    /** Inverse of evalComplex for real results: inverse FFT then odd indices. */
    private static double[] interpolateComplex(double[] vRe, double[] vIm) {
        int n = FnDsa.N;
        double[] re = new double[2 * n];
        double[] im = new double[2 * n];
        for (int k = 0; k < n; k++) {
            re[2 * k + 1] = vRe[k];
            im[2 * k + 1] = vIm[k];
        }
        fft1024(re, im, true);
        double[] out = new double[n];
        for (int i = 0; i < n; i++) {
            out[i] = re[i] / n;
        }
        return out;
    }

    static boolean orthoAcceptable(int[] f, int[] g) {
        return orthoSum(f, g) < ORTHO_THRESHOLD;
    }

    /** sum_k 1/(|fhat_k|^2+|ghat_k|^2) over the negacyclic roots. */
    static double orthoSum(int[] f, int[] g) {
        int n = FnDsa.N;
        double[] fRe = new double[n];
        double[] fIm = new double[n];
        double[] gRe = new double[n];
        double[] gIm = new double[n];
        evalComplex(f, fRe, fIm);
        evalComplex(g, gRe, gIm);
        double sum = 0.0;
        for (int k = 0; k < n; k++) {
            double d = fRe[k] * fRe[k] + fIm[k] * fIm[k] + gRe[k] * gRe[k] + gIm[k] * gIm[k];
            sum += 1.0 / d;
        }
        return sum;
    }

    // go-fn-dsa solve_NTRU size tables, indexed by depth (0 = top level).
    private static final int[] MAX_BL_SMALL = {1, 1, 2, 3, 4, 8, 14, 27, 53, 104, 207};
    private static final int[] MAX_BL_LARGE = {1, 2, 3, 6, 11, 21, 40, 78, 155, 308};
    private static final int[] WORD_WIN = {1, 1, 2, 2, 2, 3, 3, 4, 5, 7};

    /**
     * Solves f*G - g*F = q (mod X^n+1) over the integers with F,G in
     * [-127,127] by recursive halving, following go-fn-dsa's solve_NTRU
     * decision procedure: scalar Bezout at degree 1 (requiring coprime
     * resultants), then per level the reference's approximate Babai
     * iteration k = round(F/f) with its prescribed bit-shrink schedule
     * and limb-fit failure check, and a single full Babai step at the
     * top level followed by the [-127,127] range check. The reference
     * solver can fail even when a solution exists; matching its
     * success/failure decision (not merely finding any solution) is
     * required for byte-identical seed-to-key derivation, because the
     * caller resamples (f,g) on failure. Any returned pair satisfies
     * the equation exactly over the integers, because lifting preserves
     * the relation and Babai steps subtract multiples of (f,g).
     */
    static int[][] solveNtru(int[] f, int[] g) {
        int n = FnDsa.N;
        // Halving chain: chain[d] holds the polys at degree 2^d.
        java.math.BigInteger[][] fChain = new java.math.BigInteger[10][];
        java.math.BigInteger[][] gChain = new java.math.BigInteger[10][];
        fChain[9] = toBig(f);
        gChain[9] = toBig(g);
        for (int d = 9; d >= 1; d--) {
            fChain[d - 1] = halve(fChain[d]);
            gChain[d - 1] = halve(gChain[d]);
        }
        // Scalar Bezout at degree 1: a*G - b*F = q.
        java.math.BigInteger a = fChain[0][0];
        java.math.BigInteger b = gChain[0][0];
        java.math.BigInteger qBig = java.math.BigInteger.valueOf(FnDsa.Q);
        if (b.signum() == 0) {
            return null;
        }
        java.math.BigInteger gcd = a.gcd(b);
        // go-fn-dsa deepest level solves a*G - b*F = 1 (then scales by
        // q), so it requires coprime resultants.
        if (!gcd.equals(java.math.BigInteger.ONE)) {
            return null;
        }
        java.math.BigInteger a1 = a.divide(gcd);
        java.math.BigInteger b1 = b.divide(gcd);
        java.math.BigInteger gPrime;
        java.math.BigInteger bAbs = b1.abs();
        if (bAbs.equals(java.math.BigInteger.ONE)) {
            gPrime = java.math.BigInteger.ZERO;
        } else {
            java.math.BigInteger inv = a1.modInverse(bAbs);
            gPrime = inv.multiply(qBig.divide(gcd)).mod(bAbs);
        }
        java.math.BigInteger fPrime = a.multiply(gPrime).subtract(qBig).divide(b);
        java.math.BigInteger[] bigF = {fPrime};
        java.math.BigInteger[] bigG = {gPrime};
        // Lift level by level. Degrees 2..256 use the reference's
        // intermediate approximate-Babai loop (Go depth = 9 - d);
        // degree 512 uses its single full Babai step (depth 0).
        for (int d = 1; d <= 9; d++) {
            int deg = 1 << d;
            java.math.BigInteger[] fd = fChain[d];
            java.math.BigInteger[] gd = gChain[d];
            java.math.BigInteger[] f1unred = liftProduct(bigF, gd, deg);
            java.math.BigInteger[] g1unred = liftProduct(bigG, fd, deg);
            if (deg < n) {
                java.math.BigInteger[][] reduced =
                        goIntermediate(f1unred, g1unred, fd, gd, 9 - d);
                if (reduced == null) {
                    return null;
                }
                bigF = reduced[0];
                bigG = reduced[1];
            } else {
                java.math.BigInteger[] k = babaiStep(f1unred, g1unred, fd, gd, true);
                if (k == null) {
                    return null;
                }
                bigF = subNegacyclic(f1unred, convNegacyclic(k, fd));
                bigG = subNegacyclic(g1unred, convNegacyclic(k, gd));
            }
        }
        int[] outF = new int[n];
        int[] outG = new int[n];
        for (int i = 0; i < n; i++) {
            try {
                outF[i] = bigF[i].intValueExact();
                outG[i] = bigG[i].intValueExact();
            } catch (ArithmeticException e) {
                return null;
            }
            if (outF[i] < -127 || outF[i] > 127 || outG[i] < -127 || outG[i] > 127) {
                return null;
            }
        }
        // Exact verification of f*G - g*F = q over the integers.
        long[] fg = FnDsa.mulInt(f, outG);
        long[] gf = FnDsa.mulInt(g, outF);
        for (int i = 0; i < n; i++) {
            if (fg[i] - gf[i] != (i == 0 ? FnDsa.Q : 0)) {
                return null;
            }
        }
        return new int[][] {outF, outG};
    }

    // Primitive 2048-th roots of unity in fxr form (go-fn-dsa gm_tab),
    // real and imaginary parts as consecutive entries.
    private static final long[] GM_TAB = {
        0x0000000100000000L, 0x0000000000000000L, 0x0000000000000000L, 0x0000000100000000L,
        0x00000000b504f334L, 0x00000000b504f334L, 0xffffffff4afb0cccL, 0x00000000b504f334L,
        0x00000000ec835e7aL, 0x0000000061f78a9bL, 0xffffffff9e087565L, 0x00000000ec835e7aL,
        0x0000000061f78a9bL, 0x00000000ec835e7aL, 0xffffffff137ca186L, 0x0000000061f78a9bL,
        0x00000000fb14be80L, 0x0000000031f17079L, 0xffffffffce0e8f87L, 0x00000000fb14be80L,
        0x000000008e39d9cdL, 0x00000000d4db3148L, 0xffffffff2b24ceb8L, 0x000000008e39d9cdL,
        0x00000000d4db3148L, 0x000000008e39d9cdL, 0xffffffff71c62633L, 0x00000000d4db3148L,
        0x0000000031f17079L, 0x00000000fb14be80L, 0xffffffff04eb4180L, 0x0000000031f17079L,
        0x00000000fec46d1fL, 0x000000001917a6bcL, 0xffffffffe6e85944L, 0x00000000fec46d1fL,
        0x00000000a2679928L, 0x00000000c5e40359L, 0xffffffff3a1bfca7L, 0x00000000a2679928L,
        0x00000000e1c5978cL, 0x0000000078ad74e0L, 0xffffffff87528b20L, 0x00000000e1c5978cL,
        0x000000004a5018bbL, 0x00000000f4fa0ab6L, 0xffffffff0b05f54aL, 0x000000004a5018bbL,
        0x00000000f4fa0ab6L, 0x000000004a5018bbL, 0xffffffffb5afe745L, 0x00000000f4fa0ab6L,
        0x0000000078ad74e0L, 0x00000000e1c5978cL, 0xffffffff1e3a6874L, 0x0000000078ad74e0L,
        0x00000000c5e40359L, 0x00000000a2679928L, 0xffffffff5d9866d8L, 0x00000000c5e40359L,
        0x000000001917a6bcL, 0x00000000fec46d1fL, 0xffffffff013b92e1L, 0x000000001917a6bcL,
        0x00000000ffb10f1cL, 0x000000000c8fb2f9L, 0xfffffffff3704d07L, 0x00000000ffb10f1cL,
        0x00000000abeb49a4L, 0x00000000bdaef913L, 0xffffffff425106edL, 0x00000000abeb49a4L,
        0x00000000e76bd7a2L, 0x000000006d744028L, 0xffffffff928bbfd8L, 0x00000000e76bd7a2L,
        0x00000000563e69d7L, 0x00000000f1090828L, 0xffffffff0ef6f7d8L, 0x00000000563e69d7L,
        0x00000000f853f7ddL, 0x000000003e33f2f6L, 0xffffffffc1cc0d0aL, 0x00000000f853f7ddL,
        0x00000000839c3cc9L, 0x00000000db941a29L, 0xffffffff246be5d7L, 0x00000000839c3cc9L,
        0x00000000cd9f0240L, 0x00000000987fbfe7L, 0xffffffff67804019L, 0x00000000cd9f0240L,
        0x00000000259020ddL, 0x00000000fd3aabf8L, 0xffffffff02c55408L, 0x00000000259020ddL,
        0x00000000fd3aabf8L, 0x00000000259020ddL, 0xffffffffda6fdf23L, 0x00000000fd3aabf8L,
        0x00000000987fbfe7L, 0x00000000cd9f0240L, 0xffffffff3260fdc0L, 0x00000000987fbfe7L,
        0x00000000db941a29L, 0x00000000839c3cc9L, 0xffffffff7c63c337L, 0x00000000db941a29L,
        0x000000003e33f2f6L, 0x00000000f853f7ddL, 0xffffffff07ac0823L, 0x000000003e33f2f6L,
        0x00000000f1090828L, 0x00000000563e69d7L, 0xffffffffa9c19629L, 0x00000000f1090828L,
        0x000000006d744028L, 0x00000000e76bd7a2L, 0xffffffff1894285eL, 0x000000006d744028L,
        0x00000000bdaef913L, 0x00000000abeb49a4L, 0xffffffff5414b65cL, 0x00000000bdaef913L,
        0x000000000c8fb2f9L, 0x00000000ffb10f1cL, 0xffffffff004ef0e4L, 0x000000000c8fb2f9L,
        0x00000000ffec4304L, 0x000000000648557eL, 0xfffffffff9b7aa82L, 0x00000000ffec4304L,
        0x00000000b085baa9L, 0x00000000b96841bfL, 0xffffffff4697be41L, 0x00000000b085baa9L,
        0x00000000ea09a68aL, 0x0000000067bde50fL, 0xffffffff98421af1L, 0x00000000ea09a68aL,
        0x000000005c2214c4L, 0x00000000eed89db6L, 0xffffffff1127624aL, 0x000000005c2214c4L,
        0x00000000f9c79d63L, 0x00000000381704d5L, 0xffffffffc7e8fb2bL, 0x00000000f9c79d63L,
        0x0000000088f59aa1L, 0x00000000d84852c1L, 0xffffffff27b7ad3fL, 0x0000000088f59aa1L,
        0x00000000d14d3d02L, 0x0000000093682a67L, 0xffffffff6c97d599L, 0x00000000d14d3d02L,
        0x000000002bc42889L, 0x00000000fc3b27d4L, 0xffffffff03c4d82cL, 0x000000002bc42889L,
        0x00000000fe132387L, 0x000000001f564e57L, 0xffffffffe0a9b1a9L, 0x00000000fe132387L,
        0x000000009d7fd149L, 0x00000000c9d1124dL, 0xffffffff362eedb3L, 0x000000009d7fd149L,
        0x00000000debe0563L, 0x000000007e2e9370L, 0xffffffff81d16c90L, 0x00000000debe0563L,
        0x000000004447498bL, 0x00000000f6ba073bL, 0xffffffff0945f8c5L, 0x000000004447498bL,
        0x00000000f3144762L, 0x00000000504d7250L, 0xffffffffafb28db0L, 0x00000000f3144762L,
        0x000000007319ba65L, 0x00000000e4aa590aL, 0xffffffff1b55a6f6L, 0x000000007319ba65L,
        0x00000000c1d87060L, 0x00000000a73655dfL, 0xffffffff58c9aa21L, 0x00000000c1d87060L,
        0x0000000012d52093L, 0x00000000ff4e6d68L, 0xffffffff00b19298L, 0x0000000012d52093L,
        0x00000000ff4e6d68L, 0x0000000012d52093L, 0xffffffffed2adf6dL, 0x00000000ff4e6d68L,
        0x00000000a73655dfL, 0x00000000c1d87060L, 0xffffffff3e278fa0L, 0x00000000a73655dfL,
        0x00000000e4aa590aL, 0x000000007319ba65L, 0xffffffff8ce6459bL, 0x00000000e4aa590aL,
        0x00000000504d7250L, 0x00000000f3144762L, 0xffffffff0cebb89eL, 0x00000000504d7250L,
        0x00000000f6ba073bL, 0x000000004447498bL, 0xffffffffbbb8b675L, 0x00000000f6ba073bL,
        0x000000007e2e9370L, 0x00000000debe0563L, 0xffffffff2141fa9dL, 0x000000007e2e9370L,
        0x00000000c9d1124dL, 0x000000009d7fd149L, 0xffffffff62802eb7L, 0x00000000c9d1124dL,
        0x000000001f564e57L, 0x00000000fe132387L, 0xffffffff01ecdc79L, 0x000000001f564e57L,
        0x00000000fc3b27d4L, 0x000000002bc42889L, 0xffffffffd43bd777L, 0x00000000fc3b27d4L,
        0x0000000093682a67L, 0x00000000d14d3d02L, 0xffffffff2eb2c2feL, 0x0000000093682a67L,
        0x00000000d84852c1L, 0x0000000088f59aa1L, 0xffffffff770a655fL, 0x00000000d84852c1L,
        0x00000000381704d5L, 0x00000000f9c79d63L, 0xffffffff0638629dL, 0x00000000381704d5L,
        0x00000000eed89db6L, 0x000000005c2214c4L, 0xffffffffa3ddeb3cL, 0x00000000eed89db6L,
        0x0000000067bde50fL, 0x00000000ea09a68aL, 0xffffffff15f65976L, 0x0000000067bde50fL,
        0x00000000b96841bfL, 0x00000000b085baa9L, 0xffffffff4f7a4557L, 0x00000000b96841bfL,
        0x000000000648557eL, 0x00000000ffec4304L, 0xffffffff0013bcfcL, 0x000000000648557eL,
        0x00000000fffb10b5L, 0x0000000003243a40L, 0xfffffffffcdbc5c0L, 0x00000000fffb10b5L,
        0x00000000b2c8c930L, 0x00000000b73a22a7L, 0xffffffff48c5dd59L, 0x00000000b2c8c930L,
        0x00000000eb4b0b9eL, 0x0000000064dca98fL, 0xffffffff9b235671L, 0x00000000eb4b0b9eL,
        0x000000005f0ea4c4L, 0x00000000edb29312L, 0xffffffff124d6ceeL, 0x000000005f0ea4c4L,
        0x00000000fa7301d8L, 0x000000003505404bL, 0xffffffffcafabfb5L, 0x00000000fa7301d8L,
        0x000000008b9a6b1fL, 0x00000000d695e4f1L, 0xffffffff296a1b0fL, 0x000000008b9a6b1fL,
        0x00000000d31848d8L, 0x0000000090d3cccaL, 0xffffffff6f2c3336L, 0x00000000d31848d8L,
        0x000000002edbb3bdL, 0x00000000fbaccd1dL, 0xffffffff045332e3L, 0x000000002edbb3bdL,
        0x00000000fe70afebL, 0x000000001c3785c8L, 0xffffffffe3c87a38L, 0x00000000fe70afebL,
        0x000000009ff6ca9aL, 0x00000000c7de651fL, 0xffffffff38219ae1L, 0x000000009ff6ca9aL,
        0x00000000e0462134L, 0x000000007b70654cL, 0xffffffff848f9ab4L, 0x00000000e0462134L,
        0x00000000474d10fdL, 0x00000000f5dec647L, 0xffffffff0a2139b9L, 0x00000000474d10fdL,
        0x00000000f40bdd5aL, 0x000000004d50430cL, 0xffffffffb2afbcf4L, 0x00000000f40bdd5aL,
        0x0000000075e5dd6eL, 0x00000000e33c59a4L, 0xffffffff1cc3a65cL, 0x0000000075e5dd6eL,
        0x00000000c3e2007eL, 0x00000000a4d224ddL, 0xffffffff5b2ddb23L, 0x00000000c3e2007eL,
        0x0000000015f6d00bL, 0x00000000ff0e57e6L, 0xffffffff00f1a81aL, 0x0000000015f6d00bL,
        0x00000000ff84ab2cL, 0x000000000fb2b73dL, 0xfffffffff04d48c3L, 0x00000000ff84ab2cL,
        0x00000000a9941495L, 0x00000000bfc7671bL, 0xffffffff403898e5L, 0x00000000a9941495L,
        0x00000000e60f87a0L, 0x0000000070492760L, 0xffffffff8fb6d8a0L, 0x00000000e60f87a0L,
        0x000000005347890aL, 0x00000000f2135259L, 0xffffffff0decada7L, 0x000000005347890aL,
        0x00000000f78bc51fL, 0x00000000413ee039L, 0xffffffffbec11fc7L, 0x00000000f78bc51fL,
        0x0000000080e7e43aL, 0x00000000dd2d533aL, 0xffffffff22d2acc6L, 0x0000000080e7e43aL,
        0x00000000cbbbf7a6L, 0x000000009b02c588L, 0xffffffff64fd3a78L, 0x00000000cbbbf7a6L,
        0x000000002273e19eL, 0x00000000fdabcb8dL, 0xffffffff02543473L, 0x000000002273e19eL,
        0x00000000fcbfc926L, 0x0000000028aaed62L, 0xffffffffd755129eL, 0x00000000fcbfc926L,
        0x0000000095f6d930L, 0x00000000cf7a1f79L, 0xffffffff3085e087L, 0x0000000095f6d930L,
        0x00000000d9f269f8L, 0x00000000864b826bL, 0xffffffff79b47d95L, 0x00000000d9f269f8L,
        0x000000003b269fcbL, 0x00000000f91297bcL, 0xffffffff06ed6844L, 0x000000003b269fcbL,
        0x00000000eff57311L, 0x000000005931f775L, 0xffffffffa6ce088bL, 0x00000000eff57311L,
        0x000000006a9b20aeL, 0x00000000e8bf3ba2L, 0xffffffff1740c45eL, 0x000000006a9b20aeL,
        0x00000000bb8f3af8L, 0x00000000ae3bddf3L, 0xffffffff51c4220dL, 0x00000000bb8f3af8L,
        0x00000000096c32bbL, 0x00000000ffd39780L, 0xffffffff002c6880L, 0x00000000096c32bbL,
        0x00000000ffd39780L, 0x00000000096c32bbL, 0xfffffffff693cd45L, 0x00000000ffd39780L,
        0x00000000ae3bddf3L, 0x00000000bb8f3af8L, 0xffffffff4470c508L, 0x00000000ae3bddf3L,
        0x00000000e8bf3ba2L, 0x000000006a9b20aeL, 0xffffffff9564df52L, 0x00000000e8bf3ba2L,
        0x000000005931f775L, 0x00000000eff57311L, 0xffffffff100a8cefL, 0x000000005931f775L,
        0x00000000f91297bcL, 0x000000003b269fcbL, 0xffffffffc4d96035L, 0x00000000f91297bcL,
        0x00000000864b826bL, 0x00000000d9f269f8L, 0xffffffff260d9608L, 0x00000000864b826bL,
        0x00000000cf7a1f79L, 0x0000000095f6d930L, 0xffffffff6a0926d0L, 0x00000000cf7a1f79L,
        0x0000000028aaed62L, 0x00000000fcbfc926L, 0xffffffff034036daL, 0x0000000028aaed62L,
        0x00000000fdabcb8dL, 0x000000002273e19eL, 0xffffffffdd8c1e62L, 0x00000000fdabcb8dL,
        0x000000009b02c588L, 0x00000000cbbbf7a6L, 0xffffffff3444085aL, 0x000000009b02c588L,
        0x00000000dd2d533aL, 0x0000000080e7e43aL, 0xffffffff7f181bc6L, 0x00000000dd2d533aL,
        0x00000000413ee039L, 0x00000000f78bc51fL, 0xffffffff08743ae1L, 0x00000000413ee039L,
        0x00000000f2135259L, 0x000000005347890aL, 0xffffffffacb876f6L, 0x00000000f2135259L,
        0x0000000070492760L, 0x00000000e60f87a0L, 0xffffffff19f07860L, 0x0000000070492760L,
        0x00000000bfc7671bL, 0x00000000a9941495L, 0xffffffff566beb6bL, 0x00000000bfc7671bL,
        0x000000000fb2b73dL, 0x00000000ff84ab2cL, 0xffffffff007b54d4L, 0x000000000fb2b73dL,
        0x00000000ff0e57e6L, 0x0000000015f6d00bL, 0xffffffffea092ff5L, 0x00000000ff0e57e6L,
        0x00000000a4d224ddL, 0x00000000c3e2007eL, 0xffffffff3c1dff82L, 0x00000000a4d224ddL,
        0x00000000e33c59a4L, 0x0000000075e5dd6eL, 0xffffffff8a1a2292L, 0x00000000e33c59a4L,
        0x000000004d50430cL, 0x00000000f40bdd5aL, 0xffffffff0bf422a6L, 0x000000004d50430cL,
        0x00000000f5dec647L, 0x00000000474d10fdL, 0xffffffffb8b2ef03L, 0x00000000f5dec647L,
        0x000000007b70654cL, 0x00000000e0462134L, 0xffffffff1fb9deccL, 0x000000007b70654cL,
        0x00000000c7de651fL, 0x000000009ff6ca9aL, 0xffffffff60093566L, 0x00000000c7de651fL,
        0x000000001c3785c8L, 0x00000000fe70afebL, 0xffffffff018f5015L, 0x000000001c3785c8L,
        0x00000000fbaccd1dL, 0x000000002edbb3bdL, 0xffffffffd1244c43L, 0x00000000fbaccd1dL,
        0x0000000090d3cccaL, 0x00000000d31848d8L, 0xffffffff2ce7b728L, 0x0000000090d3cccaL,
        0x00000000d695e4f1L, 0x000000008b9a6b1fL, 0xffffffff746594e1L, 0x00000000d695e4f1L,
        0x000000003505404bL, 0x00000000fa7301d8L, 0xffffffff058cfe28L, 0x000000003505404bL,
        0x00000000edb29312L, 0x000000005f0ea4c4L, 0xffffffffa0f15b3cL, 0x00000000edb29312L,
        0x0000000064dca98fL, 0x00000000eb4b0b9eL, 0xffffffff14b4f462L, 0x0000000064dca98fL,
        0x00000000b73a22a7L, 0x00000000b2c8c930L, 0xffffffff4d3736d0L, 0x00000000b73a22a7L,
        0x0000000003243a40L, 0x00000000fffb10b5L, 0xffffffff0004ef4bL, 0x0000000003243a40L,
        0x00000000fffec42cL, 0x0000000001921f10L, 0xfffffffffe6de0f0L, 0x00000000fffec42cL,
        0x00000000b3e7bc25L, 0x00000000b6206b9eL, 0xffffffff49df9462L, 0x00000000b3e7bc25L,
        0x00000000ebe85816L, 0x00000000636a94bbL, 0xffffffff9c956b45L, 0x00000000ebe85816L,
        0x0000000060838ec1L, 0x00000000ed1c1d4bL, 0xffffffff12e3e2b5L, 0x0000000060838ec1L,
        0x00000000fac5158cL, 0x00000000337b97e6L, 0xffffffffcc84681aL, 0x00000000fac5158cL,
        0x000000008cead050L, 0x00000000d5b992c9L, 0xffffffff2a466d37L, 0x000000008cead050L,
        0x00000000d3fac295L, 0x000000008f87845eL, 0xffffffff70787ba2L, 0x00000000d3fac295L,
        0x000000003066cdd1L, 0x00000000fb61fbf0L, 0xffffffff049e0410L, 0x000000003066cdd1L,
        0x00000000fe9bc8a1L, 0x000000001aa7b724L, 0xffffffffe55848dcL, 0x00000000fe9bc8a1L,
        0x00000000a12ff8bcL, 0x00000000c6e22999L, 0xffffffff391dd667L, 0x00000000a12ff8bcL,
        0x00000000e106f1fdL, 0x000000007a0f83acL, 0xffffffff85f07c54L, 0x00000000e106f1fdL,
        0x0000000048ceeeafL, 0x00000000f56d9747L, 0xffffffff0a9268b9L, 0x0000000048ceeeafL,
        0x00000000f48421b1L, 0x000000004bd08b6cL, 0xffffffffb42f7494L, 0x00000000f48421b1L,
        0x00000000774a3c52L, 0x00000000e2821009L, 0xffffffff1d7deff7L, 0x00000000774a3c52L,
        0x00000000c4e3f4d2L, 0x00000000a39da8ddL, 0xffffffff5c625723L, 0x00000000c4e3f4d2L,
        0x000000001787586aL, 0x00000000feea9d00L, 0xffffffff01156300L, 0x000000001787586aL,
        0x00000000ff9c187cL, 0x000000000e214689L, 0xfffffffff1deb977L, 0x00000000ff9c187cL,
        0x00000000aac081c5L, 0x00000000bebc1b66L, 0xffffffff4143e49aL, 0x00000000aac081c5L,
        0x00000000e6becc4cL, 0x000000006edf3c8cL, 0xffffffff9120c374L, 0x00000000e6becc4cL,
        0x0000000054c36203L, 0x00000000f18f5744L, 0xffffffff0e70a8bcL, 0x0000000054c36203L,
        0x00000000f7f11060L, 0x000000003fb9b836L, 0xffffffffc04647caL, 0x00000000f7f11060L,
        0x000000008242b135L, 0x00000000dc61c694L, 0xffffffff239e396cL, 0x000000008242b135L,
        0x00000000ccae7977L, 0x0000000099c20068L, 0xffffffff663dff98L, 0x00000000ccae7977L,
        0x0000000024022daaL, 0x00000000fd747472L, 0xffffffff028b8b8eL, 0x0000000024022daaL,
        0x00000000fcfe72adL, 0x00000000271db762L, 0xffffffffd8e2489eL, 0x00000000fcfe72adL,
        0x00000000973c071fL, 0x00000000ce8d8fafL, 0xffffffff31727051L, 0x00000000973c071fL,
        0x00000000dac44ff5L, 0x0000000084f483a1L, 0xffffffff7b0b7c5fL, 0x00000000dac44ff5L,
        0x000000003cad943cL, 0x00000000f8b47aa0L, 0xffffffff074b8560L, 0x000000003cad943cL,
        0x00000000f0806651L, 0x0000000057b89cdeL, 0xffffffffa8476322L, 0x00000000f0806651L,
        0x000000006c0835b2L, 0x00000000e816a7f6L, 0xffffffff17e9580aL, 0x000000006c0835b2L,
        0x00000000bca002baL, 0x00000000ad146953L, 0xffffffff52eb96adL, 0x00000000bca002baL,
        0x000000000afe0069L, 0x00000000ffc38ed7L, 0xffffffff003c7129L, 0x000000000afe0069L,
        0x00000000ffe128f0L, 0x0000000007da4dccL, 0xfffffffff825b234L, 0x00000000ffe128f0L,
        0x00000000af61a4acL, 0x00000000ba7ca46dL, 0xffffffff45835b93L, 0x00000000af61a4acL,
        0x00000000e9659107L, 0x00000000692d049fL, 0xffffffff96d2fb61L, 0x00000000e9659107L,
        0x000000005aaa75f7L, 0x00000000ef682fbfL, 0xffffffff1097d041L, 0x000000005aaa75f7L,
        0x00000000f96e4e48L, 0x00000000399f1966L, 0xffffffffc660e69aL, 0x00000000f96e4e48L,
        0x0000000087a135d9L, 0x00000000d91e6a38L, 0xffffffff26e195c8L, 0x0000000087a135d9L,
        0x00000000d064af56L, 0x0000000094b0393bL, 0xffffffff6b4fc6c5L, 0x00000000d064af56L,
        0x000000002a37bf0bL, 0x00000000fc7eaffdL, 0xffffffff03815003L, 0x000000002a37bf0bL,
        0x00000000fde0b0bfL, 0x0000000020e5408fL, 0xffffffffdf1abf71L, 0x00000000fde0b0bfL,
        0x000000009c420c2fL, 0x00000000cac77f24L, 0xffffffff353880dcL, 0x000000009c420c2fL,
        0x00000000ddf6be25L, 0x000000007f8bd930L, 0xffffffff807426d0L, 0x00000000ddf6be25L,
        0x0000000042c3673fL, 0x00000000f7241713L, 0xffffffff08dbe8edL, 0x0000000042c3673fL,
        0x00000000f294f824L, 0x0000000051cae295L, 0xffffffffae351d6bL, 0x00000000f294f824L,
        0x0000000071b1fd26L, 0x00000000e55e0b4dL, 0xffffffff1aa1f4b3L, 0x0000000071b1fd26L,
        0x00000000c0d0d99eL, 0x00000000a86604fbL, 0xffffffff5799fb05L, 0x00000000c0d0d99eL,
        0x0000000011440135L, 0x00000000ff6ac766L, 0xffffffff0095389aL, 0x0000000011440135L,
        0x00000000ff2f9d79L, 0x0000000014661179L, 0xffffffffeb99ee87L, 0x00000000ff2f9d79L,
        0x00000000a6050a2fL, 0x00000000c2de28d7L, 0xffffffff3d21d729L, 0x00000000a6050a2fL,
        0x00000000e3f47291L, 0x0000000074805ba4L, 0xffffffff8b7fa45cL, 0x00000000e3f47291L,
        0x000000004ecf3be8L, 0x00000000f3913edbL, 0xffffffff0c6ec125L, 0x000000004ecf3be8L,
        0x00000000f64d969eL, 0x0000000045ca835eL, 0xffffffffba357ca2L, 0x00000000f64d969eL,
        0x000000007cd01659L, 0x00000000df83270bL, 0xffffffff207cd8f5L, 0x000000007cd01659L,
        0x00000000c8d8b37fL, 0x000000009ebc11c6L, 0xffffffff6143ee3aL, 0x00000000c8d8b37fL,
        0x000000001dc70eccL, 0x00000000fe432368L, 0xffffffff01bcdc98L, 0x000000001dc70eccL,
        0x00000000fbf5314fL, 0x000000002d50260aL, 0xffffffffd2afd9f6L, 0x00000000fbf5314fL,
        0x00000000921eafddL, 0x00000000d233c641L, 0xffffffff2dcc39bfL, 0x00000000921eafddL,
        0x00000000d77025a2L, 0x000000008a48ad7aL, 0xffffffff75b75286L, 0x00000000d77025a2L,
        0x00000000368e65deL, 0x00000000fa1e8430L, 0xffffffff05e17bd0L, 0x00000000368e65deL,
        0x00000000ee46be5aL, 0x000000005d98d03dL, 0xffffffffa2672fc3L, 0x00000000ee46be5aL,
        0x00000000664dc585L, 0x00000000eaab7a97L, 0xffffffff15548569L, 0x00000000664dc585L,
        0x00000000b8521599L, 0x00000000b1a81d19L, 0xffffffff4e57e2e7L, 0x00000000b8521599L,
        0x0000000004b64dafL, 0x00000000fff4e5a2L, 0xffffffff000b1a5eL, 0x0000000004b64dafL,
        0x00000000fff4e5a2L, 0x0000000004b64dafL, 0xfffffffffb49b251L, 0x00000000fff4e5a2L,
        0x00000000b1a81d19L, 0x00000000b8521599L, 0xffffffff47adea67L, 0x00000000b1a81d19L,
        0x00000000eaab7a97L, 0x00000000664dc585L, 0xffffffff99b23a7bL, 0x00000000eaab7a97L,
        0x000000005d98d03dL, 0x00000000ee46be5aL, 0xffffffff11b941a6L, 0x000000005d98d03dL,
        0x00000000fa1e8430L, 0x00000000368e65deL, 0xffffffffc9719a22L, 0x00000000fa1e8430L,
        0x000000008a48ad7aL, 0x00000000d77025a2L, 0xffffffff288fda5eL, 0x000000008a48ad7aL,
        0x00000000d233c641L, 0x00000000921eafddL, 0xffffffff6de15023L, 0x00000000d233c641L,
        0x000000002d50260aL, 0x00000000fbf5314fL, 0xffffffff040aceb1L, 0x000000002d50260aL,
        0x00000000fe432368L, 0x000000001dc70eccL, 0xffffffffe238f134L, 0x00000000fe432368L,
        0x000000009ebc11c6L, 0x00000000c8d8b37fL, 0xffffffff37274c81L, 0x000000009ebc11c6L,
        0x00000000df83270bL, 0x000000007cd01659L, 0xffffffff832fe9a7L, 0x00000000df83270bL,
        0x0000000045ca835eL, 0x00000000f64d969eL, 0xffffffff09b26962L, 0x0000000045ca835eL,
        0x00000000f3913edbL, 0x000000004ecf3be8L, 0xffffffffb130c418L, 0x00000000f3913edbL,
        0x0000000074805ba4L, 0x00000000e3f47291L, 0xffffffff1c0b8d6fL, 0x0000000074805ba4L,
        0x00000000c2de28d7L, 0x00000000a6050a2fL, 0xffffffff59faf5d1L, 0x00000000c2de28d7L,
        0x0000000014661179L, 0x00000000ff2f9d79L, 0xffffffff00d06287L, 0x0000000014661179L,
        0x00000000ff6ac766L, 0x0000000011440135L, 0xffffffffeebbfecbL, 0x00000000ff6ac766L,
        0x00000000a86604fbL, 0x00000000c0d0d99eL, 0xffffffff3f2f2662L, 0x00000000a86604fbL,
        0x00000000e55e0b4dL, 0x0000000071b1fd26L, 0xffffffff8e4e02daL, 0x00000000e55e0b4dL,
        0x0000000051cae295L, 0x00000000f294f824L, 0xffffffff0d6b07dcL, 0x0000000051cae295L,
        0x00000000f7241713L, 0x0000000042c3673fL, 0xffffffffbd3c98c1L, 0x00000000f7241713L,
        0x000000007f8bd930L, 0x00000000ddf6be25L, 0xffffffff220941dbL, 0x000000007f8bd930L,
        0x00000000cac77f24L, 0x000000009c420c2fL, 0xffffffff63bdf3d1L, 0x00000000cac77f24L,
        0x0000000020e5408fL, 0x00000000fde0b0bfL, 0xffffffff021f4f41L, 0x0000000020e5408fL,
        0x00000000fc7eaffdL, 0x000000002a37bf0bL, 0xffffffffd5c840f5L, 0x00000000fc7eaffdL,
        0x0000000094b0393bL, 0x00000000d064af56L, 0xffffffff2f9b50aaL, 0x0000000094b0393bL,
        0x00000000d91e6a38L, 0x0000000087a135d9L, 0xffffffff785eca27L, 0x00000000d91e6a38L,
        0x00000000399f1966L, 0x00000000f96e4e48L, 0xffffffff0691b1b8L, 0x00000000399f1966L,
        0x00000000ef682fbfL, 0x000000005aaa75f7L, 0xffffffffa5558a09L, 0x00000000ef682fbfL,
        0x00000000692d049fL, 0x00000000e9659107L, 0xffffffff169a6ef9L, 0x00000000692d049fL,
        0x00000000ba7ca46dL, 0x00000000af61a4acL, 0xffffffff509e5b54L, 0x00000000ba7ca46dL,
        0x0000000007da4dccL, 0x00000000ffe128f0L, 0xffffffff001ed710L, 0x0000000007da4dccL,
        0x00000000ffc38ed7L, 0x000000000afe0069L, 0xfffffffff501ff97L, 0x00000000ffc38ed7L,
        0x00000000ad146953L, 0x00000000bca002baL, 0xffffffff435ffd46L, 0x00000000ad146953L,
        0x00000000e816a7f6L, 0x000000006c0835b2L, 0xffffffff93f7ca4eL, 0x00000000e816a7f6L,
        0x0000000057b89cdeL, 0x00000000f0806651L, 0xffffffff0f7f99afL, 0x0000000057b89cdeL,
        0x00000000f8b47aa0L, 0x000000003cad943cL, 0xffffffffc3526bc4L, 0x00000000f8b47aa0L,
        0x0000000084f483a1L, 0x00000000dac44ff5L, 0xffffffff253bb00bL, 0x0000000084f483a1L,
        0x00000000ce8d8fafL, 0x00000000973c071fL, 0xffffffff68c3f8e1L, 0x00000000ce8d8fafL,
        0x00000000271db762L, 0x00000000fcfe72adL, 0xffffffff03018d53L, 0x00000000271db762L,
        0x00000000fd747472L, 0x0000000024022daaL, 0xffffffffdbfdd256L, 0x00000000fd747472L,
        0x0000000099c20068L, 0x00000000ccae7977L, 0xffffffff33518689L, 0x0000000099c20068L,
        0x00000000dc61c694L, 0x000000008242b135L, 0xffffffff7dbd4ecbL, 0x00000000dc61c694L,
        0x000000003fb9b836L, 0x00000000f7f11060L, 0xffffffff080eefa0L, 0x000000003fb9b836L,
        0x00000000f18f5744L, 0x0000000054c36203L, 0xffffffffab3c9dfdL, 0x00000000f18f5744L,
        0x000000006edf3c8cL, 0x00000000e6becc4cL, 0xffffffff194133b4L, 0x000000006edf3c8cL,
        0x00000000bebc1b66L, 0x00000000aac081c5L, 0xffffffff553f7e3bL, 0x00000000bebc1b66L,
        0x000000000e214689L, 0x00000000ff9c187cL, 0xffffffff0063e784L, 0x000000000e214689L,
        0x00000000feea9d00L, 0x000000001787586aL, 0xffffffffe878a796L, 0x00000000feea9d00L,
        0x00000000a39da8ddL, 0x00000000c4e3f4d2L, 0xffffffff3b1c0b2eL, 0x00000000a39da8ddL,
        0x00000000e2821009L, 0x00000000774a3c52L, 0xffffffff88b5c3aeL, 0x00000000e2821009L,
        0x000000004bd08b6cL, 0x00000000f48421b1L, 0xffffffff0b7bde4fL, 0x000000004bd08b6cL,
        0x00000000f56d9747L, 0x0000000048ceeeafL, 0xffffffffb7311151L, 0x00000000f56d9747L,
        0x000000007a0f83acL, 0x00000000e106f1fdL, 0xffffffff1ef90e03L, 0x000000007a0f83acL,
        0x00000000c6e22999L, 0x00000000a12ff8bcL, 0xffffffff5ed00744L, 0x00000000c6e22999L,
        0x000000001aa7b724L, 0x00000000fe9bc8a1L, 0xffffffff0164375fL, 0x000000001aa7b724L,
        0x00000000fb61fbf0L, 0x000000003066cdd1L, 0xffffffffcf99322fL, 0x00000000fb61fbf0L,
        0x000000008f87845eL, 0x00000000d3fac295L, 0xffffffff2c053d6bL, 0x000000008f87845eL,
        0x00000000d5b992c9L, 0x000000008cead050L, 0xffffffff73152fb0L, 0x00000000d5b992c9L,
        0x00000000337b97e6L, 0x00000000fac5158cL, 0xffffffff053aea74L, 0x00000000337b97e6L,
        0x00000000ed1c1d4bL, 0x0000000060838ec1L, 0xffffffff9f7c713fL, 0x00000000ed1c1d4bL,
        0x00000000636a94bbL, 0x00000000ebe85816L, 0xffffffff1417a7eaL, 0x00000000636a94bbL,
        0x00000000b6206b9eL, 0x00000000b3e7bc25L, 0xffffffff4c1843dbL, 0x00000000b6206b9eL,
        0x0000000001921f10L, 0x00000000fffec42cL, 0xffffffff00013bd4L, 0x0000000001921f10L,
        0x00000000ffffb10bL, 0x0000000000c90fc6L, 0xffffffffff36f03aL, 0x00000000ffffb10bL,
        0x00000000b4768f55L, 0x00000000b592e769L, 0xffffffff4a6d1897L, 0x00000000b4768f55L,
        0x00000000ec362422L, 0x0000000062b12e1bL, 0xffffffff9d4ed1e5L, 0x00000000ec362422L,
        0x00000000613daaacL, 0x00000000ecd006ecL, 0xffffffff132ff914L, 0x00000000613daaacL,
        0x00000000faed376aL, 0x0000000032b693d3L, 0xffffffffcd496c2dL, 0x00000000faed376aL,
        0x000000008d9280b9L, 0x00000000d54aa3d1L, 0xffffffff2ab55c2fL, 0x000000008d9280b9L,
        0x00000000d46b3b73L, 0x000000008ee0db27L, 0xffffffff711f24d9L, 0x00000000d46b3b73L,
        0x00000000312c2e50L, 0x00000000fb3baab4L, 0xffffffff04c4554cL, 0x00000000312c2e50L,
        0x00000000feb0696dL, 0x0000000019dfb6ebL, 0xffffffffe6204915L, 0x00000000feb0696dL,
        0x00000000a1cbfad9L, 0x00000000c66353a9L, 0xffffffff399cac57L, 0x00000000a1cbfad9L,
        0x00000000e1668a4aL, 0x00000000795ea1b5L, 0xffffffff86a15e4bL, 0x00000000e1668a4aL,
        0x00000000498f9a65L, 0x00000000f5341c9fL, 0xffffffff0acbe361L, 0x00000000498f9a65L,
        0x00000000f4bf61b0L, 0x000000004b10693aL, 0xffffffffb4ef96c6L, 0x00000000f4bf61b0L,
        0x0000000077fbfd9bL, 0x00000000e224198aL, 0xffffffff1ddbe676L, 0x0000000077fbfd9bL,
        0x00000000c56438f7L, 0x00000000a302d349L, 0xffffffff5cfd2cb7L, 0x00000000c56438f7L,
        0x00000000184f8713L, 0x00000000fed7d3a9L, 0xffffffff01282c57L, 0x00000000184f8713L,
        0x00000000ffa6e2a6L, 0x000000000d5880dfL, 0xfffffffff2a77f21L, 0x00000000ffa6e2a6L,
        0x00000000ab561a8dL, 0x00000000be35c4e7L, 0xffffffff41ca3b19L, 0x00000000ab561a8dL,
        0x00000000e715993dL, 0x000000006e29e054L, 0xffffffff91d61facL, 0x00000000e715993dL,
        0x000000005581004cL, 0x00000000f14c7a22L, 0xffffffff0eb385deL, 0x000000005581004cL,
        0x00000000f822d0a6L, 0x000000003ef6e901L, 0xffffffffc10916ffL, 0x00000000f822d0a6L,
        0x0000000082ef9f62L, 0x00000000dbfb3437L, 0xffffffff2404cbc9L, 0x0000000082ef9f62L,
        0x00000000cd26fd21L, 0x0000000099210f62L, 0xffffffff66def09eL, 0x00000000cd26fd21L,
        0x0000000024c9329cL, 0x00000000fd57de58L, 0xffffffff02a821a8L, 0x0000000024c9329cL,
        0x00000000fd1cdd64L, 0x000000002656f7f3L, 0xffffffffd9a9080dL, 0x00000000fd1cdd64L,
        0x0000000097de125aL, 0x00000000ce168888L, 0xffffffff31e97778L, 0x0000000097de125aL,
        0x00000000db2c78a8L, 0x0000000084488902L, 0xffffffff7bb776feL, 0x00000000db2c78a8L,
        0x000000003d70d68cL, 0x00000000f88485e4L, 0xffffffff077b7a1cL, 0x000000003d70d68cL,
        0x00000000f0c5017fL, 0x0000000056fb9e2eL, 0xffffffffa90461d2L, 0x00000000f0c5017fL,
        0x000000006cbe5c77L, 0x00000000e7c18746L, 0xffffffff183e78baL, 0x000000006cbe5c77L,
        0x00000000bd27b83eL, 0x00000000ac800eb0L, 0xffffffff537ff150L, 0x00000000bd27b83eL,
        0x000000000bc6dd53L, 0x00000000ffba9dd9L, 0xffffffff00456227L, 0x000000000bc6dd53L,
        0x00000000ffe704e7L, 0x00000000071153d3L, 0xfffffffff8eeac2dL, 0x00000000ffe704e7L,
        0x00000000aff3e5efL, 0x00000000b9f2ac70L, 0xffffffff460d5390L, 0x00000000aff3e5efL,
        0x00000000e9b7e3deL, 0x000000006875950fL, 0xffffffff978a6af1L, 0x00000000e9b7e3deL,
        0x000000005b66618eL, 0x00000000ef20b07bL, 0xffffffff10df4f85L, 0x000000005b66618eL,
        0x00000000f99b42d2L, 0x0000000038db20a7L, 0xffffffffc724df59L, 0x00000000f99b42d2L,
        0x00000000884b9247L, 0x00000000d8b3a152L, 0xffffffff274c5eaeL, 0x00000000884b9247L,
        0x00000000d0d93696L, 0x00000000940c5f7aL, 0xffffffff6bf3a086L, 0x00000000d0d93696L,
        0x000000002afe010dL, 0x00000000fc5d39beL, 0xffffffff03a2c642L, 0x000000002afe010dL,
        0x00000000fdfa3878L, 0x00000000201dd15bL, 0xffffffffdfe22ea5L, 0x00000000fdfa3878L,
        0x000000009ce11f1fL, 0x00000000ca4c871dL, 0xffffffff35b378e3L, 0x000000009ce11f1fL,
        0x00000000de5aa658L, 0x000000007edd5d71L, 0xffffffff8122a28fL, 0x00000000de5aa658L,
        0x0000000043856d38L, 0x00000000f6ef5b50L, 0xffffffff0910a4b0L, 0x0000000043856d38L,
        0x00000000f2d4eaa8L, 0x00000000510c4372L, 0xffffffffaef3bc8eL, 0x00000000f2d4eaa8L,
        0x000000007265ff0eL, 0x00000000e50478ceL, 0xffffffff1afb8732L, 0x000000007265ff0eL,
        0x00000000c154e0a0L, 0x00000000a7ce612eL, 0xffffffff58319ed2L, 0x00000000c154e0a0L,
        0x00000000120c9675L, 0x00000000ff5ce92aL, 0xffffffff00a316d6L, 0x00000000120c9675L,
        0x00000000ff3f542aL, 0x00000000139d9f13L, 0xffffffffec6260edL, 0x00000000ff3f542aL,
        0x00000000a69de36bL, 0x00000000c25b888dL, 0xffffffff3da47773L, 0x00000000a69de36bL,
        0x00000000e44fac38L, 0x0000000073cd2ebcL, 0xffffffff8c32d144L, 0x00000000e44fac38L,
        0x000000004f8e6fa6L, 0x00000000f3530e2bL, 0xffffffff0cacf1d5L, 0x000000004f8e6fa6L,
        0x00000000f6841af5L, 0x000000004508fbbfL, 0xffffffffbaf70441L, 0x00000000f6841af5L,
        0x000000007d7f7b99L, 0x00000000df20db09L, 0xffffffff20df24f7L, 0x000000007d7f7b99L,
        0x00000000c95520feL, 0x000000009e1e224cL, 0xffffffff61e1ddb4L, 0x00000000c95520feL,
        0x000000001e8eb7feL, 0x00000000fe2b71dcL, 0xffffffff01d48e24L, 0x000000001e8eb7feL,
        0x00000000fc187a52L, 0x000000002c8a3506L, 0xffffffffd375cafaL, 0x00000000fc187a52L,
        0x0000000092c39a66L, 0x00000000d1c0c253L, 0xffffffff2e3f3dadL, 0x0000000092c39a66L,
        0x00000000d7dc7ec5L, 0x00000000899f4e7fL, 0xffffffff7660b181L, 0x00000000d7dc7ec5L,
        0x000000003752c66aL, 0x00000000f9f35de1L, 0xffffffff060ca21fL, 0x000000003752c66aL,
        0x00000000ee8ff79cL, 0x000000005cdd8f25L, 0xffffffffa32270dbL, 0x00000000ee8ff79cL,
        0x000000006705f510L, 0x00000000ea5ad8d9L, 0xffffffff15a52727L, 0x000000006705f510L,
        0x00000000b8dd64b0L, 0x00000000b117227fL, 0xffffffff4ee8dd81L, 0x00000000b8dd64b0L,
        0x00000000057f5348L, 0x00000000fff0e344L, 0xffffffff000f1cbcL, 0x00000000057f5348L,
        0x00000000fff84a1eL, 0x0000000003ed452dL, 0xfffffffffc12bad3L, 0x00000000fff84a1eL,
        0x00000000b238aa1cL, 0x00000000b7c654ceL, 0xffffffff4839ab32L, 0x00000000b238aa1cL,
        0x00000000eafb8b94L, 0x00000000659556dfL, 0xffffffff9a6aa921L, 0x00000000eafb8b94L,
        0x000000005e53d798L, 0x00000000edfcf21dL, 0xffffffff12030de3L, 0x000000005e53d798L,
        0x00000000fa491036L, 0x0000000035c9e3acL, 0xffffffffca361c54L, 0x00000000fa491036L,
        0x000000008af1b727L, 0x00000000d703479aL, 0xffffffff28fcb866L, 0x000000008af1b727L,
        0x00000000d2a64885L, 0x0000000091796b31L, 0xffffffff6e8694cfL, 0x00000000d2a64885L,
        0x000000002e15fb1aL, 0x00000000fbd14ce1L, 0xffffffff042eb31fL, 0x000000002e15fb1aL,
        0x00000000fe5a381dL, 0x000000001cff533bL, 0xffffffffe300acc5L, 0x00000000fe5a381dL,
        0x000000009f599f56L, 0x00000000c85bca1bL, 0xffffffff37a435e5L, 0x000000009f599f56L,
        0x00000000dfe4e92dL, 0x000000007c20641bL, 0xffffffff83df9be5L, 0x00000000dfe4e92dL,
        0x00000000468bdff0L, 0x00000000f6167a59L, 0xffffffff09e985a7L, 0x00000000468bdff0L,
        0x00000000f3ced94dL, 0x000000004e0fd78dL, 0xffffffffb1f02873L, 0x00000000f3ced94dL,
        0x00000000753340afL, 0x00000000e398ac4dL, 0xffffffff1c6753b3L, 0x00000000753340afL,
        0x00000000c36050edL, 0x00000000a56bca8bL, 0xffffffff5a943575L, 0x00000000c36050edL,
        0x00000000152e774aL, 0x00000000ff1f495fL, 0xffffffff00e0b6a1L, 0x00000000152e774aL,
        0x00000000ff780814L, 0x00000000107b614eL, 0xffffffffef849eb2L, 0x00000000ff780814L,
        0x00000000a8fd40e7L, 0x00000000c04c5babL, 0xffffffff3fb3a455L, 0x00000000a8fd40e7L,
        0x00000000e5b71050L, 0x0000000070fdb51dL, 0xffffffff8f024ae3L, 0x00000000e5b71050L,
        0x0000000052894f44L, 0x00000000f2546ffcL, 0xffffffff0dab9004L, 0x0000000052894f44L,
        0x00000000f7583a63L, 0x0000000042013818L, 0xffffffffbdfec7e8L, 0x00000000f7583a63L,
        0x00000000803a0641L, 0x00000000dd924d06L, 0xffffffff226db2faL, 0x00000000803a0641L,
        0x00000000cb41fa16L, 0x000000009ba298dcL, 0xffffffff645d6724L, 0x00000000cb41fa16L,
        0x0000000021ac9b79L, 0x00000000fdc68c6bL, 0xffffffff02397395L, 0x0000000021ac9b79L,
        0x00000000fc9f8a7cL, 0x00000000297162ffL, 0xffffffffd68e9d01L, 0x00000000fc9f8a7cL,
        0x000000009553b744L, 0x00000000cfefa78aL, 0xffffffff30105876L, 0x000000009553b744L,
        0x00000000d988ad30L, 0x0000000086f685c2L, 0xffffffff79097a3eL, 0x00000000d988ad30L,
        0x000000003a62ee9aL, 0x00000000f940bfe2L, 0xffffffff06bf401eL, 0x000000003a62ee9aL,
        0x00000000efaf1b55L, 0x0000000059ee5273L, 0xffffffffa611ad8dL, 0x00000000efaf1b55L,
        0x0000000069e4334fL, 0x00000000e912ae37L, 0xffffffff16ed51c9L, 0x0000000069e4334fL,
        0x00000000bb062962L, 0x00000000aecef73aL, 0xffffffff513108c6L, 0x00000000bb062962L,
        0x0000000008a342eeL, 0x00000000ffdaaf21L, 0xffffffff002550dfL, 0x0000000008a342eeL,
        0x00000000ffcbe210L, 0x000000000a351cb8L, 0xfffffffff5cae348L, 0x00000000ffcbe210L,
        0x00000000ada85932L, 0x00000000bc17d8ddL, 0xffffffff43e82723L, 0x00000000ada85932L,
        0x00000000e86b397bL, 0x000000006b51cc49L, 0xffffffff94ae33b7L, 0x00000000e86b397bL,
        0x0000000058756572L, 0x00000000f03b36c9L, 0xffffffff0fc4c937L, 0x0000000058756572L,
        0x00000000f8e3d5f1L, 0x000000003bea2c7eL, 0xffffffffc415d382L, 0x00000000f8e3d5f1L,
        0x0000000085a02c3cL, 0x00000000da5ba04fL, 0xffffffff25a45fb1L, 0x0000000085a02c3cL,
        0x00000000cf04176eL, 0x0000000096999e9aL, 0xffffffff69666166L, 0x00000000cf04176eL,
        0x0000000027e45eb0L, 0x00000000fcdf6be8L, 0xffffffff03209418L, 0x0000000027e45eb0L,
        0x00000000fd906e34L, 0x00000000233b1281L, 0xffffffffdcc4ed7fL, 0x00000000fd906e34L,
        0x000000009a629296L, 0x00000000cc35778aL, 0xffffffff33ca8876L, 0x000000009a629296L,
        0x00000000dcc7d0ffL, 0x00000000819572afL, 0xffffffff7e6a8d51L, 0x00000000dcc7d0ffL,
        0x00000000407c601bL, 0x00000000f7beb729L, 0xffffffff084148d7L, 0x00000000407c601bL,
        0x00000000f1d19f64L, 0x0000000054058f70L, 0xffffffffabfa7090L, 0x00000000f1d19f64L,
        0x000000006f945460L, 0x00000000e6677106L, 0xffffffff19988efaL, 0x000000006f945460L,
        0x00000000bf41fc3eL, 0x00000000aa2a7fa9L, 0xffffffff55d58057L, 0x00000000bf41fc3eL,
        0x000000000eea037dL, 0x00000000ff90b0a7L, 0xffffffff006f4f59L, 0x000000000eea037dL,
        0x00000000fefcc918L, 0x0000000016bf1b3eL, 0xffffffffe940e4c2L, 0x00000000fefcc918L,
        0x00000000a4381983L, 0x00000000c463373aL, 0xffffffff3b9cc8c6L, 0x00000000a4381983L,
        0x00000000e2df7ad0L, 0x0000000076983174L, 0xffffffff8967ce8cL, 0x00000000e2df7ad0L,
        0x000000004c907ed9L, 0x00000000f4484addL, 0xffffffff0bb7b523L, 0x000000004c907ed9L,
        0x00000000f5a67a8bL, 0x00000000480e160fL, 0xffffffffb7f1e9f1L, 0x00000000f5a67a8bL,
        0x000000007ac01a58L, 0x00000000e0a6cee2L, 0xffffffff1f59311eL, 0x000000007ac01a58L,
        0x00000000c76084daL, 0x00000000a0939332L, 0xffffffff5f6c6cceL, 0x00000000c76084daL,
        0x000000001b6fa6ecL, 0x00000000fe868ac7L, 0xffffffff01797539L, 0x000000001b6fa6ecL,
        0x00000000fb87b21aL, 0x000000002fa14f78L, 0xffffffffd05eb088L, 0x00000000fb87b21aL,
        0x00000000902dd50cL, 0x00000000d389c6f5L, 0xffffffff2c76390bL, 0x00000000902dd50cL,
        0x00000000d627fdeaL, 0x000000008c42c8faL, 0xffffffff73bd3706L, 0x00000000d627fdeaL,
        0x0000000034407c36L, 0x00000000fa9c58fdL, 0xffffffff0563a703L, 0x0000000034407c36L,
        0x00000000ed67a167L, 0x000000005fc9374eL, 0xffffffffa036c8b2L, 0x00000000ed67a167L,
        0x000000006423be08L, 0x00000000eb99fa84L, 0xffffffff1466057cL, 0x000000006423be08L,
        0x00000000b6ad7f7aL, 0x00000000b35879fbL, 0xffffffff4ca78605L, 0x00000000b6ad7f7aL,
        0x00000000025b2d62L, 0x00000000fffd3965L, 0xffffffff0002c69bL, 0x00000000025b2d62L,
        0x00000000fffd3965L, 0x00000000025b2d62L, 0xfffffffffda4d29eL, 0x00000000fffd3965L,
        0x00000000b35879fbL, 0x00000000b6ad7f7aL, 0xffffffff49528086L, 0x00000000b35879fbL,
        0x00000000eb99fa84L, 0x000000006423be08L, 0xffffffff9bdc41f8L, 0x00000000eb99fa84L,
        0x000000005fc9374eL, 0x00000000ed67a167L, 0xffffffff12985e99L, 0x000000005fc9374eL,
        0x00000000fa9c58fdL, 0x0000000034407c36L, 0xffffffffcbbf83caL, 0x00000000fa9c58fdL,
        0x000000008c42c8faL, 0x00000000d627fdeaL, 0xffffffff29d80216L, 0x000000008c42c8faL,
        0x00000000d389c6f5L, 0x00000000902dd50cL, 0xffffffff6fd22af4L, 0x00000000d389c6f5L,
        0x000000002fa14f78L, 0x00000000fb87b21aL, 0xffffffff04784de6L, 0x000000002fa14f78L,
        0x00000000fe868ac7L, 0x000000001b6fa6ecL, 0xffffffffe4905914L, 0x00000000fe868ac7L,
        0x00000000a0939332L, 0x00000000c76084daL, 0xffffffff389f7b26L, 0x00000000a0939332L,
        0x00000000e0a6cee2L, 0x000000007ac01a58L, 0xffffffff853fe5a8L, 0x00000000e0a6cee2L,
        0x00000000480e160fL, 0x00000000f5a67a8bL, 0xffffffff0a598575L, 0x00000000480e160fL,
        0x00000000f4484addL, 0x000000004c907ed9L, 0xffffffffb36f8127L, 0x00000000f4484addL,
        0x0000000076983174L, 0x00000000e2df7ad0L, 0xffffffff1d208530L, 0x0000000076983174L,
        0x00000000c463373aL, 0x00000000a4381983L, 0xffffffff5bc7e67dL, 0x00000000c463373aL,
        0x0000000016bf1b3eL, 0x00000000fefcc918L, 0xffffffff010336e8L, 0x0000000016bf1b3eL,
        0x00000000ff90b0a7L, 0x000000000eea037dL, 0xfffffffff115fc83L, 0x00000000ff90b0a7L,
        0x00000000aa2a7fa9L, 0x00000000bf41fc3eL, 0xffffffff40be03c2L, 0x00000000aa2a7fa9L,
        0x00000000e6677106L, 0x000000006f945460L, 0xffffffff906baba0L, 0x00000000e6677106L,
        0x0000000054058f70L, 0x00000000f1d19f64L, 0xffffffff0e2e609cL, 0x0000000054058f70L,
        0x00000000f7beb729L, 0x00000000407c601bL, 0xffffffffbf839fe5L, 0x00000000f7beb729L,
        0x00000000819572afL, 0x00000000dcc7d0ffL, 0xffffffff23382f01L, 0x00000000819572afL,
        0x00000000cc35778aL, 0x000000009a629296L, 0xffffffff659d6d6aL, 0x00000000cc35778aL,
        0x00000000233b1281L, 0x00000000fd906e34L, 0xffffffff026f91ccL, 0x00000000233b1281L,
        0x00000000fcdf6be8L, 0x0000000027e45eb0L, 0xffffffffd81ba150L, 0x00000000fcdf6be8L,
        0x0000000096999e9aL, 0x00000000cf04176eL, 0xffffffff30fbe892L, 0x0000000096999e9aL,
        0x00000000da5ba04fL, 0x0000000085a02c3cL, 0xffffffff7a5fd3c4L, 0x00000000da5ba04fL,
        0x000000003bea2c7eL, 0x00000000f8e3d5f1L, 0xffffffff071c2a0fL, 0x000000003bea2c7eL,
        0x00000000f03b36c9L, 0x0000000058756572L, 0xffffffffa78a9a8eL, 0x00000000f03b36c9L,
        0x000000006b51cc49L, 0x00000000e86b397bL, 0xffffffff1794c685L, 0x000000006b51cc49L,
        0x00000000bc17d8ddL, 0x00000000ada85932L, 0xffffffff5257a6ceL, 0x00000000bc17d8ddL,
        0x000000000a351cb8L, 0x00000000ffcbe210L, 0xffffffff00341df0L, 0x000000000a351cb8L,
        0x00000000ffdaaf21L, 0x0000000008a342eeL, 0xfffffffff75cbd12L, 0x00000000ffdaaf21L,
        0x00000000aecef73aL, 0x00000000bb062962L, 0xffffffff44f9d69eL, 0x00000000aecef73aL,
        0x00000000e912ae37L, 0x0000000069e4334fL, 0xffffffff961bccb1L, 0x00000000e912ae37L,
        0x0000000059ee5273L, 0x00000000efaf1b55L, 0xffffffff1050e4abL, 0x0000000059ee5273L,
        0x00000000f940bfe2L, 0x000000003a62ee9aL, 0xffffffffc59d1166L, 0x00000000f940bfe2L,
        0x0000000086f685c2L, 0x00000000d988ad30L, 0xffffffff267752d0L, 0x0000000086f685c2L,
        0x00000000cfefa78aL, 0x000000009553b744L, 0xffffffff6aac48bcL, 0x00000000cfefa78aL,
        0x00000000297162ffL, 0x00000000fc9f8a7cL, 0xffffffff03607584L, 0x00000000297162ffL,
        0x00000000fdc68c6bL, 0x0000000021ac9b79L, 0xffffffffde536487L, 0x00000000fdc68c6bL,
        0x000000009ba298dcL, 0x00000000cb41fa16L, 0xffffffff34be05eaL, 0x000000009ba298dcL,
        0x00000000dd924d06L, 0x00000000803a0641L, 0xffffffff7fc5f9bfL, 0x00000000dd924d06L,
        0x0000000042013818L, 0x00000000f7583a63L, 0xffffffff08a7c59dL, 0x0000000042013818L,
        0x00000000f2546ffcL, 0x0000000052894f44L, 0xffffffffad76b0bcL, 0x00000000f2546ffcL,
        0x0000000070fdb51dL, 0x00000000e5b71050L, 0xffffffff1a48efb0L, 0x0000000070fdb51dL,
        0x00000000c04c5babL, 0x00000000a8fd40e7L, 0xffffffff5702bf19L, 0x00000000c04c5babL,
        0x00000000107b614eL, 0x00000000ff780814L, 0xffffffff0087f7ecL, 0x00000000107b614eL,
        0x00000000ff1f495fL, 0x00000000152e774aL, 0xffffffffead188b6L, 0x00000000ff1f495fL,
        0x00000000a56bca8bL, 0x00000000c36050edL, 0xffffffff3c9faf13L, 0x00000000a56bca8bL,
        0x00000000e398ac4dL, 0x00000000753340afL, 0xffffffff8accbf51L, 0x00000000e398ac4dL,
        0x000000004e0fd78dL, 0x00000000f3ced94dL, 0xffffffff0c3126b3L, 0x000000004e0fd78dL,
        0x00000000f6167a59L, 0x00000000468bdff0L, 0xffffffffb9742010L, 0x00000000f6167a59L,
        0x000000007c20641bL, 0x00000000dfe4e92dL, 0xffffffff201b16d3L, 0x000000007c20641bL,
        0x00000000c85bca1bL, 0x000000009f599f56L, 0xffffffff60a660aaL, 0x00000000c85bca1bL,
        0x000000001cff533bL, 0x00000000fe5a381dL, 0xffffffff01a5c7e3L, 0x000000001cff533bL,
        0x00000000fbd14ce1L, 0x000000002e15fb1aL, 0xffffffffd1ea04e6L, 0x00000000fbd14ce1L,
        0x0000000091796b31L, 0x00000000d2a64885L, 0xffffffff2d59b77bL, 0x0000000091796b31L,
        0x00000000d703479aL, 0x000000008af1b727L, 0xffffffff750e48d9L, 0x00000000d703479aL,
        0x0000000035c9e3acL, 0x00000000fa491036L, 0xffffffff05b6efcaL, 0x0000000035c9e3acL,
        0x00000000edfcf21dL, 0x000000005e53d798L, 0xffffffffa1ac2868L, 0x00000000edfcf21dL,
        0x00000000659556dfL, 0x00000000eafb8b94L, 0xffffffff1504746cL, 0x00000000659556dfL,
        0x00000000b7c654ceL, 0x00000000b238aa1cL, 0xffffffff4dc755e4L, 0x00000000b7c654ceL,
        0x0000000003ed452dL, 0x00000000fff84a1eL, 0xffffffff0007b5e2L, 0x0000000003ed452dL,
        0x00000000fff0e344L, 0x00000000057f5348L, 0xfffffffffa80acb8L, 0x00000000fff0e344L,
        0x00000000b117227fL, 0x00000000b8dd64b0L, 0xffffffff47229b50L, 0x00000000b117227fL,
        0x00000000ea5ad8d9L, 0x000000006705f510L, 0xffffffff98fa0af0L, 0x00000000ea5ad8d9L,
        0x000000005cdd8f25L, 0x00000000ee8ff79cL, 0xffffffff11700864L, 0x000000005cdd8f25L,
        0x00000000f9f35de1L, 0x000000003752c66aL, 0xffffffffc8ad3996L, 0x00000000f9f35de1L,
        0x00000000899f4e7fL, 0x00000000d7dc7ec5L, 0xffffffff2823813bL, 0x00000000899f4e7fL,
        0x00000000d1c0c253L, 0x0000000092c39a66L, 0xffffffff6d3c659aL, 0x00000000d1c0c253L,
        0x000000002c8a3506L, 0x00000000fc187a52L, 0xffffffff03e785aeL, 0x000000002c8a3506L,
        0x00000000fe2b71dcL, 0x000000001e8eb7feL, 0xffffffffe1714802L, 0x00000000fe2b71dcL,
        0x000000009e1e224cL, 0x00000000c95520feL, 0xffffffff36aadf02L, 0x000000009e1e224cL,
        0x00000000df20db09L, 0x000000007d7f7b99L, 0xffffffff82808467L, 0x00000000df20db09L,
        0x000000004508fbbfL, 0x00000000f6841af5L, 0xffffffff097be50bL, 0x000000004508fbbfL,
        0x00000000f3530e2bL, 0x000000004f8e6fa6L, 0xffffffffb071905aL, 0x00000000f3530e2bL,
        0x0000000073cd2ebcL, 0x00000000e44fac38L, 0xffffffff1bb053c8L, 0x0000000073cd2ebcL,
        0x00000000c25b888dL, 0x00000000a69de36bL, 0xffffffff59621c95L, 0x00000000c25b888dL,
        0x00000000139d9f13L, 0x00000000ff3f542aL, 0xffffffff00c0abd6L, 0x00000000139d9f13L,
        0x00000000ff5ce92aL, 0x00000000120c9675L, 0xffffffffedf3698bL, 0x00000000ff5ce92aL,
        0x00000000a7ce612eL, 0x00000000c154e0a0L, 0xffffffff3eab1f60L, 0x00000000a7ce612eL,
        0x00000000e50478ceL, 0x000000007265ff0eL, 0xffffffff8d9a00f2L, 0x00000000e50478ceL,
        0x00000000510c4372L, 0x00000000f2d4eaa8L, 0xffffffff0d2b1558L, 0x00000000510c4372L,
        0x00000000f6ef5b50L, 0x0000000043856d38L, 0xffffffffbc7a92c8L, 0x00000000f6ef5b50L,
        0x000000007edd5d71L, 0x00000000de5aa658L, 0xffffffff21a559a8L, 0x000000007edd5d71L,
        0x00000000ca4c871dL, 0x000000009ce11f1fL, 0xffffffff631ee0e1L, 0x00000000ca4c871dL,
        0x00000000201dd15bL, 0x00000000fdfa3878L, 0xffffffff0205c788L, 0x00000000201dd15bL,
        0x00000000fc5d39beL, 0x000000002afe010dL, 0xffffffffd501fef3L, 0x00000000fc5d39beL,
        0x00000000940c5f7aL, 0x00000000d0d93696L, 0xffffffff2f26c96aL, 0x00000000940c5f7aL,
        0x00000000d8b3a152L, 0x00000000884b9247L, 0xffffffff77b46db9L, 0x00000000d8b3a152L,
        0x0000000038db20a7L, 0x00000000f99b42d2L, 0xffffffff0664bd2eL, 0x0000000038db20a7L,
        0x00000000ef20b07bL, 0x000000005b66618eL, 0xffffffffa4999e72L, 0x00000000ef20b07bL,
        0x000000006875950fL, 0x00000000e9b7e3deL, 0xffffffff16481c22L, 0x000000006875950fL,
        0x00000000b9f2ac70L, 0x00000000aff3e5efL, 0xffffffff500c1a11L, 0x00000000b9f2ac70L,
        0x00000000071153d3L, 0x00000000ffe704e7L, 0xffffffff0018fb19L, 0x00000000071153d3L,
        0x00000000ffba9dd9L, 0x000000000bc6dd53L, 0xfffffffff43922adL, 0x00000000ffba9dd9L,
        0x00000000ac800eb0L, 0x00000000bd27b83eL, 0xffffffff42d847c2L, 0x00000000ac800eb0L,
        0x00000000e7c18746L, 0x000000006cbe5c77L, 0xffffffff9341a389L, 0x00000000e7c18746L,
        0x0000000056fb9e2eL, 0x00000000f0c5017fL, 0xffffffff0f3afe81L, 0x0000000056fb9e2eL,
        0x00000000f88485e4L, 0x000000003d70d68cL, 0xffffffffc28f2974L, 0x00000000f88485e4L,
        0x0000000084488902L, 0x00000000db2c78a8L, 0xffffffff24d38758L, 0x0000000084488902L,
        0x00000000ce168888L, 0x0000000097de125aL, 0xffffffff6821eda6L, 0x00000000ce168888L,
        0x000000002656f7f3L, 0x00000000fd1cdd64L, 0xffffffff02e3229cL, 0x000000002656f7f3L,
        0x00000000fd57de58L, 0x0000000024c9329cL, 0xffffffffdb36cd64L, 0x00000000fd57de58L,
        0x0000000099210f62L, 0x00000000cd26fd21L, 0xffffffff32d902dfL, 0x0000000099210f62L,
        0x00000000dbfb3437L, 0x0000000082ef9f62L, 0xffffffff7d10609eL, 0x00000000dbfb3437L,
        0x000000003ef6e901L, 0x00000000f822d0a6L, 0xffffffff07dd2f5aL, 0x000000003ef6e901L,
        0x00000000f14c7a22L, 0x000000005581004cL, 0xffffffffaa7effb4L, 0x00000000f14c7a22L,
        0x000000006e29e054L, 0x00000000e715993dL, 0xffffffff18ea66c3L, 0x000000006e29e054L,
        0x00000000be35c4e7L, 0x00000000ab561a8dL, 0xffffffff54a9e573L, 0x00000000be35c4e7L,
        0x000000000d5880dfL, 0x00000000ffa6e2a6L, 0xffffffff00591d5aL, 0x000000000d5880dfL,
        0x00000000fed7d3a9L, 0x00000000184f8713L, 0xffffffffe7b078edL, 0x00000000fed7d3a9L,
        0x00000000a302d349L, 0x00000000c56438f7L, 0xffffffff3a9bc709L, 0x00000000a302d349L,
        0x00000000e224198aL, 0x0000000077fbfd9bL, 0xffffffff88040265L, 0x00000000e224198aL,
        0x000000004b10693aL, 0x00000000f4bf61b0L, 0xffffffff0b409e50L, 0x000000004b10693aL,
        0x00000000f5341c9fL, 0x00000000498f9a65L, 0xffffffffb670659bL, 0x00000000f5341c9fL,
        0x00000000795ea1b5L, 0x00000000e1668a4aL, 0xffffffff1e9975b6L, 0x00000000795ea1b5L,
        0x00000000c66353a9L, 0x00000000a1cbfad9L, 0xffffffff5e340527L, 0x00000000c66353a9L,
        0x0000000019dfb6ebL, 0x00000000feb0696dL, 0xffffffff014f9693L, 0x0000000019dfb6ebL,
        0x00000000fb3baab4L, 0x00000000312c2e50L, 0xffffffffced3d1b0L, 0x00000000fb3baab4L,
        0x000000008ee0db27L, 0x00000000d46b3b73L, 0xffffffff2b94c48dL, 0x000000008ee0db27L,
        0x00000000d54aa3d1L, 0x000000008d9280b9L, 0xffffffff726d7f47L, 0x00000000d54aa3d1L,
        0x0000000032b693d3L, 0x00000000faed376aL, 0xffffffff0512c896L, 0x0000000032b693d3L,
        0x00000000ecd006ecL, 0x00000000613daaacL, 0xffffffff9ec25554L, 0x00000000ecd006ecL,
        0x0000000062b12e1bL, 0x00000000ec362422L, 0xffffffff13c9dbdeL, 0x0000000062b12e1bL,
        0x00000000b592e769L, 0x00000000b4768f55L, 0xffffffff4b8970abL, 0x00000000b592e769L,
        0x0000000000c90fc6L, 0x00000000ffffb10bL, 0xffffffff00004ef5L, 0x0000000000c90fc6L,
    };

    private static java.math.BigInteger[] toBig(int[] a) {
        java.math.BigInteger[] out = new java.math.BigInteger[a.length];
        for (int i = 0; i < a.length; i++) {
            out[i] = java.math.BigInteger.valueOf(a[i]);
        }
        return out;
    }

    private static int maxBits(java.math.BigInteger[] a) {
        int m = 0;
        for (java.math.BigInteger x : a) {
            m = Math.max(m, x.abs().bitLength());
        }
        return m;
    }

    /** Halves a: even/odd split, f'(y) = f0(y)^2 - y*f1(y)^2 mod (y^m+1). */
    private static java.math.BigInteger[] halve(java.math.BigInteger[] a) {
        int deg = a.length;
        int m = deg >> 1;
        java.math.BigInteger[] f0 = new java.math.BigInteger[m];
        java.math.BigInteger[] f1 = new java.math.BigInteger[m];
        for (int i = 0; i < m; i++) {
            f0[i] = a[2 * i];
            f1[i] = a[2 * i + 1];
        }
        java.math.BigInteger[] sq0 = convNegacyclic(f0, f0);
        java.math.BigInteger[] sq1 = convNegacyclic(f1, f1);
        java.math.BigInteger[] out = new java.math.BigInteger[m];
        for (int i = 0; i < m; i++) {
            // y*sq1(y) mod (y^m+1): shift up, wrap last coeff negated.
            java.math.BigInteger shifted = (i == 0)
                    ? sq1[m - 1].negate()
                    : sq1[i - 1];
            out[i] = sq0[i].subtract(shifted);
        }
        return out;
    }

    /** F'(x^2) * a(-x) mod (x^deg+1), deg = 2*len(F'). */
    private static java.math.BigInteger[] liftProduct(
            java.math.BigInteger[] prime, java.math.BigInteger[] a, int deg) {
        int m = prime.length;
        java.math.BigInteger[] expanded = new java.math.BigInteger[deg];
        java.math.BigInteger[] aNeg = new java.math.BigInteger[deg];
        for (int i = 0; i < deg; i++) {
            expanded[i] = (i % 2 == 0) ? prime[i >> 1] : java.math.BigInteger.ZERO;
            aNeg[i] = (i % 2 == 1) ? a[i].negate() : a[i];
        }
        return convNegacyclic(expanded, aNeg);
    }

    private static java.math.BigInteger[] subNegacyclic(
            java.math.BigInteger[] a, java.math.BigInteger[] b) {
        java.math.BigInteger[] out = new java.math.BigInteger[a.length];
        for (int i = 0; i < a.length; i++) {
            out[i] = a[i].subtract(b[i]);
        }
        return out;
    }

    /** Negacyclic convolution mod (x^n+1); long fast path when safe. */
    private static java.math.BigInteger[] convNegacyclic(
            java.math.BigInteger[] a, java.math.BigInteger[] b) {
        int n = a.length;
        java.math.BigInteger[] out = new java.math.BigInteger[n];
        if (maxBits(a) + maxBits(b) + 31 - Integer.numberOfLeadingZeros(n) < 62) {
            long[] la = new long[n];
            long[] lb = new long[n];
            for (int i = 0; i < n; i++) {
                la[i] = a[i].longValue();
                lb[i] = b[i].longValue();
            }
            long[] lc = convNegacyclicLong(la, lb);
            for (int i = 0; i < n; i++) {
                out[i] = java.math.BigInteger.valueOf(lc[i]);
            }
            return out;
        }
        java.math.BigInteger[] tmp = new java.math.BigInteger[2 * n - 1];
        java.util.Arrays.fill(tmp, java.math.BigInteger.ZERO);
        for (int i = 0; i < n; i++) {
            if (a[i].signum() == 0) {
                continue;
            }
            for (int j = 0; j < n; j++) {
                if (b[j].signum() != 0) {
                    tmp[i + j] = tmp[i + j].add(a[i].multiply(b[j]));
                }
            }
        }
        for (int i = 0; i < n; i++) {
            out[i] = tmp[i];
        }
        for (int i = n; i < 2 * n - 1; i++) {
            out[i - n] = out[i - n].subtract(tmp[i]);
        }
        return out;
    }

    private static long[] convNegacyclicLong(long[] a, long[] b) {
        int n = a.length;
        long[] out = new long[n];
        for (int i = 0; i < n; i++) {
            if (a[i] == 0) {
                continue;
            }
            for (int j = 0; j < n; j++) {
                int idx = i + j;
                if (idx < n) {
                    out[idx] += a[i] * b[j];
                } else {
                    out[idx - n] -= a[i] * b[j];
                }
            }
        }
        return out;
    }

    /**
     * One Babai step: k = round((F*adj(f) [+ G*adj(g)]) /
     * (f*adj(f) [+ g*adj(g)])) in the FFT domain, computed from
     * per-polynomial scaled doubles with per-term exponent alignment.
     * The full projection used at the top level, rounded to an integer
     * with floor(x + 1/2) semantics (matching fxr_round). The intermediate
     * levels instead use the fxr-arithmetic quotient in
     * {@link #babaiStepFxr}, whose rounding errors track the reference.
     * Returns null on non-finite values.
     */
    private static java.math.BigInteger[] babaiStep(
            java.math.BigInteger[] bigF, java.math.BigInteger[] bigG,
            java.math.BigInteger[] f, java.math.BigInteger[] g, boolean full) {
        int n = f.length;
        int sf = Math.max(0, maxBits(f) - 110);
        int sg = full ? Math.max(0, maxBits(g) - 110) : 0;
        double[] fRe = new double[n], fIm = new double[n];
        double[] gRe = new double[n], gIm = new double[n];
        evalNegacyclic(toScaledDoubles(f, sf), fRe, fIm);
        if (full) {
            evalNegacyclic(toScaledDoubles(g, sg), gRe, gIm);
        }
        double[] df = new double[n], dg = new double[n];
        for (int idx = 0; idx < n; idx++) {
            df[idx] = fRe[idx] * fRe[idx] + fIm[idx] * fIm[idx];
            dg[idx] = gRe[idx] * gRe[idx] + gIm[idx] * gIm[idx];
        }
        int ed = Math.max(2 * sf, 2 * sg);
        int sF = Math.max(0, maxBits(bigF) - 110);
        int sG = full ? Math.max(0, maxBits(bigG) - 110) : 0;
        double[] f1Re = new double[n], f1Im = new double[n];
        double[] g1Re = new double[n], g1Im = new double[n];
        evalNegacyclic(toScaledDoubles(bigF, sF), f1Re, f1Im);
        if (full) {
            evalNegacyclic(toScaledDoubles(bigG, sG), g1Re, g1Im);
        }
        int en = Math.max(sF + sf, sG + sg);
        int shiftE = en - ed;
        double[] kRe = new double[n], kIm = new double[n];
        for (int idx = 0; idx < n; idx++) {
            double den = Math.scalb(df[idx], 2 * sf - ed);
            if (full) {
                den += Math.scalb(dg[idx], 2 * sg - ed);
            }
            if (den == 0.0 || !Double.isFinite(den)) {
                return null;
            }
            double aRe = f1Re[idx] * fRe[idx] + f1Im[idx] * fIm[idx];
            double aIm = f1Im[idx] * fRe[idx] - f1Re[idx] * fIm[idx];
            double numRe = Math.scalb(aRe, sF + sf - en);
            double numIm = Math.scalb(aIm, sF + sf - en);
            if (full) {
                double bRe = g1Re[idx] * gRe[idx] + g1Im[idx] * gIm[idx];
                double bIm = g1Im[idx] * gRe[idx] - g1Re[idx] * gIm[idx];
                numRe += Math.scalb(bRe, sG + sg - en);
                numIm += Math.scalb(bIm, sG + sg - en);
            }
            kRe[idx] = numRe / den;
            kIm[idx] = numIm / den;
        }
        double[] kd = interpNegacyclic(kRe, kIm);
        java.math.BigInteger[] k = new java.math.BigInteger[n];
        java.math.BigDecimal pow2 = new java.math.BigDecimal(
                java.math.BigInteger.ONE.shiftLeft(Math.max(0, shiftE)));
        java.math.BigDecimal half = new java.math.BigDecimal("0.5");
        for (int i = 0; i < n; i++) {
            if (!Double.isFinite(kd[i])) {
                return null;
            }
            java.math.BigDecimal v = new java.math.BigDecimal(kd[i]);
            if (shiftE > 0) {
                v = v.multiply(pow2);
            } else if (shiftE < 0) {
                v = v.divide(new java.math.BigDecimal(
                        java.math.BigInteger.ONE.shiftLeft(-shiftE)),
                        new java.math.MathContext(80,
                                java.math.RoundingMode.HALF_UP));
            }
            k[i] = v.add(half).setScale(0, java.math.RoundingMode.FLOOR).toBigInteger();
        }
        return k;
    }

    /** True iff every coefficient fits in {@code bits} signed bits. */
    private static boolean fitsBits(java.math.BigInteger[] a, int bits) {
        java.math.BigInteger bound = java.math.BigInteger.ONE.shiftLeft(bits - 1);
        java.math.BigInteger negBound = bound.negate();
        for (java.math.BigInteger x : a) {
            if (x.compareTo(negBound) < 0 || x.compareTo(bound) >= 0) {
                return false;
            }
        }
        return true;
    }

    // ---- fxr fixed-point arithmetic (go-fn-dsa kgen_fxr.go) ----------------
    // Values are signed 64-bit fixed point with 32 fractional bits, held in
    // a Java long (two's complement, wrapping exactly as Go uint64).

    /** fxr_mul: signed 64x64 product shifted right by 32 bits. */
    private static long fxrMul(long x, long y) {
        long xh = x >> 32;
        long xl = x & 0xffffffffL;
        long yh = y >> 32;
        long yl = y & 0xffffffffL;
        return (xh * yh << 32) + xh * yl + yh * xl + ((xl * yl) >>> 32);
    }

    /** fxr_sqr: product of x with itself shifted right by 32 bits. */
    private static long fxrSqr(long x) {
        return fxrMul(x, x);
    }

    /** fxr_div: division matching the reference bit-by-bit algorithm. */
    private static long fxrDiv(long x, long y) {
        long sx = x >>> 63;
        x = (x ^ -sx) + sx;
        long sy = y >>> 63;
        y = (y ^ -sy) + sy;
        long q = 0;
        long num = x >>> 31;
        for (int i = 63; i >= 33; i--) {
            long b = 1 - ((num - y) >>> 63);
            q |= b << i;
            num -= y & -b;
            num <<= 1;
            num |= (x >>> (i - 33)) & 1;
        }
        for (int i = 32; i >= 0; i--) {
            long b = 1 - ((num - y) >>> 63);
            q |= b << i;
            num -= y & -b;
            num <<= 1;
        }
        long b = 1 - ((num - y) >>> 63);
        q += b;
        sx ^= sy;
        q = (q ^ -sx) + sx;
        return q;
    }

    /** fxr_round: floor(x + 1/2) as a 32-bit int. */
    private static int fxrRound(long x) {
        x += 0x80000000L;
        return (int) (x >> 32);
    }

    /** fxr_div2e with e=1 (fxc_half). */
    private static long fxrHalf(long x) {
        x += 1;
        return x >> 1;
    }

    private static long fxcMulRe(long xr, long xi, long yr, long yi) {
        long z0 = fxrMul(xr, yr);
        long z1 = fxrMul(xi, yi);
        return z0 - z1;
    }

    private static long fxcMulIm(long xr, long xi, long yr, long yi) {
        long z0 = fxrMul(xr, yr);
        long z1 = fxrMul(xi, yi);
        long z2 = fxrMul(xr + xi, yr + yi);
        return z2 - (z0 + z1);
    }

    /** vect_FFT: real vector to FFT representation (fxr). */
    private static void vectFft(int logn, long[] f) {
        int hn = 1 << (logn - 1);
        int t = hn;
        for (int lm = 1; lm < logn; lm++) {
            int m = 1 << lm;
            int ht = t >> 1;
            int j0 = 0;
            int hm = m >> 1;
            for (int i = 0; i < hm; i++) {
                long sre = GM_TAB[((m + i) << 1)];
                long sim = GM_TAB[((m + i) << 1) + 1];
                for (int j = j0; j < j0 + ht; j++) {
                    long xre = f[j];
                    long xim = f[j + hn];
                    long yre = f[j + ht];
                    long yim = f[j + ht + hn];
                    long nre = fxcMulRe(sre, sim, yre, yim);
                    long nim = fxcMulIm(sre, sim, yre, yim);
                    yre = nre;
                    yim = nim;
                    f[j] = xre + yre;
                    f[j + hn] = xim + yim;
                    f[j + ht] = xre - yre;
                    f[j + ht + hn] = xim - yim;
                }
                j0 += t;
            }
            t = ht;
        }
    }

    /** vect_iFFT: FFT representation back to a real vector (fxr). */
    private static void vectIfft(int logn, long[] f) {
        int hn = 1 << (logn - 1);
        int ht = 1;
        for (int lm = logn - 1; lm > 0; lm--) {
            int m = 1 << lm;
            int t = ht << 1;
            int j0 = 0;
            int hm = m >> 1;
            for (int i = 0; i < hm; i++) {
                long sre = GM_TAB[((m + i) << 1)];
                long sim = -GM_TAB[((m + i) << 1) + 1];
                for (int j = j0; j < j0 + ht; j++) {
                    long xre = f[j];
                    long xim = f[j + hn];
                    long yre = f[j + ht];
                    long yim = f[j + ht + hn];
                    long z1re = fxrHalf(xre + yre);
                    long z1im = fxrHalf(xim + yim);
                    f[j] = z1re;
                    f[j + hn] = z1im;
                    long z2re = fxrHalf(xre - yre);
                    long z2im = fxrHalf(xim - yim);
                    f[j + ht] = fxcMulRe(sre, sim, z2re, z2im);
                    f[j + ht + hn] = fxcMulIm(sre, sim, z2re, z2im);
                }
                j0 += t;
            }
            ht = t;
        }
    }

    /** vect_mul_fft: pointwise complex multiply (fxr). */
    private static void vectMulFft(int logn, long[] a, long[] b) {
        int hn = 1 << (logn - 1);
        for (int i = 0; i < hn; i++) {
            long re = fxcMulRe(a[i], a[i + hn], b[i], b[i + hn]);
            long im = fxcMulIm(a[i], a[i + hn], b[i], b[i + hn]);
            a[i] = re;
            a[i + hn] = im;
        }
    }

    /** vect_inv_mul2e_fft: a <- 2^e * adj(a) / (a*adj(a)) (fxr). */
    private static void vectInvMul2eFft(int logn, long[] a, int e) {
        int hn = 1 << (logn - 1);
        for (int i = 0; i < hn; i++) {
            long re = a[i];
            long im = -a[i + hn];
            long z = fxrSqr(re) + fxrSqr(im);
            a[i] = fxrDiv(re << e, z);
            a[i + hn] = fxrDiv(im << e, z);
        }
    }

    /** 31-bit limb j of a coefficient (two's complement chunks). */
    private static int limb31(java.math.BigInteger x, int j) {
        return x.shiftRight(31 * j).and(java.math.BigInteger.valueOf(0x7fffffffL)).intValue();
    }

    /**
     * poly_big_to_fixed over BigInteger coefficients, limb-exact: reads the
     * three 31-bit limbs around the shift point of the slice
     * [limbOff, limbOff+flen) (sign-extended beyond the slice) and assembles
     * the 64-bit fxr approximation of coeff / 2^sc, keeping 32 fractional
     * bits below the shift.
     */
    private static long[] polyBigToFixed(
            java.math.BigInteger[] coeffs, int limbOff, int flen, int sc) {
        int n = coeffs.length;
        long[] out = new long[n];
        if (flen <= 0) {
            return out;
        }
        int sch = sc / 31;
        int scl = sc % 31;
        int z = (scl - 1) >>> 31;
        if (z != 0) {
            sch -= 1;
            scl |= 31 & -z;
        }
        int t0 = sch - 1;
        int t1 = sch;
        int t2 = sch + 1;
        int mask0 = -((flen - sch) >>> 31);
        int mask1 = -((flen - sch - 1) >>> 31);
        int mask2 = -((flen - sch - 2) >>> 31);
        java.math.BigInteger bigMask = java.math.BigInteger.valueOf(0x7fffffffL);
        for (int i = 0; i < n; i++) {
            java.math.BigInteger v = coeffs[i].shiftRight(31 * limbOff);
            int w0 = 0;
            int w1 = 0;
            int w2 = 0;
            int topLimb = 0;
            for (int j = 0; j < flen; j++) {
                int w = v.and(bigMask).intValue();
                v = v.shiftRight(31);
                topLimb = w;
                if (j == t0) {
                    w0 |= w;
                } else if (j == t1) {
                    w1 |= w;
                } else if (j == t2) {
                    w2 |= w;
                }
            }
            int ws = (-(topLimb >>> 30)) >>> 1;
            w0 |= ws & mask0;
            w1 |= ws & mask1;
            w2 |= ws & mask2;
            w2 |= (w2 & 0x40000000) << 1;
            int xl = (w0 >>> (scl - 1)) | (w1 << (32 - scl));
            int xh = (w1 >>> scl) | (w2 << (31 - scl));
            out[i] = (xl & 0xffffffffL) | ((xh & 0xffffffffL) << 32);
        }
        return out;
    }

    /** poly_max_bitlength over limbs [limbOff, limbOff+flen) of f. */
    private static int polyMaxBitlength(java.math.BigInteger[] f, int limbOff, int flen) {
        if (flen == 0) {
            return 0;
        }
        int t = 0;
        int tk = 0;
        for (int i = 0; i < f.length; i++) {
            int m = -((limb31(f[i], limbOff + flen - 1) >>> 30)) & 0x7fffffff;
            int c = 0;
            int ck = 0;
            for (int j = 0; j < flen; j++) {
                int w = limb31(f[i], limbOff + j) ^ m;
                int nz = ((w - 1) >>> 31) - 1;
                c ^= nz & (c ^ w);
                ck ^= nz & (ck ^ j);
            }
            int rr = ((tk - ck) | (((tk ^ ck) - 1) & (t - c))) >> 31;
            t ^= rr & (t ^ c);
            tk ^= rr & (tk ^ ck);
        }
        return 31 * tk + 32 - Integer.numberOfLeadingZeros(t);
    }

    /**
     * Reference intermediate level (solve_NTRU_intermediate): repeatedly
     * subtract k*(f,g) with k = round(F/f), following the prescribed
     * scale schedule (scale_FG starts at llen*31, target
     * (slen-rlen)*31, decremented by 9 per iteration for logn_top=9).
     * After each decrement of the limb count FGlen (while
     * 31*(FGlen-slen) > scale_FG-scale_fg+30), F must fit in
     * 31*FGlen signed bits (the reference's top-limb sign-extension
     * check); otherwise the level fails and null is returned.
     */
    private static java.math.BigInteger[][] goIntermediate(
            java.math.BigInteger[] f1, java.math.BigInteger[] g1,
            java.math.BigInteger[] f, java.math.BigInteger[] g, int depth) {
        int slen = MAX_BL_SMALL[depth];
        int llen = MAX_BL_LARGE[depth];
        int rlen = Math.min(WORD_WIN[depth], slen);
        int scaleFg = (slen - rlen) * 31;
        int scaleFG = llen * 31;
        int fgLen = llen;
        java.math.BigInteger[] bigF = f1;
        java.math.BigInteger[] bigG = g1;
        int n = f.length;
        int logn = 0;
        while ((1 << logn) < n) {
            logn++;
        }
        int blen = slen - rlen;
        int scaleX = polyMaxBitlength(f, blen, rlen);
        int scaleT = 15 - logn;
        int tbm = (scaleX - scaleT) >> 31;
        scaleT ^= (scaleT ^ scaleX) & tbm;
        int scdiff = scaleX - scaleT;
        long[] rt3 = polyBigToFixed(f, blen, rlen, scdiff);
        vectFft(logn, rt3);
        vectInvMul2eFft(logn, rt3, scaleT);
        while (true) {
            int sch = scaleFG / 31;
            int toff = scaleFG - 31 * sch;
            int flen = fgLen - sch;
            long[] rt1 = (flen <= 0)
                    ? new long[n]
                    : polyBigToFixed(bigF, sch, flen, scaleX + toff);
            vectFft(logn, rt1);
            vectMulFft(logn, rt1, rt3);
            vectIfft(logn, rt1);
            int scaleK = scaleFG - scaleFg;
            java.math.BigInteger[] k = new java.math.BigInteger[n];
            for (int i = 0; i < n; i++) {
                k[i] = java.math.BigInteger.valueOf(fxrRound(rt1[i])).shiftLeft(scaleK);
            }
            bigF = subNegacyclic(bigF, convNegacyclic(k, f));
            bigG = subNegacyclic(bigG, convNegacyclic(k, g));
            if (scaleFG <= scaleFg) {
                break;
            }
            if (scaleFG <= scaleFg + 9) {
                scaleFG = scaleFg;
            } else {
                scaleFG -= 9;
            }
            while (fgLen > slen && 31 * (fgLen - slen) > scaleFG - scaleFg + 30) {
                fgLen--;
                if (!fitsBits(bigF, 31 * fgLen)) {
                    return null;
                }
            }
        }
        return new java.math.BigInteger[][] {bigF, bigG};
    }

    private static double[] toScaledDoubles(java.math.BigInteger[] a, int shift) {
        double[] out = new double[a.length];
        for (int i = 0; i < a.length; i++) {
            out[i] = (shift == 0)
                    ? a[i].doubleValue()
                    : a[i].shiftRight(shift).doubleValue();
        }
        return out;
    }

    /** Evaluates a at roots exp(-pi*i*(2k+1)/n) via a 2n-point FFT. */
    private static void evalNegacyclic(double[] a, double[] outRe, double[] outIm) {
        int n = a.length;
        double[] re = new double[2 * n];
        double[] im = new double[2 * n];
        System.arraycopy(a, 0, re, 0, n);
        fft1024(re, im, false);
        for (int k = 0; k < n; k++) {
            outRe[k] = re[2 * k + 1];
            outIm[k] = im[2 * k + 1];
        }
    }

    /** Inverse of evalNegacyclic for real results. */
    private static double[] interpNegacyclic(double[] vRe, double[] vIm) {
        int n = vRe.length;
        double[] re = new double[2 * n];
        double[] im = new double[2 * n];
        for (int k = 0; k < n; k++) {
            re[2 * k + 1] = vRe[k];
            im[2 * k + 1] = vIm[k];
        }
        fft1024(re, im, true);
        double[] out = new double[n];
        for (int i = 0; i < n; i++) {
            out[i] = re[i] / n;
        }
        return out;
    }
}
