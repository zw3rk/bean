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

import com.zw3rk.bean.index.OffHeapIndex;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/** CLI wrapper for {@link SundaeSwapV3PoolAudit}. */
public final class SundaeSwapV3PoolAuditMain {

  private SundaeSwapV3PoolAuditMain() {}

  public static void main(String[] args) throws Exception {
    Map<String, String> opts = parse(args);
    Path indexDir = optionalPath(opts.get("--off-heap-index"));
    Path out = optionalPath(opts.get("--out"));
    if (indexDir == null) {
      throw new IllegalArgumentException(
          "usage: --off-heap-index=<dir> [--out=<file>] [--fail-on-asymmetric-fees]");
    }
    try (OffHeapIndex index = OffHeapIndex.openExisting(indexDir)) {
      SundaeSwapV3PoolAudit.Summary summary = SundaeSwapV3PoolAudit.scan(index);
      String json = summary.toJson();
      System.out.println(json);
      if (out != null) {
        Path parent = out.toAbsolutePath().getParent();
        if (parent != null) {
          Files.createDirectories(parent);
        }
        Files.writeString(out, json + System.lineSeparator(), StandardCharsets.UTF_8);
      }
      if (opts.containsKey("--fail-on-asymmetric-fees") && summary.asymmetricFees() > 0) {
        throw new IllegalStateException(
            SundaeSwapV3PoolAudit.failureAdvice(summary).orElse("asymmetric-fee pools found"));
      }
    }
  }

  private static Map<String, String> parse(String[] args) {
    Map<String, String> out = new LinkedHashMap<>();
    for (String arg : args) {
      if ((arg.startsWith("--off-heap-index=") || arg.startsWith("--out="))
          && arg.contains("=")) {
        int eq = arg.indexOf('=');
        out.put(arg.substring(0, eq), arg.substring(eq + 1));
      } else if ("--fail-on-asymmetric-fees".equals(arg)) {
        out.put(arg, "");
      } else {
        throw new IllegalArgumentException("unknown argument: " + arg);
      }
    }
    return out;
  }

  private static Path optionalPath(String raw) {
    return raw == null || raw.isBlank() ? null : Path.of(raw);
  }
}
