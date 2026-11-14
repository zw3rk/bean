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

import static com.zw3rk.bean.node.mithril.history.HistoryFixtures.MAINNET;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.sun.net.httpserver.HttpServer;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.node.mithril.FileImmutableDigestCache;
import com.zw3rk.bean.node.mithril.ImmutableFileReconstructor;
import com.zw3rk.bean.node.mithril.MithrilArchive;
import com.zw3rk.bean.node.mithril.MithrilImmutableDigester;
import com.zw3rk.bean.node.mithril.TxRangeRootStoreFile;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** ZD92 to ZD96 and ZD201 to ZD207: the history tools' small fixes, one test group each. */
final class Regression_zd92_zd207_history {

  private static final int MAGIC = 764_824_073;

  // ---- ZD92 / ZD93 / ZD201: backfill runner ----------------------------------------------

  private static ImmutableFileReconstructor.Trio emptyTrio() {
    return new ImmutableFileReconstructor.Trio(
        new byte[0],
        ImmutableFileReconstructor.primaryBytes(List.of(), MAINNET, true),
        new byte[0]);
  }

  @Test
  void zd92_anEmptyFirstChunkDoesNotCrashTheCursorSave(@TempDir Path dir) throws Exception {
    List<DecodedBlock> all =
        HistoryFixtures.decode(HistoryFixtures.resource("history/byron-6310-6335.chunk"), MAINNET);
    SyntheticChunkSource real = new SyntheticChunkSource(MAINNET, Map.of(0L, all));
    Map<String, String> digests = new HashMap<>();
    for (var e : real.digests().entrySet()) {
      digests.put("00001" + e.getKey().substring(5), e.getValue());
    }
    ImmutableFileReconstructor.Trio empty = emptyTrio();
    digests.put("00000.chunk", SyntheticChunkSource.sha256Hex(empty.chunk()));
    digests.put("00000.primary", SyntheticChunkSource.sha256Hex(empty.primary()));
    digests.put("00000.secondary", SyntheticChunkSource.sha256Hex(empty.secondary()));
    ImmutableChunkSource source = chunkNo -> chunkNo == 0 ? empty : real.fetch(0);
    try (TxRangeRootStoreFile ranges = TxRangeRootStoreFile.open(dir, MAGIC);
        FileImmutableDigestCache cache = FileImmutableDigestCache.open(dir, MAGIC)) {
      var r =
          new HistoryBackfillRunner(
                  source,
                  digests,
                  ranges,
                  cache,
                  dir.resolve("backfill.cursor"),
                  all.get(0).prevHash(),
                  MAINNET)
              .run(0, 1);
      assertEquals(2, r.chunksProcessed());
      assertEquals(2, cache.contiguousFrom0());
      assertTrue(Files.exists(dir.resolve("backfill.cursor")), "saved once a block exists");
    }
  }

  @Test
  void zd93_aDigestCacheBehindTheRunIsAnIoExceptionNotAnIae(@TempDir Path dir) throws Exception {
    List<DecodedBlock> all =
        HistoryFixtures.decode(HistoryFixtures.resource("history/byron-6310-6335.chunk"), MAINNET);
    SyntheticChunkSource real = new SyntheticChunkSource(MAINNET, Map.of(1L, all));
    try (TxRangeRootStoreFile ranges = TxRangeRootStoreFile.open(dir, MAGIC);
        FileImmutableDigestCache cache = FileImmutableDigestCache.open(dir, MAGIC)) {
      var runner =
          new HistoryBackfillRunner(
              real,
              real.digests(),
              ranges,
              cache,
              dir.resolve("backfill.cursor"),
              all.get(0).prevHash(),
              MAINNET);
      IOException e = assertThrows(IOException.class, () -> runner.run(1, 1));
      assertTrue(e.getMessage().contains("behind"), e.getMessage());
    }
  }

  @Test
  void zd201_anInvertedSpanIsRefusedByBothRunners(@TempDir Path dir) throws Exception {
    List<DecodedBlock> all =
        HistoryFixtures.decode(HistoryFixtures.resource("history/byron-6310-6335.chunk"), MAINNET);
    SyntheticChunkSource real = new SyntheticChunkSource(MAINNET, Map.of(0L, all));
    try (TxRangeRootStoreFile ranges = TxRangeRootStoreFile.open(dir, MAGIC);
        FileImmutableDigestCache cache = FileImmutableDigestCache.open(dir, MAGIC)) {
      var backfill =
          new HistoryBackfillRunner(
              real, real.digests(), ranges, cache, dir.resolve("c"), new byte[32], MAINNET);
      assertThrows(IOException.class, () -> backfill.run(5, 2));
    }
    var scan =
        new HistoryDecodeScanRunner(
            real, real.digests(), dir.resolve("work"), "mainnet", null, MAINNET);
    assertThrows(IOException.class, () -> scan.run(5, 2));
    assertEquals(0, real.fetches, "nothing was fetched");
  }

  // ---- ZD202 / ZD203 / ZD204: decode scan ------------------------------------------------

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] header(long slot, byte[] prev, long protocolMinor) {
    CborWriter w =
        new CborWriter().writeArrayHeader(2).writeArrayHeader(10).writeUInt(slot).writeUInt(slot);
    if (prev == null) {
      w.writeNull();
    } else {
      w.writeBytes(prev);
    }
    return w.writeBytes(filled(32, 0x11))
        .writeBytes(filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(filled(64, 0x33))
        .writeBytes(filled(80, 0x44))
        .writeUInt(4)
        .writeBytes(new byte[32])
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x55))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x66))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(protocolMinor)
        .writeBytes(filled(448, 0x77))
        .toByteArray();
  }

  private static byte[] block(byte[] header) {
    return block(7, header);
  }

  private static byte[] block(int eraTag, byte[] header) {
    byte[] empty = {(byte) 0x80};
    byte[] none = {(byte) 0xa0};
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(eraTag)
        .writeArrayHeader(5)
        .writeEncoded(header)
        .writeEncoded(empty)
        .writeEncoded(empty)
        .writeEncoded(none)
        .writeEncoded(empty)
        .toByteArray();
  }

  private static byte[] concat(byte[]... parts) {
    var out = new java.io.ByteArrayOutputStream();
    for (byte[] p : parts) {
      out.writeBytes(p);
    }
    return out.toByteArray();
  }

  private static ImmutableChunkSource oneChunk(byte[] chunk, Map<String, String> digests) {
    byte[] primary = {1, 2, 3};
    byte[] secondary = {4, 5, 6};
    digests.put("00000.chunk", SyntheticChunkSource.sha256Hex(chunk));
    digests.put("00000.primary", SyntheticChunkSource.sha256Hex(primary));
    digests.put("00000.secondary", SyntheticChunkSource.sha256Hex(secondary));
    return n -> new ImmutableFileReconstructor.Trio(chunk, primary, secondary);
  }

  @Test
  void zd202_aBlockAfterAnUndecodableHeaderReportsTheUnverifiableLink(@TempDir Path work)
      throws Exception {
    // Block A's era arm is above Dijkstra, so its identity is unknown; block B's prevHash is
    // arbitrary. Before the fix B's link went silently unchecked.
    byte[] a = block(99, header(100, null, 0));
    byte[] b = block(header(101, filled(32, 0x99), 0));
    Map<String, String> digests = new HashMap<>();
    ImmutableChunkSource source = oneChunk(concat(a, b), digests);
    var r =
        new HistoryDecodeScanRunner(source, digests, work, "mainnet", null, MAINNET).run(0, 0);
    String findings = Files.readString(work.resolve("scan-findings.tsv"));
    assertTrue(findings.contains("unverifiable"), findings);
    assertTrue(r.findings() >= 2, findings);
    assertEquals(1, r.exitCode());
  }

  @Test
  void zd202_aCleanLinkedPairHasNoLinkFinding(@TempDir Path work) throws Exception {
    byte[] ha = header(100, null, 0);
    byte[] a = block(ha);
    byte[] b = block(header(101, com.zw3rk.bean.crypto.Blake2b.hash256(ha), 0));
    Map<String, String> digests = new HashMap<>();
    ImmutableChunkSource source = oneChunk(concat(a, b), digests);
    var r = new HistoryDecodeScanRunner(source, digests, work, "mainnet", null, MAINNET).run(0, 0);
    assertFalse(Files.readString(work.resolve("scan-findings.tsv")).contains("unverifiable"));
    assertEquals(2, r.byEra().values().stream().mapToLong(e -> e.blocks()).sum());
    // the cursor round-trips: a second run resumes past chunk 0
    assertEquals(
        0, new HistoryDecodeScanRunner(source, digests, work, "mainnet", null, MAINNET)
            .run(0, 0).chunksThisRun());
  }

  private static ImmutableChunkSource cleanSource(Map<String, String> digests) {
    byte[] ha = header(100, null, 0);
    return oneChunk(block(ha), digests);
  }

  @Test
  void zd203_aCursorMissingItsNetworkLineIsAnUnreadableCursorNotANpe(@TempDir Path work)
      throws Exception {
    Map<String, String> digests = new HashMap<>();
    ImmutableChunkSource source = cleanSource(digests);
    new HistoryDecodeScanRunner(source, digests, work, "mainnet", null, MAINNET).run(0, 0);
    Path cursor = work.resolve("scan.cursor");
    String text = Files.readString(cursor);
    // drop the network line and re-seal with a VALID crc, so only the missing key can be the cause
    String body =
        Arrays.stream(text.substring(0, text.lastIndexOf("crc32=")).split("\n"))
            .filter(l -> !l.startsWith("network="))
            .collect(java.util.stream.Collectors.joining("\n", "", "\n"));
    java.util.zip.CRC32 crc = new java.util.zip.CRC32();
    crc.update(body.getBytes(StandardCharsets.UTF_8));
    Files.writeString(cursor, body + "crc32=" + String.format("%08x", crc.getValue()) + "\n");
    IOException e =
        assertThrows(
            IOException.class,
            () ->
                new HistoryDecodeScanRunner(source, digests, work, "mainnet", null, MAINNET)
                    .run(0, 0));
    assertTrue(e.getMessage().contains("unreadable"), e.getMessage());
  }

  @Test
  void zd204_aCorruptedButParseableCursorIsRefused(@TempDir Path work) throws Exception {
    Map<String, String> digests = new HashMap<>();
    ImmutableChunkSource source = cleanSource(digests);
    new HistoryDecodeScanRunner(source, digests, work, "mainnet", null, MAINNET).run(0, 0);
    Path cursor = work.resolve("scan.cursor");
    String text = Files.readString(cursor);
    assertTrue(text.contains("chunksLen="), text);
    // a still-parseable length that would silently truncate committed TSV lines
    Files.writeString(cursor, text.replaceAll("chunksLen=\\d+", "chunksLen=1"));
    IOException e =
        assertThrows(
            IOException.class,
            () ->
                new HistoryDecodeScanRunner(source, digests, work, "mainnet", null, MAINNET)
                    .run(0, 0));
    assertTrue(e.getMessage().contains("unreadable"), e.getMessage());
    assertTrue(Files.size(work.resolve("scan-chunks.tsv")) > 1, "committed lines not truncated");
  }

  // ---- ZD94 / ZD95: CDN client -----------------------------------------------------------

  private static byte[] fixtureBytes() throws IOException {
    try (var in = Regression_zd92_zd207_history.class.getResourceAsStream(
        "/mithril/history/00042.tar.zst")) {
      return in.readAllBytes();
    }
  }

  private static String template(HttpServer server) {
    return "http://127.0.0.1:"
        + server.getAddress().getPort()
        + "/immutable/{immutable_file_number}.tar.zst";
  }

  @Test
  void zd94_aStalledBodyFailsAsANetworkClassTimeout() throws Exception {
    CountDownLatch stallReleased = new CountDownLatch(1);
    byte[] fixture = fixtureBytes();
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/immutable/00042.tar.zst",
        exchange -> {
          // a valid zstd prefix, then silence: the body never completes
          byte[] prefix = Arrays.copyOf(fixture, fixture.length - 4);
          exchange.sendResponseHeaders(200, fixture.length);
          OutputStream os = exchange.getResponseBody();
          os.write(prefix);
          os.flush();
          try {
            // The stall. Released by the test's finally: HttpServer.stop joins the dispatcher
            // thread that runs this handler, so a fixed sleep held every stall test for 60 s.
            stallReleased.await(60, TimeUnit.SECONDS);
          } catch (InterruptedException ignored) {
            // server stopping
          }
        });
    server.start();
    try (MithrilCdnClient client =
        new MithrilCdnClient(
            template(server),
            MithrilArchive.ExtractLimits.defaults(),
            Duration.ofMillis(1),
            Duration.ofMillis(400))) {
      IOException e =
          assertTimeoutPreemptively(
              Duration.ofSeconds(20),
              () -> assertThrows(IOException.class, () -> client.fetch(42)));
      assertTrue(e instanceof HttpTimeoutException, e.toString());
      assertTrue(RetryingChunkSource.isNetworkClass(e), "the retry layer retries a stall");
    } finally {
      stallReleased.countDown();
      server.stop(0);
    }
  }

  @Test
  void zd94_aPromptBodyStillSucceeds() throws Exception {
    byte[] fixture = fixtureBytes();
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/immutable/00042.tar.zst",
        exchange -> {
          exchange.sendResponseHeaders(200, fixture.length);
          try (var os = exchange.getResponseBody()) {
            os.write(fixture);
          }
        });
    server.start();
    try (MithrilCdnClient client =
        new MithrilCdnClient(
            template(server),
            MithrilArchive.ExtractLimits.defaults(),
            Duration.ofMillis(1),
            Duration.ofMillis(400))) {
      assertEquals(17, client.fetch(42).chunk().length);
    } finally {
      server.stop(0);
    }
  }

  @Test
  void zd95_aTooManyRequestsAnswerIsRetriedAndA404IsNot() throws Exception {
    byte[] fixture = fixtureBytes();
    AtomicInteger hits = new AtomicInteger();
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/immutable/00042.tar.zst",
        exchange -> {
          if (hits.incrementAndGet() == 1) {
            exchange.sendResponseHeaders(429, -1);
            exchange.close();
            return;
          }
          exchange.sendResponseHeaders(200, fixture.length);
          try (var os = exchange.getResponseBody()) {
            os.write(fixture);
          }
        });
    server.start();
    try (MithrilCdnClient client =
        new MithrilCdnClient(
            template(server), MithrilArchive.ExtractLimits.defaults(), Duration.ofMillis(1))) {
      client.fetch(42);
      assertEquals(2, hits.get(), "429 was retried");
    } finally {
      server.stop(0);
    }
    assertTrue(RetryingChunkSource.isNetworkClass(new IOException("chunk 1 (u) -> HTTP 429")));
    assertTrue(RetryingChunkSource.isNetworkClass(new IOException("chunk 1 (u) -> HTTP 408")));
    assertFalse(RetryingChunkSource.isNetworkClass(new IOException("chunk 1 (u) -> HTTP 404")));
    assertFalse(RetryingChunkSource.isNetworkClass(new IOException("chunk 1 (u) -> HTTP 4290")));
  }

  // ---- ZD96: the digests download is bounded ---------------------------------------------

  @Test
  void zd96_anOversizedDigestsBodyIsRefusedAndASmallOneIsReturned() throws Exception {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/small",
        exchange -> {
          byte[] b = "{}".getBytes(StandardCharsets.US_ASCII);
          exchange.sendResponseHeaders(200, b.length);
          try (var os = exchange.getResponseBody()) {
            os.write(b);
          }
        });
    server.createContext(
        "/big",
        exchange -> {
          exchange.sendResponseHeaders(200, 0); // chunked
          try (var os = exchange.getResponseBody()) {
            byte[] zeros = new byte[1 << 20];
            for (int i = 0; i < 70; i++) { // 70 MiB > the 64 MiB cap
              os.write(zeros);
            }
          } catch (IOException clientClosed) {
            // the client stopped reading at the cap: exactly the point of the fix
          }
        });
    server.start();
    try {
      String base = "http://127.0.0.1:" + server.getAddress().getPort();
      assertEquals(2, MithrilHistoryBackfillMain.fetchDigests(base + "/small").length);
      IOException e =
          assertThrows(
              IOException.class, () -> MithrilHistoryBackfillMain.fetchDigests(base + "/big"));
      assertTrue(e.getMessage().contains("exceeds"), e.getMessage());
    } finally {
      server.stop(0);
    }
  }

  @Test
  void zd96_anEndlessDigestsBodyIsRefusedAtTheCapNotBuffered() throws Exception {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/endless",
        exchange -> {
          exchange.sendResponseHeaders(200, 0); // chunked, never ends
          try (var os = exchange.getResponseBody()) {
            byte[] zeros = new byte[1 << 20];
            while (true) {
              os.write(zeros);
            }
          } catch (IOException clientClosed) {
            // the client stopped reading at the cap
          }
        });
    server.start();
    try {
      String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/endless";
      // The pre-fix readAllBytes never returns (until OOM); the cap makes it fail fast.
      IOException e =
          assertTimeoutPreemptively(
              Duration.ofSeconds(60),
              () ->
                  assertThrows(
                      IOException.class,
                      () -> MithrilHistoryBackfillMain.fetchDigests(url)));
      assertTrue(e.getMessage().contains("exceeds"), e.getMessage());
    } finally {
      server.stop(0);
    }
  }

  @Test
  void zd94_aStalledDigestsBodyFailsAsATimeout() throws Exception {
    CountDownLatch stallReleased = new CountDownLatch(1);
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/stall",
        exchange -> {
          exchange.sendResponseHeaders(200, 1000);
          OutputStream os = exchange.getResponseBody();
          os.write(new byte[10]);
          os.flush();
          try {
            // The stall. Released by the test's finally: HttpServer.stop joins the dispatcher
            // thread that runs this handler, so a fixed sleep held every stall test for 60 s.
            stallReleased.await(60, TimeUnit.SECONDS);
          } catch (InterruptedException ignored) {
            // server stopping
          }
        });
    server.start();
    try {
      String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/stall";
      IOException e =
          assertTimeoutPreemptively(
              Duration.ofSeconds(20),
              () ->
                  assertThrows(
                      IOException.class,
                      () -> MithrilHistoryBackfillMain.fetchDigests(url, Duration.ofMillis(400))));
      assertTrue(e instanceof HttpTimeoutException, e.toString());
    } finally {
      stallReleased.countDown();
      server.stop(0);
    }
  }

  // ---- ZD205: identifiers are ASCII whatever the default locale --------------------------

  @Test
  void zd205_chunkNamesAreAsciiUnderANonLatinDefaultLocale() {
    Locale saved = Locale.getDefault(Locale.Category.FORMAT);
    try {
      Locale.setDefault(Locale.Category.FORMAT, Locale.forLanguageTag("ar-SA-u-nu-arab"));
      assumeTrue(
          !String.format("%d", 5).equals("5"), "this JVM does not render non-ASCII digits here");
      assertEquals(
          "http://h/00042.tar.zst",
          MithrilCdnClient.urlFor("http://h/{immutable_file_number}.tar.zst", 42));
      assertEquals("00042.chunk", MithrilImmutableDigester.fileName(42, "chunk"));
      assertEquals("00042.chunk", StreamedChunkWindow.spoolName(42));
    } finally {
      Locale.setDefault(Locale.Category.FORMAT, saved);
    }
  }

  // ---- ZD206: a span reaching Long.MAX_VALUE starts its workers --------------------------

  @Test
  void zd206_aSpanToLongMaxStillStartsFetchWorkers() {
    ImmutableFileReconstructor.Trio trio =
        new ImmutableFileReconstructor.Trio(new byte[1], new byte[1], new byte[1]);
    try (PrefetchingChunkSource p =
        new PrefetchingChunkSource(n -> trio, 2, 4, 1 << 20, Long.MAX_VALUE)) {
      var got = assertTimeoutPreemptively(Duration.ofSeconds(20), () -> p.fetch(0));
      assertEquals(1, got.chunk().length);
    }
  }

  // ---- ZD207: the retry window starts at the first failure -------------------------------

  @Test
  void zd207_aSlowFirstFailureStillGetsItsRetries() throws Exception {
    long[] now = {0};
    AtomicInteger calls = new AtomicInteger();
    ImmutableFileReconstructor.Trio ok =
        new ImmutableFileReconstructor.Trio(new byte[1], new byte[2], new byte[3]);
    ImmutableChunkSource slowThenOk =
        chunk -> {
          if (calls.incrementAndGet() == 1) {
            now[0] += Duration.ofMinutes(45).toNanos(); // a long download that then resets
            throw new java.net.SocketException("Connection reset");
          }
          return ok;
        };
    var retrying =
        new RetryingChunkSource(
            slowThenOk,
            Duration.ofMinutes(30),
            Duration.ofSeconds(5),
            Duration.ofSeconds(60),
            w -> {},
            d -> now[0] += d.toNanos(),
            () -> now[0]);
    assertEquals(ok, retrying.fetch(1));
    assertEquals(2, calls.get());
    assertNotEquals(0, now[0]);
  }

  @Test
  void zd207_theWindowStillEndsWhenFailuresPersist() {
    long[] now = {0};
    ImmutableChunkSource failing =
        chunk -> {
          throw new java.net.SocketException("Connection reset");
        };
    var retrying =
        new RetryingChunkSource(
            failing,
            Duration.ofMinutes(1),
            Duration.ofSeconds(5),
            Duration.ofSeconds(60),
            w -> {},
            d -> now[0] += d.toNanos(),
            () -> now[0]);
    assertThrows(java.net.SocketException.class, () -> retrying.fetch(1));
    assertTrue(now[0] >= Duration.ofMinutes(1).toNanos());
  }
}
