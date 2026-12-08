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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * Smoke test: each JMH benchmark's setup + measured method runs and produces the expected result.
 * Catches a broken benchmark in {@code make test} rather than only when someone runs {@code make
 * bench}. The benchmark classes live in {@code src/main}, so this exercises them directly without
 * spinning up the JMH harness.
 *
 * <p>Also covers the {@code Mempool*} driver family ({@link MempoolRevalidationBench}, {@link
 * MempoolScalabilityBench}, {@link MempoolScalabilityMain}, {@link MempoolContentionMain}, backed
 * by {@link MempoolBenchFixture}) with small parameters, so a broken driver in that family — such
 * as {@link MempoolContentionMain}'s spare-pool exhaustion defect, regression-tested below — is
 * caught here instead of only when someone runs the multi-second {@code make bench} profile.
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

    @Test
    void mempoolRevalidationBenchmarkRevalidatesAllHeldTxs() throws IOException {
        MempoolRevalidationBench b = new MempoolRevalidationBench();
        b.txs = 8;
        b.setup();
        try {
            assertEquals(8, b.incrementalRevalidate(), "incremental revalidate must keep every held tx");
            assertEquals(8, b.fullRevalidate(), "full revalidate must keep every held tx");
        } finally {
            b.tearDown();
        }
    }

    @Test
    void mempoolScalabilityBenchmarkOperationsPreserveTheHeldSetSize() throws IOException {
        MempoolScalabilityBench b = new MempoolScalabilityBench();
        b.size = 8;
        b.setup();
        try {
            assertEquals(8, b.incrementalRevalidate(), "incremental revalidate must keep every held tx");
            assertEquals(8, b.fullRevalidate(), "full revalidate must keep every held tx");
            assertEquals(
                    8,
                    b.pruneConfirmedNoDrain(),
                    "a block confirming only foreign ids must drop nothing from the held set");
        } finally {
            b.tearDown();
        }
    }

    @Test
    void mempoolScalabilityMainProducesARowForEveryMeasuredOperation() throws Exception {
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try {
            MempoolScalabilityMain.main(
                    new String[] {
                        "--sizes=8", "--copy-sizes=8", "--reval-reps=1", "--full-reps=1", "--drained=2"
                    });
        } finally {
            System.setOut(originalOut);
        }
        String out = captured.toString(StandardCharsets.UTF_8);
        for (String op :
                new String[] {
                    "forge-snapshot-copy",
                    "fixture-fill-admit",
                    "fixture-build-wall",
                    "revalidate-incremental",
                    "revalidate-full",
                    "prune-no-drain",
                    "readmit-drained",
                    "admit-at-cap",
                    "admit-fits"
                }) {
            assertTrue(out.contains(op + "\t8\t"), "missing row for " + op + ":\n" + out);
        }
    }

    /**
     * I5 smoke: the at-cap convoy driver runs end-to-end at toy size and prints all three phase
     * rows (below-cap, at-cap-shed, at-cap-reject) — and the reject phase really rejects (its
     * accepted count is 0 while the pool sits at the cap).
     */
    @Test
    void mempoolAtCapConvoyMainPrintsAllThreePhaseRows() throws Exception {
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try {
            MempoolAtCapConvoyMain.main(
                    new String[] {
                        "--size=8",
                        "--spare=5000",
                        "--admit-threads=2",
                        "--phase-millis=10",
                        "--reconcile-every-millis=1",
                        "--below-cap-rate=50"
                    });
        } finally {
            System.setOut(originalOut);
        }
        String out = captured.toString(StandardCharsets.UTF_8);
        assertTrue(out.contains("below-cap\t"), "must print the below-cap row:\n" + out);
        assertTrue(out.contains("at-cap-shed\t"), "must print the at-cap-shed row:\n" + out);
        assertTrue(out.contains("at-cap-reject\t"), "must print the at-cap-reject row:\n" + out);
        for (String line : out.split("\n")) {
            if (line.startsWith("at-cap-reject\t")) {
                String[] cols = line.trim().split("\t");
                assertEquals("0", cols[7], "the reject phase must accept nothing at the cap: " + line);
            }
        }
    }

    /**
     * Regression test for the defect where {@link MempoolContentionMain} printed a bogus all-zero
     * "0 ops" row for a phase silently truncated by spare-tx-pool exhaustion, and only threw
     * afterwards. This drives {@code run()} directly (package-visible for exactly this purpose)
     * with the shared cursor already at the end of the spare array — precisely what happens when
     * an earlier phase has drained the pool — so the check is deterministic and does not depend on
     * real wall-clock admit throughput.
     */
    @Test
    void mempoolContentionRunFailsFastWhenTheSpareCursorIsAlreadyExhausted() throws Exception {
        try (MempoolBenchFixture.Fixture fx = MempoolBenchFixture.build(4, 2, 1L << 20)) {
            byte[][] txs = {fx.spareTx(0), fx.spareTx(1)};
            int[] cursor = {txs.length}; // an earlier phase already consumed every spare tx
            IllegalStateException ex =
                    assertThrows(
                            IllegalStateException.class,
                            () -> MempoolContentionMain.run(fx.mempool, txs, cursor, 500, false),
                            "run() must fail fast instead of returning a truncated, all-zero Result");
            assertTrue(
                    ex.getMessage().contains("spare exhausted"),
                    "the failure must name the cause: " + ex.getMessage());
        }
    }

    /**
     * Positive companion: a phase whose deadline has already elapsed (so it legitimately measures
     * zero ops) must NOT be misclassified as spare exhaustion — spare txs remain untouched, only
     * time ran out.
     */
    @Test
    void mempoolContentionRunDoesNotMistakeADeadlineExpiryForSpareExhaustion() throws Exception {
        try (MempoolBenchFixture.Fixture fx = MempoolBenchFixture.build(4, 2, 1L << 20)) {
            byte[][] txs = {fx.spareTx(0), fx.spareTx(1)};
            int[] cursor = {0};
            MempoolContentionMain.Result r = MempoolContentionMain.run(fx.mempool, txs, cursor, 0, false);
            assertEquals(0, r.ops, "a zero-length phase measures zero ops");
            assertEquals(0, cursor[0], "no spare tx may be consumed once the deadline has passed");
        }
    }

    /** End-to-end positive case: ample spare for a short phase prints both real rows. */
    @Test
    void mempoolContentionMainPrintsBothPhaseRowsWhenSpareIsSufficient() throws Exception {
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try {
            MempoolContentionMain.main(new String[] {"--size=8", "--spare=5000", "--phase-millis=10"});
        } finally {
            System.setOut(originalOut);
        }
        String out = captured.toString(StandardCharsets.UTF_8);
        assertTrue(out.contains("baseline\t"), "must print the baseline row:\n" + out);
        assertTrue(out.contains("contended\t"), "must print the contended row:\n" + out);
    }

    @Test
    void outputAssetDecodeBenchmarkDecodesEverySynthesisedAsset() {
        OutputAssetDecodeBench b = new OutputAssetDecodeBench();
        b.assets = 16;
        b.setup();
        assertEquals(16, b.decode(), "every synthesised asset must survive the decode round-trip");
    }

    @Test
    void stakeSnapshotBenchmarkFreezesAndAggregatesTheFullCredentialSet() {
        StakeSnapshotBench b = new StakeSnapshotBench();
        b.size = 64;
        b.setup();
        assertEquals(64, b.freeze().stake().size(), "the freeze must carry every credential");
        assertEquals(8, b.stakeByPool().size(), "eight pools share the 64 credentials round-robin");
        long expected = 0;
        for (int i = 0; i < 64; i++) {
            expected += 1_000_000L + i;
        }
        assertEquals(expected, b.totalStake(), "the total must sum every credential's stake");
    }

    /** End-to-end negative case: too little spare must fail loudly with no misleading row. */
    @Test
    void mempoolContentionMainNeverPrintsARowForAPhaseSpareCannotCover() {
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try {
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            MempoolContentionMain.main(
                                    new String[] {"--size=8", "--spare=2", "--phase-millis=2000"}),
                    "insufficient spare for a 2s phase must fail loudly, not silently truncate");
        } finally {
            System.setOut(originalOut);
        }
        String out = captured.toString(StandardCharsets.UTF_8);
        assertFalse(
                out.contains("baseline\t") || out.contains("contended\t"),
                "no phase row may ever be printed once the spare pool cannot cover it:\n" + out);
    }
}
