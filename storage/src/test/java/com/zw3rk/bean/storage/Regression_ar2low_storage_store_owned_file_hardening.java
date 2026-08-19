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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The 2026-08-18 second-pass storage Low findings, as executable invariants.
 *
 * <ul>
 *   <li><b>NOFOLLOW inconsistency.</b> {@code ImmutableDb} refused a symlinked segment and a
 *       symlinked {@code index} but published the sidecar through a <em>followed</em> {@code
 *       index.tmp}; {@code EbTxStore} and {@code VolatileDb} followed links on every open. A symlink
 *       standing where a store-owned file belongs is a redirection attempt, and following it turns
 *       an append (or a {@code TRUNCATE_EXISTING}) into a write anywhere the link points.
 *   <li><b>{@code EbTxStore.close()} unsynchronized</b> while {@code put}/{@code pruneBelow} hold
 *       the monitor — the LOWLVL-7 shape, unfixed here.
 *   <li><b>{@code VolatileDb}</b> accepted negative block numbers (which its own scan then refuses,
 *       so they could never come back) and healed a torn tail only in memory.
 * </ul>
 */
final class Regression_ar2low_storage_store_owned_file_hardening {

  private static byte[] hash(int b) {
    byte[] h = new byte[32];
    h[31] = (byte) b;
    return h;
  }

  /** Place {@code link} as a symlink to a decoy file, or skip the test where that is impossible. */
  private static Path linkTo(Path link, Path decoy) throws IOException {
    Files.write(decoy, new byte[0]);
    try {
      Files.createSymbolicLink(link, decoy);
    } catch (UnsupportedOperationException | IOException unsupported) {
      Assumptions.abort("this filesystem cannot create symbolic links");
    }
    return decoy;
  }

  // ---- close() must serialise with the mutating methods ------------------------------------------

  @Test
  void ebTxStoreCloseIsSynchronizedAgainstPutAndPrune() throws Exception {
    assertTrue(
        Modifier.isSynchronized(EbTxStore.class.getDeclaredMethod("close").getModifiers()),
        "EbTxStore.close() must be synchronized: put/pruneBelow mutate under the same monitor, so"
            + " an unsynchronized close can close the channel mid-append or force+close a channel a"
            + " concurrent prune has already superseded (leaking the replacement)");
  }

  @Test
  void volatileDbCloseIsSynchronizedAgainstPut() throws Exception {
    assertTrue(
        Modifier.isSynchronized(VolatileDb.class.getDeclaredMethod("close").getModifiers()),
        "VolatileDb.close() must be synchronized so it cannot close the channel mid-append");
  }

  // ---- no store-owned file is ever opened through a symlink --------------------------------------

  @Test
  void theImmutableSidecarIsNotPublishedThroughASymlinkedTempFile(@TempDir Path dir)
      throws Exception {
    Path store = dir.resolve("immutable");
    Files.createDirectories(store);
    Path decoy = linkTo(store.resolve("index.tmp"), dir.resolve("decoy"));

    ImmutableDb db = new ImmutableDb(store);
    db.append(0, 0, hash(0), new byte[] {1}, new byte[] {2});
    // close() is what publishes the sidecar; it must fail closed rather than write through the link.
    assertThrows(
        StorageException.class, db::close, "the sidecar temp file must not follow a symbolic link");
    assertEquals(0, Files.size(decoy), "and nothing may be written through it");
  }

  @Test
  void theEbTxStoreDataFileIsNotOpenedThroughASymlink(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("ebtx");
    Files.createDirectories(store);
    Path decoy = linkTo(store.resolve(EbTxStore.DATA_FILE), dir.resolve("decoy"));

    assertThrows(
        StorageException.class,
        () -> new EbTxStore(store),
        "a symlink where the EB data file belongs is a redirection attempt, not a layout");
    assertEquals(0, Files.size(decoy), "and nothing may be written through it");
  }

  @Test
  void theEbTxStorePruneStagingFileIsNotOpenedThroughASymlink(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("ebtx");
    Path decoy = dir.resolve("decoy");
    try (EbTxStore ebtx = new EbTxStore(store)) {
      ebtx.put(10, hash(1), List.of(new byte[] {7}));
      ebtx.put(90, hash(2), List.of(new byte[] {8}));
      // The open deletes any leftover staging file, so plant the link afterwards — a prune must
      // still refuse it. TRUNCATE_EXISTING through a link would otherwise wipe the target.
      linkTo(store.resolve(EbTxStore.COMPACTING_FILE), decoy);

      assertThrows(
          StorageException.class,
          () -> ebtx.pruneBelow(50),
          "the prune staging file must not follow a symbolic link");
      assertEquals(0, Files.size(decoy), "and nothing may be written through it");
      assertTrue(ebtx.contains(90, hash(2)), "the live store is untouched by the refused prune");
      assertTrue(ebtx.contains(10, hash(1)), "including the records the prune would have dropped");
    }
  }

  @Test
  void theVolatileDbFileIsNotOpenedThroughASymlink(@TempDir Path dir) throws Exception {
    Path decoy = linkTo(dir.resolve("volatile.dat"), dir.resolve("decoy"));

    assertThrows(
        StorageException.class,
        () -> new VolatileDb(dir.resolve("volatile.dat")),
        "a symlink where the volatile data file belongs is a redirection attempt");
    assertEquals(0, Files.size(decoy), "and nothing may be written through it");
  }

  // ---- VolatileDb record hygiene -----------------------------------------------------------------

  @Test
  void volatileDbRejectsRecordsItsOwnScanWouldRefuse(@TempDir Path dir) {
    Path file = dir.resolve("volatile.dat");
    try (VolatileDb db = new VolatileDb(file)) {
      assertThrows(
          StorageException.class,
          () -> db.put(-1, new byte[] {1}),
          "a negative block number is written but never scanned back — reject it at the door");
      assertThrows(StorageException.class, () -> db.put(1, null), "a null block is not a record");
      assertTrue(db.put(1, new byte[] {1}), "and a well-formed record still stores");
      assertEquals(1, db.size());
    }
  }

  @Test
  void volatileDbHealsATornTailOnDiskNotOnlyInMemory(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("volatile.dat");
    byte[] first = new byte[] {1, 2, 3, 4, 5, 6, 7, 8};
    try (VolatileDb db = new VolatileDb(file)) {
      db.put(1, first);
    }
    long intact = Files.size(file);

    // A crash mid-append: a record identity on disk with no payload behind it.
    try (var ch = java.nio.channels.FileChannel.open(file, StandardOpenOption.WRITE)) {
      ch.write(java.nio.ByteBuffer.wrap(new byte[] {0, 0, 0, 0, 0, 0, 0, 2, 0, 0}), intact);
    }
    assertTrue(Files.size(file) > intact, "precondition: the file now carries a torn tail");

    try (VolatileDb reopened = new VolatileDb(file)) {
      assertEquals(1, reopened.size(), "the torn tail is not a record");
      assertArrayEquals(first, reopened.get(1).orElseThrow(), "the intact prefix survives");
    }
    assertEquals(
        intact,
        Files.size(file),
        "the torn bytes must be truncated ON DISK: left in place, a later shorter append leaves"
            + " stale bytes past its end that the NEXT open parses as a record header");
  }
}
