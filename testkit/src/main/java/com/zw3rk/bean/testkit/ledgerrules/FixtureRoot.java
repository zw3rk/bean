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
package com.zw3rk.bean.testkit.ledgerrules;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * Where the pinned pragma ledger-rules fixtures live. They are read from the gitignored NDC cache
 * ({@code make ndc-fetch}) and never copied into this repository: the pragma repository carries no
 * licence.
 */
public final class FixtureRoot {

  /** The system property naming the NDC cache directory (set by the {@code ndc*Report} tasks). */
  public static final String CACHE_PROPERTY = "ndc.cache";

  private static final String SUFFIX = "pragma/scenarios/ledger-rules/fixtures";

  private FixtureRoot() {}

  /** The fixture data root under {@code <ndc.cache>/pragma}, which must exist. */
  public static Path fromSystemProperties() {
    String cache = System.getProperty(CACHE_PROPERTY);
    if (cache == null || cache.isBlank()) {
      throw new IllegalStateException(
          "system property " + CACHE_PROPERTY + " is not set; run through the Gradle ndc task");
    }
    return under(Path.of(cache));
  }

  /** The fixture data root under the NDC cache directory {@code cache}, which must exist. */
  public static Path under(Path cache) {
    Path root = cache.resolve(SUFFIX);
    if (!Files.isDirectory(root.resolve("scenarios"))) {
      throw new IllegalStateException(
          "ledger-rules fixtures are absent at " + root + "; run `make ndc-fetch`");
    }
    return root;
  }

  /**
   * The data roots a {@code common/...} reference resolves against, in order. First the pragma
   * fixture root itself; then the pinned Amaru checkout ({@code make ndc-fetch}), which carries
   * the shared protocol-parameter documents the pinned pragma suite references but does not
   * vendor. A caller with its own layout passes its own roots to {@link Refs#resolve}.
   */
  public static List<Path> refRoots(Path root) {
    Path cache = root.toAbsolutePath().normalize();
    for (int i = 0; i < 4 && cache.getParent() != null; i++) {
      cache = cache.getParent();
    }
    Path common =
        cache.resolve("amaru-common/crates/amaru-ledger/tests/data/transaction/common");
    if (Files.isDirectory(common)) {
      return List.of(root, common);
    }
    return List.of(root);
  }

  /** The scenario files under {@code root/scenarios}, sorted by file name. */
  public static List<Path> scenarioFiles(Path root) {
    try (Stream<Path> s = Files.list(root.resolve("scenarios"))) {
      List<Path> out =
          new ArrayList<>(s.filter(p -> p.getFileName().toString().endsWith(".json")).toList());
      out.sort(null);
      return out;
    } catch (IOException e) {
      throw new IllegalStateException("cannot list " + root.resolve("scenarios"), e);
    }
  }

  /** The five-digit fixture id: the first five characters of the file name. */
  public static String idOf(Path file) {
    String n = file.getFileName().toString();
    if (n.length() < 6 || !n.substring(0, 5).chars().allMatch(c -> c >= '0' && c <= '9')) {
      throw new FixtureFormatException(n, "file name does not start with a five-digit id");
    }
    return n.substring(0, 5);
  }
}
