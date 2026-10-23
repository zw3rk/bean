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
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * <b>CON-20</b>: the decompression-ratio guard evaluated {@code total > compressed * maxRatio} in
 * signed 64-bit arithmetic, while {@code maxRatio} arrives via the {@code
 * -Dcardano.bean.mithril.extract.maxRatio} operator override validated only as {@code > 0}. A huge
 * override overflows the product negative, so a legitimate archive is refused (every {@code total}
 * exceeds a negative bound). The guard now saturates: a bound past {@link Long#MAX_VALUE} exceeds
 * every observable total, so the guard stays silent and the absolute caps still apply.
 */
final class Regression_con20_mithril_ratio_guard_overflow {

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

  @Test
  void aHugeOperatorMaxRatioDoesNotRefuseALegitimateArchive(@TempDir Path dir) throws IOException {
    // 1 MiB of zeros: many 64 KiB chunks, so the ratio guard is evaluated with total above the
    // floor and compressed bytes counted — the exact state where the overflowing product fired.
    byte[] archive = tarZst(Map.of("state", new byte[1024 * 1024]));
    ExtractLimits limits = new ExtractLimits(1L << 40, 1L << 40, 1_000_000, Long.MAX_VALUE, 4096);
    var written =
        assertDoesNotThrow(
            () -> MithrilArchive.extractTarZst(new ByteArrayInputStream(archive), dir, limits),
            "a legitimate archive must extract under a huge operator maxRatio (saturating bound)");
    assertEquals(1, written.size());
    assertEquals(1024 * 1024, Files.size(dir.resolve("state")));
  }

  @Test
  void theRatioGuardStillFiresAtTheDefaultRatio(@TempDir Path dir) throws IOException {
    // 4 MiB of zeros compresses to a few KiB — ratio far above the default 100x. (The 64 MiB
    // default floor would not evaluate this small archive at all, so the floor is lowered while
    // the ratio itself stays at the default: what must keep firing is the ratio comparison.)
    byte[] archive = tarZst(Map.of("bomb", new byte[4 * 1024 * 1024]));
    ExtractLimits limits = new ExtractLimits(1L << 40, 1L << 40, 1_000_000, 100, 4096);
    IOException e =
        assertThrows(
            IOException.class,
            () -> MithrilArchive.extractTarZst(new ByteArrayInputStream(archive), dir, limits),
            "a high compression-ratio bomb must still be rejected at the default ratio");
    assertTrue(e.getMessage().contains("decompression ratio"), e.getMessage());
  }

  @Test
  void normalArchiveStillExtractsUnderDefaults(@TempDir Path dir) throws IOException {
    byte[] archive = tarZst(Map.of("ledger/123/state", "the-ledger-state".getBytes(UTF_8)));
    var written =
        assertDoesNotThrow(
            () -> MithrilArchive.extractTarZst(new ByteArrayInputStream(archive), dir));
    assertEquals(1, written.size());
    assertEquals("the-ledger-state", Files.readString(dir.resolve("ledger/123/state")));
  }
}
