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
import java.nio.channels.FileChannel;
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
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.CRC32C;

/** Package-private durable metadata and bounded-bootstrap implementation for the public facade. */
final class RollbackUtxoStoreSupport {

  static final String METADATA_FILE = "PROVIDER-METADATA";
  static final String METADATA_TEMP_FILE = "PROVIDER-METADATA.tmp";
  static final String TRANSITION_FILE = "PROVIDER-TRANSITION";
  static final String TRANSITION_TEMP_FILE = "PROVIDER-TRANSITION.tmp";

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

  private RollbackUtxoStoreSupport() {}

  enum FaultPoint {
    TRANSITION_TEMP_FSYNC,
    TRANSITION_PUBLISH,
    TRANSITION_DIRECTORY_FSYNC,
    BEFORE_LSM,
    AFTER_RUN_WRITE,
    AFTER_MANIFEST_WRITE,
    BEFORE_COMPACTION,
    AFTER_COMPACTION,
    BEFORE_PROMOTION,
    AFTER_PROMOTION,
    AFTER_TRANSITION_DELETE,
    FINAL_DIRECTORY_FSYNC,
    BEFORE_BOOTSTRAP_RECORD_WRITE,
    OPEN_AFTER_ROOT_CHECK;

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
          AFTER_PROMOTION,
          AFTER_TRANSITION_DELETE,
          FINAL_DIRECTORY_FSYNC);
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

  static final class RootGuard implements AutoCloseable {
    private final Path root;
    private final Object fileKey;
    private final SecureDirectoryStream<Path> directory;
    private final FileChannel directoryChannel;
    private final Map<String, Object> liveFileKeys = new HashMap<>();
    private boolean closed;

    @SuppressWarnings("unchecked")
    private RootGuard(Path root) {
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
        openedChannel = FileChannel.open(this.root, StandardOpenOption.READ);
        directoryChannel = openedChannel;
        fileKey = before.fileKey();
        requireOwned();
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
      if (!Path.of(name).equals(Path.of(name).getFileName())) {
        throw new RollbackUtxoStore.CorruptStoreException(
            "provider live-file name is not a basename");
      }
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
      liveFileKeys.clear();
      validateManifestFiles(manifest);
    }

    void forceDirectory() {
      try {
        directoryChannel.force(true);
      } catch (IOException failure) {
        throw new RollbackUtxoStore.CorruptStoreException(
            "fsyncing provider directory handle failed", failure);
      }
    }

    boolean exists(String name) {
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
      requireOwned();
      requireRegular(name);
      Set<OpenOption> options = Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
      try (SeekableByteChannel channel = directory.newByteChannel(Path.of(name), options)) {
        long size = channel.size();
        if (size < CHECKSUM_BYTES || size > maximumBytes) {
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
      requireOwned();
      if (exists(temporaryName)) {
        throw new RollbackUtxoStore.CorruptStoreException(
            "torn " + label + " temporary file is present");
      }
      CRC32C checksum = new CRC32C();
      checksum.update(body, 0, body.length);
      java.nio.ByteBuffer output =
          java.nio.ByteBuffer.allocate(body.length + CHECKSUM_BYTES)
              .put(body)
              .putInt((int) checksum.getValue())
              .flip();
      Set<OpenOption> options =
          Set.of(
              StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
      try (SeekableByteChannel opened = directory.newByteChannel(Path.of(temporaryName), options)) {
        if (!(opened instanceof FileChannel channel)) {
          throw new RollbackUtxoStore.CorruptStoreException(
              "provider filesystem cannot fsync handle-relative temporary files");
        }
        while (output.hasRemaining()) {
          channel.write(output);
        }
        channel.force(true);
        fault(afterTemporaryFsync);
      } catch (IOException failure) {
        throw new RollbackUtxoStore.CorruptStoreException(
            "writing " + label + " through its directory handle failed", failure);
      }
      fault(beforePublish);
      try {
        directory.move(Path.of(temporaryName), directory, Path.of(targetName));
        liveFileKeys.remove(targetName);
        requireRegular(targetName);
        fault(beforeDirectoryFsync);
        forceDirectory();
        requireOwned();
      } catch (IOException failure) {
        throw new RollbackUtxoStore.CorruptStoreException(
            "publishing " + label + " through its directory handle failed", failure);
      }
    }

    void deleteRegular(String name, boolean injectFault) {
      requireOwned();
      requireRegular(name);
      try {
        directory.deleteFile(Path.of(name));
        liveFileKeys.remove(name);
        if (injectFault) {
          fault(FaultPoint.AFTER_TRANSITION_DELETE);
        }
        forceDirectory();
        if (injectFault) {
          fault(FaultPoint.FINAL_DIRECTORY_FSYNC);
        }
        requireOwned();
      } catch (IOException failure) {
        throw new RollbackUtxoStore.CorruptStoreException(
            "deleting provider transition through its directory handle failed", failure);
      }
    }

    @Override
    public void close() {
      if (closed) {
        return;
      }
      closed = true;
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

  static void writeMetadata(RootGuard root, ChainMetadata metadata) {
    Objects.requireNonNull(root, "root");
    Objects.requireNonNull(metadata, "metadata");
    root.writeAtomic(
        METADATA_FILE,
        METADATA_TEMP_FILE,
        encodeMetadata(metadata),
        null,
        null,
        null,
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

  static ChainMetadata readMetadata(RootGuard root) {
    Objects.requireNonNull(root, "root");
    if (root.exists(METADATA_TEMP_FILE)) {
      throw new RollbackUtxoStore.CorruptStoreException(
          "torn provider metadata temporary file is present");
    }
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

  static void writeTransition(RootGuard root, Transition transition) {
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

  static Transition readTransition(RootGuard root) {
    Objects.requireNonNull(root, "root");
    return decodeTransition(
        root.readRegular(TRANSITION_FILE, MAXIMUM_TRANSITION_BYTES, "provider transition"));
  }

  static ChainMetadata recoverTransition(
      RootGuard root, RollbackUtxoStore.ChainIdentity expectedChain, long manifestSlot) {
    Objects.requireNonNull(root, "root");
    Objects.requireNonNull(expectedChain, "expectedChain");
    ChainMetadata metadata = readMetadata(root);
    boolean hasTransition = root.exists(TRANSITION_FILE);
    boolean hasTemporary = root.exists(TRANSITION_TEMP_FILE);
    if (hasTemporary) {
      if (hasTransition || manifestSlot != slotOf(metadata.settledPoint())) {
        throw new RollbackUtxoStore.CorruptStoreException(
            "torn provider transition cannot be reconciled with the durable frontier");
      }
      root.deleteRegular(TRANSITION_TEMP_FILE, false);
    }
    if (!hasTransition) {
      if (manifestSlot != slotOf(metadata.settledPoint())) {
        throw new RollbackUtxoStore.CorruptStoreException(
            "provider manifest advanced without a published transition");
      }
      return metadata;
    }

    Transition transition = readTransition(root);
    if (!transition.chainIdentity().equals(expectedChain)
        || !transition.chainIdentity().equals(metadata.chainIdentity())
        || !transition.basePoint().equals(metadata.basePoint())) {
      throw new RollbackUtxoStore.CorruptStoreException(
          "provider transition belongs to a foreign chain or snapshot base");
    }
    boolean metadataOld =
        metadata.settledPoint().equals(transition.oldPoint())
            && Arrays.equals(metadata.settledDeltaFingerprint(), transition.oldDeltaFingerprint());
    boolean metadataNew =
        metadata.settledPoint().equals(transition.newPoint())
            && Arrays.equals(metadata.settledDeltaFingerprint(), transition.newDeltaFingerprint());
    if (metadataOld && manifestSlot == slotOf(transition.oldPoint())) {
      root.deleteRegular(TRANSITION_FILE, true);
      return metadata;
    }
    if (metadataOld && manifestSlot == transition.newPoint().slot()) {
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
    if (metadataNew && manifestSlot == transition.newPoint().slot()) {
      root.deleteRegular(TRANSITION_FILE, true);
      return metadata;
    }
    throw new RollbackUtxoStore.CorruptStoreException(
        "provider transition, metadata, and manifest identify incompatible frontiers");
  }

  static void completeTransition(RootGuard root) {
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
    try {
      Files.createDirectories(parent);
      if (!Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) {
        throw new RollbackUtxoStore.InvalidBootstrapException(
            "bootstrap parent is symbolic or not a directory");
      }
      Path staging = Files.createTempDirectory(parent, "." + targetName + ".bootstrap-");
      PreparedBootstrap prepared =
          new PreparedBootstrap(staging, fileKey(staging), parent.resolve(targetName), limits);
      try {
        prepared.prepare(outputs, declaredCount);
        return prepared;
      } catch (RuntimeException | Error failure) {
        prepared.close();
        throw failure;
      }
    } catch (IOException failure) {
      throw new RollbackUtxoStore.InvalidBootstrapException(
          "creating bootstrap staging failed", failure);
    }
  }

  static final class PreparedBootstrap implements AutoCloseable {
    private final Path stagingRoot;
    private final Object ownerFileKey;
    private final Path target;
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
        Object ownerFileKey,
        Path target,
        RollbackUtxoStore.BootstrapLimits limits) {
      this.stagingRoot = stagingRoot;
      this.ownerFileKey = ownerFileKey;
      this.target = target;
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

    Iterator<UtxoRun.Entry> sortedEntries() {
      requireOwned();
      if (sortedFile == null) {
        throw new IllegalStateException("bootstrap has not been prepared");
      }
      return new EntryFileIterator(sortedFile);
    }

    void publish() {
      requireOwned();
      if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
        throw new RollbackUtxoStore.InvalidStoreRootException(
            "bootstrap target appeared before publish");
      }
      for (Path file : List.copyOf(currentFiles)) {
        deleteOwnedFile(file);
      }
      currentFiles.clear();
      sortedFile = null;
      try {
        Files.move(stagingRoot, target, StandardCopyOption.ATOMIC_MOVE);
        published = true;
        closed = true;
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
                  Files.newOutputStream(
                      file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)))) {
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
          EntryFileIterator reader = new EntryFileIterator(input);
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
                    Files.newOutputStream(
                        outputFile, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)))) {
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
        return Files.size(file);
      } catch (IOException failure) {
        throw new RollbackUtxoStore.InvalidBootstrapException(
            "reading bootstrap spool size failed", failure);
      }
    }

    private void requireOwned() {
      if (closed
          || !Files.isDirectory(stagingRoot, LinkOption.NOFOLLOW_LINKS)
          || !Objects.equals(ownerFileKey, fileKey(stagingRoot))) {
        throw new RollbackUtxoStore.UnsafeCleanupException(
            "bootstrap staging root was replaced; refusing to touch it");
      }
    }

    @Override
    public void close() {
      if (closed || published) {
        return;
      }
      requireOwned();
      try (var paths = Files.walk(stagingRoot)) {
        for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
          if (!path.normalize().startsWith(stagingRoot.normalize())) {
            throw new RollbackUtxoStore.UnsafeCleanupException(
                "bootstrap cleanup path escaped owned root");
          }
          Files.deleteIfExists(path);
        }
        closed = true;
      } catch (IOException failure) {
        throw new RollbackUtxoStore.InvalidBootstrapException(
            "cleaning bootstrap staging failed", failure);
      }
    }

    private void deleteOwnedFile(Path file) {
      requireOwned();
      if (!file.getParent().equals(stagingRoot)) {
        throw new RollbackUtxoStore.UnsafeCleanupException(
            "refusing to delete outside bootstrap staging");
      }
      try {
        Files.deleteIfExists(file);
      } catch (IOException failure) {
        throw new RollbackUtxoStore.InvalidBootstrapException(
            "deleting bootstrap spool failed", failure);
      }
    }
  }

  private record MergeCursor(EntryFileIterator reader, RawEntry entry) {}

  private record RawEntry(byte[] key, byte[] value) {}

  private static final class EntryFileIterator implements Iterator<UtxoRun.Entry>, AutoCloseable {
    private final DataInputStream input;
    private RawEntry next;
    private boolean ended;

    EntryFileIterator(Path file) {
      try {
        input =
            new DataInputStream(
                new BufferedInputStream(
                    Files.newInputStream(
                        file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)));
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
