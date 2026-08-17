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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class RollbackUtxoStoreSupportTest {

  @TempDir Path temporaryDirectory;

  @Test
  void metadataRoundTripsExactChainBaseSettledAndFingerprintAtomically() throws Exception {
    Path root = temporaryDirectory.resolve("metadata");
    Files.createDirectories(root);
    RollbackUtxoStoreSupport.ChainMetadata metadata =
        new RollbackUtxoStoreSupport.ChainMetadata(
            new RollbackUtxoStore.ChainIdentity(filled(32, 0x11)),
            RollbackUtxoStore.Origin.INSTANCE,
            new RollbackUtxoStore.Point(42, filled(32, 0x12)),
            filled(32, 0x13));

    RollbackUtxoStoreSupport.writeMetadata(root, metadata);

    assertEquals(metadata, RollbackUtxoStoreSupport.readMetadata(root));
    assertFalse(Files.exists(root.resolve(RollbackUtxoStoreSupport.METADATA_TEMP_FILE)));
  }

  @Test
  void metadataRejectsTamperTruncationForeignVersionAndSymlink() throws Exception {
    Path root = temporaryDirectory.resolve("tamper");
    Files.createDirectories(root);
    RollbackUtxoStoreSupport.ChainMetadata metadata =
        new RollbackUtxoStoreSupport.ChainMetadata(
            new RollbackUtxoStore.ChainIdentity(filled(32, 0x21)),
            RollbackUtxoStore.Origin.INSTANCE,
            RollbackUtxoStore.Origin.INSTANCE,
            new byte[32]);
    RollbackUtxoStoreSupport.writeMetadata(root, metadata);
    Path file = root.resolve(RollbackUtxoStoreSupport.METADATA_FILE);
    byte[] original = Files.readAllBytes(file);

    byte[] tampered = original.clone();
    tampered[tampered.length / 2] ^= 0x7F;
    Files.write(file, tampered);
    assertThrows(
        RollbackUtxoStore.CorruptStoreException.class,
        () -> RollbackUtxoStoreSupport.readMetadata(root));

    Files.write(file, Arrays.copyOf(original, original.length - 1));
    assertThrows(
        RollbackUtxoStore.CorruptStoreException.class,
        () -> RollbackUtxoStoreSupport.readMetadata(root));

    byte[] foreignVersion = original.clone();
    foreignVersion[7] ^= 0x01;
    Files.write(file, foreignVersion);
    assertThrows(
        RollbackUtxoStore.CorruptStoreException.class,
        () -> RollbackUtxoStoreSupport.readMetadata(root));

    Files.delete(file);
    Path target = temporaryDirectory.resolve("metadata-target");
    Files.write(target, original);
    Files.createSymbolicLink(file, target);
    assertThrows(
        RollbackUtxoStore.CorruptStoreException.class,
        () -> RollbackUtxoStoreSupport.readMetadata(root));
  }

  @Test
  void transitionRoundTripsBindingAndRejectsTamperMalformedAndForeignState() throws Exception {
    Path root = temporaryDirectory.resolve("transition");
    Files.createDirectories(root);
    RollbackUtxoStoreSupport.Transition transition =
        new RollbackUtxoStoreSupport.Transition(
            new RollbackUtxoStore.ChainIdentity(filled(32, 0x61)),
            RollbackUtxoStore.Origin.INSTANCE,
            RollbackUtxoStore.Origin.INSTANCE,
            new byte[32],
            new RollbackUtxoStore.Point(42, filled(32, 0x62)),
            filled(32, 0x63));
    RollbackUtxoStoreSupport.writeTransitionForTest(root, transition);
    assertEquals(transition, RollbackUtxoStoreSupport.readTransitionForTest(root));

    Path file = root.resolve(RollbackUtxoStoreSupport.TRANSITION_FILE);
    byte[] encoded = Files.readAllBytes(file);
    encoded[encoded.length / 2] ^= 0x7F;
    Files.write(file, encoded);
    assertThrows(
        RollbackUtxoStore.CorruptStoreException.class,
        () -> RollbackUtxoStoreSupport.readTransitionForTest(root));

    Files.write(file, new byte[] {1, 2, 3});
    assertThrows(
        RollbackUtxoStore.CorruptStoreException.class,
        () -> RollbackUtxoStoreSupport.readTransitionForTest(root));
  }

  @Test
  void metadataRejectsOversizeBeforeAllocatingItsBody() throws Exception {
    Path root = temporaryDirectory.resolve("oversize-metadata");
    Files.createDirectories(root);
    long maximum = RollbackUtxoStoreSupport.maximumMetadataBytesForTest();
    try (var channel =
        java.nio.channels.FileChannel.open(
            root.resolve(RollbackUtxoStoreSupport.METADATA_FILE),
            java.nio.file.StandardOpenOption.CREATE_NEW,
            java.nio.file.StandardOpenOption.WRITE)) {
      channel.position(maximum);
      channel.write(java.nio.ByteBuffer.wrap(new byte[] {1}));
    }
    assertThrows(
        RollbackUtxoStore.CorruptStoreException.class,
        () -> RollbackUtxoStoreSupport.readMetadata(root));
  }

  @Test
  void externalBootstrapSortIsBoundedMultiPassAndByteExact() throws Exception {
    RollbackUtxoStore.BootstrapLimits limits =
        new RollbackUtxoStore.BootstrapLimits(20, 2, 2, 1_000_000);
    List<RollbackUtxoStore.CreatedOutput> inputs = new ArrayList<>();
    for (int marker : List.of(9, 2, 7, 1, 6, 3, 8, 4, 5)) {
      inputs.add(
          new RollbackUtxoStore.CreatedOutput(
              new RollbackUtxoStore.OutputRef(filled(32, marker), marker),
              filled(marker + 1, marker)));
    }

    try (RollbackUtxoStoreSupport.PreparedBootstrap prepared =
        RollbackUtxoStoreSupport.prepareBootstrap(
            temporaryDirectory, "target", inputs.iterator(), inputs.size(), limits)) {
      assertEquals(inputs.size(), prepared.outputCount());
      assertTrue(prepared.maximumChunkEntriesObserved() <= limits.maximumChunkOutputs());
      assertTrue(prepared.maximumMergeFanInObserved() <= limits.maximumMergeFanIn());
      assertTrue(prepared.maximumTemporaryBytesObserved() <= limits.maximumTemporaryBytes());

      List<UtxoRun.Entry> sorted = new ArrayList<>();
      prepared.sortedEntries().forEachRemaining(sorted::add);
      assertEquals(inputs.size(), sorted.size());
      for (int i = 0; i < sorted.size(); i++) {
        int marker = i + 1;
        assertArrayEquals(filled(32, marker), sorted.get(i).txId());
        assertEquals(marker, sorted.get(i).ix());
        assertArrayEquals(filled(marker + 1, marker), sorted.get(i).value());
      }
    }
  }

  @Test
  void externalBootstrapRejectsDuplicatesAndExactCountMismatch() {
    RollbackUtxoStore.BootstrapLimits limits =
        new RollbackUtxoStore.BootstrapLimits(20, 2, 2, 1_000_000);
    RollbackUtxoStore.CreatedOutput output =
        new RollbackUtxoStore.CreatedOutput(
            new RollbackUtxoStore.OutputRef(filled(32, 0x31), 0), filled(4, 0x32));

    assertThrows(
        RollbackUtxoStore.InvalidBootstrapException.class,
        () ->
            RollbackUtxoStoreSupport.prepareBootstrap(
                temporaryDirectory, "duplicate", List.of(output, output).iterator(), 2, limits));
    assertThrows(
        RollbackUtxoStore.InvalidBootstrapException.class,
        () ->
            RollbackUtxoStoreSupport.prepareBootstrap(
                temporaryDirectory, "short", List.of(output).iterator(), 2, limits));
    assertThrows(
        RollbackUtxoStore.InvalidBootstrapException.class,
        () ->
            RollbackUtxoStoreSupport.prepareBootstrap(
                temporaryDirectory, "long", List.of(output).iterator(), 0, limits));
  }

  @Test
  void externalBootstrapChecksProjectedBytesBeforeWritingTheNextRecord() throws Exception {
    RollbackUtxoStore.BootstrapLimits limits = new RollbackUtxoStore.BootstrapLimits(2, 2, 2, 64);
    var first =
        new RollbackUtxoStore.CreatedOutput(
            new RollbackUtxoStore.OutputRef(filled(32, 0x71), 0), new byte[0]);
    var second =
        new RollbackUtxoStore.CreatedOutput(
            new RollbackUtxoStore.OutputRef(filled(32, 0x72), 0), new byte[0]);
    AtomicInteger writes = new AtomicInteger();
    try (AutoCloseable ignored =
        RollbackUtxoStoreSupport.runAtForTest(
            RollbackUtxoStoreSupport.FaultPoint.BEFORE_BOOTSTRAP_RECORD_WRITE,
            writes::incrementAndGet)) {
      assertThrows(
          RollbackUtxoStore.InvalidBootstrapException.class,
          () ->
              RollbackUtxoStoreSupport.prepareBootstrap(
                  temporaryDirectory, "projected", List.of(first, second).iterator(), 2, limits));
    }
    assertEquals(1, writes.get(), "the over-bound second record must never be written");
  }

  @Test
  void cleanupNeverDeletesAnUnexpectedStagingReplacement() throws Exception {
    RollbackUtxoStore.BootstrapLimits limits =
        new RollbackUtxoStore.BootstrapLimits(20, 2, 2, 1_000_000);
    RollbackUtxoStore.CreatedOutput output =
        new RollbackUtxoStore.CreatedOutput(
            new RollbackUtxoStore.OutputRef(filled(32, 0x41), 0), filled(4, 0x42));
    RollbackUtxoStoreSupport.PreparedBootstrap prepared =
        RollbackUtxoStoreSupport.prepareBootstrap(
            temporaryDirectory, "replacement", List.of(output).iterator(), 1, limits);
    Path owned = prepared.stagingRootForTest();
    Path displaced = temporaryDirectory.resolve("displaced-owned-staging");
    Files.move(owned, displaced, StandardCopyOption.ATOMIC_MOVE);
    Files.createDirectories(owned);
    Path sentinel = owned.resolve("sentinel");
    Files.writeString(sentinel, "must survive");

    assertThrows(RollbackUtxoStore.UnsafeCleanupException.class, prepared::close);
    assertTrue(Files.isRegularFile(sentinel));
    assertTrue(Files.isDirectory(displaced));
  }

  @Test
  void cleanupRaceAfterFinalCheckPreservesReplacement() throws Exception {
    RollbackUtxoStore.BootstrapLimits limits =
        new RollbackUtxoStore.BootstrapLimits(20, 2, 2, 1_000_000);
    RollbackUtxoStore.CreatedOutput output =
        new RollbackUtxoStore.CreatedOutput(
            new RollbackUtxoStore.OutputRef(filled(32, 0x51), 0), filled(4, 0x52));
    RollbackUtxoStoreSupport.PreparedBootstrap prepared =
        RollbackUtxoStoreSupport.prepareBootstrap(
            temporaryDirectory, "cleanup-race", List.of(output).iterator(), 1, limits);
    Path owned = prepared.stagingRootForTest();
    Path displaced = temporaryDirectory.resolve("cleanup-race-displaced");
    Path sentinel = owned.resolve("sentinel");
    try (AutoCloseable ignored =
        RollbackUtxoStoreSupport.runAtForTest(
            RollbackUtxoStoreSupport.FaultPoint.STAGING_CLEANUP_AFTER_FINAL_CHECK,
            () -> {
              try {
                Files.move(owned, displaced, StandardCopyOption.ATOMIC_MOVE);
                Files.createDirectory(owned);
                Files.writeString(sentinel, "replacement");
              } catch (java.io.IOException failure) {
                throw new java.io.UncheckedIOException(failure);
              }
            })) {
      assertThrows(RollbackUtxoStore.UnsafeCleanupException.class, prepared::close);
    }
    assertEquals("replacement", Files.readString(sentinel));
  }

  @Test
  void bootstrapParentCooperativeLockRejectsConcurrentPreparation() throws Exception {
    RollbackUtxoStore.BootstrapLimits limits =
        new RollbackUtxoStore.BootstrapLimits(20, 2, 2, 1_000_000);
    try (RollbackUtxoStoreSupport.PreparedBootstrap first =
        RollbackUtxoStoreSupport.prepareBootstrap(
            temporaryDirectory,
            "first",
            List.<RollbackUtxoStore.CreatedOutput>of().iterator(),
            0,
            limits)) {
      assertThrows(
          RollbackUtxoStore.InvalidBootstrapException.class,
          () ->
              RollbackUtxoStoreSupport.prepareBootstrap(
                  temporaryDirectory,
                  "second",
                  List.<RollbackUtxoStore.CreatedOutput>of().iterator(),
                  0,
                  limits));
    }
  }

  // ---- the open-handle registry -----------------------------------------------------------------
  // The registry used to be a ThreadLocal list: SecureDirectory registered on the OPENING thread
  // and close() removed from the CLOSING thread's list. A cross-thread open/close (a settler, a
  // shutdown hook, any executor) therefore stranded the closed handle — and its whole Path graph —
  // in the opener's list for that thread's lifetime, and left crashAtForTest's durability model
  // modelling a directory that was already closed.

  @Test
  void aDirectoryClosedOnAnotherThreadLeavesNoStrandedRegistration() throws Exception {
    Path root = temporaryDirectory.resolve("cross-thread");
    Files.createDirectories(root);
    int before = RollbackUtxoStoreSupport.openDirectoryCountForTest();

    // Open on one thread...
    java.util.concurrent.atomic.AtomicReference<RollbackUtxoStoreSupport.SecureDirectory> handle =
        new java.util.concurrent.atomic.AtomicReference<>();
    Thread opener =
        new Thread(() -> handle.set(RollbackUtxoStoreSupport.SecureDirectory.open(root)), "opener");
    opener.start();
    opener.join();
    assertEquals(
        before + 1,
        RollbackUtxoStoreSupport.openDirectoryCountForTest(),
        "an open handle is visible from every thread, not only its opener");

    // ...and close it on another.
    Thread closer = new Thread(() -> handle.get().close(), "closer");
    closer.start();
    closer.join();

    // Observed from a THIRD thread (and from the test thread) the handle must be fully deregistered.
    java.util.concurrent.atomic.AtomicInteger fromElsewhere =
        new java.util.concurrent.atomic.AtomicInteger(-1);
    Thread observer =
        new Thread(
            () -> fromElsewhere.set(RollbackUtxoStoreSupport.openDirectoryCountForTest()),
            "observer");
    observer.start();
    observer.join();
    assertEquals(
        before,
        RollbackUtxoStoreSupport.openDirectoryCountForTest(),
        "a cross-thread close must deregister the handle, not strand it");
    assertEquals(before, fromElsewhere.get(), "and it is deregistered for every thread");
  }

  @Test
  void aSameThreadOpenAndCloseStillBalancesTheRegistry() {
    Path root = temporaryDirectory.resolve("same-thread");
    try {
      Files.createDirectories(root);
    } catch (java.io.IOException failure) {
      throw new java.io.UncheckedIOException(failure);
    }
    int before = RollbackUtxoStoreSupport.openDirectoryCountForTest();
    RollbackUtxoStoreSupport.SecureDirectory directory =
        RollbackUtxoStoreSupport.SecureDirectory.open(root);
    assertEquals(before + 1, RollbackUtxoStoreSupport.openDirectoryCountForTest());
    directory.close();
    assertEquals(before, RollbackUtxoStoreSupport.openDirectoryCountForTest());
    directory.close(); // idempotent: a second close must not double-deregister anything
    assertEquals(before, RollbackUtxoStoreSupport.openDirectoryCountForTest());
  }

  private static byte[] filled(int size, int marker) {
    byte[] bytes = new byte[size];
    Arrays.fill(bytes, (byte) marker);
    return bytes;
  }
}
