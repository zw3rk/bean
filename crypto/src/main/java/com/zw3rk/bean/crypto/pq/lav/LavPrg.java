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
import org.bouncycastle.crypto.digests.SHAKEDigest;
import org.bouncycastle.crypto.engines.AESEngine;
import org.bouncycastle.crypto.modes.SICBlockCipher;
import org.bouncycastle.crypto.params.KeyParameter;
import org.bouncycastle.crypto.params.ParametersWithIV;

/**
 * The reference PRG: AES-256-CTR streams starting at counter zero (with the
 * nonce in the low 64 bits of the IV, little-endian), squeezed in 64-byte
 * blocks. A draw that would cross a block boundary starts a new block,
 * discarding the remainder. Ported from gouroboros
 * {@code internal/lav/internal/core/random.go}.
 */
final class LavPrg {
    private final SICBlockCipher stream;

    private LavPrg(SICBlockCipher stream) {
        this.stream = stream;
    }

    static LavPrg newPrg(byte[] seed32, long nonce) {
        AESEngine aes = new AESEngine();
        aes.init(true, new KeyParameter(seed32));
        byte[] iv = new byte[16];
        for (int i = 0; i < 8; i++) {
            iv[i] = (byte) (nonce >>> (8 * i));
        }
        SICBlockCipher ctr = new SICBlockCipher(aes);
        ctr.init(true, new ParametersWithIV(null, iv));
        return new LavPrg(ctr);
    }

    /** Fills out with the next keystream bytes (Go: clear then XORKeyStream). */
    void fill(byte[] out) {
        Arrays.fill(out, (byte) 0);
        byte[] keystream = new byte[out.length];
        stream.processBytes(keystream, 0, out.length, keystream, 0);
        System.arraycopy(keystream, 0, out, 0, out.length);
    }

    /** A draw source with the reference's 64-byte squeeze-block behaviour. */
    static final class Draw {
        private final LavPrg prg;
        private final byte[] block = new byte[64];
        private int pos = block.length;

        Draw(LavPrg prg) {
            this.prg = prg;
        }

        long draw(int width) {
            if (pos + width > block.length) {
                prg.fill(block);
                pos = 0;
            }
            long word = 0;
            for (int i = 0; i < width; i++) {
                word |= (long) (block[pos + i] & 0xff) << (8 * i);
            }
            pos += width;
            return word;
        }

        long drawBelow(int width, long limit) {
            while (true) {
                long x = draw(width);
                if (x < limit) {
                    return x;
                }
            }
        }
    }

    Draw draw() {
        return new Draw(this);
    }

    static void sampleCRT(LavRing.Crt[] out, LavPrg ctx) {
        sampleCRTWith(out, ctx.draw());
    }

    static void sampleCRTWith(LavRing.Crt[] out, Draw draw) {
        for (LavRing.Crt crt : out) {
            for (int j = 0; j < 32; j++) {
                crt.q0[j] = (int) (draw.drawBelow(1, 244) % LavRing.Q0);
                crt.p[j] = draw.drawBelow(5, 1097498362337L) % LavRing.P;
            }
        }
    }

    /** Samples CRT elements from SHAKE256(msg), one fresh read per draw. */
    static void gCRT(LavRing.Crt[] out, byte[] msg) {
        SHAKEDigest xof = new SHAKEDigest(256);
        xof.update(msg, 0, msg.length);
        DrawLike draw = new DrawLike() {
            @Override
            long draw(int width) {
                byte[] word = new byte[width];
                xof.doOutput(word, 0, width);
                long v = 0;
                for (int i = 0; i < width; i++) {
                    v |= (long) (word[i] & 0xff) << (8 * i);
                }
                return v;
            }

            @Override
            long drawBelow(int width, long limit) {
                while (true) {
                    long x = draw(width);
                    if (x < limit) {
                        return x;
                    }
                }
            }
        };
        sampleCRTWithLike(out, draw);
    }

    // Minimal adapter so gCRT can reuse the CRT sampling loop with a
    // SHAKE-backed draw source (Go passes a plain closure).
    abstract static class DrawLike {
        abstract long draw(int width);

        long drawBelow(int width, long limit) {
            while (true) {
                long x = draw(width);
                if (x < limit) {
                    return x;
                }
            }
        }
    }

    private static void sampleCRTWithLike(LavRing.Crt[] out, DrawLike draw) {
        for (LavRing.Crt crt : out) {
            for (int j = 0; j < 32; j++) {
                crt.q0[j] = (int) (draw.drawBelow(1, 244) % LavRing.Q0);
                crt.p[j] = draw.drawBelow(5, 1097498362337L) % LavRing.P;
            }
        }
    }

    static void sampleTernary(long[][] out, LavPrg ctx) {
        Draw draw = ctx.draw();
        for (long[] poly : out) {
            for (int j = 0; j < poly.length; j++) {
                poly[j] = (long) (int) (draw.drawBelow(1, 255) % 3) - 1;
            }
        }
    }

    static void sampleHat(long[] out, LavPrg ctx) {
        sampleHatWith(out, ctx.draw());
    }

    static void sampleHatWith(long[] out, Draw draw) {
        long limit = (1L << 32) / LavRing.QHAT * LavRing.QHAT;
        for (int i = 0; i < out.length; i++) {
            out[i] = draw.drawBelow(4, limit) % LavRing.QHAT;
        }
    }

    static void sampleHatPolys(long[][] out, LavPrg ctx) {
        Draw draw = ctx.draw();
        for (long[] hat : out) {
            sampleHatWith(hat, draw);
        }
    }

    /** Eleven signed positions in each of four columns (partial Fisher-Yates). */
    static void sampleChallenge(short[] out, LavPrg ctx) {
        Arrays.fill(out, (short) 0);
        Draw draw = ctx.draw();
        long signs = draw.draw(6);
        for (int i = 0; i < 4; i++) {
            for (int j = 21; j < 32; j++) {
                int x = (int) (draw.draw(1) & 31);
                while (x > j) {
                    x = (int) (draw.draw(1) & 31);
                }
                out[4 * j + i] = out[4 * x + i];
                out[4 * x + i] = (short) (1 - 2 * (short) (signs & 1));
                signs >>>= 1;
            }
        }
    }
}
