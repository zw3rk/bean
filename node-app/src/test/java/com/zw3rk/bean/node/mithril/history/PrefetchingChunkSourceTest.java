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
package com.zw3rk.bean.node.mithril.history;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import com.zw3rk.bean.node.mithril.ImmutableFileReconstructor;
import com.zw3rk.bean.node.mithril.MithrilArchive;
import com.zw3rk.bean.node.mithril.MithrilVerificationException;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * S3a fix A: the archive fetch of chunk k is independent of every other chunk, so a bounded window
 * of chunks is fetched in parallel while the consumer still sees them strictly in chain order. The
 * model is {@code TurboChunkSync}'s fetch pool plus reorder buffer.
 */
@Timeout(60)
final class PrefetchingChunkSourceTest {

  private static ImmutableFileReconstructor.Trio trioOf(long chunkNo, int size) {
    byte[] chunk = new byte[size];
    chunk[0] = (byte) chunkNo;
    return new ImmutableFileReconstructor.Trio(chunk, new byte[0], new byte[0]);
  }

  private static long idOf(ImmutableFileReconstructor.Trio t) {
    return t.chunk()[0];
  }

  /** A delegate whose per-chunk behaviour a test scripts; records what it was asked. */
  private static class Scripted implements ImmutableChunkSource {
    final List<Long> started = Collections.synchronizedList(new ArrayList<>());
    final List<Long> completed = Collections.synchronizedList(new ArrayList<>());
    final int size;

    Scripted(int size) {
      this.size = size;
    }

    void before(long chunkNo) throws Exception {}

    @Override
    public ImmutableFileReconstructor.Trio fetch(long chunkNo) throws IOException {
      started.add(chunkNo);
      try {
        before(chunkNo);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IOException("interrupted " + chunkNo, e);
      } catch (IOException e) {
        throw e;
      } catch (Exception e) {
        throw new IOException(e);
      }
      completed.add(chunkNo);
      return trioOf(chunkNo, size);
    }
  }

  private static void settle() throws InterruptedException {
    Thread.sleep(300);
  }

  /** The distinct chunks started so far, read under the list's lock while workers still add. */
  private static int distinctStarted(Scripted delegate) {
    synchronized (delegate.started) {
      return new HashSet<>(delegate.started).size();
    }
  }

  @Test
  void outOfOrderCompletionIsDeliveredInOrder() throws Exception {
    CountDownLatch releaseZero = new CountDownLatch(1);
    Scripted delegate =
        new Scripted(8) {
          @Override
          void before(long chunkNo) throws Exception {
            if (chunkNo == 0) {
              releaseZero.await();
            }
          }
        };
    try (PrefetchingChunkSource src = new PrefetchingChunkSource(delegate, 4, 8, 1 << 20, 5)) {
      List<Long> delivered = new ArrayList<>();
      Thread releaser =
          Thread.ofPlatform()
              .start(
                  () -> {
                    try {
                      while (delegate.completed.size() < 3) {
                        Thread.sleep(10);
                      }
                    } catch (InterruptedException e) {
                      return;
                    }
                    releaseZero.countDown();
                  });
      for (long k = 0; k <= 5; k++) {
        delivered.add(idOf(src.fetch(k)));
      }
      releaser.join();
      assertEquals(List.of(0L, 1L, 2L, 3L, 4L, 5L), delivered, "strict chain order");
      assertTrue(
          delegate.completed.indexOf(0L) >= 3,
          "later chunks finished before chunk 0: " + delegate.completed);
    }
  }

  @Test
  void theWindowBoundHoldsUnderASlowConsumer() throws Exception {
    Scripted delegate = new Scripted(8);
    try (PrefetchingChunkSource src = new PrefetchingChunkSource(delegate, 3, 3, 1 << 20, 99)) {
      src.fetch(0); // the consumer now stops reading
      // Wait for the workers to fill the window (a loaded 2-vCPU runner may not have started them
      // within one settle), then settle so a fetch past the window would have shown.
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
      while (distinctStarted(delegate) < 4) {
        assertTrue(System.nanoTime() < deadline, "the window never filled");
        Thread.sleep(5);
      }
      settle();
      // Window = chunks [next, next + 3) with next == 1 after delivering chunk 0.
      assertTrue(
          delegate.started.stream().allMatch(c -> c < 4),
          "nothing past the window is fetched: " + delegate.started);
      assertEquals(4, new HashSet<>(delegate.started).size(), delegate.started.toString());
    }
  }

  @Test
  void theByteBoundHoldsUnderASlowConsumer() throws Exception {
    Scripted delegate = new Scripted(100);
    // 100-byte chunks, 250-byte budget, 4 threads: at most 3 buffered plus the claims that were
    // already in flight when the budget filled (threads - 1).
    try (PrefetchingChunkSource src = new PrefetchingChunkSource(delegate, 4, 1000, 250, 99)) {
      src.fetch(0);
      settle();
      assertTrue(
          delegate.started.size() <= 3 + 4,
          "byte budget limits the fetch-ahead: " + delegate.started.size());
      assertTrue(delegate.started.size() < 50, "unbounded would have fetched all");
    }
  }

  @Test
  void aFailureAtKSurfacesWhenTheConsumerReachesKAndStopsTheOthers() throws Exception {
    Scripted delegate =
        new Scripted(8) {
          @Override
          void before(long chunkNo) throws Exception {
            if (chunkNo == 3) {
              throw new IOException("cdn says no for 3");
            }
          }
        };
    try (PrefetchingChunkSource src = new PrefetchingChunkSource(delegate, 4, 6, 1 << 20, 99)) {
      for (long k = 0; k < 3; k++) {
        assertEquals(k, idOf(src.fetch(k)), "chunks below the failure still arrive");
      }
      IOException e = assertThrows(IOException.class, () -> src.fetch(3));
      assertTrue(e.getMessage().contains("3"), e.getMessage());
      int startedAtFailure = delegate.started.size();
      settle();
      assertEquals(startedAtFailure, delegate.started.size(), "no new fetch after the failure");
      assertThrows(IOException.class, () -> src.fetch(4), "the source stays failed");
    }
  }

  @Test
  void nothingIsFetchedPastTheLastChunk() throws Exception {
    Scripted delegate = new Scripted(8);
    try (PrefetchingChunkSource src = new PrefetchingChunkSource(delegate, 4, 20, 1 << 20, 5)) {
      for (long k = 2; k <= 5; k++) {
        src.fetch(k); // starts at 2: the window opens at the first requested chunk
      }
      settle();
      assertEquals(Set.of(2L, 3L, 4L, 5L), new HashSet<>(delegate.started));
    }
  }

  @Test
  void closeStopsTheFetchThreadsEvenWithWorkInFlight() throws Exception {
    CountDownLatch never = new CountDownLatch(1);
    Scripted delegate =
        new Scripted(8) {
          @Override
          void before(long chunkNo) throws Exception {
            never.await(); // blocks until interrupted
          }
        };
    PrefetchingChunkSource src = new PrefetchingChunkSource(delegate, 3, 6, 1 << 20, 99);
    Thread consumer =
        Thread.ofPlatform()
            .start(
                () -> {
                  try {
                    src.fetch(0);
                  } catch (IOException ignored) {
                    // closed under it
                  }
                });
    settle();
    src.close();
    consumer.join(5000);
    assertFalse(consumer.isAlive(), "a blocked consumer is released by close()");
    assertTrue(
        Thread.getAllStackTraces().keySet().stream()
            .noneMatch(t -> t.getName().startsWith("history-prefetch") && t.isAlive()),
        "no fetch thread survives close()");
  }

  @Test
  void aChunkAskedOutOfSequenceIsRefused() throws Exception {
    try (PrefetchingChunkSource src =
        new PrefetchingChunkSource(new Scripted(8), 2, 4, 1 << 20, 9)) {
      src.fetch(0);
      assertThrows(IllegalStateException.class, () -> src.fetch(2));
    }
  }

  // ---- temp files: the real CDN client over a local server ----------------------------------

  private static Set<String> scratchDirs() throws IOException {
    try (Stream<Path> s = Files.list(Path.of(System.getProperty("java.io.tmpdir")))) {
      Set<String> names = new HashSet<>();
      s.map(p -> p.getFileName().toString())
          .filter(n -> n.startsWith("mithril-backfill-chunk-"))
          .forEach(names::add);
      return names;
    }
  }

  private static byte[] fixture() throws IOException {
    try (InputStream in =
        PrefetchingChunkSourceTest.class.getResourceAsStream("/mithril/history/00042.tar.zst")) {
      return in.readAllBytes();
    }
  }

  private static HttpServer serve(byte[] body, int failChunk, AtomicInteger hits)
      throws IOException {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/immutable/",
        exchange -> {
          hits.incrementAndGet();
          if (exchange.getRequestURI().getPath().contains(String.format("%05d", failChunk))) {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
            return;
          }
          exchange.sendResponseHeaders(200, body.length);
          try (var os = exchange.getResponseBody()) {
            os.write(body);
          }
        });
    server.start();
    return server;
  }

  private static MithrilCdnClient client(HttpServer server) {
    return new MithrilCdnClient(
        "http://127.0.0.1:"
            + server.getAddress().getPort()
            + "/immutable/{immutable_file_number}.tar.zst",
        MithrilArchive.ExtractLimits.defaults(),
        Duration.ofMillis(5));
  }

  @Test
  void everyTempDirIsRemovedOnSuccessFailureAndClose() throws Exception {
    Set<String> before = scratchDirs();
    byte[] body = fixture();
    AtomicInteger hits = new AtomicInteger();
    HttpServer server = serve(body, 45, hits);
    try {
      try (PrefetchingChunkSource ok =
          new PrefetchingChunkSource(client(server), 4, 8, 1 << 28, 49)) {
        for (long k = 40; k <= 44; k++) {
          ok.fetch(k);
        }
      } // closed with chunks 45.. still to come
      assertEquals(before, scratchDirs(), "success + early close leaves no scratch directory");

      try (PrefetchingChunkSource bad =
          new PrefetchingChunkSource(client(server), 4, 8, 1 << 28, 49)) {
        for (long k = 40; k <= 44; k++) {
          bad.fetch(k);
        }
        assertThrows(IOException.class, () -> bad.fetch(45));
      }
      assertEquals(before, scratchDirs(), "failure leaves no scratch directory");
    } finally {
      server.stop(0);
    }
  }

  // ---- certification precedes the first fetch ------------------------------------------------

  @Test
  void anUncertifiedListIsNeverFetchedAgainst() throws Exception {
    Scripted delegate = new Scripted(8);
    CertifiedDigestsSource gate =
        new CertifiedDigestsSource(
            delegate,
            new byte[] {'[', ']'},
            list -> {
              throw new MithrilVerificationException("not the certified list");
            });
    assertThrows(MithrilVerificationException.class, () -> gate.fetch(0));
    assertTrue(delegate.started.isEmpty(), "no archive was requested: " + delegate.started);
  }

  @Test
  void parallelFetchersWaitForTheOneCertification() throws Exception {
    ConcurrentHashMap<String, Long> order = new ConcurrentHashMap<>();
    Scripted delegate =
        new Scripted(8) {
          @Override
          void before(long chunkNo) {
            order.putIfAbsent("firstFetch", System.nanoTime());
          }
        };
    CountDownLatch certifying = new CountDownLatch(1);
    CertifiedDigestsSource gate =
        new CertifiedDigestsSource(
            delegate,
            new byte[] {'[', ']'},
            list -> {
              order.put("certStart", System.nanoTime());
              try {
                Thread.sleep(200);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              order.put("certEnd", System.nanoTime());
              certifying.countDown();
            });
    try (PrefetchingChunkSource src = new PrefetchingChunkSource(gate, 4, 8, 1 << 20, 9)) {
      src.fetch(0);
      src.fetch(1);
    }
    assertTrue(order.get("firstFetch") >= order.get("certEnd"), "certify, then fetch: " + order);
    assertEquals(0, certifying.getCount());
    assertTrue(TimeUnit.NANOSECONDS.toMillis(order.get("certEnd") - order.get("certStart")) >= 150);
  }

  // AD67 (-/regression): close() joins workers against one shared deadline, so N workers that
  // ignore the interrupt cost about one wait, not N waits. (+) a prompt close is still prompt.
  @Test
  void ad67CloseUsesOneSharedDeadlineAcrossWorkers() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    AtomicInteger inside = new AtomicInteger();
    ImmutableChunkSource stubborn =
        chunkNo -> {
          inside.incrementAndGet();
          while (release.getCount() > 0) { // ignores interrupts: only the latch frees it
            try {
              release.await();
            } catch (InterruptedException ignored) {
              // keep going
            }
          }
          return trioOf(chunkNo, 1);
        };
    PrefetchingChunkSource source = new PrefetchingChunkSource(stubborn, 4, 4, 1 << 20, 10);
    source.closeWaitMillis = 500;
    Thread consumer =
        Thread.ofVirtual()
            .start(
                () -> {
                  try {
                    source.fetch(0);
                  } catch (IOException ignored) {
                    // closed under it
                  }
                });
    try {
      long give = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (inside.get() < 4 && System.nanoTime() < give) {
        Thread.sleep(10);
      }
      assertEquals(4, inside.get(), "all four workers are stuck in the delegate");
      long t0 = System.nanoTime();
      source.close();
      long tookMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
      assertTrue(tookMillis < 1_400, "close took " + tookMillis + " ms; one 500 ms budget expected");
    } finally {
      release.countDown();
      consumer.join(5_000);
    }
  }

  @Test
  void ad67PromptCloseStaysPrompt() {
    PrefetchingChunkSource source =
        new PrefetchingChunkSource(new Scripted(1), 2, 2, 1 << 20, 10);
    source.close();
  }
}
