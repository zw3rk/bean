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

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.bouncycastle.crypto.digests.SHAKEDigest;

/**
 * The outer (PLUS) linear-relation proof, ported from gouroboros
 * {@code internal/lav/internal/core/plus.go}. The Rho callback binds the
 * high bits of the public-key relation to the LANES challenge: the prover
 * commits them from the masks y, the verifier reconstructs them from z
 * and c.
 */
final class LavPlus {
    private LavPlus() {
    }

    static final long PHI_ETA_BOUND = 1318888;
    static final long PHI_ETA_M_BOUND = 6256029;

    /** Binds the LANES+ challenge: statement digest plus a commit callback. */
    static final class Rho {
        final byte[] statement;
        final CommitHigh callback;

        Rho(byte[] statement, CommitHigh callback) {
            this.statement = statement;
            this.callback = callback;
        }
    }

    interface CommitHigh {
        /** Writes publicRank*64 bytes into dst; y is null on the verify path. */
        void commit(byte[] dst, LavRing.Crt[] y);
    }

    static final class PlusProof {
        long[] c = new long[32];
        long[] f = new long[32];
        final long[][] z = new long[40][];
        final LavLanes.Proof lanes = new LavLanes.Proof();

        PlusProof() {
            for (int i = 0; i < 40; i++) {
                z[i] = new long[32];
            }
        }
    }

    static final class Relation {
        LavRing.Crt[] a;
        LavRing.Crt b;
        LavRing.Crt t;
    }

    /**
     * Public part of the challenge transcript, stored once per commitment.
     * Byte order fixed by lanes_plus.c: outer domain, statement, LANES
     * matrices B0/B as 32-bit coefficients, CRT pairs (byte + uint32),
     * 40-bit entries of both linear-relation matrices, commitment hats.
     */
    static byte[] prefix(Relation rel, LavLanes.Params pp, LavLanes.Commitment com, Rho rho) {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(224 * 1024);
        byte[] dom = LavFs.FS_OUTER_DOMAIN.getBytes(StandardCharsets.UTF_8);
        buf.write(dom, 0, dom.length);
        buf.write(rho.statement, 0, rho.statement.length);
        for (int i = 0; i < 7; i++) {
            for (int j = 0; j < 22; j++) {
                appendHat(buf, pp.b0[i][j]);
            }
        }
        for (int i = 0; i < 9; i++) {
            for (int j = 0; j < 22; j++) {
                appendHat(buf, pp.b[i][j]);
            }
        }
        for (LavRing.Crt crt : rel.a) {
            appendCrt(buf, crt);
        }
        appendCrt(buf, rel.b);
        appendCrt(buf, rel.t);
        for (int i = 0; i < 32; i++) {
            for (int j = 0; j < 32; j++) {
                appendInt40(buf, LavRounding.G1[i][j]);
            }
        }
        for (int i = 0; i < 32; i++) {
            for (int j = 0; j < 128; j++) {
                appendInt40(buf, LavRounding.G2[i][j]);
            }
        }
        for (int i = 0; i < 7; i++) {
            appendHat(buf, com.t0[i]);
        }
        for (int i = 0; i < 6; i++) {
            appendHat(buf, com.t[i]);
        }
        return buf.toByteArray();
    }

    private static void appendHat(ByteArrayOutputStream buf, long[] p) {
        for (long x : p) {
            writeU32Le(buf, x);
        }
    }

    private static void appendCrt(ByteArrayOutputStream buf, LavRing.Crt p) {
        for (int i = 0; i < 32; i++) {
            buf.write(p.q0[i]);
            writeU32Le(buf, p.p[i] & 0xffffffffL);
        }
    }

    private static void appendInt40(ByteArrayOutputStream buf, long x) {
        writeU32Le(buf, x);
        buf.write((int) (x >>> 32));
    }

    private static void writeU32Le(ByteArrayOutputStream buf, long x) {
        buf.write((int) x);
        buf.write((int) (x >>> 8));
        buf.write((int) (x >>> 16));
        buf.write((int) (x >>> 24));
    }

    static final class OuterChallenge {
        long[] c;
        byte[] digest;
    }

    static OuterChallenge outerChallenge(byte[] prefix, LavRing.Crt w, Rho rho, LavRing.Crt[] y) {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(prefix.length + 48 * 64 + 160);
        buf.write(prefix, 0, prefix.length);
        appendCrt(buf, w);
        int offset = buf.size();
        byte[] rhoBytes = new byte[48 * 32 * 2];
        rho.callback.commit(rhoBytes, y);
        buf.write(rhoBytes, 0, rhoBytes.length);
        SHAKEDigest h = new SHAKEDigest(256);
        byte[] all = buf.toByteArray();
        h.update(all, 0, all.length);
        byte[] digest = new byte[32];
        h.doOutput(digest, 0, 32);
        long[] c = new long[32];
        for (int i = 0; i < 32; i++) {
            int b = digest[i] & 0xff;
            c[i] = (1 - 2L * ((b >> 4) & 1)) * (1 + (b & 15));
        }
        OuterChallenge out = new OuterChallenge();
        out.c = c;
        out.digest = digest;
        return out;
    }

    static byte[] innerBase(byte[] digest, PlusProof pi) {
        return LavFs.fsInnerStatement(digest, pi.z, pi.f);
    }

    /**
     * Inner relation: first block enforces u + c*m = f negacyclically, the
     * second enforces G1*m - G2*v = 0. Returns {a[64][192], u[64]}.
     */
    static Object[] innerRelation(long[] c, long[] f) {
        long[][] a = new long[64][192];
        long[] u = new long[64];
        for (int i = 0; i < 32; i++) {
            a[i][i] = 1;
            for (int j = 0; j < i; j++) {
                a[j][32 + i] = -c[32 + j - i];
            }
            for (int j = i; j < 32; j++) {
                a[j][32 + i] = c[j - i];
            }
            System.arraycopy(LavRounding.G1[i], 0, a[32 + i], 32, 32);
            for (int j = 0; j < 128; j++) {
                a[32 + i][64 + j] = -LavRounding.G2[i][j];
            }
        }
        System.arraycopy(f, 0, u, 0, 32);
        return new Object[] {a, u};
    }

    private static long plusNormBad(long[][] z, long bound) {
        long mask = 0;
        for (long[] poly : z) {
            for (long x : poly) {
                mask |= (bound - x) | (x + bound);
            }
        }
        return mask >>> 63;
    }

    private interface Bernoulli {
        long apply(long exponent, LavPrg rng);
    }

    private static boolean plusReject(long[][] z, long[][] shift, long bound, Bernoulli bernoulli,
            LavPrg rng) {
        long exponent = 0;
        for (int i = 0; i < z.length; i++) {
            for (int j = 0; j < 32; j++) {
                long x = shift[i][j];
                exponent += x * (x - 2 * z[i][j]);
            }
        }
        // Always draw the Bernoulli coin, including on norm failure.
        return (plusNormBad(z, bound) | (bernoulli.apply(exponent, rng) >>> 63)) != 0;
    }

    static boolean plusProve(PlusProof out, Relation rel, LavLanes.Params pp,
            LavLanes.Commitment com, short[][] sec, long[][] s, long[] m, long[] u,
            long[] witness, LavPrg rng, Rho rho) {
        byte[] prefix = prefix(rel, pp, com, rho);
        LavRing.Crt uCRT = LavRing.toCRT(u);
        LavRing.Crt bu = LavRing.crtMul(rel.b, uCRT);
        long[][] y = new long[40][];
        long[][] cs = new long[40][];
        LavRing.Crt[] yCRT = new LavRing.Crt[40];
        for (int i = 0; i < 40; i++) {
            y[i] = new long[32];
            cs[i] = new long[32];
        }
        while (true) {
            for (int i = 0; i < 40; i++) {
                LavGaussian.samplePhiEta(y[i], rng);
                yCRT[i] = LavRing.toCRT(y[i]);
            }
            LavRing.Crt w = LavRing.crtDot(rel.a, yCRT);
            w = LavRing.crtAdd(w, bu);
            OuterChallenge oc = outerChallenge(prefix, w, rho, yCRT);
            out.c = oc.c;
            for (int i = 0; i < 40; i++) {
                cs[i] = LavRing.polyMul(oc.c, s[i]);
                out.z[i] = LavRing.polyAdd(y[i], cs[i]);
            }
            long[] cm = LavRing.polyMul(oc.c, m);
            out.f = LavRing.polyAdd(u, cm);
            if (plusReject(out.z, cs, PHI_ETA_BOUND, LavGaussian::rejPhiEta, rng)) {
                continue;
            }
            if (plusReject(new long[][] {out.f}, new long[][] {cm}, PHI_ETA_M_BOUND,
                    LavGaussian::rejPhiEtaM, rng)) {
                continue;
            }
            Object[] rel2 = innerRelation(oc.c, out.f);
            @SuppressWarnings("unchecked")
            long[][] a = (long[][]) rel2[0];
            long[] target = (long[]) rel2[1];
            return LavLanes.lanesProve(out.lanes, pp, a, target, sec, witness, rng,
                    innerBase(oc.digest, out));
        }
    }

    static boolean plusVerify(PlusProof in, Relation rel, LavLanes.Params pp,
            LavLanes.Commitment com, Rho rho) {
        if ((plusNormBad(in.z, PHI_ETA_BOUND)
                | plusNormBad(new long[][] {in.f}, PHI_ETA_M_BOUND)) != 0) {
            return false;
        }
        LavRing.Crt[] zCRT = new LavRing.Crt[40];
        for (int i = 0; i < 40; i++) {
            zCRT[i] = LavRing.toCRT(in.z[i]);
        }
        long[] offsetPoly = new long[32];
        Arrays.fill(offsetPoly, LavRing.Q0 / 2);
        offsetPoly = LavRing.polyMul(offsetPoly, in.c);
        long[] f = LavRing.polyAdd(in.f, offsetPoly);
        LavRing.Crt fCRT = LavRing.toCRT(f);
        LavRing.Crt cCRT = LavRing.toCRT(in.c);
        LavRing.Crt w = LavRing.crtDot(rel.a, zCRT);
        LavRing.Crt bf = LavRing.crtMul(rel.b, fCRT);
        LavRing.Crt ct = LavRing.crtMul(cCRT, rel.t);
        w = LavRing.crtAdd(w, bf);
        w = LavRing.crtSub(w, ct);
        OuterChallenge oc = outerChallenge(prefix(rel, pp, com, rho), w, rho, null);
        if (!Arrays.equals(oc.c, in.c)) {
            return false;
        }
        Object[] rel2 = innerRelation(in.c, in.f);
        @SuppressWarnings("unchecked")
        long[][] a = (long[][]) rel2[0];
        long[] target = (long[]) rel2[1];
        return LavLanes.lanesVerify(pp, a, target, com, in.lanes, innerBase(oc.digest, in));
    }
}
