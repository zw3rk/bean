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
 * LaV128FS core protocol, ported from gouroboros
 * {@code internal/lav/internal/core/lav.go} (which follows lav_eval in the
 * C reference of Esgin et al., CRYPTO 2023, with Lav128FS transcript
 * challenges). Keys, public parameters and outputs are byte-identical to
 * the C reference; proofs use the Lav128FS encoding.
 */
public final class LavCore {
    private LavCore() {
    }

    static final int SECRET_RANK = 40;
    static final int PUBLIC_RANK = 48;
    static final int ROUND_BITS = 26;
    static final long REJECTION_BOUND = 33523200L;
    static final int SEED_SIZE = 32;
    public static final int OUTPUT_SIZE = 32 * 4;
    static final int VERIFYING_KEY_SIZE = PUBLIC_RANK * OUTPUT_SIZE;

    public static class EncodingException extends RuntimeException {
        EncodingException(String message) {
            super(message);
        }
    }

    static final class Expanded {
        final LavLanes.Params lanes = new LavLanes.Params();
        /** a[i] is the secretRank-length CRT row for public index i. */
        final LavRing.Crt[][] a = new LavRing.Crt[PUBLIC_RANK][SECRET_RANK];

        Expanded() {
            for (int i = 0; i < PUBLIC_RANK; i++) {
                for (int j = 0; j < SECRET_RANK; j++) {
                    a[i][j] = new LavRing.Crt();
                }
            }
        }
    }

    public static final class PublicParams {
        public final byte[] seed;
        public final Expanded data;

        public PublicParams(byte[] seed) {
            this.seed = seed.clone();
            this.data = new Expanded();
            LavPrg rng = LavPrg.newPrg(seed, 0);
            LavLanes.lanesGenerate(data.lanes, rng);
            for (int i = 0; i < PUBLIC_RANK; i++) {
                LavPrg.sampleCRT(data.a[i], rng);
            }
        }
    }

    public static final class ProvingKey {
        public final long[][] s = new long[SECRET_RANK][];
        public final VerifyingKey vk;
        boolean initialized;

        ProvingKey(PublicParams pp) {
            for (int i = 0; i < SECRET_RANK; i++) {
                s[i] = new long[32];
            }
            vk = new VerifyingKey(pp);
        }
    }

    public static final class VerifyingKey {
        public final PublicParams pp;
        public final long[][] t = new long[PUBLIC_RANK][];

        VerifyingKey(PublicParams pp) {
            this.pp = pp;
            for (int i = 0; i < PUBLIC_RANK; i++) {
                t[i] = new long[32];
            }
        }

        public byte[] bytes() {
            byte[] buf = new byte[VERIFYING_KEY_SIZE];
            for (int i = 0; i < PUBLIC_RANK; i++) {
                encodePoly(buf, i * OUTPUT_SIZE, t[i]);
            }
            return buf;
        }

        LavRing.Crt[] transformed() {
            LavRing.Crt[] qt = new LavRing.Crt[PUBLIC_RANK];
            for (int i = 0; i < PUBLIC_RANK; i++) {
                qt[i] = LavRing.roundToCRT(t[i]);
                LavRing.pNTT(qt[i].p);
            }
            return qt;
        }
    }

    public static ProvingKey newProvingKey(PublicParams pp, byte[] seed) {
        ProvingKey sk = new ProvingKey(pp);
        LavPrg.sampleTernary(sk.s, LavPrg.newPrg(seed, 0));
        LavRing.Crt[] sNTT = new LavRing.Crt[SECRET_RANK];
        for (int i = 0; i < SECRET_RANK; i++) {
            sNTT[i] = LavRing.toCRT(sk.s[i]);
            LavRing.pNTT(sNTT[i].p);
        }
        for (int i = 0; i < PUBLIC_RANK; i++) {
            LavRing.Crt x = LavRing.crtDotNTT(pp.data.a[i], sNTT);
            LavRing.pINTT(x.p);
            sk.vk.t[i] = LavRing.crtRound(x);
        }
        sk.initialized = true;
        return sk;
    }

    public static VerifyingKey parseVerifyingKey(PublicParams pp, byte[] b) {
        if (b.length != VERIFYING_KEY_SIZE) {
            throw new EncodingException("lav: invalid key or output encoding");
        }
        VerifyingKey vk = new VerifyingKey(pp);
        for (int i = 0; i < PUBLIC_RANK; i++) {
            if (!decodePoly(b, i * OUTPUT_SIZE, vk.t[i])) {
                throw new EncodingException("lav: invalid key or output encoding");
            }
        }
        return vk;
    }

    public static byte[] outputBytes(long[] value) {
        byte[] buf = new byte[OUTPUT_SIZE];
        encodePoly(buf, 0, value);
        return buf;
    }

    public static long[] parseOutput(byte[] b) {
        if (b.length != OUTPUT_SIZE) {
            throw new EncodingException("lav: invalid key or output encoding");
        }
        long[] out = new long[32];
        if (!decodePoly(b, 0, out)) {
            throw new EncodingException("lav: invalid key or output encoding");
        }
        return out;
    }

    private static void encodePoly(byte[] dst, int off, long[] p) {
        for (int i = 0; i < 32; i++) {
            long c = p[i];
            dst[off + 4 * i] = (byte) c;
            dst[off + 4 * i + 1] = (byte) (c >>> 8);
            dst[off + 4 * i + 2] = (byte) (c >>> 16);
            dst[off + 4 * i + 3] = (byte) (c >>> 24);
        }
    }

    private static boolean decodePoly(byte[] src, int off, long[] p) {
        for (int i = 0; i < 32; i++) {
            long c = (src[off + 4 * i] & 0xffL)
                    | ((src[off + 4 * i + 1] & 0xffL) << 8)
                    | ((src[off + 4 * i + 2] & 0xffL) << 16)
                    | ((src[off + 4 * i + 3] & 0xffL) << 24);
            if (c >= LavRing.P) {
                return false;
            }
            p[i] = c;
        }
        return true;
    }

    private static long[][] reconstruct(Expanded pp, LavPlus.PlusProof pi, LavRing.Crt[] qt) {
        LavRing.Crt[] z = new LavRing.Crt[SECRET_RANK];
        for (int i = 0; i < SECRET_RANK; i++) {
            z[i] = LavRing.toCRT(pi.z[i]);
            LavRing.pNTT(z[i].p);
        }
        LavRing.Crt c = LavRing.toCRT(pi.c);
        LavRing.pNTT(c.p);
        long[][] w = new long[PUBLIC_RANK][];
        for (int i = 0; i < PUBLIC_RANK; i++) {
            LavRing.Crt az = LavRing.crtDotNTT(pp.a[i], z);
            LavRing.Crt ct = LavRing.crtMulNTT(c, qt[i]);
            LavRing.Crt x = LavRing.crtSub(az, ct);
            LavRing.pINTT(x.p);
            w[i] = LavRing.fromCRT(x);
        }
        return w;
    }

    private static long highBits(long x) {
        return (x + (1L << (ROUND_BITS - 1)) - 1) >> ROUND_BITS;
    }

    private static void writeHigh(byte[] dst, int off, long[] p) {
        for (int i = 0; i < 32; i++) {
            long hb = highBits(p[i]);
            dst[off + 2 * i] = (byte) hb;
            dst[off + 2 * i + 1] = (byte) (hb >>> 8);
        }
    }

    private static boolean accepted(long[][] w) {
        long reject = 0;
        for (long[] poly : w) {
            for (long x : poly) {
                long low = x - (highBits(x) << ROUND_BITS);
                reject |= (REJECTION_BOUND - low) | (low + REJECTION_BOUND);
            }
        }
        return reject >= 0;
    }

    private static void commitHigh(byte[] dst, LavRing.Crt[] y, Expanded pp) {
        LavRing.Crt[] transformed = new LavRing.Crt[y.length];
        for (int i = 0; i < y.length; i++) {
            transformed[i] = y[i].copy();
            LavRing.pNTT(transformed[i].p);
        }
        for (int i = 0; i < PUBLIC_RANK; i++) {
            LavRing.Crt x = LavRing.crtDotNTT(pp.a[i], transformed);
            LavRing.pINTT(x.p);
            long[] poly = LavRing.fromCRT(x);
            writeHigh(dst, i * 64, poly);
        }
    }

    public static final class ProveResult {
        public long[] output;
        public LavRounding.RoundProof proof;
    }

    public static ProveResult prove(ProvingKey sk, byte[] msg, byte[] evalSeed) {
        VerifyingKey vk = sk.vk;
        Expanded pp = vk.pp.data;
        LavRing.Crt[] b = new LavRing.Crt[SECRET_RANK];
        for (int i = 0; i < SECRET_RANK; i++) {
            b[i] = new LavRing.Crt();
        }
        LavPrg.gCRT(b, msg);
        LavRing.Crt[] sCRT = new LavRing.Crt[SECRET_RANK];
        for (int i = 0; i < SECRET_RANK; i++) {
            sCRT[i] = LavRing.toCRT(sk.s[i]);
        }
        LavRing.Crt x = LavRing.crtDot(b, sCRT);
        long[] value = LavRing.crtRound(x);
        byte[] stmt = LavFs.fsStatement(vk.pp.seed, vk.t, value, msg);
        LavPlus.Rho rho = new LavPlus.Rho(stmt, (dst, y) -> commitHigh(dst, y, pp));
        byte[] seed = LavFs.fsCoins(evalSeed, stmt);
        LavPrg rng = LavPrg.newPrg(seed, 0);
        LavRing.Crt[] qt = vk.transformed();
        LavRounding.RoundProof raw = new LavRounding.RoundProof();
        while (true) {
            if (!LavRounding.roundingProve(raw, pp.lanes, b, value, sk.s, rng, rho)) {
                continue;
            }
            long[][] w = reconstruct(pp, raw.pi, qt);
            if (accepted(w)) {
                ProveResult out = new ProveResult();
                out.output = value;
                out.proof = raw;
                return out;
            }
        }
    }

    public static boolean verify(VerifyingKey vk, byte[] msg, long[] value, LavRounding.RoundProof proof) {
        if (vk == null || proof == null) {
            return false;
        }
        LavRing.Crt[] b = new LavRing.Crt[SECRET_RANK];
        for (int i = 0; i < SECRET_RANK; i++) {
            b[i] = new LavRing.Crt();
        }
        LavPrg.gCRT(b, msg);
        LavRing.Crt[] qt = vk.transformed();
        long[][] w = reconstruct(vk.pp.data, proof.pi, qt);
        byte[] stmt = LavFs.fsStatement(vk.pp.seed, vk.t, value, msg);
        LavPlus.Rho rho = new LavPlus.Rho(stmt, (dst, y) -> {
            for (int i = 0; i < PUBLIC_RANK; i++) {
                writeHigh(dst, i * 64, w[i]);
            }
        });
        return LavRounding.roundingVerify(vk.pp.data.lanes, b, value, proof, rho);
    }
}
