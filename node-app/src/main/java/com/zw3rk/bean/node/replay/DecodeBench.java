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
import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import java.lang.foreign.MemorySegment;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Decode-path microbench for genesis-replay levers #20/#22. It decodes the same window of
 * ImmutableDB chunks through the identical {@link MultiEraReplay#decodeOneSlice}, varying only the
 * <b>backing of the {@link MemorySegment}</b> the CBOR reader walks:
 *
 * <ul>
 *   <li><b>heap byte[]</b> — {@code MemorySegment.ofArray(chunkBytes)} (the production path);
 *   <li><b>off-heap direct</b> — {@code MemorySegment.ofBuffer(allocateDirect)} — the form #22 L2
 *       actually shipped ({@code FileChannel.read} into a RAM-resident direct buffer; <em>not</em>
 *       mmap, so no page-faulting — this isolates the per-read access cost, RAM vs RAM).
 * </ul>
 *
 * <p>This isolates the one question #22 L2 turns on: <em>is decoding an off-heap segment slower
 * than a heap-array one?</em> Both buffers are RAM-resident and built once, outside the timed loop,
 * so I/O and copy costs are excluded — only the per-read access cost differs. (mmap is deliberately
 * excluded: page-faulting from the external volume conflates segment-read cost with disk latency,
 * and it is not what L2 shipped anyway.) Critically the passes are <b>interleaved</b> (pass i runs
 * every variant back-to-back) and we keep the best of N, so any thermal drift or system load hits
 * all variants equally rather than biasing whichever ran first — the flaw in the earlier sequential
 * whole-replay A/B. Single-threaded, so allocation is read cleanly via {@code
 * ThreadMXBean.getCurrentThreadAllocatedBytes()} (identical across variants — same decode). Usage:
 *
 * <pre>
 * gradle :node-app:decodeBench -PdecodeArgs="&lt;immutable-dir&gt; &lt;startChunk&gt; &lt;nChunks&gt; &lt;passes&gt;"
 * </pre>
 *
 * <p><b>QUARANTINE — off the production path (Bean Hardening Plan T11, finding F3).</b> Nothing
 * reachable from {@code FullNodeMain} calls this class; it is driven by its own {@code main()} only. Its output is
 * a throughput measurement — a <b>harness result, not consensus evidence</b>: the node never consults it to
 * accept, reject, forge or serve anything, and a divergence here cannot by itself corrupt node
 * state.
 *
 * <p>Keep it that way. This package is a <em>second</em> implementation of ledger semantics that
 * has to track Conway/Dijkstra rule changes by hand, in the module with no ledger test depth, so
 * wiring it into a follow or resume path puts a shadow ledger on the consensus path — the exact
 * hazard F3 names. If a production path needs this rule, take it from {@code ledger-conway} (or
 * {@code ledger-dijkstra}) instead of reaching in here.
 */
public final class DecodeBench {

  private static final System.Logger LOG = System.getLogger(DecodeBench.class.getName());

  private DecodeBench() {}

  // A running sink so the JIT cannot elide the decode work.
  private static long blackhole;

  public static void main(String[] args) throws Exception {
    if (args.length < 2) {
      LOG.log(
          System.Logger.Level.WARNING,
          "usage: DecodeBench <immutable-dir> <startChunk> [nChunks=10] [passes=8]");
      System.exit(2);
      return;
    }
    Path dir = Path.of(args[0]);
    int startChunk = Integer.parseInt(args[1]);
    int nChunks = args.length > 2 ? Integer.parseInt(args[2]) : 10;
    int passes = args.length > 3 ? Integer.parseInt(args[3]) : 8;

    // Load the window once into RAM (heap byte[]).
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
        "[decode-bench] %d chunks from %05d, %.1f MB, %d passes (interleaved)%n",
        chunks.size(), startChunk, totalBytes / 1e6, passes);

    // Build each backing ONCE, outside the timed loop (I/O + copy excluded — only read cost
    // varies).
    List<MemorySegment> heap = new ArrayList<>();
    for (byte[] b : chunks) {
      heap.add(MemorySegment.ofArray(b));
    }
    List<MemorySegment> direct = new ArrayList<>();
    for (byte[] b : chunks) {
      ByteBuffer bb = ByteBuffer.allocateDirect(b.length);
      bb.put(b).flip();
      direct.add(MemorySegment.ofBuffer(bb));
    }

    String[] names = {"heap byte[]     (ofArray)", "off-heap direct (ofBuffer)"};
    @SuppressWarnings("unchecked")
    List<MemorySegment>[] variants = new List[] {heap, direct};
    int nv = variants.length;
    long[] bestNs = new long[nv];
    java.util.Arrays.fill(bestNs, Long.MAX_VALUE);
    long[] allocSum = new long[nv];

    ThreadMXBean tb = (ThreadMXBean) ManagementFactory.getThreadMXBean();
    for (int w = 0; w < 4; w++) {
      for (List<MemorySegment> v : variants) {
        blackhole += runSegs(v);
      }
    }
    // Interleaved passes: drift/load hits both equally.
    for (int i = 0; i < passes; i++) {
      for (int k = 0; k < nv; k++) {
        long a0 = tb.getCurrentThreadAllocatedBytes();
        long t0 = System.nanoTime();
        blackhole += runSegs(variants[k]);
        bestNs[k] = Math.min(bestNs[k], System.nanoTime() - t0);
        allocSum[k] += tb.getCurrentThreadAllocatedBytes() - a0;
      }
    }

    double heapMbps = totalBytes / 1e6 / (bestNs[0] / 1e9);
    for (int k = 0; k < nv; k++) {
      double s = bestNs[k] / 1e9;
      double mbps = totalBytes / 1e6 / s;
      System.out.printf(
          "  %-32s best %.3fs  %6.0f MB/s  (%.2fx heap)  alloc/pass %7.1f MB%n",
          names[k], s, mbps, mbps / heapMbps, allocSum[k] / (double) passes / 1e6);
    }
    if (blackhole == 42) {
      System.out
          .println(); // never true — keeps the accumulator live (defeats dead-code elimination)
    }
  }

  /**
   * Decode every block of every segment via the shared zero-copy path; backing varies by caller.
   */
  private static long runSegs(List<MemorySegment> segs) {
    long acc = 0;
    for (MemorySegment seg : segs) {
      for (ImmutableChunk.BlockSlice s : ImmutableChunk.blockSlices(seg)) {
        acc += System.identityHashCode(MultiEraReplay.decodeOneSlice(s.raw()));
      }
    }
    return acc;
  }
}
