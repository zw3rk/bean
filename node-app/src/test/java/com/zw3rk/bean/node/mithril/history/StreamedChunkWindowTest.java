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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import com.zw3rk.bean.node.mithril.ImmutableFileReconstructor;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The streaming window behind {@code GenesisReplayMain --mithril-stream}: ordered hand-out of the
 * exact chunk bytes, a bounded window, deletion behind the consumer, fail-closed verification,
 * retry of network failures only. Offline: a local fake source, and an in-JVM HTTP server for the
 * live wiring.
 */
@Timeout(60)
final class StreamedChunkWindowTest {

  private static byte[] chunkBytes(long c) {
    byte[] b = new byte[2048 + (int) (c * 37 % 1000)];
    for (int i = 0; i < b.length; i++) {
      b[i] = (byte) (c * 31 + i * 7);
    }
    return b;
  }

  private static ImmutableFileReconstructor.Trio trio(long c) {
    return new ImmutableFileReconstructor.Trio(
        chunkBytes(c), ("primary" + c).getBytes(StandardCharsets.UTF_8), new byte[] {(byte) c});
  }

  private static String sha(byte[] data) {
    try {
      return HexFormat.of()
          .formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(data));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private static Map<String, String> digestsFor(int chunks) {
    Map<String, String> d = new HashMap<>();
    for (long c = 0; c < chunks; c++) {
      ImmutableFileReconstructor.Trio t = trio(c);
      String p = "%05d".formatted(c);
      d.put(p + ".chunk", sha(t.chunk()));
      d.put(p + ".primary", sha(t.primary()));
      d.put(p + ".secondary", sha(t.secondary()));
    }
    return d;
  }

  /** A source serving {@link #trio}; records starts, with an optional per-chunk hook. */
  private static class Fake implements ImmutableChunkSource {
    final List<Long> started = Collections.synchronizedList(new ArrayList<>());
    final AtomicInteger inFlight = new AtomicInteger();

    void before(long c) throws Exception {}

    ImmutableFileReconstructor.Trio serve(long c) {
      return trio(c);
    }

    @Override
    public ImmutableFileReconstructor.Trio fetch(long c) throws IOException {
      started.add(c);
      inFlight.incrementAndGet();
      try {
        before(c);
        return serve(c);
      } catch (IOException e) {
        throw e;
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IOException("interrupted", e);
      } catch (Exception e) {
        throw new IOException(e);
      } finally {
        inFlight.decrementAndGet();
      }
    }
  }

  private static List<String> spoolFiles(Path dir) throws IOException {
    try (Stream<Path> s = Files.list(dir)) {
      return s.map(p -> p.getFileName().toString())
          .filter(n -> n.contains(".chunk"))
          .sorted()
          .toList();
    }
  }

  @Test
  void bytesAreIdenticalAndInOrderDespiteOutOfOrderCompletion(@TempDir Path dir) throws Exception {
    Fake src =
        new Fake() {
          @Override
          void before(long c) throws Exception {
            Thread.sleep((c * 13) % 7 == 0 ? 40 : 1); // some chunks finish late
          }
        };
    try (StreamedChunkWindow w = StreamedChunkWindow.open(src, digestsFor(25), dir, 4, 8, 24)) {
      for (long c = 0; c < 25; c++) {
        assertArrayEquals(chunkBytes(c), w.take(c), "chunk " + c);
      }
      assertNull(w.take(25), "past the last chunk is end of stream, like a missing file");
    }
  }

  @Test
  void theWindowBoundsHowFarAheadItFetches(@TempDir Path dir) throws Exception {
    Fake src = new Fake();
    int window = 5;
    try (StreamedChunkWindow w =
        StreamedChunkWindow.open(src, digestsFor(40), dir, 2, window, 39)) {
      assertArrayEquals(chunkBytes(0), w.take(0));
      Thread.sleep(400); // let the workers run as far as the window lets them
      long maxStarted;
      synchronized (src.started) {
        maxStarted = Collections.max(src.started);
      }
      assertTrue(maxStarted < 1 + window, "chunk " + maxStarted + " started beyond the window");
      assertTrue(spoolFiles(dir).size() <= window, spoolFiles(dir).toString());
      // Consuming one more chunk moves the window by exactly one.
      assertArrayEquals(chunkBytes(1), w.take(1));
      Thread.sleep(200);
      synchronized (src.started) {
        assertTrue(Collections.max(src.started) < 2 + window);
      }
    }
  }

  @Test
  void aConsumedChunkIsDeletedBehindTheConsumerAndCloseCleansUp(@TempDir Path dir)
      throws Exception {
    Fake src = new Fake();
    try (StreamedChunkWindow w = StreamedChunkWindow.open(src, digestsFor(12), dir, 3, 6, 11)) {
      for (long c = 0; c < 12; c++) {
        w.take(c);
        assertFalse(
            Files.exists(dir.resolve("%05d.chunk".formatted(c))), "chunk " + c + " not deleted");
        assertTrue(spoolFiles(dir).size() <= 6, spoolFiles(dir).toString());
      }
      Thread.sleep(100);
      assertEquals(List.of(), spoolFiles(dir), "everything consumed, everything deleted");
    }
    // Closing mid-stream drops what was prefetched.
    try (StreamedChunkWindow w = StreamedChunkWindow.open(src, digestsFor(12), dir, 3, 6, 11)) {
      w.take(0);
      Thread.sleep(200);
    }
    assertEquals(List.of(), spoolFiles(dir));
  }

  @Test
  void staleSpoolFilesAreRemovedAtOpenAndOtherFilesAreKept(@TempDir Path dir) throws Exception {
    // The stale files sit ABOVE lastChunk (4), so no fetch worker can ever recreate them: what the
    // assertions see is open()'s cleanup alone, not a race with a legitimate re-fetch.
    Files.write(dir.resolve("00007.chunk"), new byte[] {1});
    Files.write(dir.resolve("00008.chunk.part"), new byte[] {1});
    Files.write(dir.resolve("notes.txt"), new byte[] {1});
    try (StreamedChunkWindow w =
        StreamedChunkWindow.open(new Fake(), digestsFor(5), dir, 2, 4, 4)) {
      assertFalse(Files.exists(dir.resolve("00007.chunk")), "stale spool file kept");
      assertFalse(Files.exists(dir.resolve("00008.chunk.part")), "stale partial file kept");
      assertTrue(Files.exists(dir.resolve("notes.txt")), "a non-spool file was deleted");
      assertArrayEquals(chunkBytes(0), w.take(0));
    }
    assertTrue(Files.exists(dir.resolve("notes.txt")), "close() deleted a non-spool file");
  }

  @Test
  void aFetchThatFinishesAfterCloseLeavesNoSpoolFile(@TempDir Path dir) throws Exception {
    // One worker blocks inside the (non-interruptible, in real life) download of chunk 1 until it
    // is released after close() has returned; the spool must not land a file behind the cleanup.
    java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
    java.util.concurrent.CountDownLatch blocked = new java.util.concurrent.CountDownLatch(1);
    Fake slow =
        new Fake() {
          @Override
          void before(long c) throws Exception {
            if (c == 1) {
              blocked.countDown();
              while (!release.await(10, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                Thread.interrupted(); // swallow close()'s interrupt, like a blocking socket read
              }
            }
          }
        };
    StreamedChunkWindow w = StreamedChunkWindow.open(slow, digestsFor(4), dir, 1, 2, 3);
    assertArrayEquals(chunkBytes(0), w.take(0));
    assertTrue(blocked.await(10, java.util.concurrent.TimeUnit.SECONDS));
    Thread closer =
        new Thread(
            () -> {
              try {
                w.close();
              } catch (IOException e) {
                throw new IllegalStateException(e);
              }
            });
    closer.start();
    // close() gives up on the blocked worker after its bounded join (15 s), cleans the directory
    // and returns; only then is the worker released, so its fetch completes with nobody behind it.
    closer.join(45_000);
    assertFalse(closer.isAlive(), "close() did not return");
    release.countDown();
    long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (slow.inFlight.get() > 0 && System.nanoTime() < deadline) {
      Thread.sleep(10);
    }
    assertEquals(0, slow.inFlight.get(), "the released worker did not finish");
    Thread.sleep(200); // the spool's write/move would follow the fetch; let it happen if it does
    assertEquals(List.of(), spoolFiles(dir), "a fetch finishing after close left a spool file");
  }

  @Test
  void anImmutableDbDirectoryIsRefusedAndNothingInItIsDeleted(@TempDir Path dir) throws Exception {
    Files.write(dir.resolve("00000.chunk"), new byte[] {1, 2, 3});
    Files.write(dir.resolve("00000.primary"), new byte[] {1});
    Files.write(dir.resolve("00000.secondary"), new byte[] {1});
    IOException e =
        assertThrows(
            IOException.class,
            () -> StreamedChunkWindow.open(new Fake(), digestsFor(3), dir, 1, 2, 2));
    assertTrue(e.getMessage().contains("ImmutableDB"), e.getMessage());
    assertArrayEquals(new byte[] {1, 2, 3}, Files.readAllBytes(dir.resolve("00000.chunk")));
    assertTrue(Files.exists(dir.resolve("00000.primary")));
    assertTrue(Files.exists(dir.resolve("00000.secondary")));
    // The refused open released its lock: a clean directory is not blocked by it.
    Files.delete(dir.resolve("00000.primary"));
    Files.delete(dir.resolve("00000.secondary"));
    try (StreamedChunkWindow w =
        StreamedChunkWindow.open(new Fake(), digestsFor(3), dir, 1, 2, 2)) {
      assertArrayEquals(chunkBytes(0), w.take(0));
    }
  }

  @Test
  void aSecondWindowOnTheSameDirectoryIsRefused(@TempDir Path dir) throws Exception {
    try (StreamedChunkWindow w =
        StreamedChunkWindow.open(new Fake(), digestsFor(3), dir, 1, 2, 2)) {
      assertThrows(
          IOException.class,
          () -> StreamedChunkWindow.open(new Fake(), digestsFor(3), dir, 1, 2, 2));
    }
  }

  @Test
  void aDigestMismatchEndsTheStreamAtThatChunkAndNothingPastItIsDelivered(@TempDir Path dir)
      throws Exception {
    Map<String, String> digests = digestsFor(10);
    digests.put("00003.chunk", "00".repeat(32)); // the certified list disagrees with the archive
    try (StreamedChunkWindow w = StreamedChunkWindow.open(new Fake(), digests, dir, 3, 6, 9)) {
      for (long c = 0; c < 3; c++) {
        assertArrayEquals(chunkBytes(c), w.take(c));
      }
      StreamedChunkWindow.VerificationFailure vf =
          assertThrows(StreamedChunkWindow.VerificationFailure.class, () -> w.take(3));
      assertTrue(vf.getMessage().contains("chunk 3"), vf.getMessage());
      assertTrue(vf.getMessage().contains("digest mismatch"), vf.getMessage());
      assertThrows(IOException.class, () -> w.take(4));
    }
    assertFalse(Files.exists(dir.resolve("00003.chunk")), "the unverified chunk is not kept");
  }

  @Test
  void aMissingDigestEntryAndAWrongSecondaryFileAreFatalToo(@TempDir Path dir) throws Exception {
    Map<String, String> noEntry = digestsFor(4);
    noEntry.remove("00001.primary");
    try (StreamedChunkWindow w =
        StreamedChunkWindow.open(new Fake(), noEntry, dir.resolve("a"), 2, 4, 3)) {
      assertArrayEquals(chunkBytes(0), w.take(0));
      assertThrows(StreamedChunkWindow.VerificationFailure.class, () -> w.take(1));
    }
    Map<String, String> badSecondary = digestsFor(4);
    badSecondary.put("00002.secondary", "11".repeat(32));
    try (StreamedChunkWindow w = StreamedChunkWindow.open(new Fake(), badSecondary, dir, 2, 4, 3)) {
      w.take(0);
      w.take(1);
      assertThrows(StreamedChunkWindow.VerificationFailure.class, () -> w.take(2));
    }
  }

  @Test
  void aNetworkFailureIsRetriedAndTheChunkStillArrives(@TempDir Path dir) throws Exception {
    AtomicInteger attempts = new AtomicInteger();
    Fake flaky =
        new Fake() {
          @Override
          void before(long c) throws Exception {
            if (c == 2 && attempts.incrementAndGet() <= 2) {
              throw new SocketException("Connection reset");
            }
          }
        };
    List<String> warnings = Collections.synchronizedList(new ArrayList<>());
    List<Duration> pauses = Collections.synchronizedList(new ArrayList<>());
    ImmutableChunkSource retrying =
        new RetryingChunkSource(
            flaky,
            Duration.ofMinutes(30),
            Duration.ofSeconds(5),
            Duration.ofSeconds(60),
            warnings::add,
            pauses::add,
            System::nanoTime);
    try (StreamedChunkWindow w = StreamedChunkWindow.open(retrying, digestsFor(6), dir, 2, 4, 5)) {
      for (long c = 0; c < 6; c++) {
        assertArrayEquals(chunkBytes(c), w.take(c));
      }
    }
    assertEquals(3, attempts.get(), "two failures, then success");
    assertEquals(
        List.of(Duration.ofSeconds(5), Duration.ofSeconds(10)), pauses, "doubling backoff");
    assertEquals(2, warnings.size());
  }

  @Test
  void aNonNetworkFailureIsNotRetriedAndEndsTheStream(@TempDir Path dir) throws Exception {
    AtomicInteger attempts = new AtomicInteger();
    Fake corrupt =
        new Fake() {
          @Override
          void before(long c) throws Exception {
            if (c == 1) {
              attempts.incrementAndGet();
              throw new IOException("archive must contain exactly one *.chunk entry, found 0");
            }
          }
        };
    ImmutableChunkSource retrying =
        new RetryingChunkSource(
            corrupt,
            Duration.ofMinutes(30),
            Duration.ofSeconds(5),
            Duration.ofSeconds(60),
            m -> {},
            d -> {
              throw new AssertionError("must not sleep");
            },
            System::nanoTime);
    try (StreamedChunkWindow w = StreamedChunkWindow.open(retrying, digestsFor(4), dir, 2, 4, 3)) {
      assertArrayEquals(chunkBytes(0), w.take(0));
      IOException e = assertThrows(IOException.class, () -> w.take(1));
      assertFalse(e instanceof StreamedChunkWindow.VerificationFailure);
      assertEquals(1, attempts.get());
    }
  }

  @Test
  void argumentsAreValidatedAndTheDigestListsLastChunkIsFound(@TempDir Path dir) throws Exception {
    assertThrows(
        IllegalArgumentException.class,
        () -> StreamedChunkWindow.open(new Fake(), digestsFor(3), dir, 8, 4, 2));
    assertThrows(
        IllegalArgumentException.class,
        () -> StreamedChunkWindow.open(new Fake(), digestsFor(3), dir, 0, 4, 2));
    assertEquals(6, StreamedChunkWindow.lastChunkInDigests(digestsFor(7)));
    assertThrows(
        IllegalArgumentException.class, () -> StreamedChunkWindow.lastChunkInDigests(Map.of()));
  }

  // ── live wiring: the real CDN client against an in-JVM server ─────────────────────────────

  private static byte[] tarZst(Map<String, byte[]> files) throws IOException {
    var bos = new ByteArrayOutputStream();
    try (var zstd = new ZstdCompressorOutputStream(bos);
        var tar = new TarArchiveOutputStream(zstd)) {
      for (var e : files.entrySet()) {
        TarArchiveEntry entry = new TarArchiveEntry(e.getKey());
        entry.setSize(e.getValue().length);
        tar.putArchiveEntry(entry);
        tar.write(e.getValue());
        tar.closeArchiveEntry();
      }
    }
    return bos.toByteArray();
  }

  private static byte[] digestsJson(Map<String, String> digests) {
    StringBuilder sb = new StringBuilder("[");
    String sep = "";
    for (var e : new java.util.TreeMap<>(digests).entrySet()) {
      sb.append(sep)
          .append("{\"immutable_file_name\":\"")
          .append(e.getKey())
          .append("\",\"digest\":\"")
          .append(e.getValue())
          .append("\"}");
      sep = ",";
    }
    return sb.append("]").toString().getBytes(StandardCharsets.UTF_8);
  }

  @Test
  void liveWiringStreamsVerifiedChunksFromAnHttpCdnAndCertifiesFirst(@TempDir Path tmp)
      throws Exception {
    Map<Long, byte[]> archives = new ConcurrentHashMap<>();
    for (long c = 0; c < 6; c++) {
      ImmutableFileReconstructor.Trio t = trio(c);
      String p = "%05d".formatted(c);
      archives.put(
          c,
          tarZst(
              new java.util.LinkedHashMap<>(
                  Map.of(
                      p + ".chunk", t.chunk(),
                      p + ".primary", t.primary(),
                      p + ".secondary", t.secondary()))));
    }
    AtomicInteger hits = new AtomicInteger();
    AtomicInteger certified = new AtomicInteger();
    AtomicInteger hitsAtCertify = new AtomicInteger(-1);
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/immutable/",
        ex -> {
          String name = ex.getRequestURI().getPath().replaceAll(".*/(\\d+)\\.tar\\.zst", "$1");
          byte[] body = archives.get(Long.parseLong(name));
          int n = hits.incrementAndGet();
          if (n == 3) { // one transient 503: the CDN client retries it itself
            ex.sendResponseHeaders(503, -1);
          } else {
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
          }
          ex.close();
        });
    server.start();
    try {
      Path digestsFile = tmp.resolve("digests.json");
      Files.write(digestsFile, digestsJson(digestsFor(6)));
      var opts =
          new StreamedChunkWindow.LiveOptions(
              "preprod",
              digestsFile,
              null,
              "http://127.0.0.1:"
                  + server.getAddress().getPort()
                  + "/immutable/{immutable_file_number}.tar.zst",
              null,
              Duration.ofSeconds(30),
              3,
              6,
              -1,
              Long.MAX_VALUE,
              tmp.resolve("spool"));
      ByteArrayOutputStream log = new ByteArrayOutputStream();
      try (StreamedChunkWindow w =
          StreamedChunkWindow.openLive(
              opts,
              list -> {
                hitsAtCertify.set(hits.get());
                certified.incrementAndGet();
              },
              new PrintStream(log, true))) {
        assertEquals(5, w.lastChunk(), "defaults to the digest list's last chunk");
        for (long c = 0; c < 6; c++) {
          assertArrayEquals(chunkBytes(c), w.take(c));
        }
        assertNull(w.take(6));
      }
      assertEquals(1, certified.get());
      assertEquals(0, hitsAtCertify.get(), "the list is certified before any archive is requested");
      assertTrue(log.toString().contains("mithril-stream: network=preprod chunks=[0,5]"));
      assertEquals(List.of(), spoolFiles(tmp.resolve("spool")));
    } finally {
      server.stop(0);
    }
  }

  @Test
  void liveWiringHonoursTheChunkCapAndRefusesAToChunkPastTheList(@TempDir Path tmp)
      throws Exception {
    Path digestsFile = tmp.resolve("digests.json");
    Files.write(digestsFile, digestsJson(digestsFor(6)));
    StreamedChunkWindow.LiveOptions capped =
        new StreamedChunkWindow.LiveOptions(
            "preprod",
            digestsFile,
            null,
            "http://127.0.0.1:1/{immutable_file_number}",
            null,
            Duration.ZERO,
            2,
            4,
            -1,
            3,
            tmp.resolve("a"));
    try (StreamedChunkWindow w =
        StreamedChunkWindow.openLive(
            capped, list -> {}, new PrintStream(new ByteArrayOutputStream()))) {
      assertEquals(2, w.lastChunk(), "--chunks 3 means chunks 0..2");
    }
    StreamedChunkWindow.LiveOptions past =
        new StreamedChunkWindow.LiveOptions(
            "preprod",
            digestsFile,
            null,
            "http://127.0.0.1:1/{immutable_file_number}",
            null,
            Duration.ZERO,
            2,
            4,
            99,
            Long.MAX_VALUE,
            tmp.resolve("b"));
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                StreamedChunkWindow.openLive(
                    past, list -> {}, new PrintStream(new ByteArrayOutputStream())));
    assertInstanceOf(IllegalArgumentException.class, e);
    assertTrue(e.getMessage().contains("past the certified digest list"));
  }

  @Test
  void anUncertifiedListNeverRequestsAnArchive(@TempDir Path tmp) throws Exception {
    AtomicInteger hits = new AtomicInteger();
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        ex -> {
          hits.incrementAndGet();
          ex.sendResponseHeaders(404, -1);
          ex.close();
        });
    server.start();
    try {
      Path digestsFile = tmp.resolve("digests.json");
      Files.write(digestsFile, digestsJson(digestsFor(3)));
      var opts =
          new StreamedChunkWindow.LiveOptions(
              "preprod",
              digestsFile,
              null,
              "http://127.0.0.1:" + server.getAddress().getPort() + "/{immutable_file_number}",
              null,
              Duration.ZERO,
              2,
              4,
              -1,
              Long.MAX_VALUE,
              tmp.resolve("spool"));
      try (StreamedChunkWindow w =
          StreamedChunkWindow.openLive(
              opts,
              list -> {
                throw new com.zw3rk.bean.node.mithril.MithrilVerificationException(
                    "not the certified list");
              },
              new PrintStream(new ByteArrayOutputStream()))) {
        StreamedChunkWindow.VerificationFailure vf =
            assertThrows(StreamedChunkWindow.VerificationFailure.class, () -> w.take(0));
        assertTrue(vf.getMessage().contains("not the certified list"), vf.getMessage());
      }
      assertEquals(0, hits.get());
    } finally {
      server.stop(0);
    }
  }
}
