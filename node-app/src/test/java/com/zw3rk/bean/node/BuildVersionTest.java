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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import org.junit.jupiter.api.Test;

/**
 * The build-version probe ({@link BuildVersion#gitShort}). The producer stamps this into {@code
 * forge-restarts-<net>.csv} so the forge PDF annotates the deployed build (#61). The value is
 * injected at build time (the {@code git rev-parse --short HEAD} resource); when git is unavailable
 * it must degrade to a stable, non-null sentinel rather than throw.
 */
final class BuildVersionTest {

  @Test
  void gitShortIsNeverNullOrBlank() {
    String v = BuildVersion.gitShort();
    assertNotNull(v, "version must never be null");
    assertFalse(v.isBlank(), "version must be a hash or the 'unknown' sentinel, never blank");
  }

  @Test
  void gitShortIsCachedSoRepeatedReadsAgree() {
    // Read once at class load (no per-call I/O); successive reads return the same value.
    assertEquals(BuildVersion.gitShort(), BuildVersion.gitShort());
  }
}
