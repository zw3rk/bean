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
package com.zw3rk.bean.node.replay;

import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.management.ObjectName;

/**
 * Default-off heap instrumentation for the from-genesis replay (NDC-R8 gate memory work). A
 * measurement aid only: the node never consults it, and it does not touch the validation path.
 *
 * <p>Enabled by {@code -Dcardano.bean.replay.heapProbe=<N>} (every N chunks) together with {@code
 * -Dcardano.bean.replay.heapProbeDir=<dir>}. At each sampled chunk it runs the JVM's own {@code
 * GC.class_histogram} and {@code GC.heap_info} diagnostic commands (through the DiagnosticCommand
 * MBean, so no external {@code jcmd} race against the progress lines) and writes one file {@code
 * probe-chunk-<chunk>.txt} holding the replay's own counters (live coin-only UTxO count, carried
 * full-output UTxO count, off-heap bytes of the coin table, heap used right after the forced GC),
 * the heap info and the full class histogram. {@code GC.class_histogram} without arguments forces a
 * full GC first, so the histogram and the "used after GC" figure count live objects only.
 *
 * <p>Cost: one full GC plus a heap walk per sample (seconds at a 10 GB heap); with N in the
 * hundreds that is negligible against an hours-long run.
 */
final class HeapProbe {

  private static final System.Logger LOG = System.getLogger(HeapProbe.class.getName());

  private static final String EVERY = "cardano.bean.replay.heapProbe";
  private static final String DIR = "cardano.bean.replay.heapProbeDir";

  private static final String CENSUS = "cardano.bean.replay.heapProbeCensus";

  private final int every;
  private final Path dir;
  private final boolean census = Boolean.getBoolean(CENSUS);

  private HeapProbe(int every, Path dir) {
    this.every = every;
    this.dir = dir;
  }

  /** The probe configured by the system properties, or {@code null} when it is off (default). */
  static HeapProbe fromSystemProperties() {
    int n = Integer.getInteger(EVERY, 0);
    String d = System.getProperty(DIR);
    if (n <= 0 || d == null || d.isBlank()) {
      return null;
    }
    return new HeapProbe(n, Path.of(d));
  }

  /** Whether {@code chunk} is a sampled chunk. */
  boolean due(int chunk) {
    return chunk % every == 0;
  }

  /**
   * Take one sample after {@code chunk} has been applied. Runs on the fold thread, so the carried
   * map size is read without a race. A failure to sample is logged and never fails the replay.
   */
  void sample(int chunk, MultiEraReplay replay, Phase2GenesisSoak soak, long startNanos) {
    try {
      Files.createDirectories(dir);
      ObjectName name = new ObjectName("com.sun.management:type=DiagnosticCommand");
      var server = ManagementFactory.getPlatformMBeanServer();
      String[] sig = {String[].class.getName()};
      Object[] noArgs = {new String[0]};
      long t0 = System.nanoTime();
      String histogram = (String) server.invoke(name, "gcClassHistogram", noArgs, sig);
      Runtime rt = Runtime.getRuntime();
      long usedAfterGc = rt.totalMemory() - rt.freeMemory();
      String heapInfo = (String) server.invoke(name, "gcHeapInfo", noArgs, sig);
      double probeSeconds = (System.nanoTime() - t0) / 1e9;
      StringBuilder sb = new StringBuilder(histogram.length() + 4096);
      sb.append("chunk=").append(chunk).append('\n');
      sb.append("elapsedSeconds=").append((t0 - startNanos) / 1_000_000_000L).append('\n');
      sb.append("liveUtxo=").append(replay.utxoSize()).append('\n');
      sb.append("liveUtxoOffHeapBytes=").append(replay.utxoOffHeapBytes()).append('\n');
      sb.append("carriedUtxo=").append(soak == null ? -1 : soak.carriedUtxoSize()).append('\n');
      if (soak != null) {
        sb.append(soak.carriedUtxoStats().replace(' ', '\n')).append('\n');
      }
      sb.append("heapUsedAfterGcBytes=").append(usedAfterGc).append('\n');
      sb.append("heapTotalBytes=").append(rt.totalMemory()).append('\n');
      sb.append("heapMaxBytes=").append(rt.maxMemory()).append('\n');
      sb.append("probeSeconds=").append(String.format("%.1f", probeSeconds)).append('\n');
      sb.append("---- GC.heap_info ----\n").append(heapInfo).append('\n');
      sb.append("---- GC.class_histogram ----\n").append(histogram).append('\n');
      Files.writeString(
          dir.resolve(String.format("probe-chunk-%05d.txt", chunk)),
          sb.toString(),
          StandardCharsets.UTF_8);
      if (census) {
        Files.writeString(
            dir.resolve(String.format("census-chunk-%05d.txt", chunk)),
            FieldCensus.of(soak),
            StandardCharsets.UTF_8);
      }
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "[heap-probe] chunk %d: liveUtxo=%d carriedUtxo=%d heapUsedAfterGc=%d MiB"
                  + " (probe %.1fs)",
              chunk,
              replay.utxoSize(),
              soak == null ? -1 : soak.carriedUtxoSize(),
              usedAfterGc >> 20,
              probeSeconds));
    } catch (Exception e) {
      LOG.log(System.Logger.Level.WARNING, "[heap-probe] chunk " + chunk + " FAILED: " + e);
    }
  }
}
