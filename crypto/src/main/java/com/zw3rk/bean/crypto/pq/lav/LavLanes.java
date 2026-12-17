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
package com.zw3rk.bean.crypto.pq.lav;

import java.util.Arrays;

/**
 * LANES commitments and linear-relation proofs, ported from gouroboros
 * {@code internal/lav/internal/core/lanes.go}, {@code ring_hat.go} and
 * {@code lanes_membership.go}. With the Lav128FS profile, the inner
 * verifier challenges (see {@link LavFs}) are derived from the transcript
 * instead of being carried in the proof.
 */
final class LavLanes {
    private LavLanes() {
    }

    static final int LANES_NORM_BOUND = 403616040;

    static final class Params {
        final long[][][] b0 = new long[7][22][];
        final long[][][] b = new long[9][22][];

        Params() {
            for (int i = 0; i < 7; i++) {
                for (int j = 0; j < 22; j++) {
                    b0[i][j] = new long[128];
                }
            }
            for (int i = 0; i < 9; i++) {
                for (int j = 0; j < 22; j++) {
                    b[i][j] = new long[128];
                }
            }
        }
    }

    static final class Commitment {
        final long[][] t0 = new long[7][];
        final long[][] t = new long[6][];

        Commitment() {
            for (int i = 0; i < 7; i++) {
                t0[i] = new long[128];
            }
            for (int i = 0; i < 6; i++) {
                t[i] = new long[128];
            }
        }
    }

    static final class Proof {
        final long[][] tn = new long[3][];
        final long[][] w = new long[7][];
        final long[] h = new long[128];
        byte[] seed = new byte[32];
        final short[][] z = new short[22][];

        Proof() {
            for (int i = 0; i < 3; i++) {
                tn[i] = new long[128];
            }
            for (int i = 0; i < 7; i++) {
                w[i] = new long[128];
            }
            for (int i = 0; i < 22; i++) {
                z[i] = new short[128];
            }
        }
    }

    static void lanesGenerate(Params pp, LavPrg rng) {
        long[] one = new long[128];
        for (int i = 0; i < 128; i += 4) {
            one[i] = 21302177;
        }
        for (int i = 0; i < 7; i++) {
            pp.b0[i][i] = one.clone();
            long[][] rest = Arrays.copyOfRange(pp.b0[i], 7, 22);
            LavPrg.sampleHatPolys(rest, rng);
        }
        for (int i = 0; i < 9; i++) {
            pp.b[i][7 + i] = one.clone();
            long[][] rest = Arrays.copyOfRange(pp.b[i], 16, 22);
            LavPrg.sampleHatPolys(rest, rng);
        }
    }

    static long canonicalHat(long x) {
        return x + ((x >> 63) & LavRing.QHAT);
    }

    static long[] shortNTT(short[] s) {
        long[] h = new long[128];
        for (int j = 0; j < 128; j++) {
            h[j] = canonicalHat(s[j]);
        }
        LavRing.hatNTT(h);
        return h;
    }

    static void lanesCommit(Commitment pub, short[][] sec, Params pp, long[] m, LavPrg rng) {
        long[][] r = new long[22][];
        for (int i = 0; i < 22; i++) {
            LavGaussian.sampleS1(sec[i], rng);
            r[i] = shortNTT(sec[i]);
        }
        for (int i = 0; i < 7; i++) {
            pub.t0[i] = hatB0(pp.b0[i], r, i);
        }
        for (int i = 0; i < 6; i++) {
            long[] row = hatB(pp.b[i], r, i);
            for (int j = 0; j < 32; j++) {
                row[4 * j] += LavRing.hatConvert(canonicalHat(m[32 * i + j]));
            }
            hatReduce(row);
            pub.t[i] = row;
        }
    }

    static final class LinearCombination {
        long[] phi;
        long uGamma;
    }

    static LinearCombination linearCombination(long[][] a, long[] u, long[] gamma) {
        long[] phi = new long[192];
        long uGamma = 0;
        for (int j = 0; j < 64; j++) {
            long g = gamma[j];
            for (int i = 0; i < 192; i++) {
                long v = a[j][i];
                phi[i] = LavRing.hatReduceCoeff(phi[i] + LavRing.hatProduct(canonicalHat(v), g));
            }
            uGamma = LavRing.hatReduceCoeff(uGamma + LavRing.hatProduct(canonicalHat(u[j]), g));
        }
        for (int i = 0; i < 192; i++) {
            phi[i] = LavRing.hatConvert(32 * phi[i]);
        }
        LinearCombination out = new LinearCombination();
        out.phi = phi;
        out.uGamma = LavRing.hatConvert(uGamma);
        return out;
    }

    static long[] addLinearForm(long[] accIn, long[] phi, long[][] values) {
        long[] acc = accIn.clone();
        for (int i = 0; i < 6; i++) {
            for (int j = 0; j < 128; j++) {
                acc[j] += LavRing.hatProduct(phi[32 * i + j / 4], values[i][j]);
            }
        }
        hatReduce(acc);
        return acc;
    }

    static long[][] applyB(Params pp, long[][] x) {
        long[][] values = new long[6][];
        for (int i = 0; i < 6; i++) {
            values[i] = hatB(pp.b[i], x, i);
        }
        return values;
    }

    static long responseNorm2(short[][] z) {
        long sum = 0;
        for (short[] poly : z) {
            for (short coeff : poly) {
                long x = coeff;
                sum += x * x;
            }
        }
        return sum;
    }

    static boolean lanesProve(Proof pi, Params pp, long[][] a, long[] u, short[][] sec,
            long[] m, LavPrg rng, byte[] base) {
        long[] g = new long[128];
        // sampleHat on g[1:] in Go samples indices 1..127 (g[0] stays 0).
        long[] gTail = new long[127];
        LavPrg.sampleHat(gTail, rng);
        System.arraycopy(gTail, 0, g, 1, 127);
        LavRing.hatNTT(g);
        long[][] r = new long[22][];
        long[][] yNTT = new long[22][];
        short[][] y = new short[22][];
        for (int i = 0; i < 22; i++) {
            r[i] = shortNTT(sec[i]);
            y[i] = new short[128];
        }
        long[] commitG = hatB(pp.b[6], r, 6);
        pi.tn[0] = hatAdd(commitG, g);
        for (int i = 0; i < 22; i++) {
            LavGaussian.sampleS2(y[i], rng);
            yNTT[i] = shortNTT(y[i]);
        }
        for (int i = 0; i < 7; i++) {
            pi.w[i] = hatB0(pp.b0[i], yNTT, i);
        }
        long[][] by = applyB(pp, yNTT);
        long[][] alpha = new long[6][];
        for (int i = 0; i < 6; i++) {
            alpha[i] = new long[128];
        }
        long[] gamma = new long[64];
        byte[] first = LavFs.fsFirstRound(base, pi.tn[0], pi.w, Arrays.copyOf(alpha, 4), gamma);
        long[] v = new long[128];
        proveMembership(pi, v, pp, m, r, yNTT, by, alpha);
        LinearCombination lc = linearCombination(a, u, gamma);
        long[] phi = lc.phi;
        long uGamma = lc.uGamma;
        System.arraycopy(g, 0, pi.h, 0, 128);
        for (int j = 0; j < 32; j++) {
            long acc = pi.h[j * 4] + LavRing.QHAT - uGamma;
            for (int i = 0; i < 6; i++) {
                int k = i * 32 + j;
                acc += LavRing.hatProduct(phi[k], LavRing.hatConvert(canonicalHat(m[k])));
            }
            pi.h[4 * j] = LavRing.hatReduceCoeff(acc);
        }
        long[] vPrime = addLinearForm(hatB(pp.b[6], yNTT, 6), phi, by);
        pi.seed = LavFs.fsLastRound(first, pi.tn, pi.h, v, vPrime);
        short[] c = LavFs.fsChallenge(pi.seed);
        for (int i = 0; i < 22; i++) {
            pi.z[i] = shortMul(c, sec[i]);
            for (int j = 0; j < 128; j++) {
                pi.z[i][j] = (short) (pi.z[i][j] + y[i][j]);
            }
        }
        return responseNorm2(pi.z) < LANES_NORM_BOUND;
    }

    static boolean lanesVerify(Params pp, long[][] a, long[] u, Commitment com, Proof pi,
            byte[] base) {
        if (responseNorm2(pi.z) >= LANES_NORM_BOUND) {
            return false;
        }
        long[][] z = new long[22][];
        for (int i = 0; i < 22; i++) {
            z[i] = shortNTT(pi.z[i]);
        }
        short[] c = LavFs.fsChallenge(pi.seed);
        long[] cNTT = shortNTT(c);
        long[][] w = new long[7][];
        for (int i = 0; i < 7; i++) {
            long[] bz = hatB0(pp.b0[i], z, i);
            long[] ct = hatMul(cNTT, com.t0[i]);
            w[i] = hatSub(bz, ct);
        }
        long[][] alpha = new long[6][];
        for (int i = 0; i < 6; i++) {
            alpha[i] = new long[128];
        }
        long[] gamma = new long[64];
        byte[] first = LavFs.fsFirstRound(base, pi.tn[0], w, Arrays.copyOf(alpha, 4), gamma);
        long[][] bz = applyB(pp, z);
        long[] v = openMembership(pi, pp, com, cNTT, z, bz, alpha);
        long[] h = pi.h.clone();
        LavRing.hatINTT(h);
        if (h[0] != 0) {
            return false;
        }
        LinearCombination lc = linearCombination(a, u, gamma);
        long[] phi = lc.phi;
        long uGamma = lc.uGamma;
        long[] tau = new long[128];
        for (int j = 0; j < 128; j += 4) {
            tau[j] = LavRing.QHAT - uGamma;
        }
        tau = addLinearForm(tau, phi, com.t);
        long[] lhs = addLinearForm(hatB(pp.b[6], z, 6), phi, bz);
        long[] rhs = hatAdd(tau, pi.tn[0]);
        rhs = hatSub(rhs, pi.h);
        rhs = hatMul(cNTT, rhs);
        long[] vPrime = hatSub(lhs, rhs);
        return Arrays.equals(LavFs.fsLastRound(first, pi.tn, pi.h, v, vPrime), pi.seed);
    }

    // ---- hat ring operations (ring_hat.go) -----------------------------------

    static long[] hatMul(long[] a, long[] b) {
        long[] out = new long[128];
        for (int k = 0; k < 32; k++) {
            long[] coeff = new long[7];
            for (int i = 0; i < 4; i++) {
                for (int j = 0; j < 4; j++) {
                    coeff[i + j] += LavRing.hatProduct(a[4 * k + i], b[4 * k + j]);
                }
            }
            for (int i = 0; i < 3; i++) {
                long hi = LavRing.mulConst(coeff[4 + i], LavRing.HATROOTS[16 + k / 2], LavRing.QHAT);
                if (k % 2 == 0) {
                    coeff[i] += hi;
                } else {
                    coeff[i] -= hi;
                }
            }
            for (int i = 0; i < 4; i++) {
                out[4 * k + i] = LavRing.hatReduceCoeff(coeff[i]);
            }
        }
        return out;
    }

    static void hatReduce(long[] a) {
        for (int i = 0; i < a.length; i++) {
            a[i] = LavRing.hatReduceCoeff(a[i]);
        }
    }

    static long[] hatAdd(long[] a, long[] b) {
        long[] out = new long[128];
        for (int i = 0; i < 128; i++) {
            out[i] = LavRing.hatReduceCoeff(a[i] + b[i]);
        }
        return out;
    }

    static long[] hatSub(long[] a, long[] b) {
        long[] out = new long[128];
        for (int i = 0; i < 128; i++) {
            out[i] = LavRing.hatReduceCoeff(a[i] - b[i]);
        }
        return out;
    }

    static long[] hatRow(long[][] row, long[][] x, int index, int start) {
        long[] out = x[index].clone();
        for (int i = start; i < 22; i++) {
            long[] t = hatMul(row[i], x[i]);
            for (int j = 0; j < 128; j++) {
                out[j] += t[j];
            }
        }
        hatReduce(out);
        return out;
    }

    static long[] hatB0(long[][] row, long[][] x, int index) {
        return hatRow(row, x, index, 7);
    }

    static long[] hatB(long[][] row, long[][] x, int index) {
        return hatRow(row, x, 7 + index, 16);
    }

    /** Multiplies in Z/(2^16)[X]/(X^128+1) with int16 wraparound, as Go. */
    static short[] shortMul(short[] a, short[] b) {
        short[] coeff = new short[256];
        for (int i = 0; i < 128; i++) {
            for (int j = 0; j < 128; j++) {
                coeff[i + j] = (short) (coeff[i + j] + a[i] * b[j]);
            }
        }
        short[] out = new short[128];
        for (int i = 0; i < 128; i++) {
            out[i] = (short) (coeff[i] - coeff[128 + i]);
        }
        return out;
    }

    // ---- membership (lanes_membership.go) --------------------------------------

    static void proveMembership(Proof pi, long[] vOut, Params pp, long[] m, long[][] r,
            long[][] y, long[][] by, long[][] alpha) {
        long[] t1 = hatB(pp.b[7], r, 7);
        long[] t2 = hatB(pp.b[8], r, 8);
        long[] v = hatB(pp.b[7], y, 7);
        for (int i = 2; i < 6; i++) {
            long[] ab = hatMul(alpha[i - 2], by[i]);
            long[] abb = hatMul(ab, by[i]);
            long[] abbb = hatMul(abb, by[i]);
            for (int j = 0; j < 128; j++) {
                long s = m[32 * i + j / 4];
                t1[j] += 3 * LavRing.QHAT - 3 * s * abb[j];
                t2[j] += LavRing.QHAT + (3 * s * s - 1) * ab[j];
                v[j] += abbb[j];
            }
        }
        long[] b8y = hatB(pp.b[8], y, 8);
        pi.tn[1] = hatAdd(t1, b8y);
        hatReduce(t2);
        hatReduce(v);
        pi.tn[2] = t2;
        System.arraycopy(v, 0, vOut, 0, 128);
    }

    static long[] openMembership(Proof pi, Params pp, Commitment com, long[] c, long[][] z,
            long[][] bz, long[][] alpha) {
        long[] f = hatB(pp.b[8], z, 8);
        long[] ct = hatMul(c, pi.tn[2]);
        f = hatSub(f, ct);
        long[] sum = hatMul(c, f);
        for (int i = 2; i < 6; i++) {
            ct = hatMul(c, com.t[i]);
            f = hatSub(bz[i], ct);
            long[] plus = hatAdd(f, c);
            long[] minus = hatSub(f, c);
            long[] term = hatMul(f, plus);
            term = hatMul(term, minus);
            term = hatMul(alpha[i - 2], term);
            sum = hatAdd(sum, term);
        }
        f = hatB(pp.b[7], z, 7);
        ct = hatMul(c, pi.tn[1]);
        sum = hatAdd(sum, f);
        return hatSub(sum, ct);
    }
}
