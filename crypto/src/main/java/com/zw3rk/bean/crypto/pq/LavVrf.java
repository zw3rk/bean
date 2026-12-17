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

import com.zw3rk.bean.crypto.pq.lav.LavCore;
import com.zw3rk.bean.crypto.pq.lav.LavEncoding;
import com.zw3rk.bean.crypto.pq.lav.LavRounding;
import java.security.SecureRandom;

/**
 * LaV lattice VRF (Lav128FS) with CIP-0206 object wrappers, mirroring
 * gouroboros {@code pqcrypto/vrf.go} over {@code internal/lav}. The public
 * setup is expanded from a 32-byte seed shared by every VRF key on a
 * network; keys derive deterministically from 32-byte seeds; the VRF
 * output is a deterministic function of key and message, while proofs are
 * randomized. Key expansion itself is in the {@code lav} subpackage.
 */
public final class LavVrf {
    private LavVrf() {
    }

    /** LaV proving-key seed size; also the public-parameter seed size. */
    public static final int SEED_SIZE = 32;

    /** LaV output size in bytes. */
    public static final int OUTPUT_SIZE = LavCore.OUTPUT_SIZE;

    /** Result of a prove operation: raw output plus proof object bytes. */
    public record ProveResult(byte[] output, byte[] proofObject) {
    }

    /** The LaV public setup shared by every VRF key on a network. */
    public static final class Params {
        final LavCore.PublicParams core;

        public Params(byte[] seed32) {
            if (seed32.length != SEED_SIZE) {
                throw new IllegalArgumentException(
                        "lav: seed must be " + SEED_SIZE + " bytes, got " + seed32.length);
            }
            this.core = new LavCore.PublicParams(seed32.clone());
        }

        /** Derives the verification key object for a proving-key seed. */
        public byte[] publicKeyObject(byte[] seed32) {
            LavCore.ProvingKey sk = newProvingKey(seed32);
            return PqObject.encode(PqAlgId.LAV_128_FS, PqObject.Kind.PUBLIC_KEY,
                    sk.vk.bytes());
        }

        /** Raw verification key bytes for a proving-key seed. */
        public byte[] publicKey(byte[] seed32) {
            return newProvingKey(seed32).vk.bytes();
        }

        LavCore.ProvingKey newProvingKey(byte[] seed32) {
            if (seed32.length != SEED_SIZE) {
                throw new IllegalArgumentException(
                        "lav: seed must be " + SEED_SIZE + " bytes, got " + seed32.length);
            }
            return LavCore.newProvingKey(core, seed32.clone());
        }

        /** Parses a raw verification key under this setup. */
        public byte[] parseVerifyingKey(byte[] bytes) {
            return LavCore.parseVerifyingKey(core, bytes).bytes();
        }

        /**
         * Evaluates the VRF on msg with fresh proof randomness. Returns the
         * raw output and the proof as a versioned object.
         */
        public ProveResult prove(byte[] seed32, byte[] msg) {
            byte[] evalSeed = new byte[SEED_SIZE];
            new SecureRandom().nextBytes(evalSeed);
            return proveWithSeed(seed32, msg, evalSeed);
        }

        /** Deterministic prove with an explicit 32-byte eval seed (KAT form). */
        public ProveResult proveWithSeed(byte[] seed32, byte[] msg, byte[] evalSeed32) {
            if (evalSeed32.length != SEED_SIZE) {
                throw new IllegalArgumentException(
                        "lav: eval seed must be " + SEED_SIZE + " bytes, got " + evalSeed32.length);
            }
            LavCore.ProvingKey sk = newProvingKey(seed32);
            LavCore.ProveResult result = LavCore.prove(sk, msg, evalSeed32.clone());
            byte[] proofBytes = LavEncoding.encodeProof(result.proof);
            byte[] proofObj = PqObject.encode(PqAlgId.LAV_128_FS, PqObject.Kind.VRF_PROOF,
                    proofBytes);
            return new ProveResult(LavCore.outputBytes(result.output), proofObj);
        }

        /**
         * Checks that output is the VRF value of msg under the key object and
         * that the proof object proves it. Malformed inputs throw
         * {@link PqObject.MalformedObjectException}; a well-formed claim
         * that fails verification returns false.
         */
        public boolean verifyObject(byte[] pkObj, byte[] msg, byte[] output, byte[] proofObj) {
            PqObject pk = PqObject.decodeAs(pkObj, PqObject.Kind.PUBLIC_KEY);
            PqObject pr = PqObject.decodeAs(proofObj, PqObject.Kind.VRF_PROOF);
            if (pk.alg() != PqAlgId.LAV_128_FS || pr.alg() != PqAlgId.LAV_128_FS) {
                throw new PqObject.MalformedObjectException(
                        "pqcrypto: malformed object: key is " + algName(pk.alg())
                                + ", proof is " + algName(pr.alg()) + ", want LaV-128-FS");
            }
            LavCore.VerifyingKey vk;
            try {
                vk = LavCore.parseVerifyingKey(core, pk.body());
            } catch (LavCore.EncodingException e) {
                throw new PqObject.MalformedObjectException(
                        "pqcrypto: malformed object: " + e.getMessage());
            }
            long[] value;
            try {
                value = LavCore.parseOutput(output);
            } catch (LavCore.EncodingException e) {
                throw new PqObject.MalformedObjectException(
                        "pqcrypto: malformed object: " + e.getMessage());
            }
            LavRounding.RoundProof proof;
            try {
                proof = LavEncoding.decodeProof(pr.body());
            } catch (LavEncoding.BadEncoding e) {
                throw new PqObject.MalformedObjectException(
                        "pqcrypto: malformed object: " + e.getMessage());
            }
            return LavCore.verify(vk, msg, value, proof);
        }

        /**
         * Raw-form verification against a claimed output: returns the
         * output when the proof checks, null when it does not, and throws
         * {@link PqObject.MalformedObjectException} on malformed encodings.
         */
        public byte[] verify(byte[] pkBytes, byte[] msg, byte[] output,
                byte[] proofBytes) {
            LavCore.VerifyingKey vk;
            try {
                vk = LavCore.parseVerifyingKey(core, pkBytes);
            } catch (LavCore.EncodingException e) {
                throw new PqObject.MalformedObjectException(
                        "pqcrypto: malformed object: " + e.getMessage());
            }
            long[] value;
            try {
                value = LavCore.parseOutput(output);
            } catch (LavCore.EncodingException e) {
                throw new PqObject.MalformedObjectException(
                        "pqcrypto: malformed object: " + e.getMessage());
            }
            LavRounding.RoundProof proof;
            try {
                proof = LavEncoding.decodeProof(proofBytes);
            } catch (LavEncoding.BadEncoding e) {
                throw new PqObject.MalformedObjectException(
                        "pqcrypto: malformed object: " + e.getMessage());
            }
            return LavCore.verify(vk, msg, value, proof) ? output.clone() : null;
        }
    }

    private static String algName(PqAlgId alg) {
        return alg == null ? "AlgID(0x0000)" : alg.displayName();
    }

    /** Expands a public setup from its seed. */
    public static Params newParams(byte[] seed32) {
        return new Params(seed32);
    }

    /** Parses and validates a raw LaV output (32 little-endian coefficients). */
    public static byte[] parseOutput(byte[] bytes) {
        try {
            return LavCore.outputBytes(LavCore.parseOutput(bytes));
        } catch (LavCore.EncodingException e) {
            throw new PqObject.MalformedObjectException(
                    "pqcrypto: malformed object: " + e.getMessage());
        }
    }

    /** Encodes a decoded proof back to canonical bytes (round-trip check helper). */
    public static byte[] encodeProofBytes(byte[] proofBytes) {
        LavRounding.RoundProof proof = LavEncoding.decodeProof(proofBytes);
        return LavEncoding.encodeProof(proof);
    }

}
