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
import java.util.Arrays;

/**
 * Canonical MSB-first Lav128FS v1 proof encoding, ported from gouroboros
 * {@code internal/lav/internal/core/encoding.go}. The parser walks
 * fixed-size fields and stops unary runs at their bound; decoding checks
 * coefficient ranges, exact consumption and zero padding.
 */
public final class LavEncoding {
    private LavEncoding() {
    }

    static final byte[] FS_MAGIC = "LaVF\u0001".getBytes(StandardCharsets.UTF_8);

    public static class BadEncoding extends RuntimeException {
        BadEncoding(String message) {
            super(message);
        }
    }

    public static byte[] encodeProof(LavRounding.RoundProof proof) {
        BitWire wire = new BitWire(false, null);
        wire.rawBytes(FS_MAGIC);
        wire.rawBytes(proof.pi.lanes.seed);
        wire.proof(proof);
        return wire.toByteArray();
    }

    public static LavRounding.RoundProof decodeProof(byte[] data) {
        if (data.length < FS_MAGIC.length + 32 || !startsWith(data, FS_MAGIC)) {
            throw new BadEncoding("lav: invalid proof encoding");
        }
        LavRounding.RoundProof proof = new LavRounding.RoundProof();
        System.arraycopy(data, FS_MAGIC.length, proof.pi.lanes.seed, 0, 32);
        byte[] rest = Arrays.copyOfRange(data, FS_MAGIC.length + 32, data.length);
        BitWire wire = new BitWire(true, rest);
        wire.proof(proof);
        if (wire.bad || (wire.pos + 7) / 8 != rest.length
                || wire.bits(0, (-wire.pos) & 7) != 0) {
            throw new BadEncoding("lav: invalid proof encoding");
        }
        return proof;
    }

    private static boolean startsWith(byte[] data, byte[] prefix) {
        if (data.length < prefix.length) {
            return false;
        }
        for (int i = 0; i < prefix.length; i++) {
            if (data[i] != prefix[i]) {
                return false;
            }
        }
        return true;
    }

    private enum Code {
        CHALLENGE, RESIDUE, OUTER_Z, OUTER_F, INNER_Z
    }

    static final class BitWire {
        private byte[] data;
        private int pos;
        private final boolean reading;
        boolean bad;

        BitWire(boolean reading, byte[] data) {
            this.reading = reading;
            this.data = reading ? data : new byte[24000];
        }

        byte[] toByteArray() {
            return Arrays.copyOf(data, (pos + 7) / 8);
        }

        void rawBytes(byte[] b) {
            if (reading) {
                return;
            }
            if (pos % 8 != 0) {
                throw new IllegalStateException("raw bytes at unaligned position");
            }
            ensure(pos / 8 + b.length);
            System.arraycopy(b, 0, data, pos / 8, b.length);
            pos += 8 * b.length;
        }

        private void ensure(int byteCount) {
            if (byteCount > data.length) {
                data = Arrays.copyOf(data, Math.max(byteCount, data.length * 2));
            }
        }

        int bits(int value, int width) {
            int outBits = 0;
            for (int i = width - 1; i >= 0; i--) {
                int at = pos / 8;
                int shift = 7 - (pos % 8);
                if (reading) {
                    if (at >= data.length) {
                        bad = true;
                        return 0;
                    }
                    outBits = (outBits << 1) | ((data[at] >>> shift) & 1);
                } else {
                    ensure(at + 1);
                    if (((value >>> i) & 1) != 0) {
                        data[at] |= (byte) (1 << shift);
                    } else {
                        data[at] &= (byte) ~(1 << shift);
                    }
                }
                pos++;
            }
            return outBits;
        }

        int truncated(int value, int width, int shortBound) {
            if (reading) {
                int prefix = bits(0, width);
                if (prefix < shortBound) {
                    return prefix;
                }
                return 2 * prefix + bits(0, 1) - shortBound;
            }
            if (value < shortBound) {
                bits(value, width);
            } else {
                bits(value + shortBound, width + 1);
            }
            return 0;
        }

        int rice(int value, int k, int bound) {
            int x = bits(value, k);
            if (reading) {
                while (!bad && x <= bound) {
                    if (bits(0, 1) == 1) {
                        return x;
                    }
                    x += 1 << k;
                }
                bad = true;
                return 0;
            }
            for (int i = value >>> k; i > 0; i--) {
                bits(0, 1);
            }
            bits(1, 1);
            return 0;
        }

        long coefficient(Code code, long x) {
            long sign = x >>> 63;
            switch (code) {
                case CHALLENGE: {
                    long mag = x < 0 ? -x : x;
                    int word = bits((int) ((sign << 4) | ((mag - 1) & 15)), 5);
                    long value = (word & 15) + 1;
                    if ((word & 16) != 0) {
                        value = -value;
                    }
                    return value;
                }
                case RESIDUE:
                    return truncated((int) x, 26, (int) ((1 << 27) - LavRing.QHAT));
                default: {
                    int k;
                    int bound;
                    switch (code) {
                        case OUTER_Z:
                            k = 17;
                            bound = (int) LavPlus.PHI_ETA_BOUND;
                            break;
                        case OUTER_F:
                            k = 19;
                            bound = (int) LavPlus.PHI_ETA_M_BOUND;
                            break;
                        case INNER_Z:
                            k = 7;
                            bound = 32768;
                            break;
                        default:
                            throw new IllegalStateException("unknown coefficient code");
                    }
                    long mag = x < 0 ? -x : x;
                    int s = bits((int) sign, 1);
                    long m = rice((int) mag, k, bound);
                    if (s == 1) {
                        if (m == 0) {
                            bad = true;
                        }
                        return -m;
                    }
                    return m;
                }
            }
        }

        void wireLongs(Code code, long[] coeffs) {
            for (int i = 0; i < coeffs.length; i++) {
                if (bad) {
                    return;
                }
                long value = coefficient(code, coeffs[i]);
                if (reading) {
                    coeffs[i] = value;
                }
            }
        }

        void wireShorts(Code code, short[] coeffs) {
            for (int i = 0; i < coeffs.length; i++) {
                if (bad) {
                    return;
                }
                long value = coefficient(code, coeffs[i]);
                if (reading) {
                    if (value != (short) value) {
                        bad = true;
                        return;
                    }
                    coeffs[i] = (short) value;
                }
            }
        }

        void hats(long[][] polys) {
            for (long[] poly : polys) {
                wireLongs(Code.RESIDUE, poly);
            }
        }

        void proof(LavRounding.RoundProof p) {
            wireLongs(Code.CHALLENGE, p.pi.c);
            for (int i = 0; i < 40; i++) {
                wireLongs(Code.OUTER_Z, p.pi.z[i]);
            }
            wireLongs(Code.OUTER_F, p.pi.f);
            hats(p.t.t0);
            hats(p.t.t);
            hats(p.pi.lanes.tn);
            wireLongs(Code.RESIDUE, p.pi.lanes.h);
            for (int i = 0; i < 22; i++) {
                wireShorts(Code.INNER_Z, p.pi.lanes.z[i]);
            }
        }
    }
}
