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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.mithril.MithrilArchive.ExtractLimits;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * <b>STO2-2</b> companion: pins the 256 MiB CDN default entry cap and the size-before-read check in
 * {@code MithrilCdnClient.readBySuffix} directly. Needs the fixed API, so unlike {@link
 * Regression_sto2_2_mithril_cdn_client_entry_cap} this file only compiles post-fix.
 */
final class Regression_sto2_2_mithril_cdn_client_read_cap {

  @Test
  void defaultPerEntryBudgetIsCappedAt256MiB() {
    ExtractLimits defaults = ExtractLimits.defaults();
    ExtractLimits capped = MithrilCdnClient.cdnDefaults();
    assertEquals(
        MithrilCdnClient.CDN_MAX_ENTRY_BYTES,
        capped.maxEntryBytes(),
        "the CDN default per-entry budget must be 256 MiB");
    assertTrue(
        capped.maxEntryBytes() <= 256L * 1024 * 1024, "the CDN default must stay byte[]-sized");
    assertEquals(defaults.maxTotalBytes(), capped.maxTotalBytes(), "only the entry cap changes");
    assertEquals(defaults.maxEntries(), capped.maxEntries(), "only the entry cap changes");
    assertEquals(defaults.maxRatio(), capped.maxRatio(), "only the entry cap changes");
    assertEquals(
        defaults.ratioFloorBytes(), capped.ratioFloorBytes(), "only the entry cap changes");
  }

  @Test
  void readBySuffixRefusesAnOversizedFileBeforeReading(@TempDir Path dir) throws IOException {
    ExtractLimits limits = new ExtractLimits(1L << 40, 16, 1_000_000, 100, Long.MAX_VALUE);
    MithrilCdnClient client =
        new MithrilCdnClient("https://cdn.example.invalid/{immutable_file_number}.tar.zst", limits);
    Files.write(dir.resolve("big.chunk"), new byte[17]);
    IOException e =
        assertThrows(
            IOException.class,
            () -> client.readBySuffix(dir, List.of("big.chunk"), ".chunk"),
            "a file over the per-entry budget must be refused before readAllBytes");
    assertTrue(e.getMessage().contains("per-entry budget"), e.getMessage());
  }

  @Test
  void readBySuffixStillReadsAFileWithinBudget(@TempDir Path dir) throws IOException {
    ExtractLimits limits = new ExtractLimits(1L << 40, 16, 1_000_000, 100, Long.MAX_VALUE);
    MithrilCdnClient client =
        new MithrilCdnClient("https://cdn.example.invalid/{immutable_file_number}.tar.zst", limits);
    Files.write(dir.resolve("ok.chunk"), "0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
    assertArrayEquals(
        "0123456789abcdef".getBytes(StandardCharsets.US_ASCII),
        client.readBySuffix(dir, List.of("ok.chunk"), ".chunk"));
  }
}
