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
package com.zw3rk.bean.storage.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.WildcardType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class RollbackUtxoStoreTest {

  private static final Set<String> FORBIDDEN_PUBLIC_TYPE_NAMES =
      Set.of(
          "com.zw3rk.bean.storage.ImmutableDb",
          "com.zw3rk.bean.storage.LsmUtxoStore",
          "com.zw3rk.bean.storage.RawUtxoStore",
          "com.zw3rk.bean.storage.UtxoLookup",
          "com.zw3rk.bean.storage.UtxoRun",
          "com.zw3rk.bean.storage.BloomFilter",
          "java.lang.foreign.MemorySegment",
          "java.nio.ByteBuffer",
          "java.util.concurrent.locks.Lock",
          "java.lang.Thread");

  @TempDir Path temporaryDirectory;

  @Test
  void appliesAndDeterministicallyUndoesVerbatimOutputs() {
    Path root = temporaryDirectory.resolve("apply");
    RollbackUtxoStore.Settings settings =
        settings(RollbackUtxoStore.OpenMode.CREATE_NEW, Optional.empty(), 8, 8, 16);
    RollbackUtxoStore.OutputRef a = ref(0x11, 0);
    RollbackUtxoStore.OutputRef b = ref(0x22, 1);
    byte[] outputA = new byte[] {(byte) 0x82, 0x41, 0x01, 0x01};
    byte[] outputB = new byte[] {(byte) 0x82, 0x41, 0x02, 0x02};
    RollbackUtxoStore.Point point1 = point(100, 0x31);
    RollbackUtxoStore.Point point2 = point(101, 0x32);

    try (RollbackUtxoStore store = RollbackUtxoStore.createOrOpen(root, settings)) {
      RollbackUtxoStore.Applied first =
          assertInstanceOf(
              RollbackUtxoStore.Applied.class,
              store.apply(
                  new RollbackUtxoStore.BlockChanges(
                      point1,
                      List.of(),
                      List.of(new RollbackUtxoStore.CreatedOutput(a, outputA)))));
      assertEquals(point1, first.tip());
      assertArrayEquals(outputA, store.lookup(a).orElseThrow());

      store.apply(
          new RollbackUtxoStore.BlockChanges(
              point2, List.of(a), List.of(new RollbackUtxoStore.CreatedOutput(b, outputB))));
      assertTrue(store.lookup(a).isEmpty());
      assertArrayEquals(outputB, store.lookup(b).orElseThrow());

      byte[] leaked = store.lookup(b).orElseThrow();
      leaked[0] ^= 0x7F;
      assertArrayEquals(outputB, store.lookup(b).orElseThrow());

      RollbackUtxoStore.RolledBack rollback =
          assertInstanceOf(RollbackUtxoStore.RolledBack.class, store.rollbackTo(point1));
      assertEquals(point1, rollback.tip());
      assertArrayEquals(outputA, store.lookup(a).orElseThrow());
      assertTrue(store.lookup(b).isEmpty());
      assertInstanceOf(
          RollbackUtxoStore.AlreadyAt.class,
          store.rollbackTo(new RollbackUtxoStore.Point(100, filled(32, 0x31))));
    }
  }

  @Test
  void bootstrapsTheSnapshotBaseThroughAnOwnedStreamingInput() {
    Path root = temporaryDirectory.resolve("bootstrap");
    RollbackUtxoStore.Point base = point(90, 0x29);
    RollbackUtxoStore.OutputRef a = ref(0x2A, 0);
    RollbackUtxoStore.OutputRef b = ref(0x2B, 1);
    byte[] outputA = new byte[] {(byte) 0x82, 0x41, 0x11, 0x01};
    byte[] outputB = new byte[] {(byte) 0x82, 0x41, 0x12, 0x02};
    RollbackUtxoStore.Settings settings =
        settings(RollbackUtxoStore.OpenMode.CREATE_NEW, Optional.of(base), 8, 8, 16);

    try (RollbackUtxoStore store =
        RollbackUtxoStore.bootstrap(
            root,
            settings,
            base,
            List.of(
                    new RollbackUtxoStore.CreatedOutput(a, outputA),
                    new RollbackUtxoStore.CreatedOutput(b, outputB))
                .iterator())) {
      outputA[0] ^= 0x7F;
      outputB[0] ^= 0x7F;
      assertArrayEquals(new byte[] {(byte) 0x82, 0x41, 0x11, 0x01}, store.lookup(a).orElseThrow());
      assertArrayEquals(new byte[] {(byte) 0x82, 0x41, 0x12, 0x02}, store.lookup(b).orElseThrow());
      assertEquals(Optional.of(base), store.tip());
      assertEquals(Optional.of(base), store.basePoint());
      assertEquals(Optional.of(base), store.checkpoint().durablePoint());
    }

    assertThrows(
        RollbackUtxoStore.InvalidStoreRootException.class,
        () ->
            RollbackUtxoStore.bootstrap(
                root, settings, base, List.<RollbackUtxoStore.CreatedOutput>of().iterator()));
  }

  @Test
  void boundsTheUndoWindowAndCheckpointsOnlySettledState() {
    Path root = temporaryDirectory.resolve("checkpoint");
    RollbackUtxoStore.Settings create =
        settings(RollbackUtxoStore.OpenMode.CREATE_NEW, Optional.empty(), 1, 1, 16);
    RollbackUtxoStore.OutputRef a = ref(0x41, 0);
    RollbackUtxoStore.OutputRef b = ref(0x42, 0);
    RollbackUtxoStore.Point point1 = point(200, 0x51);
    RollbackUtxoStore.Point point2 = point(201, 0x52);

    RollbackUtxoStore.Checkpoint checkpoint;
    try (RollbackUtxoStore store = RollbackUtxoStore.createOrOpen(root, create)) {
      store.apply(changes(point1, a, 0x61));
      store.apply(changes(point2, b, 0x62));
      assertEquals(Optional.of(point1), store.settledPoint());
      assertInstanceOf(RollbackUtxoStore.OutsideWindow.class, store.rollbackTo(point1));
      checkpoint = store.checkpoint();
      assertEquals(Optional.of(point1), checkpoint.durablePoint());
      assertEquals(200, checkpoint.highestFlushedSlot());
      assertArrayEquals(filled(4, 0x61), store.lookup(a).orElseThrow());
      assertArrayEquals(filled(4, 0x62), store.lookup(b).orElseThrow());
    }

    RollbackUtxoStore.Settings reopen =
        settings(RollbackUtxoStore.OpenMode.OPEN_EXISTING, checkpoint.durablePoint(), 1, 1, 16);
    try (RollbackUtxoStore restored = RollbackUtxoStore.createOrOpen(root, reopen)) {
      assertEquals(checkpoint.durablePoint(), restored.tip());
      assertArrayEquals(filled(4, 0x61), restored.lookup(a).orElseThrow());
      assertTrue(
          restored.lookup(b).isEmpty(),
          "volatile state newer than the durable point is replayed by the consumer");
    }
  }

  @Test
  void rejectsAmbiguousOrUnboundedMutation() {
    Path root = temporaryDirectory.resolve("bounded");
    RollbackUtxoStore.Settings settings =
        settings(RollbackUtxoStore.OpenMode.CREATE_NEW, Optional.empty(), 2, 2, 2);
    RollbackUtxoStore.OutputRef a = ref(0x71, 0);
    RollbackUtxoStore.OutputRef b = ref(0x72, 0);
    RollbackUtxoStore.OutputRef c = ref(0x73, 0);

    try (RollbackUtxoStore store = RollbackUtxoStore.createOrOpen(root, settings)) {
      assertThrows(
          RollbackUtxoStore.InvalidChangesException.class,
          () ->
              store.apply(
                  new RollbackUtxoStore.BlockChanges(
                      point(1, 0x01),
                      List.of(a),
                      List.of(new RollbackUtxoStore.CreatedOutput(a, filled(4, 1))))));
      assertThrows(
          RollbackUtxoStore.InvalidChangesException.class,
          () ->
              store.apply(
                  new RollbackUtxoStore.BlockChanges(point(1, 0x01), List.of(a, a), List.of())));
      assertThrows(
          RollbackUtxoStore.InvalidChangesException.class,
          () ->
              store.apply(
                  new RollbackUtxoStore.BlockChanges(
                      point(1, 0x01),
                      List.of(),
                      List.of(
                          new RollbackUtxoStore.CreatedOutput(a, filled(4, 1)),
                          new RollbackUtxoStore.CreatedOutput(b, filled(4, 2)),
                          new RollbackUtxoStore.CreatedOutput(c, filled(4, 3))))));

      store.apply(changes(point(2, 0x02), a, 1));
      assertInstanceOf(
          RollbackUtxoStore.AlreadyApplied.class, store.apply(changes(point(2, 0x02), b, 2)));
      assertThrows(
          RollbackUtxoStore.InvalidChangesException.class,
          () -> store.apply(changes(point(2, 0x03), c, 3)));
    }
  }

  @Test
  void createAndOpenAreFailClosed() throws IOException {
    Path root = temporaryDirectory.resolve("modes");
    RollbackUtxoStore.Settings create =
        settings(RollbackUtxoStore.OpenMode.CREATE_NEW, Optional.empty(), 2, 2, 16);
    try (RollbackUtxoStore ignored = RollbackUtxoStore.createOrOpen(root, create)) {
      // created
    }
    assertThrows(
        RollbackUtxoStore.InvalidStoreRootException.class,
        () -> RollbackUtxoStore.createOrOpen(root, create));

    Path missing = temporaryDirectory.resolve("missing");
    RollbackUtxoStore.Settings open =
        settings(RollbackUtxoStore.OpenMode.OPEN_EXISTING, Optional.empty(), 2, 2, 16);
    assertThrows(
        RollbackUtxoStore.InvalidStoreRootException.class,
        () -> RollbackUtxoStore.createOrOpen(missing, open));

    Path regularFile = temporaryDirectory.resolve("file");
    Files.writeString(regularFile, "not a directory");
    assertThrows(
        RollbackUtxoStore.InvalidStoreRootException.class,
        () -> RollbackUtxoStore.createOrOpen(regularFile, open));

    Path target = temporaryDirectory.resolve("target");
    try (RollbackUtxoStore ignored = RollbackUtxoStore.createOrOpen(target, create)) {
      // valid target
    }
    Path symlink = temporaryDirectory.resolve("link");
    Files.createSymbolicLink(symlink, target);
    assertThrows(
        RollbackUtxoStore.InvalidStoreRootException.class,
        () -> RollbackUtxoStore.createOrOpen(symlink, open));

    Path corrupt = temporaryDirectory.resolve("corrupt");
    Files.createDirectories(corrupt);
    Files.writeString(corrupt.resolve("MANIFEST"), "not a manifest");
    assertThrows(
        RollbackUtxoStore.CorruptStoreException.class,
        () -> RollbackUtxoStore.createOrOpen(corrupt, open));
  }

  @Test
  void enforcesSingleWriterAndExplicitClose() throws Exception {
    Path root = temporaryDirectory.resolve("single-writer");
    RollbackUtxoStore.Settings settings =
        settings(RollbackUtxoStore.OpenMode.CREATE_NEW, Optional.empty(), 2, 2, 16);
    RollbackUtxoStore store = RollbackUtxoStore.createOrOpen(root, settings);
    store.apply(changes(point(1, 0x11), ref(0x12, 0), 0x13));

    try (var executor = Executors.newSingleThreadExecutor()) {
      ExecutionException failure =
          assertThrows(
              ExecutionException.class,
              () ->
                  executor
                      .submit(() -> store.apply(changes(point(2, 0x14), ref(0x15, 0), 0x16)))
                      .get());
      assertInstanceOf(RollbackUtxoStore.WrongWriterException.class, failure.getCause());
    }

    store.close();
    store.close();
    assertThrows(RollbackUtxoStore.ClosedStoreException.class, () -> store.lookup(ref(0x12, 0)));
  }

  @Test
  void publicContractContainsOnlyJdkAndFacadeOwnedTypes() {
    assertPublicSurfaceHasNoForbiddenTypes(RollbackUtxoStore.class);
  }

  private static RollbackUtxoStore.Settings settings(
      RollbackUtxoStore.OpenMode mode,
      Optional<RollbackUtxoStore.Point> restorePoint,
      int maxRollbackBlocks,
      int flushEveryBlocks,
      int maxChangesPerBlock) {
    return new RollbackUtxoStore.Settings(
        mode, restorePoint, maxRollbackBlocks, flushEveryBlocks, maxChangesPerBlock);
  }

  private static RollbackUtxoStore.BlockChanges changes(
      RollbackUtxoStore.Point point, RollbackUtxoStore.OutputRef ref, int value) {
    return new RollbackUtxoStore.BlockChanges(
        point, List.of(), List.of(new RollbackUtxoStore.CreatedOutput(ref, filled(4, value))));
  }

  private static RollbackUtxoStore.Point point(long slot, int marker) {
    return new RollbackUtxoStore.Point(slot, filled(32, marker));
  }

  private static RollbackUtxoStore.OutputRef ref(int marker, long index) {
    return new RollbackUtxoStore.OutputRef(filled(32, marker), index);
  }

  private static void assertPublicSurfaceHasNoForbiddenTypes(Class<?> root) {
    for (Constructor<?> constructor : root.getDeclaredConstructors()) {
      if (Modifier.isPublic(constructor.getModifiers())) {
        for (Type type : constructor.getGenericParameterTypes()) {
          assertAllowed(type);
        }
      }
    }
    for (Method method : root.getDeclaredMethods()) {
      if (Modifier.isPublic(method.getModifiers())) {
        assertAllowed(method.getGenericReturnType());
        for (Type type : method.getGenericParameterTypes()) {
          assertAllowed(type);
        }
      }
    }
    for (Field field : root.getDeclaredFields()) {
      if (Modifier.isPublic(field.getModifiers())) {
        assertAllowed(field.getGenericType());
      }
    }
    for (Class<?> nested : root.getDeclaredClasses()) {
      if (Modifier.isPublic(nested.getModifiers())) {
        assertPublicSurfaceHasNoForbiddenTypes(nested);
      }
    }
  }

  private static void assertAllowed(Type type) {
    if (type instanceof Class<?> clazz) {
      assertFalse(
          FORBIDDEN_PUBLIC_TYPE_NAMES.contains(clazz.getName()),
          () -> "forbidden public type " + clazz.getName());
      if (clazz.isArray()) {
        assertAllowed(clazz.getComponentType());
      }
    } else if (type instanceof ParameterizedType parameterized) {
      assertAllowed(parameterized.getRawType());
      for (Type argument : parameterized.getActualTypeArguments()) {
        assertAllowed(argument);
      }
    } else if (type instanceof GenericArrayType array) {
      assertAllowed(array.getGenericComponentType());
    } else if (type instanceof WildcardType wildcard) {
      Arrays.stream(wildcard.getUpperBounds()).forEach(RollbackUtxoStoreTest::assertAllowed);
      Arrays.stream(wildcard.getLowerBounds()).forEach(RollbackUtxoStoreTest::assertAllowed);
    }
  }

  private static byte[] filled(int size, int marker) {
    byte[] bytes = new byte[size];
    Arrays.fill(bytes, (byte) marker);
    return bytes;
  }
}
