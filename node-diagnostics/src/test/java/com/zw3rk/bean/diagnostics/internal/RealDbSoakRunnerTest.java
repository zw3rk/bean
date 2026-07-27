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
package com.zw3rk.bean.diagnostics.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

final class RealDbSoakRunnerTest {

  private static final Path REPOSITORY_SOURCE =
      Path.of(
          "node-diagnostics",
          "src",
          "main",
          "java",
          "com",
          "zw3rk",
          "bean",
          "diagnostics",
          "internal",
          "RealDbSoakRunner.java");
  private static final Path PROJECT_SOURCE =
      Path.of(
          "src",
          "main",
          "java",
          "com",
          "zw3rk",
          "bean",
          "diagnostics",
          "internal",
          "RealDbSoakRunner.java");

  @Test
  void adaptsInternalBoxedSlotToJdkOnlyObserverValue() {
    assertTrue(RealDbSoakRunner.toOptionalLong(Optional.empty()).isEmpty());
    assertEquals(42, RealDbSoakRunner.toOptionalLong(Optional.of(42L)).orElseThrow());
  }

  @Test
  void scratchCleanupStreamsPostOrderWithoutMaterializingThePathTree() throws Exception {
    String source = Files.readString(sourceFile());
    String cleanup = method(source, "private static void deleteScratch");

    assertTrue(contains(cleanup, "\\bFiles\\s*\\.\\s*walkFileTree\\s*\\("), cleanup);
    assertTrue(contains(cleanup, "\\bnew\\s+SimpleFileVisitor\\s*<>\\s*\\("), cleanup);
    assertTrue(contains(cleanup, "\\bvisitFile\\s*\\("), cleanup);
    assertTrue(contains(cleanup, "\\bpostVisitDirectory\\s*\\("), cleanup);
    assertTrue(contains(cleanup, "\\bFiles\\s*\\.\\s*delete\\s*\\(\\s*file\\s*\\)"), cleanup);
    assertTrue(contains(cleanup, "\\bFiles\\s*\\.\\s*delete\\s*\\(\\s*directory\\s*\\)"), cleanup);

    assertFalse(contains(cleanup, "\\bFiles\\s*\\.\\s*walk\\s*\\("), cleanup);
    assertFalse(contains(cleanup, "\\.\\s*sorted\\s*\\("), cleanup);
    assertFalse(contains(cleanup, "\\.\\s*toList\\s*\\("), cleanup);
  }

  private static Path sourceFile() {
    return List.of(REPOSITORY_SOURCE, PROJECT_SOURCE).stream()
        .filter(Files::isRegularFile)
        .findFirst()
        .orElseThrow(
            () ->
                new IllegalStateException(
                    "RealDbSoakRunner source not found at "
                        + REPOSITORY_SOURCE
                        + " or "
                        + PROJECT_SOURCE));
  }

  private static boolean contains(String source, String regex) {
    return Pattern.compile(regex).matcher(source).find();
  }

  private static String method(String source, String signature) {
    int start = source.indexOf(signature);
    if (start < 0) {
      throw new IllegalStateException("method signature not found: " + signature);
    }
    int openingBrace = source.indexOf('{', start);
    if (openingBrace < 0) {
      throw new IllegalStateException("method body not found: " + signature);
    }
    int depth = 0;
    for (int i = openingBrace; i < source.length(); i++) {
      char c = source.charAt(i);
      if (c == '{') {
        depth++;
      } else if (c == '}' && --depth == 0) {
        return source.substring(start, i + 1);
      }
    }
    throw new IllegalStateException("unterminated method body: " + signature);
  }
}
