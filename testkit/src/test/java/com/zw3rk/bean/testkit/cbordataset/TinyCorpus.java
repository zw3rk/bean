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

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A tiny hand-built corpus in the dataset's layout, for the harness's own tests. Nothing here is
 * dataset content: the samples are a few bytes chosen by the test.
 */
final class TinyCorpus {

  static final String PIN = "0123456789abcdef0123456789abcdef01234567";

  private final Path root;
  private final String era;
  private final Map<String, int[]> counts = new LinkedHashMap<>(); // rule -> {valid, zap0, zap1+}
  private int serial;

  TinyCorpus(Path tmp, String era) {
    this.root = tmp.resolve("cache");
    this.era = era;
  }

  private static byte[] hex(String s) {
    return HexFormat.of().parseHex(s.replace(" ", ""));
  }

  /** A valid sample: its input and the reference's {@code .expected.cbor}. */
  TinyCorpus valid(String rule, String inputHex, String expectedHex) {
    write(rule, "valid", inputHex, expectedHex);
    counts.computeIfAbsent(rule, k -> new int[3])[0]++;
    return this;
  }

  /** A sample the reference rejects at severity {@code severity}. */
  TinyCorpus zap(String rule, int severity, String inputHex) {
    write(rule, "invalid-zap-" + severity, inputHex, null);
    counts.computeIfAbsent(rule, k -> new int[3])[severity == 0 ? 1 : 2]++;
    return this;
  }

  private void write(String rule, String category, String inputHex, String expectedHex) {
    try {
      Path dir = root.resolve("dataset").resolve(era).resolve(rule).resolve(category);
      Files.createDirectories(dir);
      String name = String.format("%05d-%016x", ++serial, serial);
      Files.write(dir.resolve(name + ".input.cbor"), hex(inputHex));
      if (expectedHex != null) {
        Files.write(dir.resolve(name + ".expected.cbor"), hex(expectedHex));
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Write the reference report, the vectors, the marker and the pin; returns {@code this}. */
  TinyCorpus finish() {
    try {
      StringBuilder rules = new StringBuilder();
      for (Map.Entry<String, int[]> e : counts.entrySet()) {
        int[] c = e.getValue();
        if (rules.length() > 0) {
          rules.append(',');
        }
        rules.append(
            String.format(
                "\"%s\":{\"generated_total\":%d,\"generated_decoded_reencoded_expected\":%d,"
                    + "\"generated_decoded_reencoded_actual\":%d,\"generated_must_be_rejected_expected\":%d,"
                    + "\"generated_must_be_rejected_actual\":%d,\"zap_must_be_rejected_expected\":%d,"
                    + "\"zap_must_be_rejected_actual\":%d}",
                e.getKey(), c[0] + c[1], c[0], c[0], c[1], c[1], c[2], c[2]));
      }
      Path rep = root.resolve("dataset/reports").resolve(era);
      Files.createDirectories(rep);
      Files.writeString(
          rep.resolve("latest.json"),
          "{\"corpus\":\""
              + era
              + "-1-1\",\"protocol_version\":\"11.0\",\"successful\":true,"
              + "\"totals\":{},\"rules\":{"
              + rules
              + "},\"failures\":[]}");
      vectors("9f 01 ff", "81 01");
      vectors("01", "01");
      Files.writeString(root.resolve(".verified-commit"), PIN + "\n");
      Files.writeString(root.resolveSibling("pin"), PIN + "\n");
      return this;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Add one normalisation vector pair (a second call under the same index overwrites). */
  TinyCorpus vectors(String in, String out) {
    try {
      Path dir = root.resolve("normalization-vectors");
      Files.createDirectories(dir);
      String n = String.format("%04d", ++serial);
      Files.write(dir.resolve(n + ".in.cbor"), hex(in));
      Files.write(dir.resolve(n + ".out.cbor"), hex(out));
      return this;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  Path root() {
    return root;
  }

  Path acknowledged() {
    return root.resolveSibling("acknowledged");
  }

  Path reports() {
    return root.resolveSibling("reports");
  }

  DatasetConfig config(Duration timeout) {
    return new DatasetConfig(
        root, root.resolveSibling("pin"), acknowledged(), reports(), timeout, false);
  }
}
