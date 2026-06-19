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

import com.sun.management.ThreadMXBean;
import java.lang.foreign.MemorySegment;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Decode-path A/B microbench for genesis-replay lever #20 (fewer {@code byte[]} copies in decode).
 * It compares, on the same window of ImmutableDB chunks, two decode paths:
 *
 * <ul>
 *   <li><b>legacy</b> — {@link ImmutableChunk#blocks(byte[])} + {@link MultiEraReplay#decodeOne},
 *       which copies every block's bytes three times (read-as-array → record clone → accessor
 *       clone) before re-splitting it into items;
 *   <li><b>zero-copy</b> — {@link ImmutableChunk#blockSlices(MemorySegment)} + {@link
 *       MultiEraReplay#decodeOneSlice}, which reads straight from the chunk segment and
 *       materialises only the items the fold consumes.
 * </ul>
 *
 * <p>Decode runs <b>single-threaded</b> so the per-pass allocation is read cleanly via {@code
 * ThreadMXBean.getCurrentThreadAllocatedBytes()} (the per-block copies allocate the same regardless
 * of how the production path fans decode across threads — this isolates exactly the cost #20
 * removes). Throughput is the best of N passes. Usage:
 *
 * <pre>
 * gradle :node-app:decodeBench -PdecodeArgs="&lt;immutable-dir&gt; &lt;startChunk&gt; &lt;nChunks&gt; &lt;passes&gt;"
 * </pre>
 */
public final class DecodeBench {

  private DecodeBench() {}

  public static void main(String[] args) throws Exception {
    if (args.length < 2) {
      System.err.println("usage: DecodeBench <immutable-dir> <startChunk> [nChunks=10] [passes=8]");
      System.exit(2);
      return;
    }
    Path dir = Path.of(args[0]);
    int startChunk = Integer.parseInt(args[1]);
    int nChunks = args.length > 2 ? Integer.parseInt(args[2]) : 10;
    int passes = args.length > 3 ? Integer.parseInt(args[3]) : 8;

    List<byte[]> chunks = new ArrayList<>();
    long totalBytes = 0;
    for (int c = startChunk; c < startChunk + nChunks; c++) {
      Path p = dir.resolve(String.format("%05d.chunk", c));
      if (!Files.isRegularFile(p)) {
        break;
      }
      byte[] b = Files.readAllBytes(p);
      chunks.add(b);
      totalBytes += b.length;
    }
    System.out.printf(
        "[decode-bench] %d chunks from %05d, %.1f MB, %d passes%n",
        chunks.size(), startChunk, totalBytes / 1e6, passes);

    ThreadMXBean tb = (ThreadMXBean) ManagementFactory.getThreadMXBean();
    // Warm both paths so the JIT has compiled them before either is timed.
    for (int w = 0; w < 3; w++) {
      blackhole += runLegacy(chunks);
      blackhole += runSlice(chunks);
    }

    bench(
        "legacy  byte[] (blocks + decodeOne)",
        DecodeBench::runLegacy,
        chunks,
        passes,
        tb,
        totalBytes);
    bench(
        "zero-copy slice (blockSlices + decodeOneSlice)",
        DecodeBench::runSlice,
        chunks,
        passes,
        tb,
        totalBytes);
    if (blackhole == 42) {
      System.out
          .println(); // keep the accumulator live (never true) — defeats dead-code elimination
    }
  }

  // A running sink so the JIT cannot elide the decode work.
  private static long blackhole;

  private static long runLegacy(List<byte[]> chunks) {
    long acc = 0;
    for (byte[] c : chunks) {
      for (ImmutableChunk.Block b : ImmutableChunk.blocks(c)) {
        acc += System.identityHashCode(MultiEraReplay.decodeOne(b.raw()));
      }
    }
    return acc;
  }

  private static long runSlice(List<byte[]> chunks) {
    long acc = 0;
    for (byte[] c : chunks) {
      MemorySegment seg = MemorySegment.ofArray(c);
      for (ImmutableChunk.BlockSlice s : ImmutableChunk.blockSlices(seg)) {
        acc += System.identityHashCode(MultiEraReplay.decodeOneSlice(s.raw()));
      }
    }
    return acc;
  }

  private interface Pass {
    long run(List<byte[]> chunks);
  }

  private static void bench(
      String name, Pass p, List<byte[]> chunks, int passes, ThreadMXBean tb, long totalBytes) {
    long bestNs = Long.MAX_VALUE;
    long allocSum = 0;
    long acc = 0;
    for (int i = 0; i < passes; i++) {
      long a0 = tb.getCurrentThreadAllocatedBytes();
      long t0 = System.nanoTime();
      acc += p.run(chunks);
      bestNs = Math.min(bestNs, System.nanoTime() - t0);
      allocSum += tb.getCurrentThreadAllocatedBytes() - a0;
    }
    blackhole += acc;
    double s = bestNs / 1e9;
    System.out.printf(
        "  %-48s best %.3fs  %6.0f MB/s  alloc/pass %7.1f MB%n",
        name, s, totalBytes / 1e6 / s, allocSum / (double) passes / 1e6);
  }
}
