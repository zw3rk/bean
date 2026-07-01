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
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;

/** CLI wrapper for {@link SplashSpectrumConsumedOrderAudit}. */
public final class SplashSpectrumConsumedOrderAuditMain {

  private SplashSpectrumConsumedOrderAuditMain() {}

  public static void main(String[] args) throws Exception {
    Map<String, String> opts = parse(args);
    Path indexDir = optionalPath(opts.get("--off-heap-index"));
    Path out = optionalPath(opts.get("--out"));
    if (indexDir == null) {
      throw new IllegalArgumentException(
          "usage: --off-heap-index=<dir> [--out=<file>] [--progress-every=<n>]"
              + " [--max-credential-matches=<n>] [--stop-after-requirements]"
              + " [--require-spent-order] [--require-consumed-tx]"
              + " [--require-before-pool-context] [--require-after-pool-context]");
    }
    long progressEvery = DexAuditOutput.progressEvery(opts.get("--progress-every"), 10_000);
    long maxCredentialMatches =
        nonNegativeLong(opts.get("--max-credential-matches"), "--max-credential-matches");
    SplashSpectrumConsumedOrderAudit.ScanOptions scanOptions =
        new SplashSpectrumConsumedOrderAudit.ScanOptions(
            maxCredentialMatches, opts.containsKey("--stop-after-requirements"));
    DexAuditOutput.writeRunning(out, "splash-spectrum-consumed-order");
    Consumer<SplashSpectrumConsumedOrderAudit.Summary> progress =
        DexAuditOutput.summaryWriter(out, SplashSpectrumConsumedOrderAudit.Summary::toJson);
    try (OffHeapIndex index = OffHeapIndex.openExisting(indexDir)) {
      SplashSpectrumConsumedOrderAudit.Summary summary =
          SplashSpectrumConsumedOrderAudit.scan(index, progress, progressEvery, scanOptions);
      String json = summary.toJson();
      System.out.println(json);
      if (out != null) {
        DexAuditOutput.writeLine(out, json);
      }
      if (opts.containsKey("--require-spent-order")
          && !SplashSpectrumConsumedOrderAudit.hasSpentOrder(summary)) {
        throw new IllegalStateException("no Splash/Spectrum spent order candidate found");
      }
      if (opts.containsKey("--require-consumed-tx")
          && !SplashSpectrumConsumedOrderAudit.hasConsumedTransaction(summary)) {
        throw new IllegalStateException("no Splash/Spectrum consumed transaction found");
      }
      if (opts.containsKey("--require-before-pool-context")
          && !SplashSpectrumConsumedOrderAudit.hasBeforePoolContext(summary)) {
        throw new IllegalStateException("no Splash/Spectrum before-pool context found");
      }
      if (opts.containsKey("--require-after-pool-context")
          && !SplashSpectrumConsumedOrderAudit.hasAfterPoolContext(summary)) {
        throw new IllegalStateException("no Splash/Spectrum after-pool context found");
      }
      if (opts.containsKey("--require-before-pool-context")
          && opts.containsKey("--require-after-pool-context")
          && !SplashSpectrumConsumedOrderAudit.hasBeforeAndAfterPoolContext(summary)) {
        throw new IllegalStateException(
            "no Splash/Spectrum consumed transaction has both before and after pool context");
      }
    }
  }

  private static Map<String, String> parse(String[] args) {
    Map<String, String> out = new LinkedHashMap<>();
    for (String arg : args) {
      if ((arg.startsWith("--off-heap-index=")
              || arg.startsWith("--out=")
              || arg.startsWith("--progress-every=")
              || arg.startsWith("--max-credential-matches="))
          && arg.contains("=")) {
        int eq = arg.indexOf('=');
        out.put(arg.substring(0, eq), arg.substring(eq + 1));
      } else if ("--stop-after-requirements".equals(arg)
          || "--require-spent-order".equals(arg)
          || "--require-consumed-tx".equals(arg)
          || "--require-before-pool-context".equals(arg)
          || "--require-after-pool-context".equals(arg)) {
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

  private static long nonNegativeLong(String raw, String name) {
    if (raw == null || raw.isBlank()) {
      return 0;
    }
    try {
      long value = Long.parseLong(raw.trim());
      if (value < 0) {
        throw new IllegalArgumentException(name + " must be non-negative");
      }
      return value;
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException(name + " must be an integer", e);
    }
  }
}
