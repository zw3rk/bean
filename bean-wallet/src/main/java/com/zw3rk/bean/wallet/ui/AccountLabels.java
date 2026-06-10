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
package com.zw3rk.bean.wallet.ui;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;

/**
 * User-chosen names for derivation accounts. These are UI metadata, not secret and not part of the
 * reactive wallet state, so they live here and persist to a plain properties file (keyed by account
 * index). An unnamed account falls back to {@code "Account N"}.
 */
final class AccountLabels {

  private final Map<Integer, String> labels = new HashMap<>();
  private final Path file;

  AccountLabels(Path file) {
    this.file = file;
    load();
  }

  /** The custom label for an account, or the default {@code "Account N"} (1-based). */
  String label(int accountIndex) {
    return labels.getOrDefault(accountIndex, "Account " + (accountIndex + 1));
  }

  /** Set (or clear, if blank) an account's label and persist. */
  void rename(int accountIndex, String label) {
    if (label == null || label.isBlank()) {
      labels.remove(accountIndex);
    } else {
      labels.put(accountIndex, label.trim());
    }
    save();
  }

  private void load() {
    if (file == null || !Files.isRegularFile(file)) {
      return;
    }
    Properties p = new Properties();
    try (var in = Files.newInputStream(file)) {
      p.load(in);
      for (String key : p.stringPropertyNames()) {
        try {
          labels.put(Integer.parseInt(key), p.getProperty(key));
        } catch (NumberFormatException ignored) {
          // skip a malformed key
        }
      }
    } catch (IOException e) {
      // labels are best-effort metadata — a read failure is not fatal
    }
  }

  private void save() {
    if (file == null) {
      return;
    }
    Properties p = new Properties();
    labels.forEach((k, v) -> p.setProperty(Integer.toString(k), v));
    try {
      if (file.getParent() != null) {
        Files.createDirectories(file.getParent());
      }
      try (var out = Files.newOutputStream(file)) {
        p.store(out, "cardano-bean wallet — account labels");
      }
    } catch (IOException e) {
      throw new UncheckedIOException("could not save account labels", e);
    }
  }
}
