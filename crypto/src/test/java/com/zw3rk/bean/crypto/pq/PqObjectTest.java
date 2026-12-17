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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import org.junit.jupiter.api.Test;

class PqObjectTest {

    @Test
    void algIdsMatchCip0206AndLocalAssignments() {
        assertEquals(0x0001, PqAlgId.ML_DSA_44.id());
        assertEquals(0x0002, PqAlgId.ML_DSA_65.id());
        assertEquals(0x0003, PqAlgId.ML_DSA_87.id());
        assertEquals(0x0004, PqAlgId.SLH_DSA_SHA2_128S.id());
        assertEquals(0xF001, PqAlgId.FN_DSA_512.id());
        assertEquals(0xF101, PqAlgId.SUM6_KES_FN_DSA_512.id());
        assertEquals(0xF102, PqAlgId.HASHED_COMPACT_SUM6_KES_FN_DSA_512.id());
        assertEquals(0xF202, PqAlgId.LAV_128_FS.id());
        assertEquals(0xF301, PqAlgId.FN_DSA_512_VOTE_LIST.id());
        assertEquals(PqAlgId.ML_DSA_65, PqAlgId.fromId(0x0002));
        assertEquals(null, PqAlgId.fromId(0x7ffe));
        assertEquals(null, PqAlgId.fromId(0x0000));
        assertEquals("ML-DSA-44", PqAlgId.ML_DSA_44.displayName());
        assertEquals("SLH-DSA-SHA2-128s", PqAlgId.SLH_DSA_SHA2_128S.displayName());
        assertEquals("LaV-128-FS", PqAlgId.LAV_128_FS.displayName());
    }

    @Test
    void encodeDecodeRoundTripPreservesHeaderAndBody() {
        byte[] body = new byte[1312];
        Arrays.fill(body, (byte) 0x81);
        byte[] obj = PqObject.encode(PqAlgId.ML_DSA_44, PqObject.Kind.PUBLIC_KEY, body);
        assertEquals(0x01, obj[0] & 0xff);
        assertEquals(0x00, obj[1] & 0xff);
        assertEquals(0x01, obj[2] & 0xff);
        assertEquals(0x01, obj[3] & 0xff);
        assertEquals(PqObject.HEADER_SIZE + 1312, obj.length);
        PqObject decoded = PqObject.decode(obj);
        assertEquals(PqAlgId.ML_DSA_44, decoded.alg());
        assertEquals(PqObject.Kind.PUBLIC_KEY, decoded.kind());
        assertArrayEquals(body, decoded.body());
        assertTrue(PqObject.isObject(obj));
    }

    @Test
    void bodySizeTableMatchesPrototype() {
        assertThrows(PqObject.MalformedObjectException.class,
                () -> PqObject.encode(PqAlgId.ML_DSA_44, PqObject.Kind.PUBLIC_KEY, new byte[1311]));
        assertThrows(PqObject.MalformedObjectException.class,
                () -> PqObject.encode(PqAlgId.ML_DSA_44, PqObject.Kind.PUBLIC_KEY, new byte[1313]));
        assertThrows(PqObject.MalformedObjectException.class,
                () -> PqObject.encode(PqAlgId.ML_DSA_44, PqObject.Kind.VRF_PROOF, new byte[1312]));
        assertEquals(2780 + 4, PqObject.encode(
                PqAlgId.SUM6_KES_FN_DSA_512, PqObject.Kind.SIGNATURE, new byte[2780]).length);
        assertEquals(1755 + 4, PqObject.encode(
                PqAlgId.HASHED_COMPACT_SUM6_KES_FN_DSA_512, PqObject.Kind.SIGNATURE,
                new byte[1755]).length);
        assertEquals(6144 + 4, PqObject.encode(
                PqAlgId.LAV_128_FS, PqObject.Kind.PUBLIC_KEY, new byte[6144]).length);
        // Bounded variable-size bodies.
        PqObject.encode(PqAlgId.FN_DSA_512_VOTE_LIST, PqObject.Kind.SIGNATURE, new byte[1]);
        PqObject.encode(PqAlgId.LAV_128_FS, PqObject.Kind.VRF_PROOF, new byte[24 * 1024]);
        assertThrows(PqObject.MalformedObjectException.class,
                () -> PqObject.encode(PqAlgId.LAV_128_FS, PqObject.Kind.VRF_PROOF,
                        new byte[24 * 1024 + 1]));
    }

    @Test
    void decodeRejectsMalformedEncodings() {
        byte[] good = PqObject.encode(PqAlgId.ML_DSA_44, PqObject.Kind.PUBLIC_KEY, new byte[1312]);
        byte[] badVersion = good.clone();
        badVersion[0] = 0x02;
        assertThrows(PqObject.MalformedObjectException.class, () -> PqObject.decode(badVersion));
        assertFalse(PqObject.isObject(badVersion));

        byte[] unknownAlg = good.clone();
        unknownAlg[1] = 0x7f;
        unknownAlg[2] = (byte) 0xfe;
        assertThrows(PqObject.MalformedObjectException.class, () -> PqObject.decode(unknownAlg));

        byte[] reserved = good.clone();
        reserved[1] = 0x00;
        reserved[2] = 0x00;
        assertThrows(PqObject.MalformedObjectException.class, () -> PqObject.decode(reserved));

        byte[] badKind = good.clone();
        badKind[3] = 0x03;
        assertThrows(PqObject.MalformedObjectException.class, () -> PqObject.decode(badKind));

        assertThrows(PqObject.MalformedObjectException.class,
                () -> PqObject.decode(new byte[3]));
        assertThrows(PqObject.MalformedObjectException.class,
                () -> PqObject.decode(new byte[0]));
        byte[] shortBody = Arrays.copyOf(good, good.length - 1);
        assertThrows(PqObject.MalformedObjectException.class, () -> PqObject.decode(shortBody));
        byte[] longBody = Arrays.copyOf(good, good.length + 1);
        assertThrows(PqObject.MalformedObjectException.class, () -> PqObject.decode(longBody));

        assertThrows(PqObject.MalformedObjectException.class,
                () -> PqObject.decodeAs(good, PqObject.Kind.SIGNATURE));
    }
}
