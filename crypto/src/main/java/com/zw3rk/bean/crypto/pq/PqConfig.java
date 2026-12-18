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
 * Per-network post-quantum setting, mirroring gouroboros {@code pqcrypto
 * .Config}: a disabled config leaves a network on classical cryptography
 * exactly as before; with enabled true, validation accepts only pqcrypto
 * objects. A config is shared by reference and memoizes the LaV public
 * setup expanded from the VRF seed (lazily, thread-safely).
 */
public final class PqConfig {

    /** Returned/thrown when a post-quantum object appears on a network that
     *  has not enabled post-quantum cryptography. */
    public static final RuntimeException ERR_NOT_ENABLED =
            new RuntimeException("pqcrypto: post-quantum objects are not enabled on this network");

    /** Returned/thrown when a classical value appears on a PQ-enabled network. */
    public static final RuntimeException ERR_LEGACY_REJECTED =
            new RuntimeException("pqcrypto: classical cryptography is rejected on this network");

    /** Whether post-quantum validation is on. */
    public final boolean enabled;

    /** Seed of the LaV public setup every VRF key on the network shares (32 bytes). */
    public final byte[] vrfSeed;

    /** KES algorithm identifier, or null for the default (Sum6KES-FN-DSA-512). */
    public final PqAlgId kesAlg;

    /**
     * Operational certificate reuse header form selector. Has effect only
     * while enabled is true.
     */
    public final boolean opCertReuse;

    /**
     * Which post-quantum network profile this config speaks ({@link PqProfile#DINGO} unless
     * the operator or genesis selected IOG). Null is normalized to {@link PqProfile#DINGO}:
     * the default profile is Dingo, so every config built before profiles existed reads as
     * the pq-prototype profile, unchanged.
     */
    public final PqProfile profile;

    /**
     * Zero bytes appended to every classical Praos VRF proof ({@code PaddedVRF}), IOG profile
     * only; 0 (the default) is the plain classical proof. IOG Run D carries 6,000.
     */
    public final int vrfPaddingBytes;

    private volatile LavVrf.Params params;

    public PqConfig(boolean enabled, byte[] vrfSeed, PqAlgId kesAlg, boolean opCertReuse) {
        this(enabled, vrfSeed, kesAlg, opCertReuse, PqProfile.DINGO, 0);
    }

    public PqConfig(
            boolean enabled,
            byte[] vrfSeed,
            PqAlgId kesAlg,
            boolean opCertReuse,
            PqProfile profile,
            int vrfPaddingBytes) {
        if (vrfSeed == null || vrfSeed.length != LavVrf.SEED_SIZE) {
            throw new IllegalArgumentException(
                    "pqcrypto: VRF seed must be " + LavVrf.SEED_SIZE + " bytes");
        }
        if (vrfPaddingBytes < 0) {
            throw new IllegalArgumentException(
                    "pqcrypto: VRF padding must be non-negative, got " + vrfPaddingBytes);
        }
        this.enabled = enabled;
        this.vrfSeed = vrfSeed.clone();
        this.kesAlg = kesAlg;
        this.opCertReuse = opCertReuse;
        this.profile = profile == null ? PqProfile.DINGO : profile;
        this.vrfPaddingBytes = vrfPaddingBytes;
    }

    /** A disabled config (classical cryptography, as before). */
    public static PqConfig disabled() {
        return new PqConfig(false, new byte[LavVrf.SEED_SIZE], null, false);
    }

    /**
     * An enabled IOG-profile config (raw ML-DSA-44 / {@code HashedCompactSum6KES(ML-DSA-44)} /
     * padded classical VRF). The LaV seed is carried but unused by the IOG profile (its VRF is
     * classical Praos); the operational-certificate fields are always present in an IOG header
     * with optional cold-key authentication, which is the reuse posture.
     */
    public static PqConfig iogEnabled(byte[] vrfSeed, int vrfPaddingBytes) {
        return new PqConfig(
                true,
                vrfSeed,
                PqAlgId.HASHED_COMPACT_SUM6_KES_ML_DSA_44,
                true,
                PqProfile.IOG,
                vrfPaddingBytes);
    }

    /** This config's network profile (never null; DINGO when unset). */
    public PqProfile profile() {
        return profile;
    }

    /** Null-safe form of {@link #profile()}; a null config reads as the default DINGO. */
    public static PqProfile profile(PqConfig config) {
        return config == null ? PqProfile.DINGO : config.profile;
    }

    /** Whether this config speaks the IOG pq-kes profile. */
    public boolean isIog() {
        return profile == PqProfile.IOG;
    }

    /** Null-safe form of {@link #isIog()}. */
    public static boolean isIog(PqConfig config) {
        return PqProfile.isIog(config);
    }

    /** Whether this config speaks the Dingo pq-prototype profile (the default). */
    public boolean isDingo() {
        return profile == PqProfile.DINGO;
    }

    /** Null-safe form of {@link #isDingo()}. */
    public static boolean isDingo(PqConfig config) {
        return PqProfile.isDingo(config);
    }

    /** The {@code PaddedVRF} padding in bytes (IOG profile; 0 = unpadded classical proof). */
    public int vrfPaddingBytes() {
        return vrfPaddingBytes;
    }

    /** Null-safe form of {@link #vrfPaddingBytes()}. */
    public static int vrfPaddingBytes(PqConfig config) {
        return config == null ? 0 : config.vrfPaddingBytes;
    }

    /** A copy of this config with a different profile (the CLI {@code --pq-profile} override). */
    public PqConfig withProfile(PqProfile newProfile) {
        return new PqConfig(enabled, vrfSeed, kesAlg, opCertReuse, newProfile, vrfPaddingBytes);
    }

    /** A copy of this config with a different VRF padding (the CLI {@code --pq-vrf-padding}). */
    public PqConfig withVrfPaddingBytes(int newPaddingBytes) {
        return new PqConfig(enabled, vrfSeed, kesAlg, opCertReuse, profile, newPaddingBytes);
    }

    /** Whether post-quantum validation is on. */
    public boolean active() {
        return enabled;
    }

    /** Null-safe form of {@link #active()}. */
    public static boolean active(PqConfig config) {
        return config != null && config.enabled;
    }

    /** The KES algorithm identifier for this network (default Sum6KES-FN-DSA-512). */
    public PqAlgId kesAlgorithm() {
        return kesAlg == null ? PqAlgId.SUM6_KES_FN_DSA_512 : kesAlg;
    }

    /** Null-safe form of {@link #kesAlgorithm()}. */
    public static PqAlgId kesAlgorithm(PqConfig config) {
        if (config == null || config.kesAlg == null) {
            return PqAlgId.SUM6_KES_FN_DSA_512;
        }
        return config.kesAlg;
    }

    /** The KES variant this network selects. */
    public PqSum6Kes.Variant kesVariant() {
        return PqSum6Kes.Variant.ofAlg(kesAlgorithm());
    }

    /** Null-safe form of {@link #kesVariant()}. */
    public static PqSum6Kes.Variant kesVariant(PqConfig config) {
        return PqSum6Kes.Variant.ofAlg(kesAlgorithm(config));
    }

    /** Whether headers use the operational certificate reuse form. */
    public boolean opCertReuseActive() {
        return active() && opCertReuse;
    }

    /** Null-safe form of {@link #opCertReuseActive()}. */
    public static boolean opCertReuseActive(PqConfig config) {
        return active(config) && config.opCertReuse;
    }

    /** The LaV public setup for the VRF seed, expanded on first use and memoized. */
    public LavVrf.Params lavParams() {
        LavVrf.Params p = params;
        if (p == null) {
            synchronized (this) {
                p = params;
                if (p == null) {
                    p = new LavVrf.Params(vrfSeed.clone());
                    params = p;
                }
            }
        }
        return p;
    }

    /** Null-safe form of {@link #lavParams()}; returns null for a null config. */
    public static LavVrf.Params lavParams(PqConfig config) {
        return config == null ? null : config.lavParams();
    }

    @Override
    public boolean equals(Object other) {
        if (!(other instanceof PqConfig that)) {
            return false;
        }
        return enabled == that.enabled
                && Arrays.equals(vrfSeed, that.vrfSeed)
                && kesAlg == that.kesAlg
                && opCertReuse == that.opCertReuse
                && profile == that.profile
                && vrfPaddingBytes == that.vrfPaddingBytes;
    }

    @Override
    public int hashCode() {
        int h = Boolean.hashCode(enabled);
        h = 31 * h + Arrays.hashCode(vrfSeed);
        h = 31 * h + (kesAlg == null ? 0 : kesAlg.hashCode());
        h = 31 * h + Boolean.hashCode(opCertReuse);
        h = 31 * h + profile.hashCode();
        return 31 * h + vrfPaddingBytes;
    }

    @Override
    public String toString() {
        return "PqConfig[enabled=" + enabled + ", profile=" + profile.cliName()
                + ", kesAlg=" + kesAlgorithm()
                + ", opCertReuse=" + opCertReuse
                + ", vrfPaddingBytes=" + vrfPaddingBytes + "]";
    }
}
