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

import com.zw3rk.bean.storage.RawUtxoStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

/**
 * One off-heap UTxO lookup — {@link RawUtxoStore#get}, the O(log n) binary search over the sorted
 * mmap'd index that backs by-txin reads (see {@code
 * lode/research/performance/chain-sync-and-block-adoption.md} §1 "UTxO storage — already sound").
 * The research claims this is <b>not</b> a bottleneck; this benchmark confirms it by sweeping the
 * store size across three orders of magnitude (1k → 1M, the latter near Preview scale) and showing
 * the per-lookup time grows only logarithmically — a handful of page faults at most, with the Java
 * heap independent of n.
 *
 * <p>The store is built once per trial from synthesised entries (deterministic 32-byte keys, fixed
 * {@value #VALUE_BYTES}-byte values) into a temp directory, so the benchmark needs no corpus: the
 * cost of a binary search + a single {@code MemorySegment} slice copy is identical whatever the
 * value bytes actually are. Probes rotate through a fixed sample of present keys so every lookup
 * hits (a miss would short-circuit the search differently) and successive lookups touch different
 * index pages rather than re-reading one warm cache line.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 10, time = 1)
@Fork(value = 1)
@State(Scope.Benchmark)
public class UtxoLookupBench {

    /** Value size per entry — a small Conway TxOut is ~40–70 bytes; the copy cost is constant. */
    static final int VALUE_BYTES = 64;

    /** Number of distinct present keys we rotate through as lookup probes (kept small + on-heap). */
    private static final int SAMPLE = 1024;

    /** Store size — JMH injects each value; spans 1k → 1M (≈Preview UTxO scale). */
    @Param({"1000", "100000", "1000000"})
    public int entries;

    private RawUtxoStore store;
    private Path dir;
    private byte[][] probeKeys; // a fixed sample of keys guaranteed present in the store
    private int probe; // rotating probe index, advanced per invocation

    @Setup(Level.Trial)
    public void setup() throws IOException {
        dir = Files.createTempDirectory("bean-utxo-lookup-bench");
        byte[] value = new byte[VALUE_BYTES]; // content is irrelevant to lookup cost; reused (cloned on build)
        for (int i = 0; i < VALUE_BYTES; i++) {
            value[i] = (byte) (i * 5 + 1);
        }
        store =
            RawUtxoStore.build(
                dir,
                new Iterator<>() {
                    int i = 0;

                    @Override
                    public boolean hasNext() {
                        return i < entries;
                    }

                    @Override
                    public RawUtxoStore.Entry next() {
                        // ix = 0 for every entry; the txId alone makes each key distinct.
                        return new RawUtxoStore.Entry(txIdFor(i++), 0L, value);
                    }
                });

        // A fixed, evenly-spread sample of keys that ARE in the store, recomputed (not captured)
        // because txIdFor is deterministic. min(SAMPLE, entries) keeps tiny stores valid.
        int sample = Math.min(SAMPLE, entries);
        int stride = entries / sample;
        probeKeys = new byte[sample][];
        for (int s = 0; s < sample; s++) {
            probeKeys[s] = txIdFor(s * stride);
        }
    }

    @TearDown(Level.Trial)
    public void tearDown() throws IOException {
        if (store != null) {
            store.close();
        }
        if (dir != null) {
            Files.deleteIfExists(dir.resolve("utxo.idx"));
            Files.deleteIfExists(dir.resolve("utxo.dat"));
            Files.deleteIfExists(dir);
        }
    }

    @Benchmark
    public int lookup() {
        probe = (probe + 1) % probeKeys.length;
        // Returns the found value's length (defeats dead-code elimination); -1 would mean a miss.
        return store.get(probeKeys[probe], 0L).map(v -> v.length).orElse(-1);
    }

    /** A deterministic, well-spread, distinct 32-byte key for index {@code i} (SplitMix-style). */
    private static byte[] txIdFor(int i) {
        byte[] t = new byte[32];
        long x = i * 0x9E3779B97F4A7C15L + 0x123456789L;
        for (int b = 0; b < 32; b++) {
            x ^= (x >>> 30);
            x *= 0xBF58476D1CE4E5B9L;
            x ^= (x >>> 27);
            t[b] = (byte) x;
        }
        return t;
    }
}
