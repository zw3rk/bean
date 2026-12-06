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

import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.io.UncheckedIOException;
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
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class SettledBlockReaderTest {

  private static final Set<String> FORBIDDEN_PUBLIC_TYPE_NAMES =
      Set.of(
          "com.zw3rk.bean.storage.ImmutableDb",
          "com.zw3rk.bean.storage.LsmUtxoStore",
          "com.zw3rk.bean.storage.RawUtxoStore",
          "com.zw3rk.bean.storage.UtxoRun",
          "com.zw3rk.bean.storage.BloomFilter",
          "java.lang.foreign.MemorySegment",
          "java.nio.ByteBuffer",
          "java.util.concurrent.locks.Lock",
          "java.lang.Thread");

  @TempDir Path temporaryDirectory;

  @Test
  void readsOwnedBlocksByNumberHashAndImmutableCursor() {
    Path root = temporaryDirectory.resolve("immutable");
    byte[] hash0 = filled(32, 0x10);
    byte[] hash1 = filled(32, 0x11);
    byte[] header0 = new byte[] {(byte) 0x81, 0x00};
    byte[] body0 = new byte[] {(byte) 0x82, 0x00, 0x01};
    try (ImmutableDb db = new ImmutableDb(root)) {
      db.append(40, 100, hash0, header0, body0);
      db.append(
          41, 101, hash1, new byte[] {(byte) 0x81, 0x01}, new byte[] {(byte) 0x82, 0x01, 0x02});
    }

    try (SettledBlockReader reader = SettledBlockReader.open(root)) {
      assertEquals(2, reader.size());
      assertEquals(
          new SettledBlockReader.Frontier(
              2,
              Optional.of(new SettledBlockReader.Point(100, hash0)),
              Optional.of(new SettledBlockReader.Point(101, hash1))),
          reader.frontier());
      SettledBlockReader.Block first = reader.first().orElseThrow();
      assertEquals(40, first.blockNumber());
      assertEquals(100, first.point().slot());
      assertArrayEquals(hash0, first.point().hash());
      assertArrayEquals(header0, first.headerCbor());
      assertArrayEquals(body0, first.bodyCbor());
      assertEquals(first, reader.read(40).orElseThrow());
      assertEquals(first, reader.find(hash0).orElseThrow());
      assertEquals(40, reader.blockNumber(hash0).orElseThrow());
      assertEquals(41, reader.tip().orElseThrow().blockNumber());

      SettledBlockReader.Cursor cursor = reader.firstCursor();
      SettledBlockReader.Next firstRead =
          assertInstanceOf(SettledBlockReader.Next.class, reader.read(cursor));
      assertEquals(first, firstRead.block());
      assertEquals(new SettledBlockReader.Cursor(41), firstRead.nextCursor());
      SettledBlockReader.Next secondRead =
          assertInstanceOf(SettledBlockReader.Next.class, reader.read(firstRead.nextCursor()));
      SettledBlockReader.EndOfStream end =
          assertInstanceOf(
              SettledBlockReader.EndOfStream.class, reader.read(secondRead.nextCursor()));
      assertEquals(new SettledBlockReader.Cursor(42), end.cursor());

      SettledBlockReader.Point point = new SettledBlockReader.Point(100, hash0);
      SettledBlockReader.FollowingCursor following =
          assertInstanceOf(SettledBlockReader.FollowingCursor.class, reader.cursorAfter(point));
      assertEquals(new SettledBlockReader.Cursor(41), following.cursor());
      assertInstanceOf(
          SettledBlockReader.UnknownPoint.class,
          reader.cursorAfter(new SettledBlockReader.Point(999, hash0)),
          "a matching hash at the wrong slot is not the requested point");

      byte[] leakedHash = first.point().hash();
      byte[] leakedHeader = first.headerCbor();
      byte[] leakedBody = first.bodyCbor();
      leakedHash[0] ^= 0x7F;
      leakedHeader[0] ^= 0x7F;
      leakedBody[0] ^= 0x7F;
      assertArrayEquals(hash0, reader.read(40).orElseThrow().point().hash());
      assertArrayEquals(header0, reader.read(40).orElseThrow().headerCbor());
      assertArrayEquals(body0, reader.read(40).orElseThrow().bodyCbor());
    }
  }

  @Test
  void acceptsContiguousBlocksAtTheSameSlot() {
    Path root = temporaryDirectory.resolve("same-slot");
    byte[] ebbHash = filled(32, 0x12);
    byte[] blockHash = filled(32, 0x13);
    try (ImmutableDb db = new ImmutableDb(root)) {
      // CN29: the store admits a repeated slot only as the Byron EBB (arm 0) then a main block (1).
      db.append(40, 43_200, ebbHash, new byte[] {0x00}, new byte[] {(byte) 0x82, 0x00, 0x01});
      db.append(41, 43_200, blockHash, new byte[] {0x02}, new byte[] {(byte) 0x82, 0x01, 0x03});
    }

    try (SettledBlockReader reader = SettledBlockReader.open(root)) {
      assertEquals(40, reader.first().orElseThrow().blockNumber());
      assertEquals(41, reader.tip().orElseThrow().blockNumber());
      assertEquals(43_200, reader.read(40).orElseThrow().point().slot());
      assertEquals(43_200, reader.read(41).orElseThrow().point().slot());
    }
  }

  @Test
  void rejectsDecreasingSlots() {
    Path root = temporaryDirectory.resolve("decreasing-slot");
    // CN29: ImmutableDb.append now refuses a decreasing slot itself, so the corrupt store is laid
    // down as raw segment framing (the reader's open is what is under test).
    try {
      Files.createDirectories(root);
      try (var out =
          new java.io.DataOutputStream(Files.newOutputStream(root.resolve("seg-00000000.dat")))) {
        long[][] records = {{40, 101}, {41, 100}};
        for (int i = 0; i < records.length; i++) {
          out.writeLong(records[i][0]);
          out.writeLong(records[i][1]);
          out.writeInt(32);
          out.write(filled(32, 0x14 + i));
          out.writeInt(1);
          out.write(i * 2);
          out.writeInt(1);
          out.write(i * 2 + 1);
        }
      }
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException(e);
    }

    assertThrows(
        SettledBlockReader.CorruptStoreException.class, () -> SettledBlockReader.open(root));
  }

  @Test
  void makesMissingBlocksAndEmptyEndOfStreamExplicit() {
    Path root = temporaryDirectory.resolve("empty");
    try (ImmutableDb ignored = new ImmutableDb(root)) {
      // establish a valid, empty store
    }

    try (SettledBlockReader reader = SettledBlockReader.open(root)) {
      assertTrue(reader.first().isEmpty());
      assertTrue(reader.tip().isEmpty());
      assertTrue(reader.read(0).isEmpty());
      assertTrue(reader.find(filled(32, 0x22)).isEmpty());
      assertTrue(reader.blockNumber(filled(32, 0x22)).isEmpty());
      SettledBlockReader.EndOfStream end =
          assertInstanceOf(SettledBlockReader.EndOfStream.class, reader.read(reader.firstCursor()));
      assertEquals(reader.firstCursor(), end.cursor());
    }
  }

  @Test
  void cursorBeforeRetainedFloorAndLongMaxTipAreExplicit() {
    Path root = temporaryDirectory.resolve("cursor-boundaries");
    try (ImmutableDb db = new ImmutableDb(root)) {
      db.append(Long.MAX_VALUE, 100, filled(32, 0x25), new byte[] {1}, new byte[] {2});
    }

    try (SettledBlockReader reader = SettledBlockReader.open(root)) {
      SettledBlockReader.BeforeRetainedFloor before =
          assertInstanceOf(
              SettledBlockReader.BeforeRetainedFloor.class,
              reader.read(new SettledBlockReader.Cursor(Long.MAX_VALUE - 1)));
      assertEquals(new SettledBlockReader.Cursor(Long.MAX_VALUE), before.firstRetainedCursor());

      SettledBlockReader.TerminalBlock terminal =
          assertInstanceOf(
              SettledBlockReader.TerminalBlock.class,
              reader.read(new SettledBlockReader.Cursor(Long.MAX_VALUE)));
      assertEquals(Long.MAX_VALUE, terminal.block().blockNumber());
      SettledBlockReader.TerminalPoint terminalPoint =
          assertInstanceOf(
              SettledBlockReader.TerminalPoint.class,
              reader.cursorAfter(new SettledBlockReader.Point(100, filled(32, 0x25))));
      assertEquals(new SettledBlockReader.Point(100, filled(32, 0x25)), terminalPoint.point());
    }
  }

  @Test
  void openingIsReadOnlyBoundedAndFailClosed() throws IOException {
    Path missing = temporaryDirectory.resolve("missing");
    assertThrows(
        SettledBlockReader.InvalidStoreRootException.class, () -> SettledBlockReader.open(missing));

    Path regularFile = temporaryDirectory.resolve("not-a-directory");
    Files.writeString(regularFile, "not a store");
    assertThrows(
        SettledBlockReader.InvalidStoreRootException.class,
        () -> SettledBlockReader.open(regularFile));

    Path target = temporaryDirectory.resolve("target");
    try (ImmutableDb ignored = new ImmutableDb(target)) {
      // valid target, but the public root must not be a symlink
    }
    Path symlink = temporaryDirectory.resolve("link");
    Files.createSymbolicLink(symlink, target);
    assertThrows(
        SettledBlockReader.InvalidStoreRootException.class, () -> SettledBlockReader.open(symlink));

    Path corrupt = temporaryDirectory.resolve("corrupt");
    Files.createDirectories(corrupt);
    Path segmentTarget = temporaryDirectory.resolve("segment-target");
    Files.write(segmentTarget, new byte[] {0x01, 0x02, 0x03});
    Files.createSymbolicLink(corrupt.resolve("seg-00000000.dat"), segmentTarget);
    assertThrows(
        SettledBlockReader.CorruptStoreException.class, () -> SettledBlockReader.open(corrupt));

    Path tooLarge = temporaryDirectory.resolve("too-large");
    try (ImmutableDb db = new ImmutableDb(tooLarge)) {
      db.append(0, 0, filled(32, 0x31), new byte[] {0x00}, new byte[] {0x01});
      db.append(1, 1, filled(32, 0x32), new byte[] {0x00}, new byte[] {0x01});
    }
    assertThrows(
        SettledBlockReader.CorruptStoreException.class,
        () -> SettledBlockReader.open(tooLarge, new SettledBlockReader.Settings(1)));
  }

  @Test
  void rejectsForeignEmptyRootsTruncatedTailsAndMalformedStoredValues() throws Exception {
    Path foreign = temporaryDirectory.resolve("foreign");
    Files.createDirectories(foreign);
    Files.writeString(foreign.resolve("README"), "not a settled store");
    assertThrows(
        SettledBlockReader.CorruptStoreException.class, () -> SettledBlockReader.open(foreign));

    Path truncated = temporaryDirectory.resolve("truncated");
    try (ImmutableDb db = new ImmutableDb(truncated)) {
      db.append(0, 10, filled(32, 0x51), new byte[] {1}, new byte[] {2, 3});
      db.append(1, 11, filled(32, 0x52), new byte[] {4}, new byte[] {5, 6});
    }
    Files.delete(truncated.resolve("index"));
    Path segment = truncated.resolve("seg-00000000.dat");
    try (var channel =
        java.nio.channels.FileChannel.open(segment, java.nio.file.StandardOpenOption.WRITE)) {
      channel.truncate(Files.size(segment) - 1);
    }
    assertThrows(
        SettledBlockReader.CorruptStoreException.class, () -> SettledBlockReader.open(truncated));

    Path malformed = temporaryDirectory.resolve("malformed");
    writeRawSegment(malformed, 0, -1, filled(31, 0x61), new byte[] {1}, new byte[] {2});
    assertThrows(
        SettledBlockReader.CorruptStoreException.class,
        () -> {
          try (SettledBlockReader reader = SettledBlockReader.open(malformed)) {
            reader.tip();
          }
        });
  }

  @Test
  void closeWaitsForAnActiveReadBeforeReleasingTheStore() throws Exception {
    Path root = temporaryDirectory.resolve("serialized-close");
    try (ImmutableDb db = new ImmutableDb(root)) {
      db.append(0, 1, filled(32, 0x71), new byte[] {1}, new byte[] {2});
    }
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    SettledBlockReader reader =
        SettledBlockReader.openForTest(
            root,
            () -> {
              entered.countDown();
              try {
                assertTrue(release.await(5, TimeUnit.SECONDS));
              } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
              }
            });

    try (var executor = Executors.newFixedThreadPool(2)) {
      var read = executor.submit(() -> reader.read(0).orElseThrow());
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      var close = executor.submit(reader::close);
      Thread.sleep(50);
      assertFalse(close.isDone(), "close must wait for the active materialisation");
      release.countDown();
      assertEquals(0, read.get().blockNumber());
      close.get();
    }
  }

  @Test
  void closeIsIdempotentAndClosedOperationsAreExplicit() {
    Path root = temporaryDirectory.resolve("close");
    try (ImmutableDb ignored = new ImmutableDb(root)) {
      // establish store
    }
    SettledBlockReader reader = SettledBlockReader.open(root);
    reader.close();
    reader.close();
    assertThrows(SettledBlockReader.ClosedStoreException.class, reader::size);
    assertThrows(
        SettledBlockReader.ClosedStoreException.class,
        () -> reader.read(new SettledBlockReader.Cursor(0)));
  }

  @Test
  void publicContractContainsOnlyJdkAndFacadeOwnedTypes() {
    assertPublicSurfaceHasNoForbiddenTypes(SettledBlockReader.class, Set.of());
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
      } else if (clazz.getName().startsWith("com.zw3rk.bean.storage.api.")) {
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

  private static void writeRawSegment(
      Path root, long blockNumber, long slot, byte[] hash, byte[] header, byte[] body) {
    try {
      Files.createDirectories(root);
      try (var out =
          new java.io.DataOutputStream(Files.newOutputStream(root.resolve("seg-00000000.dat")))) {
        out.writeLong(blockNumber);
        out.writeLong(slot);
        out.writeInt(hash.length);
        out.write(hash);
        out.writeInt(header.length);
        out.write(header);
        out.writeInt(body.length);
        out.write(body);
      }
    } catch (IOException failure) {
      throw new UncheckedIOException(failure);
    }
  }

  private static byte[] filled(int size, int marker) {
    byte[] bytes = new byte[size];
    Arrays.fill(bytes, (byte) marker);
    return bytes;
  }
}
