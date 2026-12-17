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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

class PqConfigTest {

    @Test
    void inactiveByDefaultAndNullSafeHelpers() {
        PqConfig disabled = PqConfig.disabled();
        assertFalse(disabled.active());
        assertFalse(PqConfig.active(null));
        assertFalse(PqConfig.active(disabled));
        assertEquals(PqAlgId.SUM6_KES_FN_DSA_512, disabled.kesAlgorithm());
        assertEquals(PqAlgId.SUM6_KES_FN_DSA_512, PqConfig.kesAlgorithm(null));
        assertEquals(PqSum6Kes.Variant.PLAIN, disabled.kesVariant());
        assertFalse(disabled.opCertReuseActive());
        assertFalse(PqConfig.opCertReuseActive(null));
        assertNull(PqConfig.lavParams(null));
    }

    @Test
    void activeConfigHonorsKesAlgAndOpCertReuse() {
        byte[] seed = new byte[32];
        seed[0] = 9;
        PqConfig config = new PqConfig(true, seed,
                PqAlgId.HASHED_COMPACT_SUM6_KES_FN_DSA_512, false);
        assertTrue(config.active());
        assertEquals(PqAlgId.HASHED_COMPACT_SUM6_KES_FN_DSA_512, config.kesAlgorithm());
        assertEquals(PqSum6Kes.Variant.HASHED_COMPACT, config.kesVariant());
        assertFalse(config.opCertReuseActive());

        PqConfig reuse = new PqConfig(true, seed, null, true);
        assertTrue(reuse.opCertReuseActive());
        assertEquals(PqAlgId.SUM6_KES_FN_DSA_512, reuse.kesAlgorithm());

        // OpCertReuse has no effect while disabled.
        PqConfig disabledReuse = new PqConfig(false, seed, null, true);
        assertFalse(disabledReuse.opCertReuseActive());
    }

    @Test
    void lavParamsAreMemoized() {
        byte[] seed = new byte[32];
        seed[7] = 3;
        PqConfig config = new PqConfig(true, seed, null, false);
        LavVrf.Params first = config.lavParams();
        LavVrf.Params second = config.lavParams();
        assertSame(first, second);
        // A distinct config with the same seed expands an equal setup.
        PqConfig other = new PqConfig(true, seed.clone(), null, false);
        byte[] keySeed = new byte[32];
        keySeed[0] = 1;
        assertTrue(java.util.Arrays.equals(
                first.publicKey(keySeed), other.lavParams().publicKey(keySeed)));
    }

    @Test
    void lavParamsMemoizationIsThreadSafe() throws Exception {
        byte[] seed = new byte[32];
        seed[1] = 5;
        PqConfig config = new PqConfig(true, seed, null, false);
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<LavVrf.Params>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return config.lavParams();
                }));
            }
            start.countDown();
            LavVrf.Params first = futures.get(0).get();
            for (Future<LavVrf.Params> future : futures) {
                assertSame(first, future.get());
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
