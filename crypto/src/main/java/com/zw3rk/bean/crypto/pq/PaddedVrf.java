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

import com.zw3rk.bean.crypto.Vrf;
import java.util.Arrays;
import java.util.Optional;

/**
 * {@code PaddedVRF} over the classical Praos VRF, matching {@code dkaidalov/cardano-base}
 * {@code Cardano.Crypto.VRF.Padded} (commit {@code 29fef4a1}): evaluation appends {@code pad}
 * zero bytes to every proof, verification checks the padding is all zero and strips it, and
 * keys and outputs pass through unchanged — so {@code PaddedVRF 0} is the classical Praos VRF
 * with a longer name. It exists to give an IOG-profile test network's headers the size
 * contribution a post-quantum VRF proof would carry (Run D pads 6,000 bytes) without changing
 * the header type or the ledger.
 *
 * <p>Proof layout on the wire: {@code classicalProof(80) || zeros(pad)}. A proof of any other
 * length, or with a non-zero padding byte, is not a {@code PaddedVRF} proof of this padding
 * and refuses to decode ({@link #stripPadding} throws; {@link #verify} returns empty).
 */
public final class PaddedVrf {

    private PaddedVrf() {}

    /** A proved VRF result: the 64-byte output and the padded proof ({@code 80 + pad} bytes). */
    public record Result(byte[] output, byte[] proof) {
        public Result {
            output = output.clone();
            proof = proof.clone();
        }
    }

    /** The padded proof size for {@code paddingBytes} of padding. */
    public static int proofSize(int paddingBytes) {
        requireNonNegative(paddingBytes);
        return Vrf.PROOF_SIZE + paddingBytes;
    }

    /**
     * Proves {@code message} under the classical Praos secret key ({@link Vrf#SECRET_KEY_SIZE}
     * bytes) and pads the proof with {@code paddingBytes} zero bytes.
     */
    public static Result prove(byte[] secretKey, byte[] message, int paddingBytes) {
        requireNonNegative(paddingBytes);
        byte[] proof = Vrf.prove(secretKey, message);
        Optional<byte[]> output = Vrf.proofToHash(proof);
        if (output.isEmpty()) {
            throw new IllegalStateException("paddedvrf: proved proof does not decode to an output");
        }
        byte[] padded = Arrays.copyOf(proof, proof.length + paddingBytes);
        return new Result(output.get(), padded);
    }

    /**
     * Checks and strips the zero padding from {@code paddedProof}, returning the classical
     * 80-byte proof.
     *
     * @throws IllegalArgumentException when the proof has the wrong length for {@code
     *     paddingBytes} or any padding byte is non-zero
     */
    public static byte[] stripPadding(byte[] paddedProof, int paddingBytes) {
        requireNonNegative(paddingBytes);
        if (paddedProof.length != proofSize(paddingBytes)) {
            throw new IllegalArgumentException(
                    "paddedvrf: proof must be " + proofSize(paddingBytes) + " bytes for "
                            + paddingBytes + " bytes of padding, got " + paddedProof.length);
        }
        for (int i = Vrf.PROOF_SIZE; i < paddedProof.length; i++) {
            if (paddedProof[i] != 0) {
                throw new IllegalArgumentException("paddedvrf: non-zero padding");
            }
        }
        return Arrays.copyOf(paddedProof, Vrf.PROOF_SIZE);
    }

    /** Whether {@code paddedProof} is exactly a classical proof followed by zero padding. */
    public static boolean hasValidPadding(byte[] paddedProof, int paddingBytes) {
        try {
            stripPadding(paddedProof, paddingBytes);
            return true;
        } catch (RuntimeException malformed) {
            return false;
        }
    }

    /**
     * Verifies a padded proof under the classical 32-byte verification key, returning the
     * 64-byte VRF output when (and only when) the padding is well-formed and the inner Praos
     * proof verifies.
     */
    public static Optional<byte[]> verify(
            byte[] verificationKey, byte[] message, byte[] paddedProof, int paddingBytes) {
        byte[] proof;
        try {
            proof = stripPadding(paddedProof, paddingBytes);
        } catch (RuntimeException malformed) {
            return Optional.empty();
        }
        return Vrf.verify(verificationKey, message, proof);
    }

    private static void requireNonNegative(int paddingBytes) {
        if (paddingBytes < 0) {
            throw new IllegalArgumentException(
                    "paddedvrf: padding must be non-negative, got " + paddingBytes);
        }
    }
}
