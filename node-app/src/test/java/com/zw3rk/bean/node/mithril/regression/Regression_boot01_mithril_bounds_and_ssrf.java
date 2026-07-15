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
package com.zw3rk.bean.node.mithril.regression;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.mithril.MithrilArchive;
import com.zw3rk.bean.node.mithril.MithrilArchive.ExtractLimits;
import com.zw3rk.bean.node.mithril.MithrilFetchPolicy;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for BOOT-01 (C6, 2026-07-15 code-security review): the in-node Mithril bootstrap must
 * bound the resources a hostile archive can consume during extraction (zip/decompression bomb) and
 * must apply an outbound-fetch policy to the aggregator-supplied archive URI (SSRF: no
 * loopback/private/link-local resolved addresses, HTTPS-only).
 *
 * <p>Verification runs <i>after</i> extraction, so an unbounded extractor exhausts disk/heap before
 * the fail-closed check ever runs; likewise an unvalidated preferred-URI lets a malicious
 * aggregator point the node at an internal address. These tests pin the guards.
 */
final class Regression_boot01_mithril_bounds_and_ssrf {

  // --- helpers ----------------------------------------------------------------------------------

  /** Build a {@code .tar.zst} from ordered name→bytes entries (real commons-compress + zstd). */
  private static byte[] tarZst(Map<String, byte[]> files) throws IOException {
    var bos = new ByteArrayOutputStream();
    try (var zstd = new ZstdCompressorOutputStream(bos);
        var tar = new TarArchiveOutputStream(zstd)) {
      for (var e : files.entrySet()) {
        byte[] data = e.getValue();
        TarArchiveEntry entry = new TarArchiveEntry(e.getKey());
        entry.setSize(data.length);
        tar.putArchiveEntry(entry);
        tar.write(data);
        tar.closeArchiveEntry();
      }
    }
    return bos.toByteArray();
  }

  private static byte[] zeros(int n) {
    return new byte[n]; // highly compressible — a small archive that decompresses large
  }

  // --- extractor budgets
  // --------------------------------------------------------------------------

  @Test
  void rejectsArchiveExceedingTotalDecompressedCap(@TempDir Path dir) throws IOException {
    var files = new LinkedHashMap<String, byte[]>();
    files.put("a", zeros(64 * 1024));
    files.put("b", zeros(64 * 1024));
    byte[] archive = tarZst(files);
    // total cap below the combined 128 KiB; per-entry + ratio generous so TOTAL is what trips.
    ExtractLimits limits = new ExtractLimits(96 * 1024, 1 << 30, 10_000, 100_000, 1 << 30);
    assertThrows(
        IOException.class,
        () -> MithrilArchive.extractTarZst(new ByteArrayInputStream(archive), dir, limits),
        "archive exceeding the total-decompressed cap must be rejected");
  }

  @Test
  void rejectsArchiveExceedingEntryCount(@TempDir Path dir) throws IOException {
    var files = new LinkedHashMap<String, byte[]>();
    for (int i = 0; i < 50; i++) {
      files.put("f" + i, "x".getBytes(UTF_8));
    }
    byte[] archive = tarZst(files);
    ExtractLimits limits = new ExtractLimits(1 << 30, 1 << 30, 10, 100_000, 1 << 30);
    assertThrows(
        IOException.class,
        () -> MithrilArchive.extractTarZst(new ByteArrayInputStream(archive), dir, limits),
        "archive exceeding the entry-count cap must be rejected");
  }

  @Test
  void rejectsSingleEntryExceedingPerEntryCap(@TempDir Path dir) throws IOException {
    byte[] archive = tarZst(Map.of("big", zeros(256 * 1024)));
    ExtractLimits limits = new ExtractLimits(1 << 30, 64 * 1024, 10_000, 100_000, 1 << 30);
    assertThrows(
        IOException.class,
        () -> MithrilArchive.extractTarZst(new ByteArrayInputStream(archive), dir, limits),
        "an entry exceeding the per-entry cap must be rejected");
  }

  @Test
  void rejectsHighCompressionRatioBomb(@TempDir Path dir) throws IOException {
    // 4 MiB of zeros compresses to a few KiB — ratio far above 4×.
    byte[] archive = tarZst(Map.of("bomb", zeros(4 * 1024 * 1024)));
    // generous byte/entry/count budgets; a low ratio cap with a small floor is what trips.
    ExtractLimits limits = new ExtractLimits(1L << 40, 1L << 40, 1_000_000, 4, 4096);
    assertThrows(
        IOException.class,
        () -> MithrilArchive.extractTarZst(new ByteArrayInputStream(archive), dir, limits),
        "a high compression-ratio bomb must be rejected before exhausting resources");
  }

  @Test
  void rejectsSingleTarZstExceedingPerEntryCap() throws IOException {
    byte[] archive = tarZst(Map.of("digests.json", zeros(256 * 1024)));
    ExtractLimits limits = new ExtractLimits(1 << 30, 64 * 1024, 10_000, 100_000, 1 << 30);
    assertThrows(
        IOException.class,
        () -> MithrilArchive.extractSingleTarZst(new ByteArrayInputStream(archive), limits),
        "the single-file extractor must bound the entry size (no unbounded readAllBytes)");
  }

  @Test
  void normalArchiveStillExtractsUnderBudgets(@TempDir Path dir) throws IOException {
    byte[] archive =
        tarZst(
            new LinkedHashMap<>(
                Map.of(
                    "ledger/123/state", "the-ledger-state".getBytes(UTF_8),
                    "ledger/123/tables/tvar", "the-utxo".getBytes(UTF_8))));
    List<String> written = MithrilArchive.extractTarZst(new ByteArrayInputStream(archive), dir);
    assertEquals(2, written.size());
    assertEquals("the-ledger-state", Files.readString(dir.resolve("ledger/123/state")));
    assertEquals("the-utxo", Files.readString(dir.resolve("ledger/123/tables/tvar")));
  }

  @Test
  void normalSingleTarZstStillExtractsUnderDefaults() throws IOException {
    byte[] archive = tarZst(Map.of("digests.json", "{\"digests\":{}}".getBytes(UTF_8)));
    byte[] out = MithrilArchive.extractSingleTarZst(new ByteArrayInputStream(archive));
    assertEquals("{\"digests\":{}}", new String(out, UTF_8));
  }

  // --- outbound-fetch policy (SSRF)
  // ---------------------------------------------------------------

  @Test
  void rejectsNonHttpsUri() {
    assertThrows(
        IOException.class,
        () -> MithrilFetchPolicy.checkUri(URI.create("http://aggregator.example/artifact")),
        "a non-HTTPS URI must be rejected");
  }

  @Test
  void rejectsLoopbackLinkLocalAndPrivateLiterals() {
    for (String host :
        List.of("127.0.0.1", "[::1]", "169.254.169.254", "10.0.0.1", "192.168.1.1", "172.16.0.1")) {
      assertThrows(
          IOException.class,
          () -> MithrilFetchPolicy.checkUri(URI.create("https://" + host + "/object.tar.zst")),
          "a URI resolving to " + host + " (loopback/link-local/private) must be rejected");
    }
  }

  @Test
  void rejectsDnsRebindingToPrivateAddress() {
    // Public-looking host whose DNS resolves to a private address — the SSRF rebinding case.
    MithrilFetchPolicy.HostResolver rebind =
        host -> new InetAddress[] {InetAddress.getByName("169.254.169.254")};
    assertThrows(
        IOException.class,
        () -> MithrilFetchPolicy.checkUri(URI.create("https://cdn.example/object"), rebind),
        "a host resolving to a private/link-local address must be rejected");
  }

  @Test
  void acceptsLegitimatePublicAggregatorHost() {
    MithrilFetchPolicy.HostResolver publicResolver =
        host -> new InetAddress[] {InetAddress.getByName("8.8.8.8")};
    assertDoesNotThrow(
        () ->
            MithrilFetchPolicy.checkUri(
                URI.create("https://aggregator.pre-release-preview.api.mithril.network/aggregator"),
                publicResolver),
        "a legitimate HTTPS aggregator host resolving to a public address must be accepted");
  }

  @Test
  void rejectsUriWithoutHost() {
    assertThrows(
        IOException.class,
        () -> MithrilFetchPolicy.checkUri(URI.create("https:///no-host")),
        "a URI without a host must be rejected");
    assertTrue(true);
  }
}
