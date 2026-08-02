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
package com.zw3rk.bean.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import java.util.Iterator;
import java.util.List;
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

  private static final RollbackUtxoStore.ChainIdentity CHAIN =
      new RollbackUtxoStore.ChainIdentity(filled(32, 0x01));

  @TempDir Path temporaryDirectory;

  @Test
  void exactRedeliveryRequiresTheFullDeltaAndAnExactPredecessor() {
    Path root = temporaryDirectory.resolve("lineage");
    RollbackUtxoStore.OutputRef a = ref(0x11, 0);
    RollbackUtxoStore.OutputRef b = ref(0x12, 0);
    RollbackUtxoStore.Point point1 = point(100, 0x21);
    RollbackUtxoStore.Point point2 = point(105, 0x22);
    RollbackUtxoStore.BlockChanges first =
        changes(point1, RollbackUtxoStore.Origin.INSTANCE, List.of(), List.of(created(a, 0x31)));

    try (RollbackUtxoStore store =
        RollbackUtxoStore.createOrOpen(
            root, createSettings(RollbackUtxoStore.Origin.INSTANCE, 8))) {
      assertInstanceOf(RollbackUtxoStore.Applied.class, store.apply(first));
      assertInstanceOf(RollbackUtxoStore.AlreadyApplied.class, store.apply(first));

      assertThrows(
          RollbackUtxoStore.InvalidChangesException.class,
          () ->
              store.apply(
                  changes(
                      point1,
                      RollbackUtxoStore.Origin.INSTANCE,
                      List.of(),
                      List.of(created(a, 0x32)))));
      assertThrows(
          RollbackUtxoStore.InvalidChangesException.class,
          () ->
              store.apply(changes(point2, point(99, 0x7A), List.of(), List.of(created(b, 0x33)))));
      assertThrows(
          RollbackUtxoStore.InvalidChangesException.class,
          () ->
              store.apply(
                  changes(
                      point2,
                      RollbackUtxoStore.Origin.INSTANCE,
                      List.of(),
                      List.of(created(b, 0x33)))));

      assertInstanceOf(
          RollbackUtxoStore.Applied.class,
          store.apply(changes(point2, point1, List.of(), List.of(created(b, 0x33)))));
    }
  }

  @Test
  void rollbackReachesOriginBeforeSettlementAndTheExactSettledFloorAfter() {
    Path originRoot = temporaryDirectory.resolve("origin-floor");
    RollbackUtxoStore.Point point1 = point(10, 0x41);
    RollbackUtxoStore.Point point2 = point(20, 0x42);
    RollbackUtxoStore.Point point3 = point(30, 0x43);

    try (RollbackUtxoStore store =
        RollbackUtxoStore.createOrOpen(
            originRoot, createSettings(RollbackUtxoStore.Origin.INSTANCE, 3))) {
      store.apply(changes(point1, RollbackUtxoStore.Origin.INSTANCE, List.of(), List.of()));
      store.apply(changes(point2, point1, List.of(), List.of()));
      assertInstanceOf(
          RollbackUtxoStore.RolledBack.class, store.rollbackTo(RollbackUtxoStore.Origin.INSTANCE));
      assertEquals(RollbackUtxoStore.Origin.INSTANCE, store.tip());
    }

    Path settledRoot = temporaryDirectory.resolve("settled-floor");
    try (RollbackUtxoStore store =
        RollbackUtxoStore.createOrOpen(
            settledRoot, createSettings(RollbackUtxoStore.Origin.INSTANCE, 2))) {
      store.apply(changes(point1, RollbackUtxoStore.Origin.INSTANCE, List.of(), List.of()));
      store.apply(changes(point2, point1, List.of(), List.of()));
      store.apply(changes(point3, point2, List.of(), List.of()));
      assertEquals(point1, store.settledPoint());
      assertInstanceOf(RollbackUtxoStore.RolledBack.class, store.rollbackTo(point1));
      assertEquals(point1, store.tip());
      assertInstanceOf(
          RollbackUtxoStore.OutsideWindow.class,
          store.rollbackTo(RollbackUtxoStore.Origin.INSTANCE));
    }
  }

  @Test
  void checkpointReopenReplayConvergesAcrossCreateThenSpend() {
    Path root = temporaryDirectory.resolve("create-spend");
    RollbackUtxoStore.OutputRef a = ref(0x51, 0);
    RollbackUtxoStore.OutputRef b = ref(0x52, 0);
    RollbackUtxoStore.Point point1 = point(100, 0x53);
    RollbackUtxoStore.Point point2 = point(101, 0x54);
    RollbackUtxoStore.BlockChanges createA =
        changes(point1, RollbackUtxoStore.Origin.INSTANCE, List.of(), List.of(created(a, 0x61)));
    RollbackUtxoStore.BlockChanges spendA =
        changes(point2, point1, List.of(a), List.of(created(b, 0x62)));

    RollbackUtxoStore.Checkpoint checkpoint;
    try (RollbackUtxoStore store =
        RollbackUtxoStore.createOrOpen(
            root, createSettings(RollbackUtxoStore.Origin.INSTANCE, 1))) {
      store.apply(createA);
      store.apply(spendA);
      checkpoint = store.checkpoint();
      assertEquals(point1, checkpoint.durablePoint());
      assertTrue(store.lookup(a).isEmpty());
      assertArrayEquals(output(0x62), store.lookup(b).orElseThrow());
    }

    try (RollbackUtxoStore restored =
        RollbackUtxoStore.createOrOpen(root, openSettings(point1, 1))) {
      assertArrayEquals(output(0x61), restored.lookup(a).orElseThrow());
      assertTrue(restored.lookup(b).isEmpty());
      restored.apply(spendA);
      assertTrue(restored.lookup(a).isEmpty());
      assertArrayEquals(output(0x62), restored.lookup(b).orElseThrow());
    }
  }

  @Test
  void checkpointReopenReplayConvergesAcrossSpendThenCreateAndPreservesRollback() {
    Path root = temporaryDirectory.resolve("spend-create");
    RollbackUtxoStore.OutputRef baseOutput = ref(0x71, 0);
    RollbackUtxoStore.OutputRef replacement = ref(0x72, 0);
    RollbackUtxoStore.OutputRef later = ref(0x73, 0);
    RollbackUtxoStore.Point base = point(50, 0x74);
    RollbackUtxoStore.Point point1 = point(60, 0x75);
    RollbackUtxoStore.Point point2 = point(70, 0x76);
    RollbackUtxoStore.BlockChanges replace =
        changes(point1, base, List.of(baseOutput), List.of(created(replacement, 0x77)));
    RollbackUtxoStore.BlockChanges spendReplacement =
        changes(point2, point1, List.of(replacement), List.of(created(later, 0x78)));

    try (RollbackUtxoStore store =
        RollbackUtxoStore.bootstrap(
            root,
            createSettings(base, 1),
            base,
            1,
            List.of(created(baseOutput, 0x79)).iterator())) {
      store.apply(replace);
      store.apply(spendReplacement);
      assertEquals(point1, store.checkpoint().durablePoint());
      assertInstanceOf(RollbackUtxoStore.RolledBack.class, store.rollbackTo(point1));
      assertTrue(store.lookup(baseOutput).isEmpty());
      assertArrayEquals(output(0x77), store.lookup(replacement).orElseThrow());
      assertTrue(store.lookup(later).isEmpty());
    }

    try (RollbackUtxoStore restored =
        RollbackUtxoStore.createOrOpen(root, openSettings(point1, 1))) {
      assertTrue(restored.lookup(baseOutput).isEmpty());
      assertArrayEquals(output(0x77), restored.lookup(replacement).orElseThrow());
      restored.apply(spendReplacement);
      assertTrue(restored.lookup(replacement).isEmpty());
      assertArrayEquals(output(0x78), restored.lookup(later).orElseThrow());
    }
  }

  @Test
  void durableMetadataBindsChainAndExactPointAndRejectsManufacturedState() throws Exception {
    Path root = temporaryDirectory.resolve("metadata");
    RollbackUtxoStore.Point point1 = point(10, 0x41);
    RollbackUtxoStore.Point point2 = point(11, 0x42);
    try (RollbackUtxoStore store =
        RollbackUtxoStore.createOrOpen(
            root, createSettings(RollbackUtxoStore.Origin.INSTANCE, 1))) {
      store.apply(changes(point1, RollbackUtxoStore.Origin.INSTANCE, List.of(), List.of()));
      store.apply(changes(point2, point1, List.of(), List.of()));
      assertEquals(point1, store.checkpoint().durablePoint());
    }
    assertTrue(Files.isRegularFile(root.resolve(RollbackUtxoStoreSupport.METADATA_FILE)));
    assertFalse(Files.exists(root.resolve(RollbackUtxoStoreSupport.METADATA_TEMP_FILE)));

    assertThrows(
        RollbackUtxoStore.CorruptStoreException.class,
        () ->
            RollbackUtxoStore.createOrOpen(
                root, openSettings(new RollbackUtxoStore.Point(10, filled(32, 0x7F)), 1)));
    RollbackUtxoStore.ChainIdentity foreign = new RollbackUtxoStore.ChainIdentity(filled(32, 0x7E));
    assertThrows(
        RollbackUtxoStore.CorruptStoreException.class,
        () ->
            RollbackUtxoStore.createOrOpen(
                root, settings(RollbackUtxoStore.OpenMode.OPEN_EXISTING, foreign, point1, 1)));

    Path manufactured = temporaryDirectory.resolve("manufactured");
    assertThrows(
        RollbackUtxoStore.InvalidStoreRootException.class,
        () -> RollbackUtxoStore.createOrOpen(manufactured, createSettings(point1, 1)));
    assertFalse(Files.exists(manufactured));

    Path metadata = root.resolve(RollbackUtxoStoreSupport.METADATA_FILE);
    byte[] tampered = Files.readAllBytes(metadata);
    tampered[tampered.length / 2] ^= 0x7F;
    Files.write(metadata, tampered);
    assertThrows(
        RollbackUtxoStore.CorruptStoreException.class,
        () -> RollbackUtxoStore.createOrOpen(root, openSettings(point1, 1)));
  }

  @Test
  void everySettlementCrashPointRecoversExactlyOldOrNew() throws Exception {
    Set<RollbackUtxoStoreSupport.FaultPoint> oldFrontier =
        Set.of(
            RollbackUtxoStoreSupport.FaultPoint.TRANSITION_TEMP_FSYNC,
            RollbackUtxoStoreSupport.FaultPoint.TRANSITION_PUBLISH,
            RollbackUtxoStoreSupport.FaultPoint.TRANSITION_DIRECTORY_FSYNC,
            RollbackUtxoStoreSupport.FaultPoint.BEFORE_LSM,
            RollbackUtxoStoreSupport.FaultPoint.AFTER_RUN_WRITE);
    for (RollbackUtxoStoreSupport.FaultPoint fault :
        RollbackUtxoStoreSupport.FaultPoint.settlementPoints()) {
      Path root = temporaryDirectory.resolve("crash-" + fault.name().toLowerCase());
      RollbackUtxoStore.Point point1 = point(10, 0x45);
      RollbackUtxoStore.Point point2 = point(20, 0x46);
      RollbackUtxoStore.OutputRef output = ref(0x47, 0);
      RollbackUtxoStore store =
          RollbackUtxoStore.createOrOpen(
              root, createSettings(RollbackUtxoStore.Origin.INSTANCE, 1));
      store.apply(
          changes(
              point1,
              RollbackUtxoStore.Origin.INSTANCE,
              List.of(),
              List.of(created(output, 0x48))));
      try (AutoCloseable ignored =
          RollbackUtxoStoreSupport.runAtForTest(
              fault,
              () -> {
                throw new RollbackUtxoStoreSupport.InjectedFailure(fault.name());
              })) {
        assertThrows(
            RollbackUtxoStoreSupport.InjectedFailure.class,
            () -> store.apply(changes(point2, point1, List.of(), List.of())),
            fault.name());
      }
      store.close();

      RollbackUtxoStore.ChainPoint expected =
          oldFrontier.contains(fault) ? RollbackUtxoStore.Origin.INSTANCE : point1;
      try (RollbackUtxoStore recovered =
          RollbackUtxoStore.createOrOpen(root, openSettings(expected, 1))) {
        assertEquals(expected, recovered.settledPoint(), fault.name());
        assertEquals(
            expected.equals(point1),
            recovered.lookup(output).isPresent(),
            "UTxO frontier " + fault.name());
      }
      assertFalse(Files.exists(root.resolve(RollbackUtxoStoreSupport.TRANSITION_FILE)));
      assertFalse(Files.exists(root.resolve(RollbackUtxoStoreSupport.TRANSITION_TEMP_FILE)));
    }
  }

  @Test
  void metadataPublicationFaultsReconcileThroughTheTransition() throws Exception {
    for (RollbackUtxoStoreSupport.FaultPoint fault :
        List.of(
            RollbackUtxoStoreSupport.FaultPoint.METADATA_TEMP_FSYNC,
            RollbackUtxoStoreSupport.FaultPoint.METADATA_PUBLISH,
            RollbackUtxoStoreSupport.FaultPoint.METADATA_DIRECTORY_FSYNC)) {
      Path root = temporaryDirectory.resolve("metadata-recovery-" + fault.name().toLowerCase());
      RollbackUtxoStore.Point point1 = point(10, 0x55);
      RollbackUtxoStore.Point point2 = point(20, 0x56);
      RollbackUtxoStore store =
          RollbackUtxoStore.createOrOpen(
              root, createSettings(RollbackUtxoStore.Origin.INSTANCE, 1));
      store.apply(
          changes(
              point1,
              RollbackUtxoStore.Origin.INSTANCE,
              List.of(),
              List.of(created(ref(0x67, 0), 0x67))));
      try (AutoCloseable ignored =
          RollbackUtxoStoreSupport.runAtForTest(
              fault,
              () -> {
                throw new RollbackUtxoStoreSupport.InjectedFailure(fault.name());
              })) {
        assertThrows(
            RollbackUtxoStoreSupport.InjectedFailure.class,
            () -> store.apply(changes(point2, point1, List.of(), List.of())),
            fault.name());
      }
      store.close();
      try (RollbackUtxoStore recovered =
          RollbackUtxoStore.createOrOpen(root, openSettings(point1, 1))) {
        assertEquals(point1, recovered.settledPoint(), fault.name());
      }
      assertFalse(Files.exists(root.resolve(RollbackUtxoStoreSupport.METADATA_TEMP_FILE)));
      assertFalse(Files.exists(root.resolve(RollbackUtxoStoreSupport.TRANSITION_FILE)));
    }
  }

  @Test
  void simulatedNamespaceCrashRecoversEverySettlementStage() throws Exception {
    Set<RollbackUtxoStoreSupport.FaultPoint> oldFrontier =
        Set.of(
            RollbackUtxoStoreSupport.FaultPoint.TRANSITION_TEMP_FSYNC,
            RollbackUtxoStoreSupport.FaultPoint.TRANSITION_PUBLISH,
            RollbackUtxoStoreSupport.FaultPoint.TRANSITION_DIRECTORY_FSYNC,
            RollbackUtxoStoreSupport.FaultPoint.BEFORE_LSM,
            RollbackUtxoStoreSupport.FaultPoint.AFTER_RUN_WRITE);
    for (RollbackUtxoStoreSupport.FaultPoint fault :
        RollbackUtxoStoreSupport.FaultPoint.settlementPoints()) {
      Path root = temporaryDirectory.resolve("durability-" + fault.name().toLowerCase());
      RollbackUtxoStore.Point point1 = point(10, 0x65);
      RollbackUtxoStore.Point point2 = point(20, 0x66);
      RollbackUtxoStore store =
          RollbackUtxoStore.createOrOpen(
              root, createSettings(RollbackUtxoStore.Origin.INSTANCE, 1));
      store.apply(
          changes(
              point1,
              RollbackUtxoStore.Origin.INSTANCE,
              List.of(),
              List.of(created(ref(0x67, 0), 0x67))));
      try (AutoCloseable ignored = RollbackUtxoStoreSupport.crashAtForTest(fault)) {
        assertThrows(
            RollbackUtxoStoreSupport.InjectedFailure.class,
            () -> store.apply(changes(point2, point1, List.of(), List.of())),
            fault.name());
      }
      store.close();
      RollbackUtxoStore.ChainPoint expected =
          oldFrontier.contains(fault) ? RollbackUtxoStore.Origin.INSTANCE : point1;
      try (RollbackUtxoStore recovered =
          RollbackUtxoStore.createOrOpen(root, openSettings(expected, 1))) {
        assertEquals(expected, recovered.settledPoint(), fault.name());
      }
    }
  }

  @Test
  void corruptControlFilesAreInspectedBeforeLsmPrunesOrphans() throws Exception {
    for (String corruptName :
        List.of(RollbackUtxoStoreSupport.METADATA_FILE, RollbackUtxoStoreSupport.TRANSITION_FILE)) {
      Path root = temporaryDirectory.resolve("inspect-first-" + corruptName.toLowerCase());
      try (RollbackUtxoStore ignored =
          RollbackUtxoStore.createOrOpen(
              root, createSettings(RollbackUtxoStore.Origin.INSTANCE, 1))) {}
      for (String suffix : List.of(".idx", ".dat", ".bloom")) {
        Files.writeString(root.resolve("run-deadbeef" + suffix), "orphan");
      }
      Files.write(root.resolve(corruptName), new byte[] {1, 2, 3});
      assertThrows(
          RollbackUtxoStore.CorruptStoreException.class,
          () ->
              RollbackUtxoStore.createOrOpen(
                  root, openSettings(RollbackUtxoStore.Origin.INSTANCE, 1)));
      for (String suffix : List.of(".idx", ".dat", ".bloom")) {
        assertTrue(Files.exists(root.resolve("run-deadbeef" + suffix)), corruptName);
      }
    }
  }

  @Test
  void recoveryCoversAnActualCompactionCommit() throws Exception {
    for (RollbackUtxoStoreSupport.FaultPoint fault :
        List.of(
            RollbackUtxoStoreSupport.FaultPoint.BEFORE_COMPACTION,
            RollbackUtxoStoreSupport.FaultPoint.AFTER_COMPACTION)) {
      Path root = temporaryDirectory.resolve("actual-compaction-" + fault.name().toLowerCase());
      RollbackUtxoStore.Point previous = point(10, 0x31);
      RollbackUtxoStore store =
          RollbackUtxoStore.createOrOpen(
              root, createSettings(RollbackUtxoStore.Origin.INSTANCE, 1));
      store.apply(
          changes(
              previous,
              RollbackUtxoStore.Origin.INSTANCE,
              List.of(),
              List.of(created(ref(0x31, 0), 0x31))));
      for (int index = 2; index <= 4; index++) {
        RollbackUtxoStore.Point next = point(index * 10L, 0x30 + index);
        store.apply(
            changes(
                next, previous, List.of(), List.of(created(ref(0x30 + index, 0), 0x30 + index))));
        previous = next;
      }
      RollbackUtxoStore.Point expected = previous;
      RollbackUtxoStore.Point point5 = point(50, 0x35);
      try (AutoCloseable ignored = RollbackUtxoStoreSupport.crashAtForTest(fault)) {
        assertThrows(
            RollbackUtxoStoreSupport.InjectedFailure.class,
            () ->
                store.apply(
                    changes(point5, expected, List.of(), List.of(created(ref(0x35, 0), 0x35)))));
      }
      store.close();
      try (RollbackUtxoStore recovered =
          RollbackUtxoStore.createOrOpen(root, openSettings(expected, 1))) {
        assertEquals(expected, recovered.settledPoint());
      }
      int expectedRuns = fault == RollbackUtxoStoreSupport.FaultPoint.BEFORE_COMPACTION ? 4 : 1;
      assertEquals(expectedRuns, Manifest.read(root).runs().size());
    }
  }

  @Test
  void rootRenameBetweenGuardAndMutationNeverTouchesReplacement() throws Exception {
    Path root = temporaryDirectory.resolve("rename-root");
    RollbackUtxoStore.Point point1 = point(10, 0x51);
    RollbackUtxoStore.Point point2 = point(20, 0x52);
    RollbackUtxoStore store =
        RollbackUtxoStore.createOrOpen(root, createSettings(RollbackUtxoStore.Origin.INSTANCE, 1));
    store.apply(changes(point1, RollbackUtxoStore.Origin.INSTANCE, List.of(), List.of()));
    Path displaced = temporaryDirectory.resolve("displaced-live-root");
    Path sentinel = root.resolve("sentinel");
    try (AutoCloseable ignored =
        RollbackUtxoStoreSupport.runAtForTest(
            RollbackUtxoStoreSupport.FaultPoint.BEFORE_LSM,
            () -> {
              try {
                Files.move(root, displaced);
                Files.createDirectory(root);
                Files.writeString(sentinel, "replacement");
              } catch (java.io.IOException failure) {
                throw new java.io.UncheckedIOException(failure);
              }
            })) {
      assertThrows(
          RollbackUtxoStore.CorruptStoreException.class,
          () -> store.apply(changes(point2, point1, List.of(), List.of())));
    }
    store.close();
    assertEquals("replacement", Files.readString(sentinel));
    try (var replacement = Files.list(root)) {
      assertEquals(List.of(sentinel), replacement.sorted().toList());
    }
    assertTrue(Files.isDirectory(displaced));
  }

  @Test
  void rootRenameAfterFinalWriteCheckNeverTouchesReplacement() throws Exception {
    Path root = temporaryDirectory.resolve("rename-after-check");
    RollbackUtxoStore.Point point1 = point(10, 0x57);
    RollbackUtxoStore.Point point2 = point(20, 0x58);
    RollbackUtxoStore store =
        RollbackUtxoStore.createOrOpen(root, createSettings(RollbackUtxoStore.Origin.INSTANCE, 1));
    store.apply(changes(point1, RollbackUtxoStore.Origin.INSTANCE, List.of(), List.of()));
    Path displaced = temporaryDirectory.resolve("rename-after-check-displaced");
    Path sentinel = root.resolve("sentinel");
    try (AutoCloseable ignored =
        RollbackUtxoStoreSupport.runAtForTest(
            RollbackUtxoStoreSupport.FaultPoint.SECURE_WRITE_AFTER_FINAL_CHECK,
            () -> {
              try {
                Files.move(root, displaced);
                Files.createDirectory(root);
                Files.writeString(sentinel, "replacement");
              } catch (java.io.IOException failure) {
                throw new java.io.UncheckedIOException(failure);
              }
            })) {
      assertThrows(
          RollbackUtxoStore.CorruptStoreException.class,
          () -> store.apply(changes(point2, point1, List.of(), List.of())));
    }
    store.close();
    assertEquals("replacement", Files.readString(sentinel));
    try (var replacement = Files.list(root)) {
      assertEquals(List.of(sentinel), replacement.sorted().toList());
    }
  }

  @Test
  void survivingRunReplacementBeforeRefreshIsRejected() throws Exception {
    Path root = temporaryDirectory.resolve("surviving-run-replacement");
    RollbackUtxoStore.Point point1 = point(10, 0x67);
    RollbackUtxoStore.Point point2 = point(20, 0x68);
    RollbackUtxoStore.Point point3 = point(30, 0x69);
    RollbackUtxoStore store =
        RollbackUtxoStore.createOrOpen(root, createSettings(RollbackUtxoStore.Origin.INSTANCE, 1));
    store.apply(
        changes(
            point1,
            RollbackUtxoStore.Origin.INSTANCE,
            List.of(),
            List.of(created(ref(0x6A, 0), 0x6A))));
    store.apply(changes(point2, point1, List.of(), List.of(created(ref(0x6B, 0), 0x6B))));
    String surviving = Manifest.read(root).runs().getFirst().name() + ".dat";
    Path file = root.resolve(surviving);
    byte[] contents = Files.readAllBytes(file);
    try (AutoCloseable ignored =
        RollbackUtxoStoreSupport.runAtForTest(
            RollbackUtxoStoreSupport.FaultPoint.AFTER_PROMOTION,
            () -> {
              try {
                Files.delete(file);
                Files.write(file, contents);
              } catch (java.io.IOException failure) {
                throw new java.io.UncheckedIOException(failure);
              }
            })) {
      assertThrows(
          RollbackUtxoStore.CorruptStoreException.class,
          () -> store.apply(changes(point3, point2, List.of(), List.of())));
    }
    store.close();
  }

  @Test
  void recoveryRejectsForeignAndStaleTransitionBindings() throws Exception {
    RollbackUtxoStore.Point point1 = point(10, 0x61);
    RollbackUtxoStore.Point point2 = point(20, 0x62);
    Path foreignRoot = settledRoot("foreign-transition", point1, point2);
    var foreign =
        new RollbackUtxoStoreSupport.Transition(
            new RollbackUtxoStore.ChainIdentity(filled(32, 0x7E)),
            RollbackUtxoStore.Origin.INSTANCE,
            point1,
            new byte[32],
            point2,
            filled(32, 0x63));
    RollbackUtxoStoreSupport.writeTransitionForTest(foreignRoot, foreign);
    assertThrows(
        RollbackUtxoStore.CorruptStoreException.class,
        () -> RollbackUtxoStore.createOrOpen(foreignRoot, openSettings(point1, 1)));

    Path staleRoot = settledRoot("stale-transition", point1, point2);
    var stale =
        new RollbackUtxoStoreSupport.Transition(
            CHAIN,
            RollbackUtxoStore.Origin.INSTANCE,
            new RollbackUtxoStore.Point(point1.slot(), filled(32, 0x7D)),
            new byte[32],
            point2,
            filled(32, 0x64));
    RollbackUtxoStoreSupport.writeTransitionForTest(staleRoot, stale);
    assertThrows(
        RollbackUtxoStore.CorruptStoreException.class,
        () -> RollbackUtxoStore.createOrOpen(staleRoot, openSettings(point1, 1)));

    Path mismatchRoot = temporaryDirectory.resolve("manifest-transition-mismatch");
    try (RollbackUtxoStore ignored =
        RollbackUtxoStore.createOrOpen(
            mismatchRoot, createSettings(RollbackUtxoStore.Origin.INSTANCE, 1))) {}
    var mismatch =
        new RollbackUtxoStoreSupport.Transition(
            CHAIN,
            RollbackUtxoStore.Origin.INSTANCE,
            RollbackUtxoStore.Origin.INSTANCE,
            new byte[32],
            point2,
            filled(32, 0x65));
    RollbackUtxoStoreSupport.writeTransitionForTest(mismatchRoot, mismatch);
    new Manifest(0, point1.slot(), List.of()).write(mismatchRoot);
    assertThrows(
        RollbackUtxoStore.CorruptStoreException.class,
        () ->
            RollbackUtxoStore.createOrOpen(
                mismatchRoot, openSettings(RollbackUtxoStore.Origin.INSTANCE, 1)));
  }

  @Test
  void openRejectsSymlinkedLockAndRunFiles() throws Exception {
    Path lockRoot = temporaryDirectory.resolve("symlink-lock");
    try (RollbackUtxoStore ignored =
        RollbackUtxoStore.createOrOpen(
            lockRoot, createSettings(RollbackUtxoStore.Origin.INSTANCE, 1))) {}
    Path lock = lockRoot.resolve("LOCK");
    Path lockTarget = temporaryDirectory.resolve("lock-target");
    Files.delete(lock);
    Files.writeString(lockTarget, "sentinel");
    Files.createSymbolicLink(lock, lockTarget);
    assertThrows(
        RollbackUtxoStore.CorruptStoreException.class,
        () ->
            RollbackUtxoStore.createOrOpen(
                lockRoot, openSettings(RollbackUtxoStore.Origin.INSTANCE, 1)));
    assertEquals("sentinel", Files.readString(lockTarget));

    RollbackUtxoStore.Point point1 = point(10, 0x71);
    RollbackUtxoStore.Point point2 = point(20, 0x72);
    Path runRoot = temporaryDirectory.resolve("symlink-run");
    try (RollbackUtxoStore store =
        RollbackUtxoStore.createOrOpen(
            runRoot, createSettings(RollbackUtxoStore.Origin.INSTANCE, 1))) {
      store.apply(
          changes(
              point1,
              RollbackUtxoStore.Origin.INSTANCE,
              List.of(),
              List.of(created(ref(0x73, 0), 0x74))));
      store.apply(changes(point2, point1, List.of(), List.of()));
    }
    String runName = Manifest.read(runRoot).runs().getFirst().name();
    Path index = runRoot.resolve(runName + ".idx");
    Path indexTarget = temporaryDirectory.resolve("run-index-target");
    Files.move(index, indexTarget);
    Files.createSymbolicLink(index, indexTarget);
    assertThrows(
        RollbackUtxoStore.CorruptStoreException.class,
        () -> RollbackUtxoStore.createOrOpen(runRoot, openSettings(point1, 1)));
  }

  @Test
  void openRootRenameRaceLeavesReplacementSentinelUntouched() throws Exception {
    Path root = temporaryDirectory.resolve("open-rename");
    try (RollbackUtxoStore ignored =
        RollbackUtxoStore.createOrOpen(
            root, createSettings(RollbackUtxoStore.Origin.INSTANCE, 1))) {}
    Path displaced = temporaryDirectory.resolve("open-displaced");
    Path sentinel = root.resolve("sentinel");
    try (AutoCloseable ignored =
        RollbackUtxoStoreSupport.runAtForTest(
            RollbackUtxoStoreSupport.FaultPoint.OPEN_AFTER_ROOT_CHECK,
            () -> {
              try {
                Files.move(root, displaced);
                Files.createDirectory(root);
                Files.writeString(sentinel, "replacement");
              } catch (java.io.IOException failure) {
                throw new java.io.UncheckedIOException(failure);
              }
            })) {
      assertThrows(
          RollbackUtxoStore.CorruptStoreException.class,
          () ->
              RollbackUtxoStore.createOrOpen(
                  root, openSettings(RollbackUtxoStore.Origin.INSTANCE, 1)));
    }
    assertEquals("replacement", Files.readString(sentinel));
    try (var replacement = Files.list(root)) {
      assertEquals(List.of(sentinel), replacement.sorted().toList());
    }
  }

  @Test
  void bootstrapRejectsCountDuplicatesBoundsAndCleansOwnedPartialState() {
    RollbackUtxoStore.Point base = point(90, 0x29);
    RollbackUtxoStore.OutputRef a = ref(0x2A, 0);
    RollbackUtxoStore.CreatedOutput output = created(a, 0x2B);

    assertBootstrapFails(
        "short",
        base,
        2,
        List.of(output).iterator(),
        RollbackUtxoStore.InvalidBootstrapException.class);
    assertBootstrapFails(
        "long",
        base,
        0,
        List.of(output).iterator(),
        RollbackUtxoStore.InvalidBootstrapException.class);
    assertBootstrapFails(
        "duplicate",
        base,
        2,
        List.of(output, output).iterator(),
        RollbackUtxoStore.InvalidBootstrapException.class);

    RollbackUtxoStore.BootstrapLimits tiny = new RollbackUtxoStore.BootstrapLimits(1, 1, 2, 64);
    Path bounded = temporaryDirectory.resolve("bounded");
    assertThrows(
        RollbackUtxoStore.InvalidBootstrapException.class,
        () ->
            RollbackUtxoStore.bootstrap(
                bounded,
                settings(RollbackUtxoStore.OpenMode.CREATE_NEW, CHAIN, base, 1, 16, tiny),
                base,
                2,
                List.of(output, created(ref(0x2C, 0), 0x2D)).iterator()));
    assertFalse(Files.exists(bounded));

    Path failed = temporaryDirectory.resolve("partial");
    Iterator<RollbackUtxoStore.CreatedOutput> broken =
        new Iterator<>() {
          private int index;

          @Override
          public boolean hasNext() {
            return index < 2;
          }

          @Override
          public RollbackUtxoStore.CreatedOutput next() {
            if (index++ == 0) {
              return output;
            }
            throw new IllegalStateException("source failed");
          }
        };
    assertThrows(
        RollbackUtxoStore.InvalidBootstrapException.class,
        () -> RollbackUtxoStore.bootstrap(failed, createSettings(base, 1), base, 2, broken));
    assertFalse(Files.exists(failed));
    try (var siblings = Files.list(temporaryDirectory)) {
      assertTrue(
          siblings.noneMatch(
              path -> path.getFileName().toString().startsWith(".partial.bootstrap-")));
    } catch (java.io.IOException failure) {
      throw new AssertionError(failure);
    }
  }

  @Test
  void enforcesSingleWriterAndExplicitClose() throws Exception {
    Path root = temporaryDirectory.resolve("single-writer");
    RollbackUtxoStore store =
        RollbackUtxoStore.createOrOpen(root, createSettings(RollbackUtxoStore.Origin.INSTANCE, 2));
    RollbackUtxoStore.Point point1 = point(1, 0x11);
    store.apply(changes(point1, RollbackUtxoStore.Origin.INSTANCE, List.of(), List.of()));

    try (var executor = Executors.newSingleThreadExecutor()) {
      ExecutionException failure =
          assertThrows(
              ExecutionException.class,
              () ->
                  executor
                      .submit(
                          () -> store.apply(changes(point(2, 0x12), point1, List.of(), List.of())))
                      .get());
      assertInstanceOf(RollbackUtxoStore.WrongWriterException.class, failure.getCause());
    }

    store.close();
    store.close();
    assertThrows(RollbackUtxoStore.ClosedStoreException.class, store::tip);
  }

  @Test
  void publicContractContainsOnlyJdkAndFacadeOwnedTypesRecursively() {
    assertPublicSurfaceHasNoForbiddenTypes(RollbackUtxoStore.class, Set.of());
  }

  private void assertBootstrapFails(
      String name,
      RollbackUtxoStore.Point base,
      long declared,
      Iterator<RollbackUtxoStore.CreatedOutput> outputs,
      Class<? extends Throwable> expected) {
    Path root = temporaryDirectory.resolve(name);
    assertThrows(
        expected,
        () -> RollbackUtxoStore.bootstrap(root, createSettings(base, 1), base, declared, outputs));
    assertFalse(Files.exists(root));
  }

  private Path settledRoot(
      String name, RollbackUtxoStore.Point point1, RollbackUtxoStore.Point point2) {
    Path root = temporaryDirectory.resolve(name);
    try (RollbackUtxoStore store =
        RollbackUtxoStore.createOrOpen(
            root, createSettings(RollbackUtxoStore.Origin.INSTANCE, 1))) {
      store.apply(changes(point1, RollbackUtxoStore.Origin.INSTANCE, List.of(), List.of()));
      store.apply(changes(point2, point1, List.of(), List.of()));
    }
    return root;
  }

  private static RollbackUtxoStore.Settings createSettings(
      RollbackUtxoStore.ChainPoint restore, int rollbackBlocks) {
    return settings(RollbackUtxoStore.OpenMode.CREATE_NEW, CHAIN, restore, rollbackBlocks);
  }

  private static RollbackUtxoStore.Settings openSettings(
      RollbackUtxoStore.ChainPoint restore, int rollbackBlocks) {
    return settings(RollbackUtxoStore.OpenMode.OPEN_EXISTING, CHAIN, restore, rollbackBlocks);
  }

  private static RollbackUtxoStore.Settings settings(
      RollbackUtxoStore.OpenMode mode,
      RollbackUtxoStore.ChainIdentity chain,
      RollbackUtxoStore.ChainPoint restore,
      int rollbackBlocks) {
    return settings(
        mode,
        chain,
        restore,
        rollbackBlocks,
        16,
        new RollbackUtxoStore.BootstrapLimits(10_000, 128, 8, 64L * 1024 * 1024));
  }

  private static RollbackUtxoStore.Settings settings(
      RollbackUtxoStore.OpenMode mode,
      RollbackUtxoStore.ChainIdentity chain,
      RollbackUtxoStore.ChainPoint restore,
      int rollbackBlocks,
      int maxChanges,
      RollbackUtxoStore.BootstrapLimits limits) {
    return new RollbackUtxoStore.Settings(mode, chain, restore, rollbackBlocks, maxChanges, limits);
  }

  private static RollbackUtxoStore.BlockChanges changes(
      RollbackUtxoStore.Point point,
      RollbackUtxoStore.ChainPoint predecessor,
      List<RollbackUtxoStore.OutputRef> spent,
      List<RollbackUtxoStore.CreatedOutput> created) {
    return new RollbackUtxoStore.BlockChanges(point, predecessor, spent, created);
  }

  private static RollbackUtxoStore.CreatedOutput created(
      RollbackUtxoStore.OutputRef reference, int marker) {
    return new RollbackUtxoStore.CreatedOutput(reference, output(marker));
  }

  private static byte[] output(int marker) {
    return filled(4, marker);
  }

  private static RollbackUtxoStore.Point point(long slot, int marker) {
    return new RollbackUtxoStore.Point(slot, filled(32, marker));
  }

  private static RollbackUtxoStore.OutputRef ref(int marker, long index) {
    return new RollbackUtxoStore.OutputRef(filled(32, marker), index);
  }

  private static void assertPublicSurfaceHasNoForbiddenTypes(Class<?> root, Set<Class<?>> visited) {
    if (visited.contains(root)) {
      return;
    }
    Set<Class<?>> nextVisited = new java.util.HashSet<>(visited);
    nextVisited.add(root);
    for (Constructor<?> constructor : root.getDeclaredConstructors()) {
      if (Modifier.isPublic(constructor.getModifiers())) {
        for (Type type : constructor.getGenericParameterTypes()) {
          assertAllowed(type, nextVisited);
        }
      }
    }
    for (Method method : root.getDeclaredMethods()) {
      if (Modifier.isPublic(method.getModifiers())) {
        assertAllowed(method.getGenericReturnType(), nextVisited);
        for (Type type : method.getGenericParameterTypes()) {
          assertAllowed(type, nextVisited);
        }
      }
    }
    for (Field field : root.getDeclaredFields()) {
      if (Modifier.isPublic(field.getModifiers())) {
        assertAllowed(field.getGenericType(), nextVisited);
      }
    }
    for (Class<?> nested : root.getDeclaredClasses()) {
      if (Modifier.isPublic(nested.getModifiers())) {
        assertPublicSurfaceHasNoForbiddenTypes(nested, nextVisited);
      }
    }
  }

  private static void assertAllowed(Type type, Set<Class<?>> visited) {
    if (type instanceof Class<?> clazz) {
      assertFalse(
          FORBIDDEN_PUBLIC_TYPE_NAMES.contains(clazz.getName()),
          () -> "forbidden public type " + clazz.getName());
      if (clazz.isArray()) {
        assertAllowed(clazz.getComponentType(), visited);
      } else if (clazz.getName().startsWith(RollbackUtxoStore.class.getName() + "$")) {
        assertPublicSurfaceHasNoForbiddenTypes(clazz, visited);
      }
    } else if (type instanceof ParameterizedType parameterized) {
      assertAllowed(parameterized.getRawType(), visited);
      for (Type argument : parameterized.getActualTypeArguments()) {
        assertAllowed(argument, visited);
      }
    } else if (type instanceof GenericArrayType array) {
      assertAllowed(array.getGenericComponentType(), visited);
    } else if (type instanceof WildcardType wildcard) {
      Arrays.stream(wildcard.getUpperBounds()).forEach(bound -> assertAllowed(bound, visited));
      Arrays.stream(wildcard.getLowerBounds()).forEach(bound -> assertAllowed(bound, visited));
    }
  }

  private static byte[] filled(int size, int marker) {
    byte[] bytes = new byte[size];
    Arrays.fill(bytes, (byte) marker);
    return bytes;
  }
}
