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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * OPT-IN, LIVE: set {@code BEAN_MITHRIL_LIVE=1} to run. Fetches the newest CardanoDatabase and
 * CardanoTransactions certificates of the PUBLIC preview aggregator (read-only GETs, nothing else
 * live) and verifies their chains to the bundled genesis key with the production verifier. Skipped
 * in every normal run.
 */
final class CertifiedRootsLiveTest {

  @Test
  void thePublicPreviewChainsVerifyToTheBundledGenesisKey() throws IOException {
    Assumptions.assumeTrue(
        "1".equals(System.getenv("BEAN_MITHRIL_LIVE")), "set BEAN_MITHRIL_LIVE=1");
    CertifiedRoots roots = CertifiedRoots.forNetwork("preview", null);

    CertifiedRoots.Certified cdb = roots.newestCdbWithin(Long.MAX_VALUE).orElseThrow();
    System.out.println("live CDB: " + cdb);
    assertEquals(64, cdb.rootHex().length());
    assertTrue(cdb.chainLength() > 1);

    CertifiedRoots.Certified ctx = roots.newestCtxWithin(Long.MAX_VALUE).orElseThrow();
    System.out.println("live CTx: " + ctx);
    assertEquals(64, ctx.rootHex().length());
  }
}
