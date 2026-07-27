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
package com.zw3rk.bean.kalxas.adapter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.kalxas.model.MultiAsset;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection;
import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** Guards the exact public/source closure of the Kalxas-owned ledger adapter. */
final class KalxasChainAdapterClosureTest {

  private static final String PRIVATE_ASSET_ID =
      "com.zw3rk.bean.ledger.conway.AssetId";
  private static final String PRIVATE_MULTI_ASSET =
      "com.zw3rk.bean.ledger.conway.MultiAsset";

  @Test
  void ownsExactlyOneProductionAdapter() throws IOException {
    Path source =
        repositoryRoot()
            .resolve("kalxas-chain-adapter/src/main/java")
            .resolve("com/zw3rk/bean/kalxas/adapter");
    Set<String> actual = new TreeSet<>();
    try (Stream<Path> files = Files.list(source)) {
      files
          .filter(path -> path.getFileName().toString().endsWith(".java"))
          .map(path -> path.getFileName().toString())
          .forEach(actual::add);
    }

    assertEquals(Set.of("LedgerValueAdapter.java"), actual);
  }

  @Test
  void sourceNeverConsumesThePrivateLedgerValueModel() throws IOException {
    Path source = repositoryRoot().resolve("kalxas-chain-adapter/src/main/java");
    try (Stream<Path> files = Files.walk(source)) {
      for (Path file : files.filter(Files::isRegularFile).toList()) {
        String content = Files.readString(file);
        assertFalse(content.contains(PRIVATE_ASSET_ID), () -> file + " names private AssetId");
        assertFalse(
            content.contains(PRIVATE_MULTI_ASSET), () -> file + " names private MultiAsset");
        assertFalse(
            content.contains("import com.zw3rk.bean.ledger.conway.*;"),
            () -> file + " uses a private-ledger wildcard import");
      }
    }
  }

  @Test
  void publicSurfaceIsExactlyTheTwoOwnerNeutralConversions() throws NoSuchMethodException {
    Method assetId =
        LedgerValueAdapter.class.getMethod(
            "assetId", LedgerTransactionProjection.Asset.class);
    Method multiAsset =
        LedgerValueAdapter.class.getMethod(
            "multiAsset", LedgerTransactionProjection.Value.class);
    Set<Method> publicMethods =
        Arrays.stream(LedgerValueAdapter.class.getDeclaredMethods())
            .filter(method -> Modifier.isPublic(method.getModifiers()))
            .collect(Collectors.toUnmodifiableSet());

    assertEquals(Set.of(assetId, multiAsset), publicMethods);
    assertEquals(AssetId.class, assetId.getReturnType());
    assertEquals(MultiAsset.class, multiAsset.getReturnType());
    assertTrue(Modifier.isStatic(assetId.getModifiers()));
    assertTrue(Modifier.isStatic(multiAsset.getModifiers()));
    assertEquals(0, LedgerValueAdapter.class.getConstructors().length);
  }

  private static Path repositoryRoot() {
    Path current = Path.of("").toAbsolutePath();
    while (current != null && !Files.isDirectory(current.resolve("kalxas-chain-adapter"))) {
      current = current.getParent();
    }
    if (current == null) {
      throw new IllegalStateException("cannot locate repository root");
    }
    return current;
  }
}
