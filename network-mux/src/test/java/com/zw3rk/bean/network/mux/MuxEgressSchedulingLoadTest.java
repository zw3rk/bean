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
package com.zw3rk.bean.network.mux;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * HC59 measurement: block-fetch / chain-sync egress latency and tx / EB throughput on ONE bearer
 * saturated by best-effort traffic, under both {@link EgressScheduling} modes.
 *
 * <p>The bearer is a rate-limited test double ({@value #RATE_BYTES_PER_SECOND} B/s: each SDU write
 * parks for its byte time), so the link is the bottleneck, as on a saturated socket. Load,
 * concurrently: ChainSync (2) serves a 1 KiB header every 20 ms and BlockFetch (3) a 64 KiB block
 * every 100 ms (~0.7 MB/s of consensus demand), while TxSubmission2 (4) writes 256 KiB replies and
 * LeiosFetch (19) 2 MiB EB bodies back to back — unlimited best-effort demand, the "tx/EB flood".
 * Latency is a message's {@code writeSdu} duration (queueing for the gate + its own SDUs).
 *
 * <p>The numbers are written to {@code build/reports/hc59-egress-load.txt}. The assertions are
 * no-regression bounds, not targets: consensus latency stays bounded in both modes and, under
 * round-robin, each best-effort protocol keeps a fair share of the link.
 */
final class MuxEgressSchedulingLoadTest {

  private static final long RATE_BYTES_PER_SECOND = 4_000_000L;
  private static final long WARMUP_MILLIS = 500;
  private static final long MEASURE_MILLIS = 4_000;

  /** Parks each write for its byte time at {@link #RATE_BYTES_PER_SECOND}. */
  private static final class RateLimitedBearer implements MuxBearer {
    @Override
    public void readFully(byte[] dst, int off, int len) {
      throw new MuxException("egress-only test");
    }

    @Override
    public void writeFully(byte[] src, int off, int len) {
      LockSupport.parkNanos(len * 1_000_000_000L / RATE_BYTES_PER_SECOND);
    }

    @Override
    public void close() {}
  }

  record Result(
      EgressScheduling mode,
      long[] chainSyncMicros,
      long[] blockFetchMicros,
      double txBytesPerSecond,
      double ebBytesPerSecond) {

    String line() {
      return String.format(
          Locale.ROOT,
          "%-11s chain-sync 1KiB: n=%d p50=%.1fms p99=%.1fms max=%.1fms | block-fetch 64KiB: n=%d"
              + " p50=%.1fms p99=%.1fms max=%.1fms | tx %.2f MB/s | EB %.2f MB/s",
          mode.propertyValue(),
          chainSyncMicros.length,
          pct(chainSyncMicros, 50) / 1e3,
          pct(chainSyncMicros, 99) / 1e3,
          pct(chainSyncMicros, 100) / 1e3,
          blockFetchMicros.length,
          pct(blockFetchMicros, 50) / 1e3,
          pct(blockFetchMicros, 99) / 1e3,
          pct(blockFetchMicros, 100) / 1e3,
          txBytesPerSecond / 1e6,
          ebBytesPerSecond / 1e6);
    }
  }

  static long pct(long[] sorted, int p) {
    if (sorted.length == 0) {
      return 0;
    }
    int i = (int) Math.ceil(p / 100.0 * sorted.length) - 1;
    return sorted[Math.max(0, Math.min(sorted.length - 1, i))];
  }

  private static Result run(EgressScheduling mode) throws InterruptedException {
    Mux mux = new Mux(new RateLimitedBearer(), 0).egressScheduling(mode); // ingress never started
    AtomicBoolean running = new AtomicBoolean(true);
    AtomicBoolean measuring = new AtomicBoolean(false);
    List<Long> cs = Collections.synchronizedList(new ArrayList<>());
    List<Long> bf = Collections.synchronizedList(new ArrayList<>());
    AtomicLong txBytes = new AtomicLong();
    AtomicLong ebBytes = new AtomicLong();
    List<Thread> writers = new ArrayList<>();
    writers.add(
        periodic(mux, running, measuring, MiniProtocolId.CHAIN_SYNC.number(), 1024, 20, cs));
    writers.add(
        periodic(mux, running, measuring, MiniProtocolId.BLOCK_FETCH.number(), 64 * 1024, 100, bf));
    writers.add(
        flood(
            mux,
            running,
            measuring,
            MiniProtocolId.TX_SUBMISSION2.number(),
            false,
            256 * 1024,
            txBytes));
    writers.add(flood(mux, running, measuring, 19, true, 2 * 1024 * 1024, ebBytes));
    Thread.sleep(WARMUP_MILLIS);
    measuring.set(true);
    long start = System.nanoTime();
    Thread.sleep(MEASURE_MILLIS);
    measuring.set(false);
    double seconds = (System.nanoTime() - start) / 1e9;
    running.set(false);
    for (Thread t : writers) {
      t.join(TimeUnit.SECONDS.toMillis(10));
    }
    mux.close();
    return new Result(
        mode, sorted(cs), sorted(bf), txBytes.get() / seconds, ebBytes.get() / seconds);
  }

  private static long[] sorted(List<Long> xs) {
    synchronized (xs) {
      return xs.stream().mapToLong(Long::longValue).sorted().toArray();
    }
  }

  /** A consensus writer: one message every {@code periodMillis}, latency recorded in µs. */
  private static Thread periodic(
      Mux mux,
      AtomicBoolean running,
      AtomicBoolean measuring,
      int protocol,
      int size,
      long periodMillis,
      List<Long> latencies) {
    byte[] msg = new byte[size];
    return Thread.ofPlatform()
        .start(
            () -> {
              long next = System.nanoTime();
              while (running.get()) {
                long t0 = System.nanoTime();
                mux.writeSdu(protocol, true, msg, 0, msg.length);
                if (measuring.get()) {
                  latencies.add((System.nanoTime() - t0) / 1_000L);
                }
                next += periodMillis * 1_000_000L;
                long wait = next - System.nanoTime();
                if (wait > 0) {
                  LockSupport.parkNanos(wait);
                } else {
                  next = System.nanoTime(); // overran: do not burst to catch up
                }
              }
            });
  }

  /** A best-effort writer with unlimited demand: messages back to back, bytes counted. */
  private static Thread flood(
      Mux mux,
      AtomicBoolean running,
      AtomicBoolean measuring,
      int protocol,
      boolean responder,
      int size,
      AtomicLong bytes) {
    byte[] msg = new byte[size];
    return Thread.ofPlatform()
        .start(
            () -> {
              while (running.get()) {
                // Count per SDU so a long message straddling the window is attributed fairly.
                for (int off = 0; off < size && running.get(); off += Mux.MAX_SDU_PAYLOAD) {
                  int chunk = Math.min(Mux.MAX_SDU_PAYLOAD, size - off);
                  mux.writeSdu(protocol, responder, msg, off, chunk);
                  if (measuring.get()) {
                    bytes.addAndGet(chunk);
                  }
                }
              }
            });
  }

  @Test
  @Timeout(60)
  void consensusLatencyStaysBoundedUnderAFloodInBothModes() throws Exception {
    Result roundRobin = run(EgressScheduling.ROUND_ROBIN);
    Result priority = run(EgressScheduling.PRIORITY);
    String report =
        "HC59 egress load, link "
            + RATE_BYTES_PER_SECOND / 1_000_000.0
            + " MB/s, "
            + MEASURE_MILLIS
            + " ms per mode\n"
            + roundRobin.line()
            + "\n"
            + priority.line()
            + "\n";
    System.out.print(report);
    try {
      Path out = Path.of("build", "reports", "hc59-egress-load.txt");
      Files.createDirectories(out.getParent());
      Files.writeString(
          out,
          report,
          StandardCharsets.UTF_8,
          StandardOpenOption.CREATE,
          StandardOpenOption.APPEND);
    } catch (IOException ignored) {
      // the report file is a convenience; the assertions below are the test
    }
    for (Result r : List.of(roundRobin, priority)) {
      assertTrue(r.chainSyncMicros().length > 50, r.line());
      assertTrue(pct(r.chainSyncMicros(), 99) < 150_000, "chain-sync p99 bounded: " + r.line());
      assertTrue(pct(r.blockFetchMicros(), 99) < 1_500_000, "block-fetch p99 bounded: " + r.line());
    }
    // Round-robin: neither best-effort protocol is starved; each keeps a real share of the link.
    double share = 0.15 * RATE_BYTES_PER_SECOND;
    assertTrue(roundRobin.txBytesPerSecond() > share, "tx share: " + roundRobin.line());
    assertTrue(roundRobin.ebBytesPerSecond() > share, "EB share: " + roundRobin.line());
  }
}
