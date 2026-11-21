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
package com.zw3rk.bean.storage;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A focused read/compaction micro-benchmark for {@link LsmUtxoStore} (fix/lsm-reclaim-interrupt):
 * the cost of a run read on the lookup and scan paths, alone and racing compaction. Not a test; run
 * the main on each JVM:
 *
 * <pre>
 * java -cp storage/build/classes/java/main:storage/build/classes/java/test \
 *   com.zw3rk.bean.storage.LsmReadBench &lt;dir&gt; [rounds]
 * </pre>
 *
 * <p>Store: 8 runs of 50,000 keys each (64-byte values), the memtable empty. Lookups mix hits
 * spread across the runs (3 of 4) with misses (1 of 4), which probe every run. Phases, each a 2 s
 * warm-up then a 3 s measurement, per round: one reader; six readers; four readers while one writer
 * overwrites existing keys, flushes and compacts (the reclaim path); one full {@code scanLive}. The
 * racing phase compacts the 8 runs, so compare rounds across builds, not within one. Prints one
 * line per phase and round.
 */
public final class LsmReadBench {

  private static final int RUNS = 8;
  private static final int PER_RUN = 50_000;
  private static final byte[] VALUE = new byte[64];

  private LsmReadBench() {}

  private static byte[] txId(long i) {
    byte[] t = new byte[32];
    long x = i * 0x9E3779B97F4A7C15L;
    for (int b = 0; b < 8; b++) {
      t[b] = (byte) (x >>> (56 - 8 * b));
    }
    t[31] = (byte) i;
    t[30] = (byte) (i >>> 8);
    t[29] = (byte) (i >>> 16);
    return t;
  }

  public static void main(String[] args) throws Exception {
    Path dir = Path.of(args[0]);
    int rounds = args.length > 1 ? Integer.parseInt(args[1]) : 3;
    Files.createDirectories(dir);
    String jvm = System.getProperty("java.vm.name") + " " + System.getProperty("java.version");
    try (LsmUtxoStore store = LsmUtxoStore.create(dir.resolve("store"), 10)) {
      long slot = 1;
      for (int r = 0; r < RUNS; r++) {
        for (int i = 0; i < PER_RUN; i++) {
          store.put(txId((long) r * PER_RUN + i), 0, VALUE, slot);
        }
        store.flush(slot++);
      }
      long keys = (long) RUNS * PER_RUN;
      for (int round = 1; round <= rounds; round++) {
        report(jvm, round, "lookup x1", readers(store, keys, 1, null));
        report(jvm, round, "lookup x6", readers(store, keys, 6, null));
        long[] compactions = {0};
        double[] racing =
            readers(
                store,
                keys,
                4,
                stop -> {
                  long s = 1_000_000L * 1000;
                  long k = 0;
                  while (!stop.get()) {
                    for (int i = 0; i < 2_000; i++) {
                      store.put(
                          txId(k++ % keys), 0, VALUE, s); // overwrite: the key set stays fixed
                    }
                    try {
                      store.flush(s++);
                      while (store.compactOnce()) {
                        compactions[0]++;
                      }
                    } catch (java.io.IOException e) {
                      throw new java.io.UncheckedIOException(e);
                    }
                  }
                });
        report(jvm, round, "lookup x4 + compaction (" + compactions[0] + " merges)", racing);
        long t0 = System.nanoTime();
        long[] n = {0};
        store.scanLive((k, v) -> n[0]++);
        double scanMs = (System.nanoTime() - t0) / 1e6;
        System.out.printf("%s round %d scanLive %d entries %.1f ms%n", jvm, round, n[0], scanMs);
      }
    }
  }

  private static void report(String jvm, int round, String phase, double[] r) {
    System.out.printf(
        "%s round %d %s %.0f lookups/s cpu %.1f ns/lookup%n", jvm, round, phase, r[0], r[1]);
  }

  /**
   * {@code threads} readers for 2 s warm-up + 3 s measured: {lookups per second (all readers),
   * reader CPU nanoseconds per lookup}. The CPU figure (per-thread CPU time over the measured
   * window) is the one to compare on a loaded host; the wall-clock rate moves with the load.
   */
  private static double[] readers(
      LsmUtxoStore store, long keys, int threads, java.util.function.Consumer<AtomicBoolean> writer)
      throws InterruptedException {
    AtomicBoolean stop = new AtomicBoolean();
    AtomicBoolean measuring = new AtomicBoolean();
    AtomicLong ops = new AtomicLong();
    AtomicLong cpuNanos = new AtomicLong();
    java.lang.management.ThreadMXBean mx = java.lang.management.ManagementFactory.getThreadMXBean();
    List<Thread> ts = new ArrayList<>();
    for (int t = 0; t < threads; t++) {
      long seed = 17 + t;
      ts.add(
          Thread.ofPlatform()
              .start(
                  () -> {
                    SplittableRandom r = new SplittableRandom(seed);
                    long local = 0;
                    long sink = 0;
                    long cpuStart = -1;
                    long cpuEnd = -1;
                    while (!stop.get()) {
                      long i = r.nextLong(keys);
                      byte[] id = r.nextInt(4) == 0 ? missId(i) : txId(i);
                      sink += store.lookup(id, 0) instanceof UtxoLookup.Present ? 1 : 0;
                      if (measuring.get()) {
                        if (cpuStart < 0) {
                          cpuStart = mx.getCurrentThreadCpuTime();
                        }
                        local++;
                      } else if (cpuStart >= 0 && cpuEnd < 0) {
                        cpuEnd = mx.getCurrentThreadCpuTime();
                      }
                    }
                    if (cpuStart >= 0 && cpuEnd < 0) {
                      cpuEnd = mx.getCurrentThreadCpuTime();
                    }
                    ops.addAndGet(local);
                    cpuNanos.addAndGet(cpuStart < 0 ? 0 : cpuEnd - cpuStart);
                    if (sink == 42) {
                      System.out.print("");
                    }
                  }));
    }
    Thread w = writer == null ? null : Thread.ofPlatform().start(() -> writer.accept(stop));
    Thread.sleep(2_000);
    measuring.set(true);
    long t0 = System.nanoTime();
    Thread.sleep(3_000);
    measuring.set(false);
    double secs = (System.nanoTime() - t0) / 1e9;
    stop.set(true);
    for (Thread t : ts) {
      t.join();
    }
    if (w != null) {
      w.join();
    }
    return new double[] {
      ops.get() / secs, ops.get() == 0 ? 0 : (double) cpuNanos.get() / ops.get()
    };
  }

  private static byte[] missId(long i) {
    byte[] t = txId(i);
    t[8] ^= 0x5A; // a key no run holds
    return Arrays.copyOf(t, 32);
  }
}
