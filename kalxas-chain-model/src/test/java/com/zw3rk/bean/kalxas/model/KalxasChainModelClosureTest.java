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
package com.zw3rk.bean.kalxas.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** Guards the exact owner-local, dependency-free Kalxas chain-value closure. */
final class KalxasChainModelClosureTest {

  private static final String PACKAGE = "com.zw3rk.bean.kalxas.model";
  private static final Set<String> PRODUCTION_FILES =
      Set.of("AssetId.java", "Credential.java", "MultiAsset.java");

  @Test
  void ownsExactlyTheThreeAcceptedProductionValues() throws IOException {
    Path source =
        repositoryRoot()
            .resolve("kalxas-chain-model/src/main/java")
            .resolve(PACKAGE.replace('.', '/'));
    Set<String> actual = new TreeSet<>();
    try (Stream<Path> files = Files.list(source)) {
      files
          .filter(path -> path.getFileName().toString().endsWith(".java"))
          .map(path -> path.getFileName().toString())
          .forEach(actual::add);
    }

    assertEquals(new TreeSet<>(PRODUCTION_FILES), actual);
  }

  @Test
  void sourceAndBuildHaveNoZw3rkLedgerDependency() throws IOException {
    Path module = repositoryRoot().resolve("kalxas-chain-model");
    try (Stream<Path> files = Files.walk(module.resolve("src/main/java"))) {
      for (Path file : files.filter(Files::isRegularFile).toList()) {
        String source = Files.readString(file);
        assertFalse(
            source.contains("com.zw3rk.bean.ledger"),
            () -> file + " imports or names the zw3rk ledger");
      }
    }
    String build = Files.readString(module.resolve("build.gradle.kts"));
    assertFalse(build.contains("project("), "chain values must not declare project dependencies");
  }

  @Test
  void publicSignaturesExposeNoZw3rkLedgerType() {
    for (Class<?> type : List.of(AssetId.class, MultiAsset.class, Credential.class)) {
      assertEquals(PACKAGE, type.getPackageName());
      Stream<String> signatures =
          Stream.concat(
              Stream.of(type.getMethods())
                  .filter(method -> method.getDeclaringClass() != Object.class)
                  .flatMap(KalxasChainModelClosureTest::signatureNames),
              Stream.of(type.getConstructors())
                  .flatMap(KalxasChainModelClosureTest::signatureNames));
      assertTrue(
          signatures.noneMatch(name -> name.startsWith("com.zw3rk.bean.ledger.")),
          () -> type.getName() + " exposes an zw3rk ledger type");
    }
  }

  private static Stream<String> signatureNames(Method method) {
    return Stream.concat(
        Stream.of(method.getGenericReturnType().getTypeName()),
        Stream.of(method.getGenericParameterTypes()).map(java.lang.reflect.Type::getTypeName));
  }

  private static Stream<String> signatureNames(Constructor<?> constructor) {
    return Stream.of(constructor.getGenericParameterTypes())
        .map(java.lang.reflect.Type::getTypeName);
  }

  private static Path repositoryRoot() {
    Path current = Path.of("").toAbsolutePath();
    while (current != null && !Files.isDirectory(current.resolve("kalxas-chain-model"))) {
      current = current.getParent();
    }
    if (current == null) {
      throw new IllegalStateException("cannot locate repository root");
    }
    return current;
  }
}
