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

/**
 * Ring arithmetic for LaV128FS, ported from gouroboros
 * {@code internal/lav/internal/core/ring.go} and {@code ring_roots.go}.
 * The outer ring is Z/(61*p)[X]/(X^32+1) with p = 2281701377; the P
 * component is Plantard-scaled and only that component supports an NTT.
 * The LANES ring is Z/qhat[X]/(X^128+1) with qhat = 67112897, in quartic
 * NTT basis. All wrapping (mod 2^64) semantics of the reference are
 * preserved bit-for-bit.
 */
final class LavRing {
    static final long Q0 = 61;
    static final long P = 2281701377L;
    static final long QHAT = 67112897L;

    private LavRing() {
    }

    /** A CRT element: Q0 component in [0,61), P component Plantard-scaled. */
    static final class Crt {
        final int[] q0 = new int[32];
        final long[] p = new long[32];

        Crt copy() {
            Crt out = new Crt();
            System.arraycopy(q0, 0, out.q0, 0, 32);
            System.arraycopy(p, 0, out.p, 0, 32);
            return out;
        }
    }

    static long mulConst(long a, long b, long q) {
        long x = a * b;
        return (((x >>> 32) + 1) * q) >>> 32;
    }

    static long pProduct(long a, long b) {
        return mulConst(a, b * 5206161166958592001L, P);
    }

    static long hatProduct(long a, long b) {
        return mulConst(a, b * 4458602998682878017L, QHAT);
    }

    static long hatConvert(long a) {
        return mulConst(a, 5855145954016288630L, QHAT);
    }

    static long reduceSigned(long a, long q, long reciprocal) {
        long sign = a >> 63;
        long magnitude = (a ^ sign) - sign;
        long quotient = Math.unsignedMultiplyHigh(magnitude, reciprocal);
        long r = magnitude - quotient * q;
        r = correct(r - q, q);
        return correct((r ^ sign) - sign, q);
    }

    static long hatReduceCoeff(long a) {
        return reduceSigned(a, QHAT, Long.divideUnsigned(~0L, QHAT));
    }

    static long correct(long r, long q) {
        return r + ((r >> 63) & q);
    }

    static void forwardNTT(long[] a, long[] roots, long q, long firstScale) {
        for (int groups = 1; groups < 32; groups *= 2) {
            int half = a.length / (2 * groups);
            for (int i = 0; i < groups; i++) {
                int start = 2 * i * half;
                long twiddle = roots[groups + i];
                for (int j = start; j < start + half; j++) {
                    long x = a[j];
                    if (groups == 1 && firstScale != 0) {
                        x = mulConst(x, firstScale, q);
                    }
                    long y = mulConst(a[j + half], twiddle, q);
                    a[j] = correct(x + y - q, q);
                    a[j + half] = correct(x - y, q);
                }
            }
        }
    }

    static void inverseNTT(long[] a, long[] roots, long q, long lastScale) {
        for (int groups = 16; groups >= 1; groups /= 2) {
            int half = a.length / (2 * groups);
            for (int i = 0; i < groups; i++) {
                int start = 2 * i * half;
                long twiddle = roots[groups + i];
                for (int j = start; j < start + half; j++) {
                    long x = a[j];
                    long y = a[j + half];
                    long sum = correct(x + y - q, q);
                    if (groups == 1) {
                        sum = mulConst(sum, lastScale, q);
                    }
                    a[j] = sum;
                    a[j + half] = mulConst(correct(x - y, q), twiddle, q);
                }
            }
        }
    }

    static void pNTT(long[] a) {
        forwardNTT(a, PROOTS, P, 0);
    }

    static void pINTT(long[] a) {
        inverseNTT(a, PINVROOTS, P, 0xf80000000f0f0f0fL);
    }

    static void hatNTT(long[] a) {
        forwardNTT(a, HATROOTS, QHAT, 5855145954016288630L);
    }

    static void hatINTT(long[] a) {
        inverseNTT(a, HATINVROOTS, QHAT, 1292252848315686915L);
    }

    static Crt toCRT(long[] a) {
        Crt out = new Crt();
        for (int i = 0; i < 32; i++) {
            long x = a[i];
            out.q0[i] = (int) reduceSigned(x, Q0, Long.divideUnsigned(~0L, Q0));
            out.p[i] = mulConst(reduceSigned(x, P, Long.divideUnsigned(~0L, P)), 0xa930b8391be0871dL, P);
        }
        return out;
    }

    static Crt roundToCRT(long[] a) {
        Crt out = new Crt();
        for (int i = 0; i < 32; i++) {
            out.p[i] = mulConst(reduceSigned(a[i] * Q0, P, Long.divideUnsigned(~0L, P)), 0xa930b8391be0871dL, P);
        }
        return out;
    }

    static long[] crtRound(Crt a) {
        long[] out = new long[32];
        for (int i = 0; i < 32; i++) {
            long xp = a.p[i];
            long x0 = a.q0[i];
            long delta = pProduct(xp, 1) - x0 + P;
            out[i] = mulConst(mulConst(delta, 9157516120954838369L, P), 0xa930b8391be0871dL, P);
        }
        return out;
    }

    static long[] fromCRT(Crt a) {
        long[] out = crtRound(a);
        for (int i = 0; i < 32; i++) {
            out[i] = out[i] * Q0 + a.q0[i];
        }
        return out;
    }

    static Crt crtAdd(Crt a, Crt b) {
        Crt out = new Crt();
        for (int i = 0; i < 32; i++) {
            out.p[i] = correct(a.p[i] + b.p[i] - P, P);
            out.q0[i] = (int) correct((long) a.q0[i] + b.q0[i] - Q0, Q0);
        }
        return out;
    }

    static Crt crtSub(Crt a, Crt b) {
        Crt out = new Crt();
        for (int i = 0; i < 32; i++) {
            out.p[i] = correct(a.p[i] - b.p[i], P);
            out.q0[i] = (int) correct((long) a.q0[i] - b.q0[i], Q0);
        }
        return out;
    }

    static int[] mulQ0(int[] a, int[] b) {
        int[] coeff = new int[64];
        for (int i = 0; i < 32; i++) {
            for (int j = 0; j < 32; j++) {
                coeff[i + j] += a[i] * b[j];
            }
        }
        int[] out = new int[32];
        for (int i = 0; i < 32; i++) {
            out[i] = (int) reduceSigned((long) coeff[i] - coeff[i + 32], Q0, Long.divideUnsigned(~0L, Q0));
        }
        return out;
    }

    static Crt crtMul(Crt a, Crt b) {
        Crt out = new Crt();
        out.q0[0] = 0;
        int[] q = mulQ0(a.q0, b.q0);
        System.arraycopy(q, 0, out.q0, 0, 32);
        long[] coeff = new long[64];
        for (int i = 0; i < 32; i++) {
            for (int j = 0; j < 32; j++) {
                coeff[i + j] += pProduct(a.p[i], b.p[j]);
            }
        }
        for (int i = 0; i < 32; i++) {
            out.p[i] = reduceSigned(coeff[i] - coeff[i + 32], P, Long.divideUnsigned(~0L, P));
        }
        return out;
    }

    static Crt crtMulNTT(Crt a, Crt b) {
        Crt out = new Crt();
        int[] q = mulQ0(a.q0, b.q0);
        System.arraycopy(q, 0, out.q0, 0, 32);
        for (int i = 0; i < 32; i++) {
            out.p[i] = pProduct(a.p[i], b.p[i]);
        }
        return out;
    }

    static Crt crtDot(Crt[] a, Crt[] b) {
        Crt out = new Crt();
        for (int i = 0; i < a.length; i++) {
            Crt term = crtMul(a[i], b[i]);
            out = crtAdd(out, term);
        }
        return out;
    }

    static Crt crtDotNTT(Crt[] a, Crt[] b) {
        Crt out = new Crt();
        for (int i = 0; i < a.length; i++) {
            Crt term = crtMulNTT(a[i], b[i]);
            out = crtAdd(out, term);
        }
        return out;
    }

    static long[] polyMul(long[] a, long[] b) {
        long[] coeff = new long[64];
        for (int i = 0; i < 32; i++) {
            for (int j = 0; j < 32; j++) {
                coeff[i + j] += a[i] * b[j];
            }
        }
        long[] out = new long[32];
        for (int i = 0; i < 32; i++) {
            out[i] = coeff[i] - coeff[i + 32];
        }
        return out;
    }

    static long[] polyAdd(long[] a, long[] b) {
        long[] out = new long[32];
        for (int i = 0; i < 32; i++) {
            out[i] = a[i] + b[i];
        }
        return out;
    }

    // Plantard multipliers in bit-reversed order from the canonical C
    // lanes/lanes_rqhat.c and lanes_plus/lanes_plus_rq.c (ring_roots.go).
    static final long[] PROOTS = {
        0L, 2783139825253419406L, 3911378489849582285L, 0xbeacf4e43eba6f44L,
        4994613084452191226L, 0xe22d1dda927de5edL, 4051950905875537496L, 4070360109897766091L,
        0xe30a79699fec48a3L, 1260801841781336139L, 0xab59e27ebd74ec3fL, 0x8c49a6ca43392066L,
        4446540784799406064L, 2107078276361782921L, 0x9c2ad7a47faf5b07L, 0x903e7bc2b43f170aL,
        1753865598974529551L, 8200875624690353608L, 3075946716311312389L, 7243959789694319171L,
        0xda64e28228ab82cfL, 0xa20a11edde0b298cL, 0x8ddbbb285e626378L, 0xf4637dfa7035a974L,
        0xcd0cb5e6058db8aaL, 0xa68010bec6967712L, 0xdbf8564043d23078L, 1617940859020368167L,
        0xb922b0f71bfaef20L, 0xd01f3e150ed43fd9L, 0xc90005660d2d2304L, 0xc42f52a7f81f646aL,
    };
    static final long[] PINVROOTS = {
        0L, 7983477412708759476L, 4707118249366884541L, 0xc9b7fdfca2696d34L,
        0xc7832d0bb59fab36L, 0xc7c4941e87f761a9L, 2149028622588058132L, 0xbaaf91dcbeb58407L,
        8052863007513962743L, 7193700353254139130L, 0xe2c22778af837978L, 0xc24ab6b70abea811L,
        8337949847458340763L, 6099595186324313026L, 0xee80bb67a87717b6L, 2086721982771214174L,
        4310135436994452375L, 3963161736220171517L, 3449970529378484264L, 5106324452111880417L,
        0xe98beb5c668026daL, 2596230351163346825L, 6449136254832969967L, 3671359596673517399L,
        836686591182919309L, 8224774512405486729L, 6770579376467924597L, 2709792027114241330L,
        0x9b7848f3900e85beL, 0xd5500ac2323c27fcL, 0x8e30a311c72bfa39L, 0xe7a90487b5586ff2L,
    };
    static final long[] HATROOTS = {
        0L, 0xd4766478b6cb9211L, 1441476195723759768L, 0xd6bb9cc797c6e87bL,
        6969354039420396171L, 8156019709824759973L, 6998183151042788213L, 4065494866158964331L,
        8315332943953142396L, 3801024337331293016L, 0xad209a2458ea58d0L, 2641183489302420022L,
        1871746687454754416L, 4953568989795301330L, 1823101169147695433L, 8159293308964994983L,
        3815745638452354887L, 0xd70e18c2bafb0f15L, 7040801783678316293L, 0xa02d07a6a69de649L,
        6720234794016844547L, 7488226374682364421L, 4457846305279597834L, 0xd1803d62ae3c1948L,
        0x817e58fe22011a94L, 0xaa4fe1bae337b29cL, 595693894531704885L, 2514763192429374614L,
        6299926103598993263L, 5686780160048809646L, 4859135961901600127L, 241382721893879515L,
    };
    static final long[] HATINVROOTS = {
        0L, 0xdf20acb78fc20c10L, 2973610747889260422L, 0xebfed90989b42f69L,
        0xc79475f58a6bb196L, 0x9ee1758088f8848cL, 0x8ecfff494ecf875cL, 0x9f47e16d2669dd76L,
        0x8ec45df71ceb805aL, 0xe6b30b25575a2eb8L, 0xbb41633fb8dc482fL, 0xe606384e00bec991L,
        0xdb58a19c2d80a5cbL, 5971603624992024369L, 0xcb400c80fec0f4a9L, 0x8c9a00be7691dd85L,
        0xfca66fb17e993126L, 0xbc90e19663877282L, 0xb1147f93048d3953L, 0xa8922a9653c57092L,
        0xdd19c4334505136bL, 0xf7bbab8f1d9197ccL, 6174468371309415781L, 9115750747235870061L,
        3350610628724385465L, 0xc2228c676e85a2f7L, 0x981479c95b58b5fcL, 0xa2bcee0f6767d4feL,
        6904854241347770808L, 0x9e4a0c14ddead0fcL, 2950393481241358572L, 0xcb0bbf8efacd20baL,
    };
}
