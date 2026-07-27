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

import com.zw3rk.bean.storage.UtxoRun;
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
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.zip.CRC32C;

/** Package-private durable metadata and bounded-bootstrap implementation for the public facade. */
final class RollbackUtxoStoreSupport {

  static final String METADATA_FILE = "PROVIDER-METADATA";
  static final String METADATA_TEMP_FILE = "PROVIDER-METADATA.tmp";

  private static final int METADATA_MAGIC = 0x42555458; // "BUTX"
  private static final int METADATA_VERSION = 1;
  private static final int CHECKSUM_BYTES = Integer.BYTES;
  private static final int KEY_BYTES = 40;

  private RollbackUtxoStoreSupport() {}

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

  static void writeMetadata(Path root, ChainMetadata metadata) {
    Objects.requireNonNull(root, "root");
    Objects.requireNonNull(metadata, "metadata");
    if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
      throw new RollbackUtxoStore.CorruptStoreException(
          "metadata root is not a non-symbolic-link directory");
    }
    Path target = root.resolve(METADATA_FILE);
    Path temporary = root.resolve(METADATA_TEMP_FILE);
    if (Files.exists(temporary, LinkOption.NOFOLLOW_LINKS)) {
      throw new RollbackUtxoStore.CorruptStoreException(
          "torn provider metadata temporary file is present");
    }
    byte[] body = encodeMetadata(metadata);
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
    } catch (IOException failure) {
      throw new RollbackUtxoStore.CorruptStoreException(
          "writing provider metadata failed", failure);
    }
    try {
      Files.move(
          temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (IOException failure) {
      throw new RollbackUtxoStore.CorruptStoreException(
          "publishing provider metadata failed", failure);
    }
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
          output.write(key);
          output.writeInt(value.length);
          output.write(value);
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
            output.write(entry.key());
            output.writeInt(entry.value().length);
            output.write(entry.value());
            outputBytes =
                Math.addExact(outputBytes, KEY_BYTES + Integer.BYTES + (long) entry.value().length);
            observeTemporaryBytes(Math.addExact(currentTemporaryBytes, outputBytes));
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
      return key != null ? key : attributes.creationTime() + ":" + attributes.lastModifiedTime();
    } catch (IOException failure) {
      throw new RollbackUtxoStore.UnsafeCleanupException(
          "cannot identify bootstrap staging root", failure);
    }
  }

  private static byte[] longBytes(long value) {
    return java.nio.ByteBuffer.allocate(Long.BYTES).putLong(value).array();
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
