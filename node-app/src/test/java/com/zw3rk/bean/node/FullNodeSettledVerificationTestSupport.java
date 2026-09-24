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

import com.zw3rk.bean.storage.ImmutableDb;

/**
 * Test-only access to the exact settled-store content verifier {@link FullNodeMain} wires into the
 * production {@link ImmutableDb} open (S-IMM-CRC) — the sibling of {@link
 * FullNodeRecoveryValidationTestSupport} for the volatile sidecar.
 */
public final class FullNodeSettledVerificationTestSupport {

  private FullNodeSettledVerificationTestSupport() {}

  public static ImmutableDb.SettledContentVerifier verifier() {
    return FullNodeMain::verifySettledBlockContent;
  }
}
