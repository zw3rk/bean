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

import java.util.Arrays;

/**
 * A CIP-0206 versioned object: {@code version(0x01) || algId(uint16 BE) ||
 * kind(1 byte) || body}. The verifier always reads the scheme from algId,
 * never from a field's length. Encoding and validation match gouroboros
 * {@code pqcrypto/object.go} byte-for-byte, including the exact body-size
 * table and the bounded variable-size bodies (vote list, LaV proof).
 */
public final class PqObject {

    /** The only supported object encoding version. */
    public static final int VERSION = 0x01;

    /** Size of the version, algId and kind header. */
    public static final int HEADER_SIZE = 4;

    /** What an object's body holds. CIP-0206 defines only kinds 0x01 and
     *  0x02; the VRF proof kind is valid only for local VRF identifiers. */
    public enum Kind {
        PUBLIC_KEY(0x01),
        SIGNATURE(0x02),
        VRF_PROOF(0x03);

        private final int id;

        Kind(int id) {
            this.id = id;
        }

        public int id() {
            return id;
        }

        public static Kind fromId(int id) {
            for (Kind kind : values()) {
                if (kind.id == id) {
                    return kind;
                }
            }
            return null;
        }
    }

    /** Thrown when an object's encoding is malformed, as distinct from a
     *  well-formed signature that does not verify. Mirrors the pq-prototype
     *  {@code ErrMalformed}. */
    public static class MalformedObjectException extends IllegalArgumentException {
        public MalformedObjectException(String message) {
            super(message);
        }
    }

    private record BodySize(int min, int max) {
    }

    private static BodySize exact(int n) {
        return new BodySize(n, n);
    }

    // Body-size table transcribed from pqcrypto/object.go algSpecs.
    private static BodySize bodySize(PqAlgId alg, Kind kind) {
        if (alg == null || kind == null) {
            return null;
        }
        switch (alg) {
            case ML_DSA_44:
                if (kind == Kind.PUBLIC_KEY) return exact(1312);
                if (kind == Kind.SIGNATURE) return exact(2420);
                return null;
            case ML_DSA_65:
                if (kind == Kind.PUBLIC_KEY) return exact(1952);
                if (kind == Kind.SIGNATURE) return exact(3309);
                return null;
            case ML_DSA_87:
                if (kind == Kind.PUBLIC_KEY) return exact(2592);
                if (kind == Kind.SIGNATURE) return exact(4627);
                return null;
            case SLH_DSA_SHA2_128S:
                if (kind == Kind.PUBLIC_KEY) return exact(32);
                if (kind == Kind.SIGNATURE) return exact(7856);
                return null;
            case FN_DSA_512:
                if (kind == Kind.PUBLIC_KEY) return exact(897);
                if (kind == Kind.SIGNATURE) return exact(666);
                return null;
            case SUM6_KES_FN_DSA_512:
                if (kind == Kind.PUBLIC_KEY) return exact(32);
                if (kind == Kind.SIGNATURE) return exact(2780);
                return null;
            case HASHED_COMPACT_SUM6_KES_FN_DSA_512:
                if (kind == Kind.PUBLIC_KEY) return exact(32);
                if (kind == Kind.SIGNATURE) return exact(1755);
                return null;
            case HASHED_COMPACT_SUM6_KES_ML_DSA_44:
                if (kind == Kind.PUBLIC_KEY) return exact(32);
                if (kind == Kind.SIGNATURE) return exact(3924);
                return null;
            case FN_DSA_512_VOTE_LIST:
                if (kind == Kind.SIGNATURE) return new BodySize(1, 2 << 20);
                return null;
            case LAV_128_FS:
                if (kind == Kind.PUBLIC_KEY) return exact(6144);
                if (kind == Kind.VRF_PROOF) return new BodySize(1, 24 * 1024);
                return null;
            default:
                return null;
        }
    }

    private static void checkBody(PqAlgId alg, int algIdValue, Kind kind, int kindId, int n) {
        if (alg == null) {
            throw new MalformedObjectException(
                    "pqcrypto: malformed object: unsupported identifier 0x"
                            + String.format("%04x", algIdValue));
        }
        BodySize size = bodySize(alg, kind);
        if (size == null) {
            throw new MalformedObjectException(
                    "pqcrypto: malformed object: kind 0x" + String.format("%02x", kindId)
                            + " is not valid for " + alg.displayName());
        }
        if (n < size.min() || n > size.max()) {
            if (size.min() == size.max()) {
                throw new MalformedObjectException(
                        "pqcrypto: malformed object: " + alg.displayName() + " body is " + n
                                + " bytes, want " + size.min());
            }
            throw new MalformedObjectException(
                    "pqcrypto: malformed object: " + alg.displayName() + " body is " + n
                            + " bytes, want " + size.min() + " to " + size.max());
        }
    }

    private final PqAlgId alg;
    private final Kind kind;
    private final byte[] body;

    private PqObject(PqAlgId alg, Kind kind, byte[] body) {
        this.alg = alg;
        this.kind = kind;
        this.body = body;
    }

    public PqAlgId alg() {
        return alg;
    }

    public Kind kind() {
        return kind;
    }

    /** The object body (a copy). */
    public byte[] body() {
        return body.clone();
    }

    /** Builds a versioned object. Rejects a body whose length does not
     *  match the scheme. */
    public static byte[] encode(PqAlgId alg, Kind kind, byte[] body) {
        int algIdValue = alg == null ? 0 : alg.id();
        checkBody(alg, algIdValue, kind, kind == null ? 0 : kind.id(), body.length);
        byte[] out = new byte[HEADER_SIZE + body.length];
        out[0] = (byte) VERSION;
        out[1] = (byte) (alg.id() >>> 8);
        out[2] = (byte) alg.id();
        out[3] = (byte) kind.id();
        System.arraycopy(body, 0, out, HEADER_SIZE, body.length);
        return out;
    }

    /** Parses and validates a versioned object. */
    public static PqObject decode(byte[] b) {
        if (b.length < HEADER_SIZE) {
            throw new MalformedObjectException(
                    "pqcrypto: malformed object: " + b.length + " bytes is shorter than the header");
        }
        if (b[0] != (byte) VERSION) {
            throw new MalformedObjectException(
                    "pqcrypto: malformed object: unsupported version 0x"
                            + String.format("%02x", b[0] & 0xff));
        }
        int algIdValue = ((b[1] & 0xff) << 8) | (b[2] & 0xff);
        int kindId = b[3] & 0xff;
        PqAlgId alg = PqAlgId.fromId(algIdValue);
        Kind kind = Kind.fromId(kindId);
        byte[] body = Arrays.copyOfRange(b, HEADER_SIZE, b.length);
        checkBody(alg, algIdValue, kind, kindId, body.length);
        return new PqObject(alg, kind, body);
    }

    /** Decodes and requires the given kind. */
    public static PqObject decodeAs(byte[] b, Kind kind) {
        PqObject obj = decode(b);
        if (obj.kind != kind) {
            throw new MalformedObjectException(
                    "pqcrypto: malformed object: kind 0x" + String.format("%02x", obj.kind.id())
                            + ", want 0x" + String.format("%02x", kind.id()));
        }
        return obj;
    }

    /** Reports whether b is a well-formed versioned object of any kind. */
    public static boolean isObject(byte[] b) {
        try {
            decode(b);
            return true;
        } catch (MalformedObjectException e) {
            return false;
        }
    }

    @Override
    public boolean equals(Object other) {
        if (!(other instanceof PqObject that)) {
            return false;
        }
        return alg == that.alg && kind == that.kind && Arrays.equals(body, that.body);
    }

    @Override
    public int hashCode() {
        int h = 31 * alg.hashCode() + kind.hashCode();
        return 31 * h + Arrays.hashCode(body);
    }

    @Override
    public String toString() {
        return "PqObject[" + alg.displayName() + " " + kind + " body=" + body.length + "B]";
    }
}
