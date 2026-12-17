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

import java.nio.charset.StandardCharsets;
import org.bouncycastle.crypto.digests.SHAKEDigest;

/**
 * Lav128FS Fiat-Shamir transcript, ported from gouroboros
 * {@code internal/lav/internal/core/fs.go}. The hash layout follows the
 * RustCrypto Lav128Compact round structure, but every domain string is
 * distinct ("BlinkLabs/LaV/Lav128FS/v1/"), so a Lav128FS transcript can
 * never be mistaken for a Lav128Compact one.
 */
final class LavFs {
    private LavFs() {
    }

    static final String FS_DOMAIN = "BlinkLabs/LaV/Lav128FS/v1/";
    static final String FS_OUTER_DOMAIN = FS_DOMAIN + "outer\u0000";

    private static SHAKEDigest fsHash(String label, byte[] initial) {
        SHAKEDigest h = new SHAKEDigest(256);
        byte[] dom = (FS_DOMAIN + label + "\u0000").getBytes(StandardCharsets.UTF_8);
        h.update(dom, 0, dom.length);
        h.update(initial, 0, initial.length);
        return h;
    }

    private static void outerPolyHash(SHAKEDigest h, long[] poly) {
        byte[] block = new byte[32 * 8];
        for (int i = 0; i < 32; i++) {
            long x = poly[i];
            for (int b = 0; b < 8; b++) {
                block[8 * i + b] = (byte) (x >>> (8 * b));
            }
        }
        h.update(block, 0, block.length);
    }

    private static void innerPolyHash(SHAKEDigest h, long[] poly) {
        byte[] block = new byte[128 * 4];
        for (int i = 0; i < 128; i++) {
            long x = poly[i];
            for (int b = 0; b < 4; b++) {
                block[4 * i + b] = (byte) (x >>> (8 * b));
            }
        }
        h.update(block, 0, block.length);
    }

    private static byte[] fsDigest(SHAKEDigest h) {
        byte[] out = new byte[32];
        h.doOutput(out, 0, 32);
        return out;
    }

    /** Binds setup seed, verification key, claimed output and message. */
    static byte[] fsStatement(byte[] setup, long[][] key, long[] value, byte[] msg) {
        SHAKEDigest h = fsHash("statement", setup);
        for (long[] poly : key) {
            outerPolyHash(h, poly);
        }
        outerPolyHash(h, value);
        h.update(msg, 0, msg.length);
        return fsDigest(h);
    }

    /** Hedges the prover's randomness with the statement. */
    static byte[] fsCoins(byte[] seed, byte[] statement) {
        SHAKEDigest h = fsHash("coins", seed);
        h.update(statement, 0, statement.length);
        return fsDigest(h);
    }

    static byte[] fsInnerStatement(byte[] outer, long[][] z, long[] f) {
        SHAKEDigest h = fsHash("inner", outer);
        for (long[] poly : z) {
            outerPolyHash(h, poly);
        }
        outerPolyHash(h, f);
        return fsDigest(h);
    }

    /**
     * Derives alpha and gamma from the first message and the full
     * commitment masks w. alpha holds the first four of six hats.
     */
    static byte[] fsFirstRound(byte[] base, long[] tn0, long[][] w, long[][] alpha, long[] gamma) {
        SHAKEDigest h = fsHash("round1", base);
        innerPolyHash(h, tn0);
        for (long[] poly : w) {
            innerPolyHash(h, poly);
        }
        byte[] seed = fsDigest(h);
        LavPrg.sampleHatPolys(alpha, LavPrg.newPrg(seed, 0));
        LavPrg.sampleHat(gamma, LavPrg.newPrg(seed, 1));
        return seed;
    }

    /** Binds the remaining prover messages; the digest is the transmitted proof seed. */
    static byte[] fsLastRound(byte[] first, long[][] tn, long[] hHat, long[] v, long[] vPrime) {
        SHAKEDigest state = fsHash("round2", first);
        innerPolyHash(state, tn[1]);
        innerPolyHash(state, tn[2]);
        innerPolyHash(state, hHat);
        innerPolyHash(state, v);
        innerPolyHash(state, vPrime);
        return fsDigest(state);
    }

    static short[] fsChallenge(byte[] seed) {
        short[] c = new short[128];
        LavPrg.sampleChallenge(c, LavPrg.newPrg(seed, 2));
        return c;
    }
}
