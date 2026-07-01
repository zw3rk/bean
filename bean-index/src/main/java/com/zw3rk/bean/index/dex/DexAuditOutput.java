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
package com.zw3rk.bean.index.dex;

import com.zw3rk.bean.index.http.Json;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.function.Consumer;
import java.util.function.Function;

/** Atomic JSON artifact writer for long-running read-only DEX audit CLIs. */
final class DexAuditOutput {

  private DexAuditOutput() {}

  static long progressEvery(String raw, long defaultValue) {
    if (raw == null || raw.isBlank()) {
      return defaultValue;
    }
    try {
      long parsed = Long.parseLong(raw);
      if (parsed < 0) {
        throw new IllegalArgumentException("--progress-every must be >= 0");
      }
      return parsed;
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("--progress-every must be an integer", e);
    }
  }

  static void writeRunning(Path out, String auditName) throws IOException {
    if (out != null) {
      writeLine(
          out,
          Json.obj()
              .str("status", "running")
              .str("audit", auditName)
              .str("started_at", Instant.now().toString())
              .build());
    }
  }

  static <T> Consumer<T> summaryWriter(Path out, Function<T, String> json) {
    if (out == null) {
      return ignored -> {};
    }
    return summary -> writeLineUnchecked(out, json.apply(summary));
  }

  static void writeLineUnchecked(Path out, String json) {
    try {
      writeLine(out, json);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  static void writeLine(Path out, String json) throws IOException {
    Path absolute = out.toAbsolutePath();
    Path parent = absolute.getParent();
    if (parent != null) {
      Files.createDirectories(parent);
    }
    Path tmp =
        parent == null
            ? Files.createTempFile(absolute.getFileName().toString(), ".tmp")
            : Files.createTempFile(parent, absolute.getFileName().toString() + ".", ".tmp");
    try {
      Files.writeString(tmp, json + System.lineSeparator(), StandardCharsets.UTF_8);
      try {
        Files.move(
            tmp,
            absolute,
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE);
      } catch (AtomicMoveNotSupportedException e) {
        Files.move(tmp, absolute, StandardCopyOption.REPLACE_EXISTING);
      }
    } finally {
      Files.deleteIfExists(tmp);
    }
  }
}
