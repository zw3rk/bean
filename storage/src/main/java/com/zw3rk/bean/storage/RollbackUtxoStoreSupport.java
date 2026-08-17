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

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.CRC32C;

/** Package-private durable metadata and bounded-bootstrap implementation for the public facade. */
final class RollbackUtxoStoreSupport {

  static final String METADATA_FILE = "PROVIDER-METADATA";
  static final String METADATA_TEMP_FILE = "PROVIDER-METADATA.tmp";
  static final String TRANSITION_FILE = "PROVIDER-TRANSITION";
  static final String TRANSITION_TEMP_FILE = "PROVIDER-TRANSITION.tmp";
  private static final String BOOTSTRAP_LOCK_FILE = ".bean-provider-bootstrap.lock";

  private static final int METADATA_MAGIC = 0x42555458; // "BUTX"
  private static final int METADATA_VERSION = 1;
  private static final int TRANSITION_MAGIC = 0x42555452; // "BUTR"
  private static final int TRANSITION_VERSION = 1;
  private static final int CHECKSUM_BYTES = Integer.BYTES;
  private static final int KEY_BYTES = 40;
  private static final long MAXIMUM_METADATA_BYTES =
      8L + 32 + 2L * (1 + Long.BYTES + 32) + 32 + CHECKSUM_BYTES;
  private static final long MAXIMUM_TRANSITION_BYTES =
      8L + 32 + 3L * (1 + Long.BYTES + 32) + 2L * 32 + CHECKSUM_BYTES;

  private static final ThreadLocal<AtomicReference<TestHook>> TEST_HOOK =
      ThreadLocal.withInitial(() -> new AtomicReference<>());

  /**
   * Every currently-open {@link SecureDirectory}, by identity. Process-wide and thread-safe — NOT
   * thread-local: a store is routinely opened on one thread and closed on another (a settler, a
   * shutdown hook, an executor), and a per-thread list only ever removes from the <em>closing</em>
   * thread's list. That stranded the closed handle (and its whole {@code Path} graph) in the opening
   * thread's list for that thread's lifetime, and made {@code crashAtForTest}'s durability model
   * both incomplete (it could not see a directory opened on another thread) and wrong (it could snap
   * a directory that was already closed).
   */
  private static final Set<SecureDirectory> OPEN_DIRECTORIES = ConcurrentHashMap.newKeySet();

  private static final ThreadLocal<DurabilityModel> DURABILITY_MODEL = new ThreadLocal<>();

  private RollbackUtxoStoreSupport() {}

  enum FaultPoint {
    TRANSITION_TEMP_FSYNC,
    TRANSITION_PUBLISH,
    TRANSITION_DIRECTORY_FSYNC,
    BEFORE_LSM,
    AFTER_RUN_DATA_FSYNC,
    AFTER_RUN_INDEX_FSYNC,
    AFTER_RUN_BLOOM_FSYNC,
    BEFORE_RUN_DIRECTORY_FSYNC,
    AFTER_RUN_DIRECTORY_FSYNC,
    AFTER_RUN_WRITE,
    MANIFEST_TEMP_FSYNC,
    MANIFEST_PUBLISH,
    MANIFEST_DIRECTORY_FSYNC,
    AFTER_MANIFEST_WRITE,
    AFTER_OLD_RUN_DELETE,
    AFTER_OLD_RUNS_DIRECTORY_FSYNC,
    BEFORE_COMPACTION,
    AFTER_COMPACTION,
    BEFORE_PROMOTION,
    METADATA_TEMP_FSYNC,
    METADATA_PUBLISH,
    METADATA_DIRECTORY_FSYNC,
    AFTER_PROMOTION,
    AFTER_TRANSITION_DELETE,
    FINAL_DIRECTORY_FSYNC,
    BEFORE_BOOTSTRAP_RECORD_WRITE,
    OPEN_AFTER_ROOT_CHECK,
    SECURE_WRITE_AFTER_FINAL_CHECK,
    STAGING_CLEANUP_AFTER_FINAL_CHECK,
    // The ImmutableDb `index` sidecar publication (same temp-fsync → publish → directory-fsync
    // shape as the manifest points above); each fires immediately AFTER the step it names.
    IMMUTABLE_INDEX_TEMP_FSYNC,
    IMMUTABLE_INDEX_PUBLISH,
    IMMUTABLE_INDEX_DIRECTORY_FSYNC,
    // Fires immediately after a segment record's IDENTITY bytes (blockNo/slotNo/hashLen/hash) are
    // written and before its header/body — the exact position at which a crash leaves a torn tail
    // that recovery has to heal on disk, not just in memory.
    IMMUTABLE_SEGMENT_APPEND_IDENTITY;

    static List<FaultPoint> settlementPoints() {
      return List.of(
          TRANSITION_TEMP_FSYNC,
          TRANSITION_PUBLISH,
          TRANSITION_DIRECTORY_FSYNC,
          BEFORE_LSM,
          AFTER_RUN_WRITE,
          AFTER_MANIFEST_WRITE,
          BEFORE_COMPACTION,
          AFTER_COMPACTION,
          BEFORE_PROMOTION,
          METADATA_TEMP_FSYNC,
          METADATA_PUBLISH,
          METADATA_DIRECTORY_FSYNC,
          AFTER_PROMOTION,
          AFTER_TRANSITION_DELETE,
          FINAL_DIRECTORY_FSYNC);
    }

    static List<FaultPoint> lsmFlushPublicationPoints() {
      return List.of(
          AFTER_RUN_DATA_FSYNC,
          AFTER_RUN_INDEX_FSYNC,
          AFTER_RUN_BLOOM_FSYNC,
          BEFORE_RUN_DIRECTORY_FSYNC,
          AFTER_RUN_DIRECTORY_FSYNC,
          AFTER_RUN_WRITE,
          MANIFEST_TEMP_FSYNC,
          MANIFEST_PUBLISH,
          MANIFEST_DIRECTORY_FSYNC,
          AFTER_MANIFEST_WRITE);
    }
  }

  static final class InjectedFailure extends RuntimeException {
    InjectedFailure(String message) {
      super(message);
    }
  }

  private record TestHook(FaultPoint point, Runnable action) {}

  static AutoCloseable runAtForTest(FaultPoint point, Runnable action) {
    Objects.requireNonNull(point, "point");
    Objects.requireNonNull(action, "action");
    AtomicReference<TestHook> slot = TEST_HOOK.get();
    TestHook previous = slot.getAndSet(new TestHook(point, action));
    return () -> slot.set(previous);
  }

  static AutoCloseable crashAtForTest(FaultPoint point) {
    DurabilityModel previousModel = DURABILITY_MODEL.get();
    DurabilityModel model = new DurabilityModel();
    DURABILITY_MODEL.set(model);
    try {
      for (SecureDirectory directory : OPEN_DIRECTORIES) {
        if (directory.live()) { // a handle closed (or whose root vanished) has nothing to model
          model.markDurable(directory);
        }
      }
    } catch (RuntimeException failure) {
      if (previousModel == null) {
        DURABILITY_MODEL.remove();
      } else {
        DURABILITY_MODEL.set(previousModel);
      }
      throw failure;
    }
    AutoCloseable hook =
        runAtForTest(
            point,
            () -> {
              model.crash();
              throw new InjectedFailure(point.name());
            });
    return () -> {
      hook.close();
      if (previousModel == null) {
        DURABILITY_MODEL.remove();
      } else {
        DURABILITY_MODEL.set(previousModel);
      }
    };
  }

  /** How many {@link SecureDirectory} handles are open right now, across every thread. */
  static int openDirectoryCountForTest() {
    return OPEN_DIRECTORIES.size();
  }

  static void fault(FaultPoint point) {
    TestHook hook = TEST_HOOK.get().get();
    if (hook != null && hook.point() == point) {
      hook.action().run();
    }
  }

  static long maximumMetadataBytesForTest() {
    return MAXIMUM_METADATA_BYTES;
  }

  static RootGuard openRoot(Path root) {
    return new RootGuard(root);
  }

  /**
   * Stable handle-relative access to one provider-owned directory.
   *
   * <p>Java cannot exclude an uncooperative same-UID process from renaming entries in a directory
   * it can write. Provider publication therefore additionally requires a private parent and a
   * cooperative lock; this class prevents path replacement and symlink traversal within that threat
   * model and fails closed when {@link SecureDirectoryStream} is unavailable.
   */
  static class SecureDirectory implements AutoCloseable {
    final Path root;
    final Object fileKey;
    private final SecureDirectoryStream<Path> directory;
    private final FileChannel directoryChannel;
    private final Map<String, Object> liveFileKeys = new HashMap<>();
    // Volatile: a handle may be closed on a thread other than the one that opened it.
    private volatile boolean closed;

    static SecureDirectory open(Path root) {
      return new SecureDirectory(root);
    }

    @SuppressWarnings("unchecked")
    SecureDirectory(Path root) {
      this.root = root.toAbsolutePath().normalize();
      DirectoryStream<Path> opened = null;
      FileChannel openedChannel = null;
      try {
        BasicFileAttributes before =
            Files.readAttributes(this.root, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!before.isDirectory() || before.isSymbolicLink() || before.fileKey() == null) {
          throw new RollbackUtxoStore.CorruptStoreException(
              "provider root has no stable non-symbolic-link identity");
        }
        opened = Files.newDirectoryStream(this.root);
        if (!(opened instanceof SecureDirectoryStream<?> secure)) {
          opened.close();
          throw new RollbackUtxoStore.CorruptStoreException(
              "provider filesystem has no secure handle-relative directory operations");
        }
        directory = (SecureDirectoryStream<Path>) secure;
        SeekableByteChannel relativeDirectory =
            directory.newByteChannel(
                Path.of("."), Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS));
        if (!(relativeDirectory instanceof FileChannel relativeFileChannel)) {
          relativeDirectory.close();
          throw new RollbackUtxoStore.CorruptStoreException(
              "provider filesystem cannot fsync its handle-relative directory");
        }
        openedChannel = relativeFileChannel;
        directoryChannel = openedChannel;
        fileKey = before.fileKey();
        requireOwned();
        OPEN_DIRECTORIES.add(this);
        DurabilityModel model = DURABILITY_MODEL.get();
        if (model != null) {
          model.markDurable(this);
        }
      } catch (IOException | RuntimeException failure) {
        if (opened != null) {
          try {
            opened.close();
          } catch (IOException ignored) {
            // best effort while rejecting an incomplete root handle
          }
        }
        if (openedChannel != null) {
          try {
            openedChannel.close();
          } catch (IOException ignored) {
            // best effort while rejecting an incomplete root handle
          }
        }
        throw new RollbackUtxoStore.CorruptStoreException(
            "opening stable provider root failed", failure);
      }
    }

    /**
     * Whether this handle is still open <em>and</em> still names a live directory — the precondition
     * a durability model needs before it can snapshot the directory's contents.
     */
    boolean live() {
      if (closed) {
        return false;
      }
      try {
        requireOwned();
        return true;
      } catch (RuntimeException gone) {
        return false;
      }
    }

    void requireOwned() {
      if (closed) {
        throw new RollbackUtxoStore.CorruptStoreException("provider root handle is closed");
      }
      try {
        BasicFileAttributes attributes =
            Files.readAttributes(root, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isDirectory()
            || attributes.isSymbolicLink()
            || !fileKey.equals(attributes.fileKey())) {
          throw new RollbackUtxoStore.CorruptStoreException(
              "provider root path was renamed or replaced");
        }
      } catch (IOException failure) {
        throw new RollbackUtxoStore.CorruptStoreException(
            "provider root identity cannot be revalidated", failure);
      }
    }

    void requireRegular(String name) {
      requireBasename(name);
      try {
        BasicFileAttributeView view =
            directory.getFileAttributeView(
                Path.of(name), BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        BasicFileAttributes attributes = view == null ? null : view.readAttributes();
        if (attributes == null
            || !attributes.isRegularFile()
            || attributes.isSymbolicLink()
            || attributes.fileKey() == null) {
          throw new RollbackUtxoStore.CorruptStoreException(
              "provider live file has no stable regular-file identity: " + name);
        }
        Object previous = liveFileKeys.putIfAbsent(name, attributes.fileKey());
        if (previous != null && !previous.equals(attributes.fileKey())) {
          throw new RollbackUtxoStore.CorruptStoreException(
              "provider live file was replaced while opening: " + name);
        }
      } catch (IOException failure) {
        throw new RollbackUtxoStore.CorruptStoreException(
            "provider live file cannot be inspected: " + name, failure);
      }
    }

    void validateManifestFiles(Manifest manifest) {
      requireRegular(LsmUtxoStore.LOCK_FILE);
      requireRegular(Manifest.FILE);
      requireRegular(METADATA_FILE);
      for (Manifest.Entry run : manifest.runs()) {
        requireRegular(run.name() + ".idx");
        requireRegular(run.name() + ".dat");
        requireRegular(run.name() + ".bloom");
      }
      requireOwned();
    }

    void refreshManifestFiles(Manifest manifest) {
      validateManifestFiles(manifest);
      Set<String> retained = new HashSet<>();
      retained.add(LsmUtxoStore.LOCK_FILE);
      retained.add(Manifest.FILE);
      retained.add(METADATA_FILE);
      for (Manifest.Entry run : manifest.runs()) {
        retained.add(run.name() + ".idx");
        retained.add(run.name() + ".dat");
        retained.add(run.name() + ".bloom");
      }
      for (String tracked : List.copyOf(liveFileKeys.keySet())) {
        if (!retained.contains(tracked) && !exists(tracked)) {
          liveFileKeys.remove(tracked);
        }
      }
    }

    void forceDirectory() {
      try {
        directoryChannel.force(true);
        DurabilityModel model = DURABILITY_MODEL.get();
        if (model != null) {
          model.markDurable(this);
        }
      } catch (IOException failure) {
        throw new RollbackUtxoStore.CorruptStoreException(
            "fsyncing provider directory handle failed", failure);
      }
    }

    boolean exists(String name) {
      requireBasename(name);
      try {
        BasicFileAttributeView view =
            directory.getFileAttributeView(
                Path.of(name), BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (view == null) {
          return false;
        }
        view.readAttributes();
        return true;
      } catch (java.nio.file.NoSuchFileException absent) {
        return false;
      } catch (IOException failure) {
        throw new RollbackUtxoStore.CorruptStoreException(
            "provider file existence cannot be inspected: " + name, failure);
      }
    }

    void requireAbsent(String name) {
      requireOwned();
      if (exists(name)) {
        throw new RollbackUtxoStore.CorruptStoreException(
            "unexpected provider temporary file is present: " + name);
      }
    }

    byte[] readRegular(String name, long maximumBytes, String label) {
      return readRegular(name, CHECKSUM_BYTES, maximumBytes, label);
    }

    byte[] readRegular(String name, long minimumBytes, long maximumBytes, String label) {
      requireOwned();
      requireRegular(name);
      Set<OpenOption> options = Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
      try (SeekableByteChannel channel = directory.newByteChannel(Path.of(name), options)) {
        long size = channel.size();
        if (size < minimumBytes || size > maximumBytes) {
          throw new RollbackUtxoStore.CorruptStoreException(
              label + " violates its fixed size bound");
        }
        java.nio.ByteBuffer bytes = java.nio.ByteBuffer.allocate(Math.toIntExact(size));
        while (bytes.hasRemaining()) {
          if (channel.read(bytes) < 0) {
            throw new RollbackUtxoStore.CorruptStoreException(
                label + " was truncated while being read");
          }
        }
        if (channel.read(java.nio.ByteBuffer.allocate(1)) != -1) {
          throw new RollbackUtxoStore.CorruptStoreException(label + " grew while being read");
        }
        requireRegular(name);
        requireOwned();
        return bytes.array();
      } catch (IOException failure) {
        throw new RollbackUtxoStore.CorruptStoreException(
            "reading " + label + " through its directory handle failed", failure);
      }
    }

    void writeAtomic(
        String targetName,
        String temporaryName,
        byte[] body,
        FaultPoint afterTemporaryFsync,
        FaultPoint beforePublish,
        FaultPoint beforeDirectoryFsync,
        String label) {
      CRC32C checksum = new CRC32C();
      checksum.update(body, 0, body.length);
      byte[] encoded =
          java.nio.ByteBuffer.allocate(body.length + CHECKSUM_BYTES)
              .put(body)
              .putInt((int) checksum.getValue())
              .array();
      writeAtomicRaw(
          targetName,
          temporaryName,
          encoded,
          afterTemporaryFsync,
          beforePublish,
          beforeDirectoryFsync,
          label);
    }

    void writeAtomicRaw(
        String targetName,
        String temporaryName,
        byte[] encoded,
        FaultPoint afterTemporaryFsync,
        FaultPoint beforePublish,
        FaultPoint beforeDirectoryFsync,
        String label) {
      requireOwned();
      requireBasename(targetName);
      requireBasename(temporaryName);
      if (exists(temporaryName)) {
        throw new StorageException("torn " + label + " temporary file is present");
      }
      try (FileChannel channel =
          openFileChannel(
              temporaryName,
              StandardOpenOption.CREATE_NEW,
              StandardOpenOption.WRITE,
              LinkOption.NOFOLLOW_LINKS)) {
        java.nio.ByteBuffer output = java.nio.ByteBuffer.wrap(encoded);
        Manifest.writeFully(channel, output);
        channel.force(true);
        pinNewRegular(temporaryName);
        fault(afterTemporaryFsync);
      } catch (IOException failure) {
        throw new StorageException(
            "writing " + label + " through its directory handle failed", failure);
      }
      fault(beforePublish);
      try {
        requireRegular(temporaryName);
        directory.move(Path.of(temporaryName), directory, Path.of(targetName));
        liveFileKeys.remove(temporaryName);
        rebindRegular(targetName);
        fault(beforeDirectoryFsync);
        forceDirectory();
        requireOwned();
      } catch (IOException failure) {
        throw new StorageException(
            "publishing " + label + " through its directory handle failed", failure);
      }
    }

    FileChannel openFileChannel(String name, OpenOption... options) throws IOException {
      requireOwned();
      requireBasename(name);
      boolean write = Arrays.stream(options).anyMatch(SecureDirectory::isWriteOption);
      if (write) {
        fault(FaultPoint.SECURE_WRITE_AFTER_FINAL_CHECK);
      }
      SeekableByteChannel opened = directory.newByteChannel(Path.of(name), Set.of(options));
      if (!(opened instanceof FileChannel channel)) {
        opened.close();
        throw new StorageException("provider filesystem did not return a file channel for " + name);
      }
      return channel;
    }

    java.io.OutputStream createOutput(String name) throws IOException {
      return Channels.newOutputStream(
          openFileChannel(
              name,
              StandardOpenOption.CREATE_NEW,
              StandardOpenOption.WRITE,
              LinkOption.NOFOLLOW_LINKS));
    }

    java.io.InputStream openInput(String name) throws IOException {
      requireRegular(name);
      return Channels.newInputStream(
          openFileChannel(name, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS));
    }

    long regularFileSize(String name) throws IOException {
      requireRegular(name);
      try (FileChannel channel =
          openFileChannel(name, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
        return channel.size();
      }
    }

    List<String> names() {
      requireOwned();
      List<String> names = new ArrayList<>();
      try (SecureDirectoryStream<Path> listing =
          directory.newDirectoryStream(Path.of("."), LinkOption.NOFOLLOW_LINKS)) {
        for (Path entry : listing) {
          Path name = entry.getFileName();
          if (name != null && !name.toString().equals(".")) {
            names.add(name.toString());
          }
        }
      } catch (IOException failure) {
        throw new RollbackUtxoStore.CorruptStoreException(
            "provider directory cannot be listed through its stable handle", failure);
      }
      return names;
    }

    private boolean isRegularUntracked(String name) throws IOException {
      BasicFileAttributeView view =
          directory.getFileAttributeView(
              Path.of(name), BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
      if (view == null) {
        return false;
      }
      BasicFileAttributes attributes = view.readAttributes();
      return attributes.isRegularFile() && !attributes.isSymbolicLink();
    }

    private byte[] readAllUntracked(String name) throws IOException {
      try (SeekableByteChannel input =
          directory.newByteChannel(Path.of(name), Set.of(StandardOpenOption.READ))) {
        long size = input.size();
        if (size > Integer.MAX_VALUE) {
          throw new IOException("durability-test file is too large");
        }
        java.nio.ByteBuffer bytes = java.nio.ByteBuffer.allocate((int) size);
        while (bytes.hasRemaining()) {
          if (input.read(bytes) < 0) {
            throw new EOFException("durability-test file was truncated");
          }
        }
        return bytes.array();
      }
    }

    void pinNewRegular(String name) {
      liveFileKeys.remove(name);
      requireRegular(name);
    }

    void deleteRegular(String name, boolean injectFault) {
      deleteRegular(name, true, injectFault);
    }

    void deleteRegular(String name, boolean forceDirectory, boolean injectFault) {
      requireOwned();
      requireRegular(name);
      try {
        directory.deleteFile(Path.of(name));
        liveFileKeys.remove(name);
        if (injectFault) {
          fault(FaultPoint.AFTER_TRANSITION_DELETE);
        }
        if (forceDirectory) {
          forceDirectory();
        }
        if (injectFault) {
          fault(FaultPoint.FINAL_DIRECTORY_FSYNC);
        }
        requireOwned();
      } catch (IOException failure) {
        throw new RollbackUtxoStore.CorruptStoreException(
            "deleting provider transition through its directory handle failed", failure);
      }
    }

    void deleteIfExists(String name, boolean forceDirectory) throws IOException {
      requireOwned();
      if (!exists(name)) {
        return;
      }
      requireRegular(name);
      directory.deleteFile(Path.of(name));
      liveFileKeys.remove(name);
      if (forceDirectory) {
        forceDirectory();
      }
      requireOwned();
    }

    void moveTo(String sourceName, SecureDirectory targetDirectory, String targetName)
        throws IOException {
      requireOwned();
      targetDirectory.requireOwned();
      requireBasename(sourceName);
      requireBasename(targetName);
      directory.move(Path.of(sourceName), targetDirectory.directory, Path.of(targetName));
      liveFileKeys.remove(sourceName);
      targetDirectory.rebindRegular(targetName);
      targetDirectory.forceDirectory();
    }

    void moveDirectory(String sourceName, String targetName, Object expectedFileKey)
        throws IOException {
      requireOwned();
      requireDirectoryIdentity(sourceName, expectedFileKey);
      if (exists(targetName)) {
        throw new RollbackUtxoStore.InvalidStoreRootException(
            "bootstrap target appeared before publish");
      }
      directory.move(Path.of(sourceName), directory, Path.of(targetName));
      forceDirectory();
      requireOwned();
    }

    void deleteDirectory(String name, Object expectedFileKey) throws IOException {
      requireOwned();
      requireDirectoryIdentity(name, expectedFileKey);
      directory.deleteDirectory(Path.of(name));
      forceDirectory();
      requireOwned();
    }

    private void requireDirectoryIdentity(String name, Object expectedFileKey) throws IOException {
      requireBasename(name);
      BasicFileAttributeView view =
          directory.getFileAttributeView(
              Path.of(name), BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
      BasicFileAttributes attributes = view == null ? null : view.readAttributes();
      if (attributes == null
          || !attributes.isDirectory()
          || attributes.isSymbolicLink()
          || !Objects.equals(expectedFileKey, attributes.fileKey())) {
        throw new RollbackUtxoStore.UnsafeCleanupException(
            "bootstrap staging root was replaced; refusing to touch it");
      }
    }

    private void rebindRegular(String name) {
      liveFileKeys.remove(name);
      requireRegular(name);
    }

    private static boolean isWriteOption(OpenOption option) {
      return option == StandardOpenOption.WRITE
          || option == StandardOpenOption.APPEND
          || option == StandardOpenOption.CREATE
          || option == StandardOpenOption.CREATE_NEW
          || option == StandardOpenOption.TRUNCATE_EXISTING
          || option == StandardOpenOption.DELETE_ON_CLOSE;
    }

    private static void requireBasename(String name) {
      if (!Path.of(name).equals(Path.of(name).getFileName())) {
        throw new StorageException("provider live-file name is not a basename");
      }
    }

    @Override
    public void close() {
      if (closed) {
        return;
      }
      closed = true;
      OPEN_DIRECTORIES.remove(this);
      try {
        directoryChannel.close();
      } catch (IOException ignored) {
        // release every held handle best effort
      }
      try {
        directory.close();
      } catch (IOException ignored) {
        // release every held handle best effort
      }
    }
  }

  static final class RootGuard extends SecureDirectory {
    private RootGuard(Path root) {
      super(root);
    }
  }

  private static final class DurabilityModel {
    private final Map<SecureDirectory, Map<String, byte[]>> durable = new HashMap<>();

    void markDurable(SecureDirectory directory) {
      durable.put(directory, snapshot(directory));
    }

    void crash() {
      for (Map.Entry<SecureDirectory, Map<String, byte[]>> entry :
          List.copyOf(durable.entrySet())) {
        restore(entry.getKey(), entry.getValue());
      }
    }

    private static Map<String, byte[]> snapshot(SecureDirectory directory) {
      Map<String, byte[]> files = new HashMap<>();
      for (String name : directory.names()) {
        try {
          if (directory.isRegularUntracked(name)) {
            files.put(name, directory.readAllUntracked(name));
          }
        } catch (IOException failure) {
          throw new UncheckedIOException(failure);
        }
      }
      return files;
    }

    private static void restore(SecureDirectory directory, Map<String, byte[]> durableFiles) {
      try {
        for (String name : directory.names()) {
          if (directory.isRegularUntracked(name) && !durableFiles.containsKey(name)) {
            directory.directory.deleteFile(Path.of(name));
          }
        }
        for (Map.Entry<String, byte[]> file : durableFiles.entrySet()) {
          byte[] current =
              directory.exists(file.getKey()) && directory.isRegularUntracked(file.getKey())
                  ? directory.readAllUntracked(file.getKey())
                  : null;
          if (Arrays.equals(current, file.getValue())) {
            continue;
          }
          if (current != null) {
            directory.directory.deleteFile(Path.of(file.getKey()));
          }
          try (SeekableByteChannel output =
              directory.directory.newByteChannel(
                  Path.of(file.getKey()),
                  Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
            java.nio.ByteBuffer bytes = java.nio.ByteBuffer.wrap(file.getValue());
            while (bytes.hasRemaining()) {
              output.write(bytes);
            }
          }
        }
      } catch (IOException failure) {
        throw new UncheckedIOException(failure);
      }
    }
  }

  record ChainMetadata(
      RollbackUtxoStore.ChainIdentity chainIdentity,
      RollbackUtxoStore.ChainPoint basePoint,
      RollbackUtxoStore.ChainPoint settledPoint,
      byte[] settledDeltaFingerprint) {
    ChainMetadata {
      Objects.requireNonNull(chainIdentity, "chainIdentity");
      Objects.requireNonNull(basePoint, "basePoint");
      Objects.requireNonNull(settledPoint, "settledPoint");
      settledDeltaFingerprint = fixedBytes(settledDeltaFingerprint, 32, "settledDeltaFingerprint");
      if (settledPoint instanceof RollbackUtxoStore.Origin
          && !(basePoint instanceof RollbackUtxoStore.Origin)) {
        throw new IllegalArgumentException("origin settled point cannot follow a non-origin base");
      }
      if (basePoint instanceof RollbackUtxoStore.Point base
          && settledPoint instanceof RollbackUtxoStore.Point settled
          && settled.slot() < base.slot()) {
        throw new IllegalArgumentException("settled point precedes the snapshot base");
      }
    }

    @Override
    public byte[] settledDeltaFingerprint() {
      return settledDeltaFingerprint.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof ChainMetadata metadata
          && chainIdentity.equals(metadata.chainIdentity)
          && basePoint.equals(metadata.basePoint)
          && settledPoint.equals(metadata.settledPoint)
          && Arrays.equals(settledDeltaFingerprint, metadata.settledDeltaFingerprint);
    }

    @Override
    public int hashCode() {
      int result = 31 * chainIdentity.hashCode() + basePoint.hashCode();
      result = 31 * result + settledPoint.hashCode();
      return 31 * result + Arrays.hashCode(settledDeltaFingerprint);
    }
  }

  record Transition(
      RollbackUtxoStore.ChainIdentity chainIdentity,
      RollbackUtxoStore.ChainPoint basePoint,
      RollbackUtxoStore.ChainPoint oldPoint,
      byte[] oldDeltaFingerprint,
      RollbackUtxoStore.Point newPoint,
      byte[] newDeltaFingerprint) {
    Transition {
      Objects.requireNonNull(chainIdentity, "chainIdentity");
      Objects.requireNonNull(basePoint, "basePoint");
      Objects.requireNonNull(oldPoint, "oldPoint");
      Objects.requireNonNull(newPoint, "newPoint");
      oldDeltaFingerprint = fixedBytes(oldDeltaFingerprint, 32, "oldDeltaFingerprint");
      newDeltaFingerprint = fixedBytes(newDeltaFingerprint, 32, "newDeltaFingerprint");
      if (newPoint.slot() <= slotOf(oldPoint)) {
        throw new IllegalArgumentException("transition new point must follow old point");
      }
    }

    @Override
    public byte[] oldDeltaFingerprint() {
      return oldDeltaFingerprint.clone();
    }

    @Override
    public byte[] newDeltaFingerprint() {
      return newDeltaFingerprint.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Transition transition
          && chainIdentity.equals(transition.chainIdentity)
          && basePoint.equals(transition.basePoint)
          && oldPoint.equals(transition.oldPoint)
          && Arrays.equals(oldDeltaFingerprint, transition.oldDeltaFingerprint)
          && newPoint.equals(transition.newPoint)
          && Arrays.equals(newDeltaFingerprint, transition.newDeltaFingerprint);
    }

    @Override
    public int hashCode() {
      int result = 31 * chainIdentity.hashCode() + basePoint.hashCode();
      result = 31 * result + oldPoint.hashCode();
      result = 31 * result + Arrays.hashCode(oldDeltaFingerprint);
      result = 31 * result + newPoint.hashCode();
      return 31 * result + Arrays.hashCode(newDeltaFingerprint);
    }
  }

  static void writeMetadata(Path root, ChainMetadata metadata) {
    Objects.requireNonNull(root, "root");
    Objects.requireNonNull(metadata, "metadata");
    writeAtomic(
        root,
        METADATA_FILE,
        METADATA_TEMP_FILE,
        encodeMetadata(metadata),
        null,
        null,
        null,
        "provider metadata");
  }

  static void writeMetadata(SecureDirectory root, ChainMetadata metadata) {
    Objects.requireNonNull(root, "root");
    Objects.requireNonNull(metadata, "metadata");
    root.writeAtomic(
        METADATA_FILE,
        METADATA_TEMP_FILE,
        encodeMetadata(metadata),
        FaultPoint.METADATA_TEMP_FSYNC,
        FaultPoint.METADATA_PUBLISH,
        FaultPoint.METADATA_DIRECTORY_FSYNC,
        "provider metadata");
  }

  static ChainMetadata readMetadata(Path root) {
    Objects.requireNonNull(root, "root");
    Path file = root.resolve(METADATA_FILE);
    Path temporary = root.resolve(METADATA_TEMP_FILE);
    if (Files.exists(temporary, LinkOption.NOFOLLOW_LINKS)) {
      throw new RollbackUtxoStore.CorruptStoreException(
          "torn provider metadata temporary file is present");
    }
    if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
      throw new RollbackUtxoStore.CorruptStoreException(
          "provider metadata is missing, symbolic, or not regular");
    }
    try {
      if (Files.size(file) > MAXIMUM_METADATA_BYTES) {
        throw new RollbackUtxoStore.CorruptStoreException(
            "provider metadata exceeds its fixed size bound");
      }
      byte[] encoded = Files.readAllBytes(file);
      if (encoded.length < 8 + 32 + 1 + 1 + 32 + CHECKSUM_BYTES) {
        throw new RollbackUtxoStore.CorruptStoreException("provider metadata is truncated");
      }
      int bodyLength = encoded.length - CHECKSUM_BYTES;
      CRC32C checksum = new CRC32C();
      checksum.update(encoded, 0, bodyLength);
      int stored = java.nio.ByteBuffer.wrap(encoded, bodyLength, CHECKSUM_BYTES).getInt();
      if ((int) checksum.getValue() != stored) {
        throw new RollbackUtxoStore.CorruptStoreException("provider metadata checksum mismatch");
      }
      try (DataInputStream input =
          new DataInputStream(new ByteArrayInputStream(encoded, 0, bodyLength))) {
        int magic = input.readInt();
        int version = input.readInt();
        if (magic != METADATA_MAGIC || version != METADATA_VERSION) {
          throw new RollbackUtxoStore.CorruptStoreException(
              "provider metadata magic/version mismatch");
        }
        byte[] chain = input.readNBytes(32);
        RollbackUtxoStore.ChainPoint base = readPoint(input);
        RollbackUtxoStore.ChainPoint settled = readPoint(input);
        byte[] fingerprint = input.readNBytes(32);
        if (chain.length != 32 || fingerprint.length != 32 || input.read() != -1) {
          throw new RollbackUtxoStore.CorruptStoreException(
              "provider metadata has a truncated or trailing body");
        }
        return new ChainMetadata(
            new RollbackUtxoStore.ChainIdentity(chain), base, settled, fingerprint);
      }
    } catch (EOFException failure) {
      throw new RollbackUtxoStore.CorruptStoreException("provider metadata is truncated", failure);
    } catch (IllegalArgumentException malformed) {
      throw new RollbackUtxoStore.CorruptStoreException(
          "provider metadata contains a malformed identity", malformed);
    } catch (IOException failure) {
      throw new RollbackUtxoStore.CorruptStoreException(
          "reading provider metadata failed", failure);
    }
  }

  static ChainMetadata readMetadata(SecureDirectory root) {
    Objects.requireNonNull(root, "root");
    return decodeMetadata(
        root.readRegular(METADATA_FILE, MAXIMUM_METADATA_BYTES, "provider metadata"));
  }

  static void writeTransitionForTest(Path root, Transition transition) {
    writeTransition(root, transition);
  }

  static Transition readTransitionForTest(Path root) {
    return readTransition(root);
  }

  static void writeTransition(Path root, Transition transition) {
    Objects.requireNonNull(root, "root");
    Objects.requireNonNull(transition, "transition");
    writeAtomic(
        root,
        TRANSITION_FILE,
        TRANSITION_TEMP_FILE,
        encodeTransition(transition),
        FaultPoint.TRANSITION_TEMP_FSYNC,
        FaultPoint.TRANSITION_PUBLISH,
        FaultPoint.TRANSITION_DIRECTORY_FSYNC,
        "provider transition");
  }

  static void writeTransition(SecureDirectory root, Transition transition) {
    Objects.requireNonNull(root, "root");
    Objects.requireNonNull(transition, "transition");
    root.writeAtomic(
        TRANSITION_FILE,
        TRANSITION_TEMP_FILE,
        encodeTransition(transition),
        FaultPoint.TRANSITION_TEMP_FSYNC,
        FaultPoint.TRANSITION_PUBLISH,
        FaultPoint.TRANSITION_DIRECTORY_FSYNC,
        "provider transition");
  }

  static Transition readTransition(Path root) {
    Path file = root.resolve(TRANSITION_FILE);
    if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
      throw new RollbackUtxoStore.CorruptStoreException(
          "provider transition is missing, symbolic, or not regular");
    }
    try {
      byte[] encoded = readBounded(file, MAXIMUM_TRANSITION_BYTES, "provider transition");
      int bodyLength = verifyChecksum(encoded, "provider transition");
      try (DataInputStream input =
          new DataInputStream(new ByteArrayInputStream(encoded, 0, bodyLength))) {
        if (input.readInt() != TRANSITION_MAGIC || input.readInt() != TRANSITION_VERSION) {
          throw new RollbackUtxoStore.CorruptStoreException(
              "provider transition magic/version mismatch");
        }
        byte[] chain = input.readNBytes(32);
        RollbackUtxoStore.ChainPoint base = readPoint(input);
        RollbackUtxoStore.ChainPoint old = readPoint(input);
        byte[] oldFingerprint = input.readNBytes(32);
        RollbackUtxoStore.ChainPoint next = readPoint(input);
        byte[] newFingerprint = input.readNBytes(32);
        if (chain.length != 32
            || oldFingerprint.length != 32
            || !(next instanceof RollbackUtxoStore.Point block)
            || newFingerprint.length != 32
            || input.read() != -1) {
          throw new RollbackUtxoStore.CorruptStoreException(
              "provider transition has a truncated or trailing body");
        }
        return new Transition(
            new RollbackUtxoStore.ChainIdentity(chain),
            base,
            old,
            oldFingerprint,
            block,
            newFingerprint);
      }
    } catch (EOFException failure) {
      throw new RollbackUtxoStore.CorruptStoreException(
          "provider transition is truncated", failure);
    } catch (IllegalArgumentException malformed) {
      throw new RollbackUtxoStore.CorruptStoreException(
          "provider transition contains malformed identity", malformed);
    } catch (IOException failure) {
      throw new RollbackUtxoStore.CorruptStoreException(
          "reading provider transition failed", failure);
    }
  }

  static Transition readTransition(SecureDirectory root) {
    Objects.requireNonNull(root, "root");
    return decodeTransition(
        root.readRegular(TRANSITION_FILE, MAXIMUM_TRANSITION_BYTES, "provider transition"));
  }

  record RecoveryInspection(
      ChainMetadata metadata,
      ChainMetadata metadataTemporary,
      Transition transition,
      Transition transitionTemporary,
      long manifestSlot) {}

  static RecoveryInspection inspectRecovery(
      RootGuard root, RollbackUtxoStore.ChainIdentity expectedChain, long manifestSlot) {
    Objects.requireNonNull(root, "root");
    Objects.requireNonNull(expectedChain, "expectedChain");
    ChainMetadata metadata = readMetadata(root);
    ChainMetadata metadataTemporary =
        root.exists(METADATA_TEMP_FILE)
            ? decodeMetadata(
                root.readRegular(
                    METADATA_TEMP_FILE, MAXIMUM_METADATA_BYTES, "provider metadata temporary"))
            : null;
    Transition transition = root.exists(TRANSITION_FILE) ? readTransition(root) : null;
    Transition transitionTemporary =
        root.exists(TRANSITION_TEMP_FILE)
            ? decodeTransition(
                root.readRegular(
                    TRANSITION_TEMP_FILE,
                    MAXIMUM_TRANSITION_BYTES,
                    "provider transition temporary"))
            : null;
    if (!metadata.chainIdentity().equals(expectedChain)) {
      throw new RollbackUtxoStore.CorruptStoreException(
          "provider metadata belongs to a foreign chain");
    }
    if (transition != null && transitionTemporary != null) {
      throw new RollbackUtxoStore.CorruptStoreException(
          "published and temporary provider transitions coexist");
    }
    if (transitionTemporary != null) {
      if (!transitionTemporary.chainIdentity().equals(expectedChain)
          || !transitionTemporary.chainIdentity().equals(metadata.chainIdentity())
          || !transitionTemporary.basePoint().equals(metadata.basePoint())
          || !transitionTemporary.oldPoint().equals(metadata.settledPoint())
          || !Arrays.equals(
              transitionTemporary.oldDeltaFingerprint(), metadata.settledDeltaFingerprint())
          || manifestSlot != slotOf(metadata.settledPoint())) {
        throw new RollbackUtxoStore.CorruptStoreException(
            "torn provider transition cannot be reconciled with the durable frontier");
      }
    }
    if (transition == null) {
      if (metadataTemporary != null) {
        throw new RollbackUtxoStore.CorruptStoreException(
            "provider metadata temporary file has no published transition");
      }
      if (manifestSlot != slotOf(metadata.settledPoint())) {
        throw new RollbackUtxoStore.CorruptStoreException(
            "provider manifest advanced without a published transition");
      }
      return new RecoveryInspection(metadata, null, null, transitionTemporary, manifestSlot);
    }

    if (!transition.chainIdentity().equals(expectedChain)
        || !transition.chainIdentity().equals(metadata.chainIdentity())
        || !transition.basePoint().equals(metadata.basePoint())) {
      throw new RollbackUtxoStore.CorruptStoreException(
          "provider transition belongs to a foreign chain or snapshot base");
    }
    if (metadataTemporary != null) {
      ChainMetadata expectedPromoted =
          new ChainMetadata(
              transition.chainIdentity(),
              transition.basePoint(),
              transition.newPoint(),
              transition.newDeltaFingerprint());
      if (!metadataTemporary.equals(expectedPromoted)
          || manifestSlot != transition.newPoint().slot()) {
        throw new RollbackUtxoStore.CorruptStoreException(
            "provider metadata temporary file does not match the published transition");
      }
    }
    boolean metadataOld =
        metadata.settledPoint().equals(transition.oldPoint())
            && Arrays.equals(metadata.settledDeltaFingerprint(), transition.oldDeltaFingerprint());
    boolean metadataNew =
        metadata.settledPoint().equals(transition.newPoint())
            && Arrays.equals(metadata.settledDeltaFingerprint(), transition.newDeltaFingerprint());
    if (metadataOld && manifestSlot == slotOf(transition.oldPoint())) {
      if (metadataTemporary != null) {
        throw new RollbackUtxoStore.CorruptStoreException(
            "metadata promotion started before the manifest advanced");
      }
      return new RecoveryInspection(metadata, null, transition, null, manifestSlot);
    }
    if (metadataOld && manifestSlot == transition.newPoint().slot()) {
      return new RecoveryInspection(metadata, metadataTemporary, transition, null, manifestSlot);
    }
    if (metadataNew && manifestSlot == transition.newPoint().slot()) {
      if (metadataTemporary != null) {
        throw new RollbackUtxoStore.CorruptStoreException(
            "promoted metadata coexists with a temporary replacement");
      }
      return new RecoveryInspection(metadata, null, transition, null, manifestSlot);
    }
    throw new RollbackUtxoStore.CorruptStoreException(
        "provider transition, metadata, and manifest identify incompatible frontiers");
  }

  static ChainMetadata recoverTransition(RootGuard root, RecoveryInspection inspection) {
    Objects.requireNonNull(root, "root");
    Objects.requireNonNull(inspection, "inspection");
    if (inspection.transitionTemporary() != null) {
      root.deleteRegular(TRANSITION_TEMP_FILE, false);
      return inspection.metadata();
    }
    if (inspection.transition() == null) {
      return inspection.metadata();
    }
    Transition transition = inspection.transition();
    ChainMetadata metadata = inspection.metadata();
    boolean metadataOld =
        metadata.settledPoint().equals(transition.oldPoint())
            && Arrays.equals(metadata.settledDeltaFingerprint(), transition.oldDeltaFingerprint());
    if (metadataOld && inspection.manifestSlot() == transition.newPoint().slot()) {
      if (inspection.metadataTemporary() != null) {
        root.deleteRegular(METADATA_TEMP_FILE, false);
      }
      ChainMetadata promoted =
          new ChainMetadata(
              transition.chainIdentity(),
              transition.basePoint(),
              transition.newPoint(),
              transition.newDeltaFingerprint());
      writeMetadata(root, promoted);
      root.deleteRegular(TRANSITION_FILE, true);
      return promoted;
    }
    root.deleteRegular(TRANSITION_FILE, true);
    return metadata;
  }

  static void completeTransition(SecureDirectory root) {
    root.deleteRegular(TRANSITION_FILE, true);
  }

  static byte[] fingerprint(RollbackUtxoStore.BlockChanges changes) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      digest.update(longBytes(changes.point().slot()));
      digest.update(changes.point().hash());
      updatePoint(digest, changes.predecessor());
      digest.update(longBytes(changes.spentOutputs().size()));
      for (RollbackUtxoStore.OutputRef spent : changes.spentOutputs()) {
        digest.update(spent.transactionId());
        digest.update(longBytes(spent.index()));
      }
      digest.update(longBytes(changes.createdOutputs().size()));
      for (RollbackUtxoStore.CreatedOutput created : changes.createdOutputs()) {
        digest.update(created.reference().transactionId());
        digest.update(longBytes(created.reference().index()));
        byte[] value = created.txOutCbor();
        digest.update(longBytes(value.length));
        digest.update(value);
      }
      return digest.digest();
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("JDK has no SHA-256", impossible);
    }
  }

  private static void requirePrivateParent(Path parent) {
    PosixFileAttributeView view =
        Files.getFileAttributeView(parent, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
    if (view == null) {
      throw new RollbackUtxoStore.InvalidBootstrapException(
          "bootstrap parent has no enforceable private POSIX permissions");
    }
    try {
      Set<PosixFilePermission> permissions = view.readAttributes().permissions();
      if (permissions.contains(PosixFilePermission.GROUP_WRITE)
          || permissions.contains(PosixFilePermission.OTHERS_WRITE)) {
        throw new RollbackUtxoStore.InvalidBootstrapException(
            "bootstrap parent must not be writable by group or others");
      }
    } catch (IOException failure) {
      throw new RollbackUtxoStore.InvalidBootstrapException(
          "bootstrap parent permissions cannot be inspected", failure);
    }
  }

  private static BootstrapParentLock acquireBootstrapParentLock(SecureDirectory parent)
      throws IOException {
    FileChannel channel;
    if (parent.exists(BOOTSTRAP_LOCK_FILE)) {
      parent.requireRegular(BOOTSTRAP_LOCK_FILE);
      channel =
          parent.openFileChannel(
              BOOTSTRAP_LOCK_FILE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
    } else {
      channel =
          parent.openFileChannel(
              BOOTSTRAP_LOCK_FILE,
              StandardOpenOption.CREATE_NEW,
              StandardOpenOption.WRITE,
              LinkOption.NOFOLLOW_LINKS);
      parent.pinNewRegular(BOOTSTRAP_LOCK_FILE);
      parent.forceDirectory();
    }
    try {
      FileLock lock = channel.tryLock();
      if (lock == null) {
        channel.close();
        throw new RollbackUtxoStore.InvalidBootstrapException(
            "another cooperative provider bootstrap owns the parent");
      }
      return new BootstrapParentLock(channel, lock);
    } catch (OverlappingFileLockException busy) {
      channel.close();
      throw new RollbackUtxoStore.InvalidBootstrapException(
          "another cooperative provider bootstrap owns the parent", busy);
    }
  }

  private record BootstrapParentLock(FileChannel channel, FileLock lock) implements AutoCloseable {
    @Override
    public void close() {
      try {
        lock.release();
      } catch (IOException | RuntimeException ignored) {
        // best effort; channel close also releases the cooperative lock
      }
      try {
        channel.close();
      } catch (IOException | RuntimeException ignored) {
        // best effort
      }
    }
  }

  static PreparedBootstrap prepareBootstrap(
      Path parent,
      String targetName,
      Iterator<RollbackUtxoStore.CreatedOutput> outputs,
      long declaredCount,
      RollbackUtxoStore.BootstrapLimits limits) {
    Objects.requireNonNull(parent, "parent");
    Objects.requireNonNull(targetName, "targetName");
    Objects.requireNonNull(outputs, "outputs");
    Objects.requireNonNull(limits, "limits");
    if (declaredCount < 0 || declaredCount > limits.maximumOutputs()) {
      throw new RollbackUtxoStore.InvalidBootstrapException(
          "declared bootstrap count exceeds its configured bound");
    }
    SecureDirectory parentDirectory = null;
    BootstrapParentLock parentLock = null;
    PreparedBootstrap prepared = null;
    try {
      Files.createDirectories(parent);
      if (!Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) {
        throw new RollbackUtxoStore.InvalidBootstrapException(
            "bootstrap parent is symbolic or not a directory");
      }
      requirePrivateParent(parent);
      parentDirectory = SecureDirectory.open(parent);
      parentLock = acquireBootstrapParentLock(parentDirectory);
      Path staging = Files.createTempDirectory(parent, "." + targetName + ".bootstrap-");
      SecureDirectory stagingDirectory = SecureDirectory.open(staging);
      parentDirectory.forceDirectory();
      prepared =
          new PreparedBootstrap(
              staging, stagingDirectory, parentDirectory, parentLock, targetName, limits);
      prepared.prepare(outputs, declaredCount);
      return prepared;
    } catch (IOException failure) {
      closeFailedBootstrap(prepared, parentLock, parentDirectory);
      throw new RollbackUtxoStore.InvalidBootstrapException(
          "creating bootstrap staging failed", failure);
    } catch (RuntimeException | Error failure) {
      closeFailedBootstrap(prepared, parentLock, parentDirectory);
      throw failure;
    }
  }

  private static void closeFailedBootstrap(
      PreparedBootstrap prepared, BootstrapParentLock parentLock, SecureDirectory parentDirectory) {
    if (prepared != null) {
      prepared.close();
      return;
    }
    if (parentLock != null) {
      parentLock.close();
    }
    if (parentDirectory != null) {
      parentDirectory.close();
    }
  }

  static final class PreparedBootstrap implements AutoCloseable {
    private final Path stagingRoot;
    private final SecureDirectory stagingDirectory;
    private final SecureDirectory parentDirectory;
    private final BootstrapParentLock parentLock;
    private final String stagingName;
    private final String targetName;
    private final RollbackUtxoStore.BootstrapLimits limits;
    private final List<Path> currentFiles = new ArrayList<>();
    private Path sortedFile;
    private long outputCount;
    private long currentTemporaryBytes;
    private long maximumTemporaryBytesObserved;
    private int maximumChunkEntriesObserved;
    private int maximumMergeFanInObserved;
    private boolean published;
    private boolean closed;

    private PreparedBootstrap(
        Path stagingRoot,
        SecureDirectory stagingDirectory,
        SecureDirectory parentDirectory,
        BootstrapParentLock parentLock,
        String targetName,
        RollbackUtxoStore.BootstrapLimits limits) {
      this.stagingRoot = stagingRoot;
      this.stagingDirectory = stagingDirectory;
      this.parentDirectory = parentDirectory;
      this.parentLock = parentLock;
      this.stagingName = stagingRoot.getFileName().toString();
      this.targetName = targetName;
      this.limits = limits;
    }

    long outputCount() {
      return outputCount;
    }

    int maximumChunkEntriesObserved() {
      return maximumChunkEntriesObserved;
    }

    int maximumMergeFanInObserved() {
      return maximumMergeFanInObserved;
    }

    long maximumTemporaryBytesObserved() {
      return maximumTemporaryBytesObserved;
    }

    Path stagingRootForTest() {
      return stagingRoot;
    }

    SecureDirectory secureDirectory() {
      requireOwned();
      return stagingDirectory;
    }

    Iterator<UtxoRun.Entry> sortedEntries() {
      requireOwned();
      if (sortedFile == null) {
        throw new IllegalStateException("bootstrap has not been prepared");
      }
      return new EntryFileIterator(stagingDirectory, sortedFile.getFileName().toString());
    }

    void publish() {
      requireOwned();
      if (parentDirectory.exists(targetName)) {
        throw new RollbackUtxoStore.InvalidStoreRootException(
            "bootstrap target appeared before publish");
      }
      for (Path file : List.copyOf(currentFiles)) {
        deleteOwnedFile(file);
      }
      currentFiles.clear();
      sortedFile = null;
      try {
        parentDirectory.moveDirectory(stagingName, targetName, stagingDirectory.fileKey);
        stagingDirectory.close();
        published = true;
        closed = true;
        releaseParent();
      } catch (IOException failure) {
        throw new RollbackUtxoStore.InvalidBootstrapException(
            "publishing bootstrap root failed", failure);
      }
    }

    private void prepare(Iterator<RollbackUtxoStore.CreatedOutput> outputs, long declaredCount) {
      List<RollbackUtxoStore.CreatedOutput> chunk = new ArrayList<>(limits.maximumChunkOutputs());
      long seen = 0;
      while (outputs.hasNext()) {
        if (seen >= declaredCount) {
          throw new RollbackUtxoStore.InvalidBootstrapException(
              "bootstrap source exceeds declared output count");
        }
        RollbackUtxoStore.CreatedOutput output =
            Objects.requireNonNull(outputs.next(), "bootstrap output");
        long encodedBytes = Math.addExact(KEY_BYTES + Integer.BYTES, output.txOutCbor().length);
        if (encodedBytes > limits.maximumTemporaryBytes()) {
          throw new RollbackUtxoStore.InvalidBootstrapException(
              "one bootstrap output exceeds the temporary-byte bound");
        }
        chunk.add(output);
        seen++;
        if (chunk.size() == limits.maximumChunkOutputs()) {
          writeChunk(chunk);
          chunk.clear();
        }
      }
      if (seen != declaredCount) {
        throw new RollbackUtxoStore.InvalidBootstrapException(
            "bootstrap source count " + seen + " != declared " + declaredCount);
      }
      if (!chunk.isEmpty() || currentFiles.isEmpty()) {
        writeChunk(chunk);
      }
      outputCount = seen;
      mergePasses();
      sortedFile = currentFiles.getFirst();
    }

    private void writeChunk(List<RollbackUtxoStore.CreatedOutput> entries) {
      maximumChunkEntriesObserved = Math.max(maximumChunkEntriesObserved, entries.size());
      List<RollbackUtxoStore.CreatedOutput> sorted = new ArrayList<>(entries);
      sorted.sort(Comparator.comparing(output -> key(output.reference()), Arrays::compareUnsigned));
      byte[] previous = null;
      Path file = stagingRoot.resolve("spool-" + currentFiles.size() + ".bin");
      long outputBytes = 0;
      try (DataOutputStream output =
          new DataOutputStream(
              new BufferedOutputStream(
                  stagingDirectory.createOutput(file.getFileName().toString())))) {
        for (RollbackUtxoStore.CreatedOutput entry : sorted) {
          byte[] key = key(entry.reference());
          if (previous != null && Arrays.equals(previous, key)) {
            throw new RollbackUtxoStore.InvalidBootstrapException(
                "duplicate bootstrap output reference");
          }
          previous = key;
          byte[] value = entry.txOutCbor();
          long recordBytes = KEY_BYTES + Integer.BYTES + (long) value.length;
          observeTemporaryBytes(
              Math.addExact(currentTemporaryBytes, Math.addExact(outputBytes, recordBytes)));
          fault(FaultPoint.BEFORE_BOOTSTRAP_RECORD_WRITE);
          output.write(key);
          output.writeInt(value.length);
          output.write(value);
          outputBytes = Math.addExact(outputBytes, recordBytes);
        }
      } catch (IOException failure) {
        throw new RollbackUtxoStore.InvalidBootstrapException(
            "writing bootstrap chunk failed", failure);
      }
      addTemporaryFile(file);
    }

    private void mergePasses() {
      int pass = 0;
      while (currentFiles.size() > 1) {
        List<Path> inputs = List.copyOf(currentFiles);
        List<Path> outputs = new ArrayList<>();
        for (int start = 0; start < inputs.size(); start += limits.maximumMergeFanIn()) {
          int end = Math.min(inputs.size(), start + limits.maximumMergeFanIn());
          List<Path> group = inputs.subList(start, end);
          maximumMergeFanInObserved = Math.max(maximumMergeFanInObserved, group.size());
          Path merged = stagingRoot.resolve("merge-" + pass + "-" + outputs.size() + ".bin");
          merge(group, merged);
          outputs.add(merged);
          for (Path input : group) {
            long size = fileSize(input);
            deleteOwnedFile(input);
            currentTemporaryBytes -= size;
            currentFiles.remove(input);
          }
          addTemporaryFile(merged);
        }
        currentFiles.clear();
        currentFiles.addAll(outputs);
        pass++;
      }
    }

    private void merge(List<Path> inputs, Path outputFile) {
      List<EntryFileIterator> readers = new ArrayList<>();
      PriorityQueue<MergeCursor> queue =
          new PriorityQueue<>(
              Comparator.comparing(cursor -> cursor.entry.key(), Arrays::compareUnsigned));
      try {
        for (Path input : inputs) {
          EntryFileIterator reader =
              new EntryFileIterator(stagingDirectory, input.getFileName().toString());
          readers.add(reader);
          if (reader.hasNextRaw()) {
            queue.add(new MergeCursor(reader, reader.nextRaw()));
          }
        }
        long outputBytes = 0;
        byte[] previous = null;
        try (DataOutputStream output =
            new DataOutputStream(
                new BufferedOutputStream(
                    stagingDirectory.createOutput(outputFile.getFileName().toString())))) {
          while (!queue.isEmpty()) {
            MergeCursor cursor = queue.remove();
            RawEntry entry = cursor.entry;
            if (previous != null && Arrays.equals(previous, entry.key())) {
              throw new RollbackUtxoStore.InvalidBootstrapException(
                  "duplicate bootstrap output reference");
            }
            previous = entry.key();
            long recordBytes = KEY_BYTES + Integer.BYTES + (long) entry.value().length;
            long projectedOutputBytes = Math.addExact(outputBytes, recordBytes);
            observeTemporaryBytes(Math.addExact(currentTemporaryBytes, projectedOutputBytes));
            output.write(entry.key());
            output.writeInt(entry.value().length);
            output.write(entry.value());
            outputBytes = projectedOutputBytes;
            if (cursor.reader.hasNextRaw()) {
              queue.add(new MergeCursor(cursor.reader, cursor.reader.nextRaw()));
            }
          }
        }
      } catch (IOException failure) {
        throw new RollbackUtxoStore.InvalidBootstrapException(
            "merging bootstrap chunks failed", failure);
      } finally {
        readers.forEach(EntryFileIterator::close);
      }
    }

    private void addTemporaryFile(Path file) {
      long size = fileSize(file);
      currentTemporaryBytes = Math.addExact(currentTemporaryBytes, size);
      observeTemporaryBytes(currentTemporaryBytes);
      currentFiles.add(file);
    }

    private void observeTemporaryBytes(long bytes) {
      maximumTemporaryBytesObserved = Math.max(maximumTemporaryBytesObserved, bytes);
      if (bytes > limits.maximumTemporaryBytes()) {
        throw new RollbackUtxoStore.InvalidBootstrapException(
            "bootstrap temporary bytes exceed configured bound");
      }
    }

    private long fileSize(Path file) {
      try {
        return stagingDirectory.regularFileSize(file.getFileName().toString());
      } catch (IOException failure) {
        throw new RollbackUtxoStore.InvalidBootstrapException(
            "reading bootstrap spool size failed", failure);
      }
    }

    private void requireOwned() {
      if (closed
          || !Files.isDirectory(stagingRoot, LinkOption.NOFOLLOW_LINKS)
          || !Objects.equals(stagingDirectory.fileKey, fileKey(stagingRoot))) {
        throw new RollbackUtxoStore.UnsafeCleanupException(
            "bootstrap staging root was replaced; refusing to touch it");
      }
    }

    @Override
    public void close() {
      if (closed || published) {
        return;
      }
      RuntimeException failure = null;
      try {
        requireOwned();
        for (String name : stagingDirectory.names()) {
          stagingDirectory.deleteIfExists(name, false);
        }
        stagingDirectory.forceDirectory();
        stagingDirectory.requireOwned();
        fault(FaultPoint.STAGING_CLEANUP_AFTER_FINAL_CHECK);
        parentDirectory.deleteDirectory(stagingName, stagingDirectory.fileKey);
        closed = true;
      } catch (RuntimeException runtime) {
        failure = runtime;
      } catch (IOException ioFailure) {
        failure =
            new RollbackUtxoStore.InvalidBootstrapException(
                "cleaning bootstrap staging failed", ioFailure);
      } finally {
        stagingDirectory.close();
        releaseParent();
      }
      if (failure != null) {
        throw failure;
      }
    }

    private void deleteOwnedFile(Path file) {
      requireOwned();
      if (!file.getParent().equals(stagingRoot)) {
        throw new RollbackUtxoStore.UnsafeCleanupException(
            "refusing to delete outside bootstrap staging");
      }
      try {
        stagingDirectory.deleteIfExists(file.getFileName().toString(), true);
      } catch (IOException failure) {
        throw new RollbackUtxoStore.InvalidBootstrapException(
            "deleting bootstrap spool failed", failure);
      }
    }

    private void releaseParent() {
      parentLock.close();
      parentDirectory.close();
    }
  }

  private record MergeCursor(EntryFileIterator reader, RawEntry entry) {}

  private record RawEntry(byte[] key, byte[] value) {}

  private static final class EntryFileIterator implements Iterator<UtxoRun.Entry>, AutoCloseable {
    private final DataInputStream input;
    private RawEntry next;
    private boolean ended;

    EntryFileIterator(SecureDirectory directory, String name) {
      try {
        input = new DataInputStream(new BufferedInputStream(directory.openInput(name)));
      } catch (IOException failure) {
        throw new RollbackUtxoStore.InvalidBootstrapException(
            "opening bootstrap spool failed", failure);
      }
    }

    boolean hasNextRaw() {
      load();
      return next != null;
    }

    RawEntry nextRaw() {
      load();
      if (next == null) {
        throw new NoSuchElementException();
      }
      RawEntry result = next;
      next = null;
      return result;
    }

    @Override
    public boolean hasNext() {
      return hasNextRaw();
    }

    @Override
    public UtxoRun.Entry next() {
      RawEntry raw = nextRaw();
      return UtxoRun.Entry.of(Arrays.copyOf(raw.key(), 32), indexOf(raw.key()), raw.value());
    }

    private void load() {
      if (next != null || ended) {
        return;
      }
      try {
        byte[] key = input.readNBytes(KEY_BYTES);
        if (key.length == 0) {
          ended = true;
          close();
          return;
        }
        if (key.length != KEY_BYTES) {
          throw new EOFException("truncated bootstrap key");
        }
        int valueLength = input.readInt();
        if (valueLength < 0) {
          throw new IOException("negative bootstrap value length");
        }
        byte[] value = input.readNBytes(valueLength);
        if (value.length != valueLength) {
          throw new EOFException("truncated bootstrap value");
        }
        next = new RawEntry(key, value);
      } catch (IOException failure) {
        close();
        throw new RollbackUtxoStore.InvalidBootstrapException(
            "reading bootstrap spool failed", failure);
      }
    }

    @Override
    public void close() {
      try {
        input.close();
      } catch (IOException ignored) {
        // best-effort read-handle cleanup inside an already-owned staging root
      }
    }
  }

  private static byte[] encodeMetadata(ChainMetadata metadata) {
    try {
      ByteArrayOutputStream bytes = new ByteArrayOutputStream();
      try (DataOutputStream output = new DataOutputStream(bytes)) {
        output.writeInt(METADATA_MAGIC);
        output.writeInt(METADATA_VERSION);
        output.write(metadata.chainIdentity().identifier());
        writePoint(output, metadata.basePoint());
        writePoint(output, metadata.settledPoint());
        output.write(metadata.settledDeltaFingerprint());
      }
      return bytes.toByteArray();
    } catch (IOException impossible) {
      throw new UncheckedIOException(impossible);
    }
  }

  private static ChainMetadata decodeMetadata(byte[] encoded) {
    try {
      if (encoded.length < 8 + 32 + 1 + 1 + 32 + CHECKSUM_BYTES) {
        throw new RollbackUtxoStore.CorruptStoreException("provider metadata is truncated");
      }
      int bodyLength = verifyChecksum(encoded, "provider metadata");
      try (DataInputStream input =
          new DataInputStream(new ByteArrayInputStream(encoded, 0, bodyLength))) {
        if (input.readInt() != METADATA_MAGIC || input.readInt() != METADATA_VERSION) {
          throw new RollbackUtxoStore.CorruptStoreException(
              "provider metadata magic/version mismatch");
        }
        byte[] chain = input.readNBytes(32);
        RollbackUtxoStore.ChainPoint base = readPoint(input);
        RollbackUtxoStore.ChainPoint settled = readPoint(input);
        byte[] fingerprint = input.readNBytes(32);
        if (chain.length != 32 || fingerprint.length != 32 || input.read() != -1) {
          throw new RollbackUtxoStore.CorruptStoreException(
              "provider metadata has a truncated or trailing body");
        }
        return new ChainMetadata(
            new RollbackUtxoStore.ChainIdentity(chain), base, settled, fingerprint);
      }
    } catch (EOFException failure) {
      throw new RollbackUtxoStore.CorruptStoreException("provider metadata is truncated", failure);
    } catch (IllegalArgumentException malformed) {
      throw new RollbackUtxoStore.CorruptStoreException(
          "provider metadata contains a malformed identity", malformed);
    } catch (IOException failure) {
      throw new RollbackUtxoStore.CorruptStoreException(
          "reading provider metadata failed", failure);
    }
  }

  private static byte[] encodeTransition(Transition transition) {
    try {
      ByteArrayOutputStream bytes = new ByteArrayOutputStream();
      try (DataOutputStream output = new DataOutputStream(bytes)) {
        output.writeInt(TRANSITION_MAGIC);
        output.writeInt(TRANSITION_VERSION);
        output.write(transition.chainIdentity().identifier());
        writePoint(output, transition.basePoint());
        writePoint(output, transition.oldPoint());
        output.write(transition.oldDeltaFingerprint());
        writePoint(output, transition.newPoint());
        output.write(transition.newDeltaFingerprint());
      }
      return bytes.toByteArray();
    } catch (IOException impossible) {
      throw new UncheckedIOException(impossible);
    }
  }

  private static Transition decodeTransition(byte[] encoded) {
    try {
      int bodyLength = verifyChecksum(encoded, "provider transition");
      try (DataInputStream input =
          new DataInputStream(new ByteArrayInputStream(encoded, 0, bodyLength))) {
        if (input.readInt() != TRANSITION_MAGIC || input.readInt() != TRANSITION_VERSION) {
          throw new RollbackUtxoStore.CorruptStoreException(
              "provider transition magic/version mismatch");
        }
        byte[] chain = input.readNBytes(32);
        RollbackUtxoStore.ChainPoint base = readPoint(input);
        RollbackUtxoStore.ChainPoint old = readPoint(input);
        byte[] oldFingerprint = input.readNBytes(32);
        RollbackUtxoStore.ChainPoint next = readPoint(input);
        byte[] newFingerprint = input.readNBytes(32);
        if (chain.length != 32
            || oldFingerprint.length != 32
            || !(next instanceof RollbackUtxoStore.Point block)
            || newFingerprint.length != 32
            || input.read() != -1) {
          throw new RollbackUtxoStore.CorruptStoreException(
              "provider transition has a truncated or trailing body");
        }
        return new Transition(
            new RollbackUtxoStore.ChainIdentity(chain),
            base,
            old,
            oldFingerprint,
            block,
            newFingerprint);
      }
    } catch (EOFException failure) {
      throw new RollbackUtxoStore.CorruptStoreException(
          "provider transition is truncated", failure);
    } catch (IllegalArgumentException malformed) {
      throw new RollbackUtxoStore.CorruptStoreException(
          "provider transition contains malformed identity", malformed);
    } catch (IOException failure) {
      throw new RollbackUtxoStore.CorruptStoreException(
          "reading provider transition failed", failure);
    }
  }

  private static void writeAtomic(
      Path root,
      String targetName,
      String temporaryName,
      byte[] body,
      FaultPoint afterTemporaryFsync,
      FaultPoint beforePublish,
      FaultPoint beforeDirectoryFsync,
      String label) {
    if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
      throw new RollbackUtxoStore.CorruptStoreException(
          label + " root is not a non-symbolic-link directory");
    }
    Path target = root.resolve(targetName);
    Path temporary = root.resolve(temporaryName);
    if (Files.exists(temporary, LinkOption.NOFOLLOW_LINKS)) {
      throw new RollbackUtxoStore.CorruptStoreException(
          "torn " + label + " temporary file is present");
    }
    CRC32C checksum = new CRC32C();
    checksum.update(body, 0, body.length);
    try (FileChannel channel =
        FileChannel.open(
            temporary,
            StandardOpenOption.CREATE_NEW,
            StandardOpenOption.WRITE,
            LinkOption.NOFOLLOW_LINKS)) {
      java.nio.ByteBuffer output =
          java.nio.ByteBuffer.allocate(body.length + CHECKSUM_BYTES)
              .put(body)
              .putInt((int) checksum.getValue())
              .flip();
      while (output.hasRemaining()) {
        channel.write(output);
      }
      channel.force(true);
      fault(afterTemporaryFsync);
    } catch (IOException failure) {
      throw new RollbackUtxoStore.CorruptStoreException("writing " + label + " failed", failure);
    }
    fault(beforePublish);
    try {
      Files.move(
          temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      fault(beforeDirectoryFsync);
      fsyncDirectory(root);
    } catch (IOException failure) {
      throw new RollbackUtxoStore.CorruptStoreException("publishing " + label + " failed", failure);
    }
  }

  private static byte[] readBounded(Path file, long maximumBytes, String label) throws IOException {
    long size = Files.size(file);
    if (size < CHECKSUM_BYTES || size > maximumBytes) {
      throw new RollbackUtxoStore.CorruptStoreException(label + " violates its fixed size bound");
    }
    byte[] encoded = Files.readAllBytes(file);
    if (encoded.length != size) {
      throw new RollbackUtxoStore.CorruptStoreException(label + " changed while being read");
    }
    return encoded;
  }

  private static int verifyChecksum(byte[] encoded, String label) {
    int bodyLength = encoded.length - CHECKSUM_BYTES;
    CRC32C checksum = new CRC32C();
    checksum.update(encoded, 0, bodyLength);
    int stored = java.nio.ByteBuffer.wrap(encoded, bodyLength, CHECKSUM_BYTES).getInt();
    if ((int) checksum.getValue() != stored) {
      throw new RollbackUtxoStore.CorruptStoreException(label + " checksum mismatch");
    }
    return bodyLength;
  }

  private static void fsyncDirectory(Path root) throws IOException {
    try (FileChannel directory = FileChannel.open(root, StandardOpenOption.READ)) {
      directory.force(true);
    }
  }

  private static void writePoint(DataOutputStream output, RollbackUtxoStore.ChainPoint point)
      throws IOException {
    switch (point) {
      case RollbackUtxoStore.Origin ignored -> output.writeByte(0);
      case RollbackUtxoStore.Point block -> {
        output.writeByte(1);
        output.writeLong(block.slot());
        output.write(block.hash());
      }
    }
  }

  private static RollbackUtxoStore.ChainPoint readPoint(DataInputStream input) throws IOException {
    return switch (input.readUnsignedByte()) {
      case 0 -> RollbackUtxoStore.Origin.INSTANCE;
      case 1 -> new RollbackUtxoStore.Point(input.readLong(), input.readNBytes(32));
      default ->
          throw new RollbackUtxoStore.CorruptStoreException(
              "provider metadata has an unknown point tag");
    };
  }

  private static void updatePoint(MessageDigest digest, RollbackUtxoStore.ChainPoint point) {
    switch (point) {
      case RollbackUtxoStore.Origin ignored -> digest.update((byte) 0);
      case RollbackUtxoStore.Point block -> {
        digest.update((byte) 1);
        digest.update(longBytes(block.slot()));
        digest.update(block.hash());
      }
    }
  }

  private static byte[] key(RollbackUtxoStore.OutputRef reference) {
    byte[] key = new byte[KEY_BYTES];
    System.arraycopy(reference.transactionId(), 0, key, 0, 32);
    long index = reference.index();
    for (int offset = 0; offset < Long.BYTES; offset++) {
      key[KEY_BYTES - 1 - offset] = (byte) (index >>> (offset * 8));
    }
    return key;
  }

  private static long indexOf(byte[] key) {
    long index = 0;
    for (int offset = 32; offset < KEY_BYTES; offset++) {
      index = (index << 8) | (key[offset] & 0xFFL);
    }
    return index;
  }

  private static Object fileKey(Path path) {
    try {
      BasicFileAttributes attributes =
          Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
      if (!attributes.isDirectory() || attributes.isSymbolicLink()) {
        throw new RollbackUtxoStore.UnsafeCleanupException(
            "bootstrap staging is not an owned directory");
      }
      Object key = attributes.fileKey();
      if (key == null) {
        throw new RollbackUtxoStore.UnsafeCleanupException(
            "bootstrap filesystem exposes no stable inode identity");
      }
      return key;
    } catch (IOException failure) {
      throw new RollbackUtxoStore.UnsafeCleanupException(
          "cannot identify bootstrap staging root", failure);
    }
  }

  private static byte[] longBytes(long value) {
    return java.nio.ByteBuffer.allocate(Long.BYTES).putLong(value).array();
  }

  private static long slotOf(RollbackUtxoStore.ChainPoint point) {
    return point instanceof RollbackUtxoStore.Point block ? block.slot() : -1;
  }

  private static byte[] fixedBytes(byte[] bytes, int expected, String label) {
    byte[] copy = Objects.requireNonNull(bytes, label).clone();
    if (copy.length != expected) {
      throw new IllegalArgumentException(
          label + " must be " + expected + " bytes, got " + copy.length);
    }
    return copy;
  }
}
