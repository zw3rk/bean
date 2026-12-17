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

/**
 * FN-DSA-512 signing following go-fn-dsa (public domain): FFT-domain
 * Gram/LDL decomposition of the trapdoor basis [[g,-f],[G,-F]] and
 * recursive Gaussian sampling (ffsamp) over IEEE doubles, with the
 * reference's SHAKE256-driven sampler. Polynomial operands live in one
 * workspace array addressed by offsets, mirroring the reference slice
 * layout (including the capacity-extending reslices, made explicit here).
 */
final class FnSign {
    private FnSign() {
    }

    // go-fn-dsa fgm table: for index p, angle = rev10(p)*pi/1024, i.e.
    // FGM[2p] = cos(rev10(p)*pi/1024), FGM[2p+1] = sin(rev10(p)*pi/1024),
    // with p=0 unused (0,0) and p=1 giving (-0,1). The butterfly loops
    // below index this bit-reversed table exactly as the reference does.
    private static final double[] FGM = new double[2048];

    static {
        for (int p = 0; p < 1024; p++) {
            int rev = 0;
            for (int b = 0; b < 10; b++) {
                rev = (rev << 1) | ((p >>> b) & 1);
            }
            double ang = rev * Math.PI / 1024.0;
            FGM[2 * p] = Math.cos(ang);
            FGM[2 * p + 1] = Math.sin(ang);
        }
        FGM[0] = 0.0;
        FGM[1] = 0.0;
        FGM[2] = -0.0;
        FGM[3] = 1.0;
    }

    private static final double INV_Q = Math.scalb(6004310871091074.0, -66);

    private static double f64mk(long i, int e) {
        return Math.scalb((double) i, e);
    }

    private static int rint(double x) {
        return (int) Math.rint(x);
    }

    // ---- complex helpers (packed re/im pairs in local vars) ----------------

    private static void fft(int logn, double[] f, int fo) {
        int n = 1 << logn;
        int hn = n >> 1;
        int t = hn;
        for (int lm = 1; lm < logn; lm++) {
            int m = 1 << lm;
            int hm = m >> 1;
            int ht = t >> 1;
            int j0 = 0;
            for (int i = 0; i < hm; i++) {
                double sRe = FGM[((m + i) << 1)];
                double sIm = FGM[((m + i) << 1) + 1];
                for (int j = 0; j < ht; j++) {
                    int j1 = j0 + j;
                    int j2 = j1 + ht;
                    double xRe = f[fo + j1];
                    double xIm = f[fo + j1 + hn];
                    double yRe = f[fo + j2];
                    double yIm = f[fo + j2 + hn];
                    double zRe = yRe * sRe - yIm * sIm;
                    double zIm = yIm * sRe + yRe * sIm;
                    f[fo + j1] = xRe + zRe;
                    f[fo + j1 + hn] = xIm + zIm;
                    f[fo + j2] = xRe - zRe;
                    f[fo + j2 + hn] = xIm - zIm;
                }
                j0 += t;
            }
            t = ht;
        }
    }

    private static void ifft(int logn, double[] f, int fo) {
        int n = 1 << logn;
        int hn = n >> 1;
        int t = 1;
        for (int lm = 1; lm < logn; lm++) {
            int hm = 1 << (logn - lm);
            int dt = t << 1;
            int j0 = 0;
            for (int i = 0; i < (hm >> 1); i++) {
                double sRe = FGM[((hm + i) << 1)];
                double sIm = FGM[((hm + i) << 1) + 1];
                for (int j = 0; j < t; j++) {
                    int j1 = j0 + j;
                    int j2 = j1 + t;
                    double xRe = f[fo + j1];
                    double xIm = f[fo + j1 + hn];
                    double yRe = f[fo + j2];
                    double yIm = f[fo + j2 + hn];
                    f[fo + j1] = xRe + yRe;
                    f[fo + j1 + hn] = xIm + yIm;
                    double tRe = xRe - yRe;
                    double tIm = xIm - yIm;
                    // mulconj(t, s)
                    f[fo + j2] = tRe * sRe + tIm * sIm;
                    f[fo + j2 + hn] = tIm * sRe - tRe * sIm;
                }
                j0 += dt;
            }
            t = dt;
        }
        if (logn > 1) {
            double scale = Math.scalb(1.0, -(logn - 1));
            for (int i = 0; i < n; i++) {
                f[fo + i] *= scale;
            }
        }
    }

    private static void setSmall(int logn, double[] d, int doff, int[] f) {
        int n = 1 << logn;
        for (int i = 0; i < n; i++) {
            d[doff + i] = f[i];
        }
    }

    private static void add(int logn, double[] a, int ao, double[] b, int bo) {
        int n = 1 << logn;
        for (int i = 0; i < n; i++) {
            a[ao + i] += b[bo + i];
        }
    }

    private static void sub(int logn, double[] a, int ao, double[] b, int bo) {
        int n = 1 << logn;
        for (int i = 0; i < n; i++) {
            a[ao + i] -= b[bo + i];
        }
    }

    private static void neg(int logn, double[] a, int ao) {
        int n = 1 << logn;
        for (int i = 0; i < n; i++) {
            a[ao + i] = -a[ao + i];
        }
    }

    private static void mulConst(int logn, double[] a, int ao, double x) {
        int n = 1 << logn;
        for (int i = 0; i < n; i++) {
            a[ao + i] *= x;
        }
    }

    private static void mulFft(int logn, double[] a, int ao, double[] b, int bo) {
        int hn = 1 << (logn - 1);
        for (int i = 0; i < hn; i++) {
            double xRe = a[ao + i];
            double xIm = a[ao + i + hn];
            double yRe = b[bo + i];
            double yIm = b[bo + i + hn];
            a[ao + i] = xRe * yRe - xIm * yIm;
            a[ao + i + hn] = xIm * yRe + xRe * yIm;
        }
    }

    private static void ldlFft(int logn, double[] g00, int o00, double[] g01, int o01,
            double[] g11, int o11) {
        int hn = 1 << (logn - 1);
        for (int i = 0; i < hn; i++) {
            double g00Re = g00[o00 + i];
            double g01Re = g01[o01 + i];
            double g01Im = g01[o01 + i + hn];
            double g11Re = g11[o11 + i];
            double inv = 1.0 / g00Re;
            double muRe = g01Re * inv;
            double muIm = g01Im * inv;
            double zoRe = muRe * g01Re + muIm * g01Im;
            g11[o11 + i] = g11Re - zoRe;
            g01[o01 + i] = muRe;
            g01[o01 + i + hn] = -muIm;
        }
    }

    private static void splitFft(int logn, double[] f0, int o0, double[] f1, int o1,
            double[] f, int fo) {
        int hn = 1 << (logn - 1);
        int qn = hn >> 1;
        if (logn == 1) {
            f0[o0] = f[fo];
            f1[o1] = f[fo + hn];
            return;
        }
        for (int i = 0; i < qn; i++) {
            double aRe = f[fo + (i << 1)];
            double aIm = f[fo + (i << 1) + hn];
            double bRe = f[fo + (i << 1) + 1];
            double bIm = f[fo + (i << 1) + 1 + hn];
            double tRe = aRe + bRe;
            double tIm = aIm + bIm;
            f0[o0 + i] = tRe * 0.5;
            f0[o0 + i + qn] = tIm * 0.5;
            tRe = aRe - bRe;
            tIm = aIm - bIm;
            double sRe = FGM[((i + hn) << 1)];
            double sIm = FGM[((i + hn) << 1) + 1];
            double uRe = tRe * sRe + tIm * sIm;
            double uIm = tIm * sRe - tRe * sIm;
            f1[o1 + i] = uRe * 0.5;
            f1[o1 + i + qn] = uIm * 0.5;
        }
    }

    private static void splitSelfadjFft(int logn, double[] f0, int o0, double[] f1, int o1,
            double[] f, int fo) {
        int hn = 1 << (logn - 1);
        int qn = hn >> 1;
        if (logn == 1) {
            f0[o0] = f[fo];
            f1[o1] = 0.0;
            return;
        }
        for (int i = 0; i < qn; i++) {
            double aRe = f[fo + (i << 1)];
            double bRe = f[fo + (i << 1) + 1];
            double tRe = aRe + bRe;
            f0[o0 + i] = tRe * 0.5;
            f0[o0 + i + qn] = 0.0;
            tRe = (aRe - bRe) * 0.5;
            f1[o1 + i] = tRe * FGM[((i + hn) << 1)];
            f1[o1 + i + qn] = tRe * (-FGM[((i + hn) << 1) + 1]);
        }
    }

    private static void mergeFft(int logn, double[] f, int fo, double[] f0, int o0,
            double[] f1, int o1) {
        int hn = 1 << (logn - 1);
        int qn = hn >> 1;
        if (logn == 1) {
            f[fo] = f0[o0];
            f[fo + hn] = f1[o1];
            return;
        }
        for (int i = 0; i < qn; i++) {
            double aRe = f0[o0 + i];
            double aIm = f0[o0 + i + qn];
            double bRe = f1[o1 + i];
            double bIm = f1[o1 + i + qn];
            double sRe = FGM[((i + hn) << 1)];
            double sIm = FGM[((i + hn) << 1) + 1];
            double cRe = bRe * sRe - bIm * sIm;
            double cIm = bIm * sRe + bRe * sIm;
            f[fo + (i << 1)] = aRe + cRe;
            f[fo + (i << 1) + hn] = aIm + cIm;
            f[fo + (i << 1) + 1] = aRe - cRe;
            f[fo + (i << 1) + 1 + hn] = aIm - cIm;
        }
    }

    private static void gramFft(int logn, double[] b00, int o00, double[] b01, int o01,
            double[] b10, int o10, double[] b11, int o11) {
        int hn = 1 << (logn - 1);
        for (int i = 0; i < hn; i++) {
            double r00 = b00[o00 + i];
            double i00 = b00[o00 + i + hn];
            double r01 = b01[o01 + i];
            double i01 = b01[o01 + i + hn];
            double r10 = b10[o10 + i];
            double i10 = b10[o10 + i + hn];
            double r11 = b11[o11 + i];
            double i11 = b11[o11 + i + hn];
            double g00Re = (r00 * r00 + i00 * i00) + (r01 * r01 + i01 * i01);
            double uRe = r00 * r10 + i00 * i10;
            double uIm = i00 * r10 - r00 * i10;
            double vRe = r01 * r11 + i01 * i11;
            double vIm = i01 * r11 - r01 * i11;
            double g11Re = (r10 * r10 + i10 * i10) + (r11 * r11 + i11 * i11);
            b00[o00 + i] = g00Re;
            b00[o00 + i + hn] = 0.0;
            b01[o01 + i] = uRe + vRe;
            b01[o01 + i + hn] = uIm + vIm;
            b10[o10 + i] = g11Re;
            b10[o10 + i + hn] = 0.0;
        }
    }

    private static void applyBasis(int logn, double[] t0, int o0, double[] t1, int o1,
            double[] b01, int ob01, double[] b11, int ob11, int[] hm) {
        int n = 1 << logn;
        for (int i = 0; i < n; i++) {
            t0[o0 + i] = hm[i];
        }
        fft(logn, t0, o0);
        System.arraycopy(t0, o0, t1, o1, n);
        mulFft(logn, t1, o1, b01, ob01);
        mulConst(logn, t1, o1, -INV_Q);
        mulFft(logn, t0, o0, b11, ob11);
        mulConst(logn, t0, o0, INV_Q);
    }

    // ---- sampler ------------------------------------------------------------

    private static final double INV_2SQR_SIGMA0 = f64mk(5435486223186882L, -55);
    private static final double INV_SIGMA_9 = f64mk(6956347512113097L, -60);
    private static final double SIGMA_MIN_9 = f64mk(5754851361258101L, -52);
    private static final double LOG2 = f64mk(6243314768165359L, -53);
    private static final double INV_LOG2 = f64mk(6497320848556798L, -52);

    private static final int[] GAUSSIAN0_RCDT = {
        1375468055, 6936092, 9176346,
        711562636, 1023934, 15582455,
        289335016, 4826132, 14746371,
        90749601, 12313548, 10843417,
        21676598, 5732767, 9419414,
        3908963, 11171514, 6206010,
        529006, 11146683, 11891888,
        53503, 15610582, 11661180,
        4032, 7095613, 11671091,
        225, 16701698, 407118,
        9, 6787688, 1638204,
        0, 4870085, 8687822,
        0, 111406, 13946073,
        0, 1887, 12017202,
        0, 23, 11452285,
        0, 0, 3689579,
        0, 0, 25354,
        0, 0, 129
    };

    private static final long[] EXPM_COEFFS = {
        0x00000004741183A3L,
        0x00000036548CFC06L,
        0x0000024FDCBF140AL,
        0x0000171D939DE045L,
        0x0000D00CF58F6F84L,
        0x000680681CF796E3L,
        0x002D82D8305B0FEAL,
        0x011111110E066FD0L,
        0x0555555555070F00L,
        0x155555555581FF00L,
        0x400000000002B400L,
        0x7FFFFFFFFFFF4800L,
        0x8000000000000000L
    };

    private static long mtwop63(double x) {
        return (long) (x * 9223372036854775808.0);
    }

    private static long expmP63(double x, double ccs) {
        long y = EXPM_COEFFS[0];
        long z = mtwop63(x) << 1;
        long w = mtwop63(ccs) << 1;
        for (int i = 1; i < EXPM_COEFFS.length; i++) {
            long c = Math.unsignedMultiplyHigh(y, z);
            y = EXPM_COEFFS[i] - c;
        }
        return Math.unsignedMultiplyHigh(y, w);
    }

    private static final class Sampler {
        private final FnShake256 pc;
        private final int logn;

        Sampler(int logn, byte[] seed) {
            this.logn = logn;
            this.pc = new FnShake256(seed);
        }

        void readBytes(byte[] dst) {
            for (int i = 0; i < dst.length; i++) {
                dst[i] = (byte) pc.nextU8();
            }
        }

        /** Returns {z, b} packed: z non-negative, b sign bit. */
        private long gaussian0() {
            long lo = pc.nextU64();
            int hi = pc.nextU16();
            int v0 = ((int) lo >>> 1) & 0xFFFFFF;
            int v1 = (int) (lo >>> 25) & 0xFFFFFF;
            int v2 = (int) (lo >>> 49) | (hi << 15);
            int b = (int) lo & 1;
            int z = 0;
            for (int i = 0; i < GAUSSIAN0_RCDT.length; i += 3) {
                int cc = (v0 - GAUSSIAN0_RCDT[i + 2]) >> 31;
                cc = (v1 - GAUSSIAN0_RCDT[i + 1] - cc) >> 31;
                cc = (v2 - GAUSSIAN0_RCDT[i] - cc) >> 31;
                z += cc;
            }
            return ((long) z << 32) | (b & 0xffffffffL);
        }

        private boolean berExp(double x, double ccs) {
            int ti = (int) (x * INV_LOG2);
            double r = x - ti * LOG2;
            int t = ti;
            t |= (63 - t) >>> 26;
            t &= 63;
            long z = (expmP63(r, ccs) << 1) - 1;
            z >>>= t;
            for (int i = 56; i >= 0; i -= 8) {
                int w = pc.nextU8();
                long bz = (z >>> i) & 0xff;
                if (w != bz) {
                    return w < bz;
                }
            }
            return false;
        }

        int next(double mu, double isigma) {
            int t = (int) Math.floor(mu);
            double r = mu - t;
            double dss = (isigma * isigma) * 0.5;
            double ccs = isigma * SIGMA_MIN_9;
            while (true) {
                long packed = gaussian0();
                int z0 = (int) (packed >>> 32);
                int b = (int) packed;
                int z = b + ((b << 1) - 1) * z0;
                double dz = z - r;
                double x = dz * dz * dss - (double) (z0 * z0) * INV_2SQR_SIGMA0;
                if (berExp(x, ccs)) {
                    return t + z;
                }
            }
        }

        void ffsamp(double[] ws, int t0o, int t1o, int g00o, int g01o, int g11o, int tmpo) {
            ffsampInner(logn, ws, t0o, t1o, g00o, g01o, g11o, tmpo);
        }

        private void ffsampInner(int logn, double[] ws, int t0o, int t1o, int g00o,
                int g01o, int g11o, int tmpo) {
            if (logn == 1) {
                double g00Re = ws[g00o];
                double g01Re = ws[g01o];
                double g01Im = ws[g01o + 1];
                double g11Re = ws[g11o];
                double inv = 1.0 / g00Re;
                double muRe = g01Re * inv;
                double muIm = g01Im * inv;
                double zoRe = muRe * g01Re + muIm * g01Im;
                double l01Re = muRe;
                double l01Im = -muIm;
                double d11Re = g11Re - zoRe;
                double w0 = ws[t1o];
                double w1 = ws[t1o + 1];
                double leaf = Math.sqrt(d11Re) * INV_SIGMA_9;
                double y0 = next(w0, leaf);
                double y1 = next(w1, leaf);
                double aRe = w0 - y0;
                double aIm = w1 - y1;
                double bRe = aRe * l01Re - aIm * l01Im;
                double bIm = aIm * l01Re + aRe * l01Im;
                double x0 = ws[t0o] + bRe;
                double x1 = ws[t0o + 1] + bIm;
                ws[t1o] = y0;
                ws[t1o + 1] = y1;
                double leaf0 = Math.sqrt(g00Re) * INV_SIGMA_9;
                ws[t0o] = next(x0, leaf0);
                ws[t0o + 1] = next(x1, leaf0);
                return;
            }
            int n = 1 << logn;
            int hn = n >> 1;
            ldlFft(logn, ws, g00o, ws, g01o, ws, g11o);
            int w0 = tmpo;
            int w1 = tmpo + hn;
            splitSelfadjFft(logn, ws, w0, ws, w1, ws, g00o);
            System.arraycopy(ws, w0, ws, g00o, n);
            splitSelfadjFft(logn, ws, w0, ws, w1, ws, g11o);
            System.arraycopy(ws, w0, ws, g11o, hn);
            System.arraycopy(ws, w1, ws, g11o + hn, hn);
            System.arraycopy(ws, g01o, ws, tmpo, n);
            System.arraycopy(ws, g00o, ws, g01o, hn);
            System.arraycopy(ws, g11o, ws, g01o + hn, hn);
            int left00 = g00o;
            int left01 = g00o + hn;
            int right00 = g11o;
            int right01 = g11o + hn;
            int left11 = g01o;
            int right11 = g01o + hn;
            int sw0 = tmpo + n;
            int sw1 = tmpo + n + hn;
            int sw2 = tmpo + 2 * n;
            splitFft(logn, ws, sw0, ws, sw1, ws, t1o);
            ffsampInner(logn - 1, ws, sw0, sw1, right00, right01, right11, sw2);
            mergeFft(logn, ws, sw2, ws, sw0, ws, sw1);
            int l10 = tmpo;
            int w = tmpo + n;
            int z1 = tmpo + 2 * n;
            System.arraycopy(ws, t1o, ws, w, n);
            sub(logn, ws, w, ws, z1);
            System.arraycopy(ws, z1, ws, t1o, n);
            mulFft(logn, ws, l10, ws, w);
            add(logn, ws, t0o, ws, l10);
            int tw0 = tmpo;
            int tw1 = tmpo + hn;
            int tw2 = tmpo + n;
            splitFft(logn, ws, tw0, ws, tw1, ws, t0o);
            ffsampInner(logn - 1, ws, tw0, tw1, left00, left01, left11, tw2);
            mergeFft(logn, ws, t0o, ws, tw0, ws, tw1);
        }
    }

    private static void basisToFft(int logn, int[] f, int[] g, int[] bigF, int[] bigG,
            double[] ws, int off) {
        int n = 1 << logn;
        int b00 = off;
        int b01 = off + n;
        int b10 = off + 2 * n;
        int b11 = off + 3 * n;
        setSmall(logn, ws, b01, f);
        setSmall(logn, ws, b00, g);
        setSmall(logn, ws, b11, bigF);
        setSmall(logn, ws, b10, bigG);
        fft(logn, ws, b01);
        fft(logn, ws, b00);
        fft(logn, ws, b11);
        fft(logn, ws, b10);
        neg(logn, ws, b01);
        neg(logn, ws, b11);
    }

    /** G = (g/f)*F mod (X^n+1,q), centered; fails if any |coeff| > 127. */
    private static int[] recomputeG(int[] f, int[] g, int[] bigF) {
        int[] h = FnKeyGen.polyInvMul(f, g);
        int[] prod = FnDsa.mulModQ(h, bigF);
        int[] out = new int[FnDsa.N];
        for (int i = 0; i < FnDsa.N; i++) {
            int v = prod[i];
            if (v > (FnDsa.Q - 1) / 2) {
                v -= FnDsa.Q;
            }
            if (v < -127 || v > 127) {
                throw new IllegalArgumentException("FN-DSA signing key G out of range");
            }
            out[i] = v;
        }
        return out;
    }

    /**
     * sign_core: given (f,g,F), mu and the 40-byte seed, produce the
     * 666-byte signature. Mirrors the reference loop (usually one attempt).
     */
    static byte[] signCore(int[] f, int[] g, int[] bigF, byte[] mu, byte[] seed) {
        int logn = FnDsa.LOGN;
        int n = FnDsa.N;
        int[] bigG = recomputeG(f, g, bigF);
        double[] ws = new double[9 * n];
        int[] s2 = new int[n];
        for (int counter = 0; counter < 27; counter++) {
            byte[] subseed = new byte[41];
            System.arraycopy(seed, 0, subseed, 0, 40);
            subseed[40] = (byte) counter;
            Sampler ss = new Sampler(logn, subseed);
            byte[] nonce = new byte[40];
            ss.readBytes(nonce);
            int[] hm = FnDsa.hashToPoint(nonce, mu);
            basisToFft(logn, f, g, bigF, bigG, ws, 0);
            int b00 = 0;
            int b01 = n;
            int b10 = 2 * n;
            int b11 = 3 * n;
            int t0copy = 4 * n;
            System.arraycopy(ws, b01, ws, t0copy, n);
            gramFft(logn, ws, b00, ws, b01, ws, b10, ws, b11);
            int g00 = b00;
            int g01 = b01;
            int g11 = b10;
            int b01saved = t0copy;
            int t0 = 5 * n;
            int t1 = 6 * n;
            applyBasis(logn, ws, t0, ws, t1, ws, b01saved, ws, b11, hm);
            System.arraycopy(ws, 5 * n, ws, 3 * n, 2 * n);
            int nt0 = 3 * n;
            int nt1 = 4 * n;
            ss.ffsamp(ws, nt0, nt1, g00, g01, g11, 5 * n);
            System.arraycopy(ws, nt0, ws, 4 * n, 2 * n);
            basisToFft(logn, f, g, bigF, bigG, ws, 0);
            int nb00 = 0;
            int nb01 = n;
            int nb10 = 2 * n;
            int nb11 = 3 * n;
            int ot0 = 4 * n;
            int ot1 = 5 * n;
            int tx = 6 * n;
            int ty = 7 * n;
            System.arraycopy(ws, ot0, ws, tx, n);
            System.arraycopy(ws, ot1, ws, ty, n);
            mulFft(logn, ws, tx, ws, nb00);
            mulFft(logn, ws, ty, ws, nb10);
            add(logn, ws, tx, ws, ty);
            System.arraycopy(ws, ot0, ws, ty, n);
            mulFft(logn, ws, ty, ws, nb01);
            System.arraycopy(ws, tx, ws, ot0, n);
            mulFft(logn, ws, ot1, ws, nb11);
            add(logn, ws, ot1, ws, ty);
            ifft(logn, ws, ot0);
            ifft(logn, ws, ot1);
            long sqn = 0;
            long ng = 0;
            for (int i = 0; i < n; i++) {
                int zu = hm[i] - (short) rint(ws[ot0 + i]);
                int z = (short) zu;
                sqn += (long) z * z;
                ng |= sqn;
                ng |= (long) (FnDsa.B_INF - z);
                ng |= (long) (FnDsa.B_INF + z);
            }
            for (int i = 0; i < n; i++) {
                int zu = -(short) rint(ws[ot1 + i]);
                int z = (short) zu;
                sqn += (long) z * z;
                ng |= sqn;
                s2[i] = z;
            }
            if ((ng & 0x80000000L) != 0) {
                // Go saturates sqn to 2^32-1 via: sqn |= uint32(int32(ng)>>31).
                // int32(ng)>>31 is -1 when bit31 set, so sqn becomes 0xFFFFFFFF.
                sqn = 0xffffffffL;
            }
            if (sqn > FnDsa.sqnormBound()) {
                continue;
            }
            byte[] sig = new byte[FnDsa.SIGNATURE_SIZE];
            if (FnDsa.compEncode(s2, sig, 41)) {
                sig[0] = (byte) (0x30 + logn);
                System.arraycopy(nonce, 0, sig, 1, 40);
                return sig;
            }
        }
        throw new IllegalStateException("FN-DSA signature failure (invalid key?)");
    }
}
