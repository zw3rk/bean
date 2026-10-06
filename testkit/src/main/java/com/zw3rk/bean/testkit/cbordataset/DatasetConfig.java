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
package com.zw3rk.bean.testkit.cbordataset;

import java.nio.file.Path;
import java.time.Duration;

/**
 * Where the fetched corpus, the pin, the acknowledged-divergence files and the reports live, and
 * how long one sample may run. The Gradle {@code cborDatasetTest} tasks set the system properties;
 * tests build one directly.
 *
 * @param root the cache holding the fetched corpus ({@code dataset/}, {@code
 *     normalization-vectors/} and the {@code .verified-commit} marker the fetch target writes)
 * @param pinFile the file holding the full pinned commit id
 * @param acknowledgedDir {@code conformance/cbor-dataset/acknowledged}
 * @param reportDir where {@code <era>.json} is written
 * @param sampleTimeout the per-sample wall-clock bound beyond which the outcome is HANG
 * @param writeBaseline rewrite the acknowledged files from this run instead of comparing
 */
public record DatasetConfig(
    Path root,
    Path pinFile,
    Path acknowledgedDir,
    Path reportDir,
    Duration sampleTimeout,
    boolean writeBaseline) {

  /** Default per-sample bound; the machine can be heavily loaded, so it is generous. */
  public static final long DEFAULT_TIMEOUT_MILLIS = 20_000;

  /** Read the {@code cbor.dataset.*} system properties the Gradle task forwards. */
  public static DatasetConfig fromSystemProperties() {
    return new DatasetConfig(
        Path.of(required("cbor.dataset.root")),
        Path.of(required("cbor.dataset.pin")),
        Path.of(required("cbor.dataset.acknowledged")),
        Path.of(required("cbor.dataset.reports")),
        Duration.ofMillis(Long.getLong("cbor.dataset.timeoutMillis", DEFAULT_TIMEOUT_MILLIS)),
        Boolean.getBoolean("cbor.dataset.writeBaseline"));
  }

  private static String required(String key) {
    String v = System.getProperty(key);
    if (v == null || v.isBlank()) {
      throw new IllegalStateException(
          "system property "
              + key
              + " is not set; run the dataset check through"
              + " `make cbor-dataset-check`, which sets it");
    }
    return v;
  }
}
