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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * REPLAY-LIBSODIUM-REQUIRE guardrail: every node-app entry point ({@code static void main}) that
 * arms the Ed25519 backend must call {@link NativeCrypto#requireLibsodiumEd25519()}, never the
 * best-effort {@link NativeCrypto#installLibsodiumEd25519()}. Witnesses are verified by
 * per-signature {@code Ed25519.verify}, so a silent BouncyCastle fallback would run a different
 * accept set from cardano-node (CRY-1/POOLCRY-1). A source scan, as {@link ArchitectureTest} does.
 */
class NativeCryptoEntryPointTest {

  private static Path nodeAppMain() {
    Path p = Paths.get("").toAbsolutePath();
    for (Path c = p; c != null; c = c.getParent()) {
      if (Files.isRegularFile(c.resolve("settings.gradle.kts"))) {
        return c.resolve("node-app/src/main/java");
      }
    }
    throw new AssertionError("could not locate the repository root above " + p);
  }

  private static String read(Path f) {
    try {
      return Files.readString(f, StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @Test
  void entryPointsRequireLibsodiumEd25519() throws IOException {
    List<Path> mains;
    try (Stream<Path> s = Files.walk(nodeAppMain())) {
      mains =
          s.filter(f -> f.toString().endsWith(".java"))
              .filter(f -> read(f).contains("static void main("))
              .collect(Collectors.toList());
    }
    TreeSet<String> requiring = new TreeSet<>();
    TreeSet<String> bestEffort = new TreeSet<>();
    for (Path f : mains) {
      String src = read(f);
      String name = f.getFileName().toString();
      if (src.contains("NativeCrypto.installLibsodiumEd25519(")) {
        bestEffort.add(name);
      }
      if (src.contains("requireLibsodiumEd25519(")) {
        requiring.add(name);
      }
    }
    // Non-vacuous: the known witness-verifying mains are in the scanned set.
    for (String m :
        List.of(
            "Main.java",
            "FullNodeMain.java",
            "GenesisReplayMain.java",
            "FromGenesisSyncMain.java",
            "TurboChunkSyncMain.java")) {
      assertTrue(requiring.contains(m), () -> m + " does not require libsodium Ed25519");
    }
    assertEquals(
        new TreeSet<String>(),
        bestEffort,
        "entry points arm Ed25519 best-effort (silent BouncyCastle fallback)");
  }
}
