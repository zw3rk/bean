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
package com.zw3rk.bean.index.http;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Step 3 gate (#37): does the Helidon Níma server over HTTP/2 actually beat the JDK
 * {@code com.sun.net.httpserver} over HTTP/1.1 on the same trivial blocking route? Both run on
 * virtual threads; both are driven by the JDK HttpClient with connection reuse at increasing
 * concurrency. Prints sustained req/s + p50/p99; the migration is only worth it if Helidon wins at
 * high concurrency. Guarded by core count; prints results (the go/no-go decision is read off the
 * table, not a brittle perf assertion).
 */
final class TransportThroughputBenchmark {

  private static final byte[] BODY =
      "{\"slot\":115778452,\"id\":\"cc262c147c8752d66964d8288b5369be46bb70ef\"}".getBytes(UTF_8);
  private static final long WARMUP_MS = 600;
  private static final long MEASURE_MS = 2500;

  private record Result(double reqPerSec, double p50ms, double p99ms, long errors) {}

  @Test
  @Timeout(240)
  void helidonHttp2VsJdkHttp1OnABlockingRoute() throws Exception {
    int cores = Runtime.getRuntime().availableProcessors();
    Assumptions.assumeTrue(cores >= 4, "needs >= 4 cores for a meaningful transport comparison");

    HelidonHttpServer helidon = new HelidonHttpServer();
    int hPort =
        helidon.start(
            0, "127.0.0.1", req -> new HelidonHttpServer.Reply(200, "application/json", BODY));

    HttpServer jdk = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 1024);
    jdk.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    jdk.createContext(
        "/",
        ex -> {
          ex.getResponseHeaders().set("Content-Type", "application/json");
          ex.sendResponseHeaders(200, BODY.length);
          try (OutputStream os = ex.getResponseBody()) {
            os.write(BODY);
          }
        });
    jdk.start();
    int jPort = jdk.getAddress().getPort();

    try {
      System.out.println(
          "\n[transport-benchmark] cores="
              + cores
              + "  (JDK com.sun HTTP/1.1 keep-alive vs Helidon Níma HTTP/2 multiplexed)");
      System.out.printf(
          "%6s | %14s %10s %10s | %14s %10s %10s | %8s%n",
          "conc",
          "jdk req/s",
          "jdk p50",
          "jdk p99",
          "helidon r/s",
          "h p50",
          "h p99",
          "speedup");
      System.out.println(
          "-------+-------------------------------------+-------------------------------------+--------");

      double bestRatioAtHighConc = 0;
      for (int conc : new int[] {64, 256, 1024}) {
        Result j = load("http://127.0.0.1:" + jPort + "/tip", HttpClient.Version.HTTP_1_1, conc);
        Result h = load("http://127.0.0.1:" + hPort + "/tip", HttpClient.Version.HTTP_2, conc);
        double ratio = h.reqPerSec / j.reqPerSec;
        System.out.printf(
            "%6d | %14.0f %9.2fms %9.2fms | %14.0f %9.2fms %9.2fms | %7.2fx%n",
            conc,
            j.reqPerSec,
            j.p50ms,
            j.p99ms,
            h.reqPerSec,
            h.p50ms,
            h.p99ms,
            ratio);
        if (j.errors > 0 || h.errors > 0) {
          System.out.printf(
              "       (errors: jdk=%d helidon=%d)%n", j.errors, h.errors);
        }
        bestRatioAtHighConc = ratio;
      }
      System.out.printf(
          "%n[verdict] Helidon/HTTP-2 is %.2fx the JDK/HTTP-1.1 req/s at 1024 concurrency"
              + " (>1 ⇒ the migration is justified)%n",
          bestRatioAtHighConc);

      // Sanity only — both must actually serve. The perf verdict is read off the table.
      assertTrue(bestRatioAtHighConc > 0, "both servers should serve requests");
    } finally {
      helidon.stop();
      jdk.stop(0);
    }
  }

  /** Drive {@code threads} concurrent clients (connection reuse on) for a fixed window. */
  private static Result load(String url, HttpClient.Version version, int threads) throws Exception {
    HttpClient client =
        HttpClient.newBuilder()
            .version(version)
            .executor(Executors.newVirtualThreadPerTaskExecutor())
            .build();
    HttpRequest request = HttpRequest.newBuilder(URI.create(url)).GET().build();

    AtomicBoolean warming = new AtomicBoolean(true);
    AtomicBoolean stop = new AtomicBoolean(false);
    LongAdder count = new LongAdder();
    LongAdder errors = new LongAdder();
    // Bounded latency sample (nanos) for percentiles.
    long[] samples = new long[200_000];
    LongAdder sampleIdx = new LongAdder();

    ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch go = new CountDownLatch(1);
    for (int i = 0; i < threads; i++) {
      pool.submit(
          () -> {
            ready.countDown();
            awaitQuietly(go);
            while (!stop.get()) {
              long t0 = System.nanoTime();
              try {
                HttpResponse<Void> r = client.send(request, HttpResponse.BodyHandlers.discarding());
                if (r.statusCode() != 200) {
                  errors.increment();
                  continue;
                }
              } catch (Exception e) {
                errors.increment();
                continue;
              }
              if (!warming.get()) {
                count.increment();
                int idx = (int) sampleIdx.sum();
                if (idx < samples.length) {
                  samples[idx] = System.nanoTime() - t0;
                  sampleIdx.increment();
                }
              }
            }
          });
    }
    ready.await();
    go.countDown();
    Thread.sleep(WARMUP_MS);
    warming.set(false);
    long start = System.nanoTime();
    Thread.sleep(MEASURE_MS);
    stop.set(true);
    double seconds = (System.nanoTime() - start) / 1e9;
    pool.shutdown();
    pool.awaitTermination(30, TimeUnit.SECONDS);

    int n = Math.min((int) sampleIdx.sum(), samples.length);
    long[] sorted = java.util.Arrays.copyOf(samples, n);
    java.util.Arrays.sort(sorted);
    double p50 = percentileMs(sorted, 50);
    double p99 = percentileMs(sorted, 99);
    return new Result(count.sum() / seconds, p50, p99, errors.sum());
  }

  private static double percentileMs(long[] sortedNanos, int p) {
    if (sortedNanos.length == 0) {
      return Double.NaN;
    }
    int idx = Math.min(sortedNanos.length - 1, (int) Math.ceil(p / 100.0 * sortedNanos.length) - 1);
    return sortedNanos[Math.max(0, idx)] / 1e6;
  }

  private static void awaitQuietly(CountDownLatch latch) {
    try {
      latch.await(30, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
