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
package com.zw3rk.bean.benchmark;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import org.junit.jupiter.api.Test;

/**
 * Smoke test: each JMH benchmark's setup + measured method runs and produces the expected result.
 * Catches a broken benchmark in {@code make test} rather than only when someone runs {@code make
 * bench}. The benchmark classes live in {@code src/main}, so this exercises them directly without
 * spinning up the JMH harness.
 */
class BenchSmokeTest {

    @Test
    void ed25519BenchmarkVerifiesItsOwnSignature() {
        Ed25519VerifyBench b = new Ed25519VerifyBench();
        b.setup();
        assertTrue(b.verify(), "the benchmark's generated signature must verify");
    }

    @Test
    void blockDecodeBenchmarkDecodesAnEmptyBlock() {
        BlockDecodeBench b = new BlockDecodeBench();
        b.setup();
        assertEquals(0, b.decode(), "the synthetic block has an empty transaction body");
    }

    @Test
    void witnessVerifyBenchmarkVerifiesAllItsSignaturesSerially() {
        WitnessVerifyBench b = new WitnessVerifyBench();
        b.witnessCount = 4;
        b.mode = "serial";
        b.setup();
        assertTrue(b.verifyAll(), "every synthesised witness must verify in serial mode");
    }

    @Test
    void witnessVerifyBenchmarkVerifiesAllItsSignaturesInParallel() {
        WitnessVerifyBench b = new WitnessVerifyBench();
        b.witnessCount = 4;
        b.mode = "parallel";
        b.setup();
        assertTrue(b.verifyAll(), "every synthesised witness must verify in parallel mode");
    }

    @Test
    void utxoLookupBenchmarkFindsAPresentEntry() throws IOException {
        UtxoLookupBench b = new UtxoLookupBench();
        b.entries = 64;
        b.setup();
        try {
            // Every probe key is a synthesised entry that was built into the store, so a lookup
            // must hit and return the (fixed) value length, never the -1 miss sentinel.
            assertEquals(UtxoLookupBench.VALUE_BYTES, b.lookup(), "a present entry must be found");
        } finally {
            b.tearDown();
        }
    }
}
