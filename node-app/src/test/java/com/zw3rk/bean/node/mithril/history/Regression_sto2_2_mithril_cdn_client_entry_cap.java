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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import com.zw3rk.bean.node.mithril.ImmutableFileReconstructor;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Random;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorOutputStream;
import org.junit.jupiter.api.Test;

/**
 * <b>STO2-2</b>: {@code MithrilCdnClient(String)} used the 16 GiB generic {@code maxEntryBytes}
 * default and then called {@code Files.readAllBytes}, which cannot allocate a {@code byte[]} past
 * ~2 GiB and dies with {@code OutOfMemoryError} instead of a clean {@code IOException}. A 257 MiB
 * chunk entry must now be refused with the 256 MiB per-entry budget while a tiny legitimate trio
 * still fetches. (Budgets are spelled as literals here so this test also compiles pre-fix.)
 */
final class Regression_sto2_2_mithril_cdn_client_entry_cap {

  @Test
  void defaultClientRefusesAnEntryOver256MiB() throws Exception {
    // A 257 MiB .chunk: under the old 16 GiB default the fetch succeeds (the bytes even fit in
    // a byte[]), under the 256 MiB CDN cap extraction must refuse with the per-entry budget.
    byte[] archive = hugeChunkArchive();
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/immutable/00042.tar.zst",
        exchange -> {
          exchange.sendResponseHeaders(200, archive.length);
          try (var os = exchange.getResponseBody()) {
            os.write(archive);
          }
        });
    server.start();
    try {
      String template =
          "http://127.0.0.1:"
              + server.getAddress().getPort()
              + "/immutable/{immutable_file_number}.tar.zst";
      MithrilCdnClient client = new MithrilCdnClient(template);
      IOException e =
          assertThrows(
              IOException.class,
              () -> client.fetch(42),
              "an entry over the 256 MiB CDN cap must fail cleanly, not OOM");
      assertTrue(e.getMessage().contains("per-entry budget"), e.getMessage());
    } finally {
      server.stop(0);
    }
  }

  @Test
  void defaultClientStillFetchesATinyTrio() throws Exception {
    byte[] fixture;
    try (InputStream in =
        MithrilCdnClientTest.class.getResourceAsStream("/mithril/history/00042.tar.zst")) {
      fixture = in.readAllBytes();
    }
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
    try {
      String template =
          "http://127.0.0.1:"
              + server.getAddress().getPort()
              + "/immutable/{immutable_file_number}.tar.zst";
      MithrilCdnClient client = new MithrilCdnClient(template);
      ImmutableFileReconstructor.Trio trio = client.fetch(42);
      assertArrayEquals("hello-chunk-bytes".getBytes(StandardCharsets.US_ASCII), trio.chunk());
      assertArrayEquals("hello-primary-bytes".getBytes(StandardCharsets.US_ASCII), trio.primary());
      assertArrayEquals(
          "hello-secondary-bytes".getBytes(StandardCharsets.US_ASCII), trio.secondary());
    } finally {
      server.stop(0);
    }
  }

  /**
   * A tar.zst holding one {@code 00042.chunk} of 257 MiB that compresses ~20x (every 20th byte
   * random, the rest zeros). The modest ratio keeps the pre-existing 100x decompression-ratio guard
   * silent, so only the 256 MiB per-entry cap can refuse it.
   */
  private static byte[] hugeChunkArchive() throws IOException {
    long size = 256L * 1024 * 1024 + 1024L * 1024;
    var bos = new ByteArrayOutputStream();
    Random rng = new Random(0x5EED1234L);
    byte[] block = new byte[1024 * 1024];
    try (var zstd = new ZstdCompressorOutputStream(bos);
        var tar = new TarArchiveOutputStream(zstd)) {
      TarArchiveEntry entry = new TarArchiveEntry("00042.chunk");
      entry.setSize(size);
      tar.putArchiveEntry(entry);
      long remaining = size;
      while (remaining > 0) {
        int n = (int) Math.min(block.length, remaining);
        Arrays.fill(block, 0, n, (byte) 0);
        for (int i = 0; i < n; i += 20) {
          block[i] = (byte) rng.nextInt();
        }
        tar.write(block, 0, n);
        remaining -= n;
      }
      tar.closeArchiveEntry();
    }
    return bos.toByteArray();
  }
}
