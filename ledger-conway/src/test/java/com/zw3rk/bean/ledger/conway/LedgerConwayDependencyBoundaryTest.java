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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Guards the neutral ledger boundary used by transaction-reference consumers. */
final class LedgerConwayDependencyBoundaryTest {

  @Test
  void ledgerConwayDoesNotDependOnNetworkProtocols() throws IOException {
    Path root = repositoryRoot();
    String build = Files.readString(root.resolve("ledger-conway/build.gradle.kts"));
    assertFalse(
        build.matches(
            "(?s).*\\n\\s*(?:api|implementation|runtimeOnly)"
                + "\\(project\\(\":network-protocols\"\\)\\).*"),
        "ledger-conway production must not depend on the Leios wire module");

    Path productionSources = root.resolve("ledger-conway/src/main/java");
    try (var paths = Files.walk(productionSources)) {
      List<Path> networkImports =
          paths
              .filter(path -> path.toString().endsWith(".java"))
              .filter(
                  path -> {
                    try {
                      return Files.readString(path)
                          .contains("com.zw3rk.bean.network.protocols");
                    } catch (IOException e) {
                      throw new IllegalStateException(e);
                    }
                  })
              .toList();
      assertTrue(
          networkImports.isEmpty(),
          "ledger-conway production sources import network protocols: " + networkImports);
    }
  }

  private static Path repositoryRoot() {
    Path path = Path.of(System.getProperty("user.dir")).toAbsolutePath();
    while (path != null && !Files.exists(path.resolve("settings.gradle.kts"))) {
      path = path.getParent();
    }
    if (path == null) {
      throw new IllegalStateException("cannot locate repository root");
    }
    return path;
  }
}
