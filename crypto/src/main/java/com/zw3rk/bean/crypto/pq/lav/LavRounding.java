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
 * Low-digit rounding gadget for the LaV rounding proof, ported from
 * {@code internal/lav/internal/core/rounding.go}. The gadget weights are
 * 1, 3, 9, 17 (plus the +30 offset); where two decompositions are possible
 * the reference fixes the one tabulated here.
 */
public final class LavRounding {
    private LavRounding() {
    }

    static final int[][] Q0_DIGITS = {
        {-1, -1, -1, -1},
        {0, -1, -1, -1},
        {1, -1, -1, -1},
        {-1, 0, -1, -1},
        {0, 0, -1, -1},
        {1, 0, -1, -1},
        {-1, 1, -1, -1},
        {0, 1, -1, -1},
        {1, 1, -1, -1},
        {-1, -1, 0, -1},
        {0, -1, 0, -1},
        {1, -1, 0, -1},
        {-1, 0, 0, -1},
        {0, 0, 0, -1},
        {1, 0, 0, -1},
        {-1, 1, 0, -1},
        {0, 1, 0, -1},
        {-1, -1, -1, 0},
        {0, -1, -1, 0},
        {1, -1, -1, 0},
        {-1, 0, -1, 0},
        {0, 0, -1, 0},
        {1, 0, -1, 0},
        {-1, 1, -1, 0},
        {0, 1, -1, 0},
        {1, 1, -1, 0},
        {-1, -1, 0, 0},
        {0, -1, 0, 0},
        {1, -1, 0, 0},
        {-1, 0, 0, 0},
        {0, 0, 0, 0},
        {1, 0, 0, 0},
        {-1, 1, 0, 0},
        {0, 1, 0, 0},
        {1, 1, 0, 0},
        {-1, -1, 1, 0},
        {0, -1, 1, 0},
        {1, -1, 1, 0},
        {-1, 0, 1, 0},
        {0, 0, 1, 0},
        {1, 0, 1, 0},
        {-1, 1, 1, 0},
        {0, 1, 1, 0},
        {1, 1, 1, 0},
        {0, -1, 0, 1},
        {1, -1, 0, 1},
        {-1, 0, 0, 1},
        {0, 0, 0, 1},
        {1, 0, 0, 1},
        {-1, 1, 0, 1},
        {0, 1, 0, 1},
        {1, 1, 0, 1},
        {-1, -1, 1, 1},
        {0, -1, 1, 1},
        {1, -1, 1, 1},
        {-1, 0, 1, 1},
        {0, 0, 1, 1},
        {1, 0, 1, 1},
        {-1, 1, 1, 1},
        {0, 1, 1, 1},
        {1, 1, 1, 1},
    };

    static long[] decomposeQ0(long x) {
        long[] out = new long[4];
        for (int i = 0; i < 61; i++) {
            long diff = (long) i ^ x;
            long mask = ~((diff | -diff) >> 63);
            for (int j = 0; j < 4; j++) {
                out[j] |= Q0_DIGITS[i][j] & mask;
            }
        }
        return out;
    }

    static final long[][] G1 = new long[32][32];
    static final long[][] G2 = new long[32][128];

    static {
        long[] gadget = {1, 3, 9, 17};
        for (int i = 0; i < 32; i++) {
            G1[i][i] = 1;
            System.arraycopy(gadget, 0, G2[i], 4 * i, 4);
        }
    }

    static LavPlus.Relation roundingRelation(LavRing.Crt[] b, long[] v) {
        LavRing.Crt negOne = new LavRing.Crt();
        negOne.q0[0] = 60;
        negOne.p[0] = 773725730L;
        LavPlus.Relation rel = new LavPlus.Relation();
        rel.a = b;
        rel.b = negOne;
        rel.t = LavRing.roundToCRT(v);
        return rel;
    }

    static boolean roundingProve(RoundProof out, LavLanes.Params pp, LavRing.Crt[] b,
            long[] v, long[][] s, LavPrg rng, LavPlus.Rho rho) {
        LavPlus.Relation rel = roundingRelation(b, v);
        LavRing.Crt[] sCRT = new LavRing.Crt[s.length];
        for (int i = 0; i < s.length; i++) {
            sCRT[i] = LavRing.toCRT(s[i]);
        }
        LavRing.Crt eCRT = LavRing.crtDot(b, sCRT);
        eCRT = LavRing.crtSub(eCRT, rel.t);
        long[] e = LavRing.fromCRT(eCRT);
        long[] witness = new long[192];
        long[] u = new long[32];
        LavGaussian.samplePhiEtaM(u, rng);
        System.arraycopy(u, 0, witness, 0, 32);
        for (int i = 0; i < 32; i++) {
            long[] digits = decomposeQ0(e[i]);
            System.arraycopy(digits, 0, witness, 64 + 4 * i, 4);
            e[i] = e[i] - LavRing.Q0 / 2;
        }
        System.arraycopy(e, 0, witness, 32, 32);
        short[][] sec = new short[22][];
        for (int i = 0; i < 22; i++) {
            sec[i] = new short[128];
        }
        LavLanes.lanesCommit(out.t, sec, pp, witness, rng);
        return LavPlus.plusProve(out.pi, rel, pp, out.t, sec, s, e, u, witness, rng, rho);
    }

    static boolean roundingVerify(LavLanes.Params pp, LavRing.Crt[] b, long[] v,
            RoundProof in, LavPlus.Rho rho) {
        LavPlus.Relation rel = roundingRelation(b, v);
        return LavPlus.plusVerify(in.pi, rel, pp, in.t, rho);
    }

    public static final class RoundProof {
        final LavLanes.Commitment t = new LavLanes.Commitment();
        final LavPlus.PlusProof pi = new LavPlus.PlusProof();
    }
}
