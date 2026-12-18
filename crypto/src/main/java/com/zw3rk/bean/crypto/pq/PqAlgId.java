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

import java.util.HashMap;
import java.util.Map;

/**
 * CIP-0206 algorithm identifiers for versioned post-quantum objects.
 * Identifiers 0x0001 to 0x0004 are assigned by CIP-0206; identifiers from
 * 0xF000 are local to the pq-prototype naming and carry no meaning outside
 * it. These values match gouroboros {@code pqcrypto/object.go}.
 */
public enum PqAlgId {
    /** ML-DSA-44 (FIPS 204), assigned by CIP-0206. */
    ML_DSA_44(0x0001, "ML-DSA-44"),
    /** ML-DSA-65 (FIPS 204), assigned by CIP-0206. */
    ML_DSA_65(0x0002, "ML-DSA-65"),
    /** ML-DSA-87 (FIPS 204), assigned by CIP-0206. */
    ML_DSA_87(0x0003, "ML-DSA-87"),
    /** SLH-DSA-SHA2-128s (FIPS 205), assigned by CIP-0206. */
    SLH_DSA_SHA2_128S(0x0004, "SLH-DSA-SHA2-128s"),
    /** FN-DSA-512 as implemented by go-fn-dsa (FIPS 206 draft). Local identifier. */
    FN_DSA_512(0xF001, "FN-DSA-512"),
    /** Sum6KES over an FN-DSA-512 leaf. Local identifier. */
    SUM6_KES_FN_DSA_512(0xF101, "Sum6KES-FN-DSA-512"),
    /** Hashed compact Sum6KES over an FN-DSA-512 leaf. Local identifier. */
    HASHED_COMPACT_SUM6_KES_FN_DSA_512(0xF102, "HashedCompactSum6KES-FN-DSA-512"),
    /**
     * HashedCompactSum6KES over an ML-DSA-44 leaf (IOG pq-kes {@code
     * HashedCompactSum6KES MLDSA44DSIGN Blake2b_256}): 32-byte root key, 3,924-byte signature.
     * Local identifier; the IOG profile carries both raw on the wire, never as an object.
     */
    HASHED_COMPACT_SUM6_KES_ML_DSA_44(0xF103, "HashedCompactSum6KES-ML-DSA-44"),
    /**
     * LaV lattice VRF at its 128-bit parameter set with transcript-derived
     * inner challenges (Lav128FS v1). Local identifier.
     */
    LAV_128_FS(0xF202, "LaV-128-FS"),
    /**
     * Leios certificate body for networks that vote with FN-DSA-512. Local
     * identifier; the body layout belongs to the certificate verifier.
     */
    FN_DSA_512_VOTE_LIST(0xF301, "FN-DSA-512-VoteList");

    private static final Map<Integer, PqAlgId> BY_ID = new HashMap<>();

    static {
        for (PqAlgId alg : values()) {
            BY_ID.put(alg.id, alg);
        }
    }

    private final int id;
    private final String displayName;

    PqAlgId(int id, String displayName) {
        this.id = id;
        this.displayName = displayName;
    }

    /** The big-endian uint16 identifier carried in the object header. */
    public int id() {
        return id;
    }

    /** The scheme name, matching the pq-prototype naming. */
    public String displayName() {
        return displayName;
    }

    @Override
    public String toString() {
        return displayName;
    }

    /** Returns the identifier for a numeric algId, or null if unassigned. */
    public static PqAlgId fromId(int id) {
        return BY_ID.get(id);
    }

    /** Formats an unassigned numeric identifier as {@code AlgID(0x....)}. */
    public static String formatUnknown(int id) {
        return String.format("AlgID(0x%04x)", id);
    }
}
