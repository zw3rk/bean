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
package com.zw3rk.bean.dex.pending;

import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** Guards the public contract intended for the narrow pending-order module. */
final class PendingOrderClosureTest {

  private static final Set<String> FORBIDDEN =
      Set.of(
          "com.zw3rk.bean.ledger.conway.AssetId",
          "com.zw3rk.bean.ledger.conway.MultiAsset",
          "com.zw3rk.bean.ledger.conway.Transaction",
          "com.zw3rk.bean.index.Match",
          "com.zw3rk.bean.index.dex.PoolState",
          "com.zw3rk.bean.index.QueryIndex");

  @Test
  void acceptedPublicTypesDoNotExposeIndexerOrTransactionTypes() {
    List<Class<?>> accepted =
        List.of(
            Dex.class,
            DexOrderIntent.class,
            DexOrderDef.class,
            DexOrderLookup.class,
            DexOrderRegistry.class,
            PendingDexOrder.class,
            PendingOrderOutput.class,
            PendingOrderDetector.class,
            PendingOrders.class,
            MinswapV1OrderDef.class,
            MinswapV2OrderDef.class,
            SundaeSwapV3OrderDef.class,
            WingRidersV2OrderDef.class,
            MinswapV2PoolPair.class,
            MinswapV2PoolPairContext.class,
            MinswapV2PoolPairResolver.class);

    for (Class<?> type : accepted) {
      Stream<Class<?>> signatures =
          Stream.concat(
              Stream.of(type.getMethods())
                  .filter(m -> m.getDeclaringClass() != Object.class)
                  .filter(m -> !m.isAnnotationPresent(Deprecated.class))
                  .flatMap(PendingOrderClosureTest::signatureTypes),
              Stream.of(type.getConstructors())
                  .filter(c -> Modifier.isPublic(c.getModifiers()))
                  .filter(c -> !c.isAnnotationPresent(Deprecated.class))
                  .flatMap(PendingOrderClosureTest::signatureTypes));
      assertFalse(
          signatures.anyMatch(PendingOrderClosureTest::isForbidden),
          () -> type.getName() + " exposes an owner-local index/transaction type");
    }
  }

  @Test
  void sourceNeverConsumesThePrivateLedgerValueModel() throws IOException {
    Path source = repositoryRoot().resolve("dex-pending/src/main/java");
    try (Stream<Path> files = Files.walk(source)) {
      for (Path file : files.filter(Files::isRegularFile).toList()) {
        String content = Files.readString(file);
        assertFalse(
            content.contains("com.zw3rk.bean.ledger.conway.AssetId"),
            () -> file + " names private AssetId");
        assertFalse(
            content.contains("com.zw3rk.bean.ledger.conway.MultiAsset"),
            () -> file + " names private MultiAsset");
        assertFalse(
            content.contains("import com.zw3rk.bean.ledger.conway.*;"),
            () -> file + " uses a private-ledger wildcard import");
      }
    }
  }

  private static Stream<Class<?>> signatureTypes(Method method) {
    return Stream.concat(Stream.of(method.getReturnType()), Stream.of(method.getParameterTypes()));
  }

  private static Stream<Class<?>> signatureTypes(Constructor<?> constructor) {
    return Stream.of(constructor.getParameterTypes());
  }

  private static boolean isForbidden(Class<?> type) {
    if (FORBIDDEN.contains(type.getName())) {
      return true;
    }
    if (type.isArray()) {
      return isForbidden(type.componentType());
    }
    return false;
  }

  private static Path repositoryRoot() {
    Path current = Path.of("").toAbsolutePath();
    while (current != null && !Files.isDirectory(current.resolve("dex-pending"))) {
      current = current.getParent();
    }
    if (current == null) {
      throw new IllegalStateException("cannot locate repository root");
    }
    return current;
  }
}
