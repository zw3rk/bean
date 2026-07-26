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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** Executable PKG-08B ownership and dependency contract. */
final class Pkg08bExtractionTest {

  private static final String PACKAGE = "com.zw3rk.bean.dex.pending";
  private static final Set<String> ACCEPTED_PRODUCTION_CLOSURE =
      Set.of(
          "Dex.java",
          "DexOrderDef.java",
          "DexOrderIntent.java",
          "DexOrderLookup.java",
          "DexOrderRegistry.java",
          "MinswapV1OrderDef.java",
          "MinswapV2OrderDef.java",
          "MinswapV2PoolPair.java",
          "MinswapV2PoolPairContext.java",
          "MinswapV2PoolPairResolver.java",
          "PendingDexOrder.java",
          "PendingOrderAddress.java",
          "PendingOrderDetector.java",
          "PendingOrderOutput.java",
          "PendingOrders.java",
          "PendingPlutusData.java",
          "SundaeSwapV3OrderDef.java",
          "WingRidersV2OrderDef.java");

  @Test
  void extractedArtifactOwnsExactlyTheAcceptedProductionClosure() throws IOException {
    Path source =
        repositoryRoot()
            .resolve("dex-pending/src/main/java")
            .resolve(PACKAGE.replace('.', '/'));
    Set<String> actual;
    try (var files = Files.list(source)) {
      actual =
          files
              .filter(path -> path.getFileName().toString().endsWith(".java"))
              .map(path -> path.getFileName().toString())
              .collect(Collectors.toCollection(TreeSet::new));
    }
    assertEquals(new TreeSet<>(ACCEPTED_PRODUCTION_CLOSURE), actual);

    Path formerOwner =
        repositoryRoot()
            .resolve("bean-index/src/main/java/com/zw3rk/bean/index/dex");
    for (String file : ACCEPTED_PRODUCTION_CLOSURE) {
      assertFalse(Files.exists(formerOwner.resolve(file)), () -> file + " still has two owners");
    }
  }

  @Test
  void publicContractHasNoIndexerTransactionOrJsonLeak() throws Exception {
    Set<String> forbiddenPrefixes =
        Set.of(
            "com.zw3rk.bean.index.",
            "com.zw3rk.bean.ledger.conway.Transaction",
            "java.net.",
            "java.net.http.");
    for (String file : ACCEPTED_PRODUCTION_CLOSURE) {
      Class<?> type = Class.forName(PACKAGE + "." + file.replace(".java", ""));
      assertTrue(type.getPackageName().equals(PACKAGE));
      for (Method method : type.getMethods()) {
        assertFalse(
            signatureNames(method).stream()
                .anyMatch(name -> forbiddenPrefixes.stream().anyMatch(name::startsWith)),
            () -> type.getName() + "#" + method.getName() + " leaks an owner-local type");
      }
    }

    Path source = repositoryRoot().resolve("dex-pending/src");
    try (var files = Files.walk(source)) {
      for (Path file : files.filter(Files::isRegularFile).toList()) {
        String text = Files.readString(file);
        assertFalse(text.contains("JsonParser"), () -> file + " contains JSON parsing");
        assertFalse(text.contains("eventJson("), () -> file + " owns transport JSON");
      }
    }
  }

  @Test
  void legacyTransactionAndIndexBridgesAreAbsent() throws Exception {
    Class<?> detector = Class.forName(PACKAGE + ".PendingOrderDetector");
    Class<?> pendingOrders = Class.forName(PACKAGE + ".PendingOrders");
    Class<?> transaction = Class.forName("com.zw3rk.bean.ledger.conway.Transaction");
    Class<?> input = Class.forName("com.zw3rk.bean.ledger.conway.Transaction$Input");
    Class<?> dexRegistry = Class.forName("com.zw3rk.bean.index.dex.DexRegistry");

    assertThrows(
        NoSuchMethodException.class, () -> detector.getConstructor(dexRegistry), "index bridge");
    assertThrows(
        NoSuchMethodException.class,
        () -> detector.getMethod("detect", transaction, String.class),
        "transaction bridge");
    assertThrows(
        NoSuchMethodException.class, () -> pendingOrders.getMethod("key", input), "input bridge");
  }

  @Test
  void sentryIngestUsesTheNarrowArtifactAndOwnsItsJsonAdapter() throws IOException {
    String build = Files.readString(repositoryRoot().resolve("sentry-ingest/build.gradle.kts"));
    String resolver =
        Files.readString(
            repositoryRoot()
                .resolve(
                    "sentry-ingest/src/main/java/com/zw3rk/bean/sentry/ingest/"
                        + "CachedMinswapV2PoolPairResolver.java"));
    assertTrue(build.contains("implementation(project(\":dex-pending\"))"));
    assertFalse(build.contains("project(\":bean-index\")"));
    assertFalse(build.contains("io.helidon"));
    assertFalse(resolver.contains("com.zw3rk.bean.index."));
    assertTrue(resolver.contains("PoolPairSnapshotJson.parse("));
  }

  private static Set<String> signatureNames(Method method) {
    Set<String> names = new TreeSet<>();
    names.add(method.getReturnType().getTypeName());
    for (Class<?> parameter : method.getParameterTypes()) {
      names.add(parameter.getTypeName());
    }
    return names;
  }

  private static Path repositoryRoot() {
    return Path.of(System.getProperty("user.dir")).toAbsolutePath().getParent();
  }
}
