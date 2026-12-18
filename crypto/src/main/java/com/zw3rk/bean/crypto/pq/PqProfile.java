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

import java.util.Locale;

/**
 * Which post-quantum network profile a node speaks. The profile selects the wire formats,
 * signature framing and KES scheme of every PQ object on the network:
 *
 * <ul>
 *   <li>{@link #DINGO} — the Blink Labs pq-prototype profile: CIP-0206 versioned objects
 *       (gouroboros / bursa), LaV VRF, Sum6KES over FN-DSA-512, and the Dingo header forms.
 *       This is the default; a network that omits {@code --pq-profile} speaks Dingo.
 *   <li>{@link #IOG} — the IOG pq-kes profile (dkaidalov {@code cardano-base}/{@code
 *       cardano-ledger} pq-kes branch): raw ML-DSA-44 signatures with no CIP-0206 framing,
 *       {@code HashedCompactSum6KES(ML-DSA-44)}, classical Praos VRF optionally padded
 *       ({@code PaddedVRF}), and the {@code HeaderOCert} Praos header whose issuer is a key
 *       hash and whose cold-key authentication is optional.
 * </ul>
 *
 * <p>Classical networks (mainnet, preview, preprod, Musashi) carry no profile at all: PQ is
 * disabled there and every profile-gated path is inert.
 */
public enum PqProfile {
    /** Blink Labs pq-prototype: CIP-0206 objects, LaV VRF, Sum6KES-FN-DSA-512. The default. */
    DINGO,
    /** IOG pq-kes: raw ML-DSA-44, HashedCompactSum6KES(ML-DSA-44), (padded) classical Praos VRF. */
    IOG;

    /** The CLI spelling of this profile ({@code dingo} / {@code iog}). */
    public String cliName() {
        return switch (this) {
            case DINGO -> "dingo";
            case IOG -> "iog";
        };
    }

    /**
     * Parse a CLI profile value, case-insensitively.
     *
     * @throws IllegalArgumentException when the value names neither profile
     */
    public static PqProfile parse(String value) {
        if (value != null) {
            switch (value.trim().toLowerCase(Locale.ROOT)) {
                case "dingo":
                    return DINGO;
                case "iog":
                    return IOG;
                default:
                    break;
            }
        }
        throw new IllegalArgumentException(
                "post-quantum profile must be iog|dingo, got: " + value);
    }

    /** Whether this profile is the IOG pq-kes profile. */
    public boolean isIog() {
        return this == IOG;
    }

    /** Whether this profile is the Dingo (Blink Labs pq-prototype) profile. */
    public boolean isDingo() {
        return this == DINGO;
    }

    /** Null-safe form of {@link #isIog()} over a config's profile; null reads as Dingo. */
    public static boolean isIog(PqConfig config) {
        return config != null && config.profile() == IOG;
    }

    /** Null-safe form of {@link #isDingo()} over a config's profile; null reads as Dingo. */
    public static boolean isDingo(PqConfig config) {
        return config == null || config.profile() == DINGO;
    }
}
