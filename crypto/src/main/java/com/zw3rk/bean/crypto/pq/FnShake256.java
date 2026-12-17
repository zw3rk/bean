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

import org.bouncycastle.crypto.digests.SHAKEDigest;

/**
 * SHAKE256 PRNG matching go-fn-dsa {@code shake256prng}: a SHAKE256 stream
 * seeded with the given bytes, squeezed through a 136-byte buffer with the
 * reference's draw-boundary behaviour (a fresh squeeze block is started
 * whenever a draw would cross the buffer boundary).
 */
final class FnShake256 {
    private final SHAKEDigest state;
    private final byte[] buf = new byte[136];
    private int ptr;

    FnShake256(byte[] seed) {
        state = new SHAKEDigest(256);
        state.update(seed, 0, seed.length);
        ptr = buf.length;
    }

    int nextU8() {
        if (ptr == buf.length) {
            squeeze(buf);
            ptr = 0;
        }
        return buf[ptr++] & 0xff;
    }

    int nextU16() {
        if (ptr >= buf.length - 1) {
            return nextU8() | (nextU8() << 8);
        }
        int v = (buf[ptr] & 0xff) | ((buf[ptr + 1] & 0xff) << 8);
        ptr += 2;
        return v;
    }

    long nextU64() {
        if (ptr >= buf.length - 7) {
            long x = 0;
            for (int i = 0; i < 8; i++) {
                x |= (long) nextU8() << (8 * i);
            }
            return x;
        }
        long x = 0;
        for (int i = 0; i < 8; i++) {
            x |= (long) (buf[ptr + i] & 0xff) << (8 * i);
        }
        ptr += 8;
        return x;
    }

    // BC SHAKEDigest squeezes via doOutput; repeated doOutput calls
    // continue the stream (the digest is not reset by doOutput).
    private void squeeze(byte[] out) {
        state.doOutput(out, 0, out.length);
    }
}
