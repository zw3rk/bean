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

import java.util.function.LongFunction;

/**
 * Scalar port of the reference Gaussian samplers
 * ({@code prg/gaussian_avx.c} via gouroboros
 * {@code internal/lav/internal/core/sampler_gaussian.go}), including the
 * CDT table, the exp2 polynomial, and the Bernoulli rejection tests.
 * Java's strict IEEE double semantics and explicit {@link Math#fma}
 * reproduce the reference's rounding choices (the Go code uses FMA in
 * gaussianAcceptBit and explicitly forbids contraction in rejBernoulli;
 * Java does not contract a*b+c, matching the latter).
 */
final class LavGaussian {
    private LavGaussian() {
    }

    // CDT entries are 126-bit thresholds, each stored as two 63-bit limbs.
    private static final long[][] GAUSSIAN_CDT = {
        {2200310400551559144L, 3327841033070651387L},
        {7912151619254726620L, 380075531178589176L},
        {5167367257772081627L, 11604843442081400L},
        {5081592746475748971L, 90134450315532L},
        {6522074513864805092L, 175786317361L},
        {2579734681240182346L, 85801740L},
        {8175784047440310133L, 10472L},
        {2947787991558061753L, 0L},
        {22489665999543L, 0L},
    };

    private static final double[] EXP2_COEFFS = new double[10];

    static {
        long[] bits = {
            0x3e833b70ffa2c5d4L, 0x3eb4a480fda7e6e1L, 0x3ef01b254493363fL,
            0x3f242e0e0aa273ccL, 0x3f55d8a2334ed31bL, 0x3f83b2aa56db0f1aL,
            0x3fac6b08e11fc57eL, 0x3fcebfbdff556072L, 0x3fe62e42fefa7fe6L,
        };
        for (int i = 0; i < bits.length; i++) {
            EXP2_COEFFS[i] = Double.longBitsToDouble(bits[i]);
        }
        EXP2_COEFFS[9] = 1.0;
    }

    static long cdtSample(long low, long high) {
        low &= Long.MAX_VALUE;
        high &= Long.MAX_VALUE;
        long x = 0;
        for (long[] t : GAUSSIAN_CDT) {
            long borrow = Long.compareUnsigned(low, t[0]) < 0 ? 1 : 0;
            long borrowOut = Long.compareUnsigned(high, t[1] + borrow) < 0 ? 1 : 0;
            x += borrowOut;
        }
        return x;
    }

    private static final long MANTISSA_MASK = (1L << 52) - 1;
    private static final long DRAW_MASK = (1L << 53) - 1;
    private static final long ONE_BITS = 1023L << 52;

    static long gaussianAcceptBit(long x, long draw, int extra, double negInvK2) {
        double v = (double) x * negInvK2;
        double whole = Math.floor(v);
        double fraction = v - whole;
        double sum = EXP2_COEFFS[0];
        for (int i = 1; i < EXP2_COEFFS.length; i++) {
            sum = Math.fma(sum, fraction, EXP2_COEFFS[i]);
        }
        long res = ((long) whole << 52) + Double.doubleToLongBits(sum);
        long mantissa = (res & MANTISSA_MASK) | (1L << 52);
        long exponent = 1L << (int) ((res >>> 52) + 20 - 1023);
        long randomExp = (draw >>> 53) | ((long) extra << 11);
        int ltMantissa = Long.compareUnsigned(draw & DRAW_MASK, mantissa) < 0 ? 1 : 0;
        int ltExponent = Long.compareUnsigned(randomExp, exponent) < 0 ? 1 : 0;
        long diff = res ^ ONE_BITS;
        long equalOne = 1 ^ ((diff | -diff) >>> 63);
        return equalOne | (ltMantissa & ltExponent);
    }

    static final class Dist {
        final long k;
        final int width;
        final int words;
        final int batchSize;
        final long limit;
        final LongFunction<Long> reduce;

        Dist(long k, int width, int words, int batchSize, long limit, LongFunction<Long> reduce) {
            this.k = k;
            this.width = width;
            this.words = words;
            this.batchSize = batchSize;
            this.limit = limit;
            this.reduce = reduce;
        }
    }

    private static long mod40(long x, long k) {
        long reciprocal = (1L << 40) / k;
        long r = x - ((x * reciprocal) >>> 40) * k;
        long d = r - k;
        int borrow = Long.compareUnsigned(r, k) < 0 ? 1 : 0;
        return d + (-(long) borrow & k);
    }

    static final Dist S1 = new Dist(7, 1, 34, 256, 252, x -> (long) (int) (x % 7));
    static final Dist S2 = new Dist(308, 3, 17, 256, 16777068L, x -> (long) (int) (x % 308));
    static final Dist PHI_ETA = new Dist(258812, 5, 15, 320, 1099511537224L, x -> mod40(x, 258812));
    static final Dist PHI_ETA_M = new Dist(1227652, 5, 15, 320, 1099510911892L, x -> mod40(x, 1227652));

    private static long le64(byte[] b, int off) {
        long v = 0;
        for (int i = 0; i < 8; i++) {
            v |= (long) (b[off + i] & 0xff) << (8 * i);
        }
        return v;
    }

    /** Returns {uniform[8], signs} via holder; ok=false when batch is discarded. */
    private static boolean uniform(Dist d, byte[] tail, long[] out, int[] signsOut) {
        int signOffset = d.words * d.width;
        int signs = tail[signOffset] & 0xff;
        int n = 0;
        for (int offset = 0; offset < signOffset; offset += d.width) {
            long x = le64(pad8(tail, offset, d.width), 0);
            if (x < d.limit) {
                out[n++] = d.reduce.apply(x);
                if (n == 8) {
                    signsOut[0] = signs;
                    return true;
                }
            }
        }
        return false;
    }

    private static byte[] pad8(byte[] b, int off, int width) {
        byte[] word = new byte[8];
        System.arraycopy(b, off, word, 0, width);
        return word;
    }

    private static <T> void gaussianSamplesGeneric(int len, LavPrg ctx, Dist d, LongConsumer<T> emit) {
        byte[] batch = new byte[320];
        double negInvK2 = -1.0 / (double) (d.k * d.k);
        int written = 0;
        while (written < len) {
            byte[] fill = new byte[d.batchSize];
            ctx.fill(fill);
            System.arraycopy(fill, 0, batch, 0, d.batchSize);
            long[] uniformVals = new long[8];
            int[] signs = new int[1];
            byte[] tail = new byte[d.batchSize - 200];
            System.arraycopy(batch, 200, tail, 0, tail.length);
            if (!uniform(d, tail, uniformVals, signs)) {
                continue;
            }
            for (int i = 0; i < 8; i++) {
                int halfOff = 100 * (i / 4);
                int lane = i % 4;
                long low = le64(batch, halfOff + 8 * lane);
                long high = le64(batch, halfOff + 32 + 8 * lane);
                long draw = le64(batch, halfOff + 64 + 8 * lane);
                long y = uniformVals[i];
                long x = cdtSample(low, high) * d.k;
                long z = x + y;
                long sign = (signs[0] >>> i) & 1;
                long accepted = gaussianAcceptBit((z + x) * y, draw, batch[halfOff + 96 + lane] & 0xff, negInvK2);
                long magnitudeOrSign = z | sign;
                if ((accepted & (((magnitudeOrSign | -magnitudeOrSign) >>> 63))) != 0) {
                    long value = (z ^ -sign) + sign;
                    emit.accept(written, value);
                    written++;
                    if (written == len) {
                        return;
                    }
                }
            }
        }
    }

    private interface LongConsumer<T> {
        void accept(int index, long value);
    }

    static void sampleS1(short[] out, LavPrg ctx) {
        gaussianSamplesGeneric(out.length, ctx, S1, (idx, v) -> out[idx] = (short) v);
    }

    static void sampleS2(short[] out, LavPrg ctx) {
        gaussianSamplesGeneric(out.length, ctx, S2, (idx, v) -> out[idx] = (short) v);
    }

    static void samplePhiEta(long[] out, LavPrg ctx) {
        gaussianSamplesGeneric(out.length, ctx, PHI_ETA, (idx, v) -> out[idx] = v);
    }

    static void samplePhiEtaM(long[] out, LavPrg ctx) {
        gaussianSamplesGeneric(out.length, ctx, PHI_ETA_M, (idx, v) -> out[idx] = v);
    }

    static long rejBernoulli(long x, long draw, long k) {
        double mu = (1.0 + (1.0 / 288.0)) / Math.log(2);
        double invK2 = 1.0 / (double) (k * k);
        double v = (double) x * invK2 - mu;
        double whole = Math.floor(v);
        double fraction = v - whole;
        double sum = EXP2_COEFFS[0];
        for (int i = 1; i < EXP2_COEFFS.length; i++) {
            sum = sum * fraction + EXP2_COEFFS[i];
        }
        long res = ((long) whole << 52) + Double.doubleToLongBits(sum);
        long mantissa = (res & MANTISSA_MASK) | (1L << 52);
        long exponent = 1L << (int) (((res >>> 52) + 12 - 1023) & 63);
        long a = (res - ONE_BITS) | (ONE_BITS - res);
        long b = (1L << 63) ^ ((((draw & DRAW_MASK) - mantissa))
                & (((draw >>> 53)) - exponent));
        // Go: (1<<63 ^ ((draw&drawMask)-mantissa)&((draw>>53)-exponent))
        // where the subtractions are uint64 wrapping, then & with a.
        return a & b;
    }

    static long gaussianRejection(long x, LavPrg ctx, long k) {
        byte[] block = new byte[64];
        ctx.fill(block);
        return rejBernoulli(x, le64(block, 0), k);
    }

    static long rejPhiEta(long x, LavPrg ctx) {
        return gaussianRejection(x, ctx, PHI_ETA.k);
    }

    static long rejPhiEtaM(long x, LavPrg ctx) {
        return gaussianRejection(x, ctx, PHI_ETA_M.k);
    }
}
