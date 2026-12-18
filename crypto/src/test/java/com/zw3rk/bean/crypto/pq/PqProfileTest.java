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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** The {@code --pq-profile iog|dingo} profile value and its carriage on {@link PqConfig}. */
final class PqProfileTest {

    @Test
    void parseAcceptsBothProfilesCaseInsensitively() {
        assertEquals(PqProfile.DINGO, PqProfile.parse("dingo"));
        assertEquals(PqProfile.DINGO, PqProfile.parse("DINGO"));
        assertEquals(PqProfile.IOG, PqProfile.parse("iog"));
        assertEquals(PqProfile.IOG, PqProfile.parse(" IOG "));
        assertEquals("dingo", PqProfile.DINGO.cliName());
        assertEquals("iog", PqProfile.IOG.cliName());
        assertTrue(PqProfile.IOG.isIog());
        assertFalse(PqProfile.IOG.isDingo());
        assertTrue(PqProfile.DINGO.isDingo());
    }

    @Test
    void parseRejectsAnythingElse() {
        assertThrows(IllegalArgumentException.class, () -> PqProfile.parse("blink"));
        assertThrows(IllegalArgumentException.class, () -> PqProfile.parse(""));
        assertThrows(IllegalArgumentException.class, () -> PqProfile.parse(null));
    }

    @Test
    void configDefaultsToDingoWithNoPadding() {
        PqConfig legacy = new PqConfig(true, new byte[32], null, true);
        assertEquals(PqProfile.DINGO, legacy.profile());
        assertEquals(PqProfile.DINGO, legacy.profile);
        assertEquals(0, legacy.vrfPaddingBytes());
        assertEquals(0, legacy.vrfPaddingBytes);
        assertTrue(legacy.isDingo());
        assertFalse(legacy.isIog());
        assertEquals(PqProfile.DINGO, PqConfig.profile(null));
        assertEquals(0, PqConfig.vrfPaddingBytes(null));
        assertEquals(PqProfile.DINGO, PqConfig.disabled().profile());
    }

    @Test
    void iogEnabledCarriesProfilePaddingAndKes() {
        PqConfig iog = PqConfig.iogEnabled(new byte[32], 6000);
        assertTrue(iog.enabled);
        assertEquals(PqProfile.IOG, iog.profile());
        assertEquals(6000, iog.vrfPaddingBytes());
        assertEquals(PqAlgId.HASHED_COMPACT_SUM6_KES_ML_DSA_44, iog.kesAlgorithm());
        assertTrue(PqProfile.isIog(iog));
        assertFalse(PqProfile.isDingo(iog));
        assertThrows(
                IllegalArgumentException.class, () -> PqConfig.iogEnabled(new byte[32], -1));
    }

    @Test
    void withersAndEquality() {
        PqConfig base = new PqConfig(true, new byte[32], null, false);
        PqConfig iog = base.withProfile(PqProfile.IOG).withVrfPaddingBytes(6000);
        assertEquals(PqProfile.IOG, iog.profile());
        assertEquals(6000, iog.vrfPaddingBytes());
        assertNotEquals(base, iog);
        assertEquals(base, new PqConfig(true, new byte[32], null, false));
        assertEquals(base.hashCode(), new PqConfig(true, new byte[32], null, false).hashCode());
        assertThrows(IllegalArgumentException.class, () -> base.withVrfPaddingBytes(-5));
        // A null profile normalizes to the Dingo default.
        assertEquals(
                PqProfile.DINGO,
                new PqConfig(true, new byte[32], null, false, null, 0).profile());
    }
}
