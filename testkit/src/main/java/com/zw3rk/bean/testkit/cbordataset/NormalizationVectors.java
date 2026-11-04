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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

/**
 * Checks the harness's normaliser against the dataset's own {@code normalization-vectors/}, fetched
 * and never vendored (CBD rule 12). Run at the start of every era check: a normaliser that is wrong
 * would make every comparison below it meaningless.
 */
final class NormalizationVectors {

  private NormalizationVectors() {}

  /** Fail unless every {@code <n>.in.cbor} normalises to its {@code <n>.out.cbor}. */
  static void verify(Path dir) {
    if (!Files.isDirectory(dir)) {
      throw new CorpusException(
          "normalization vectors not found at " + dir + "; run `make cbor-dataset-fetch`");
    }
    List<String> problems = new ArrayList<>();
    int pairs = 0;
    int unchanged = 0;
    int changed = 0;
    try (Stream<Path> files = Files.list(dir)) {
      for (Path in :
          (Iterable<Path>)
              files
                      .filter(
                          p -> {
                            String fn = p.getFileName().toString();
                            return fn.endsWith(".in.cbor") || fn.endsWith(".input.cbor");
                          })
                      .sorted()
                  ::iterator) {
        String name = in.getFileName().toString();
        String expectedSuffix = name.endsWith(".input.cbor") ? ".expected.cbor" : ".out.cbor";
        String inputSuffix = name.endsWith(".input.cbor") ? ".input.cbor" : ".in.cbor";
        Path out =
            in.resolveSibling(
                name.substring(0, name.length() - inputSuffix.length()) + expectedSuffix);
        if (!Files.isRegularFile(out)) {
          problems.add(name + ": no " + expectedSuffix + " beside it");
          continue;
        }
        pairs++;
        byte[] input = Files.readAllBytes(in);
        byte[] want = Files.readAllBytes(out);
        if (Arrays.equals(input, want)) {
          unchanged++;
        } else {
          changed++;
        }
        try {
          if (!Arrays.equals(CborNormalizer.normalize(input), want)) {
            problems.add(name + ": normalises to different bytes than its " + expectedSuffix);
          }
        } catch (CborNormalizer.NormalizeException e) {
          problems.add(name + ": " + e.getMessage());
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    if (pairs == 0 || unchanged == 0 || changed == 0) {
      problems.add(
          "the vectors are vacuous: "
              + pairs
              + " pairs, "
              + unchanged
              + " unchanged, "
              + changed
              + " changed (need both kinds)");
    }
    if (!problems.isEmpty()) {
      throw new AssertionError(
          "the normaliser disagrees with the dataset's normalization-vectors:\n  "
              + String.join("\n  ", problems));
    }
  }
}
