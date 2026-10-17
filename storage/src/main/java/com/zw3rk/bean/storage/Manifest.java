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

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.WritableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * The durable list of live {@link UtxoRun}s for a {@link LsmUtxoStore} — its single source of
 * truth. It records, newest-first, each run's name, level and slot range, plus the next run
 * sequence and the highest flushed slot. It is rewritten atomically (temp file + {@code
 * ATOMIC_MOVE}) on every flush and compaction, so it is always consistent: a crash leaves either
 * the old or the new manifest, and on open any run file <i>not</i> named by the manifest is a
 * half-written orphan to be discarded (ADR-0022 Stage 3). This makes the rename the commit point
 * for both flush and compaction.
 */
record Manifest(long nextRunSeq, long highestFlushedSlot, List<Entry> runs) {

  static final String FILE = "MANIFEST";

  private static final int MAGIC = 0x424D414E; // "BMAN"

  /**
   * Manifest format version. <b>2</b> carries a CRC32C trailer (S-LSM-RUNCRC); <b>1</b>, which is
   * still read, does not.
   *
   * <p>This file is the store's single source of truth for which run files are live, so a flipped
   * byte in it points the store at the wrong run set, or at a {@code highestFlushedSlot} the runs
   * do not support, with nothing to notice. It was written with {@code writeAtomicRaw} while the
   * CRC32C {@code writeAtomic} sat right beside it in the same class.
   */
  private static final int VERSION = 2;

  private static final int LEGACY_VERSION_NO_CHECKSUM = 1;
  private static final int CHECKSUM_BYTES = 4; // CRC32C trailer, version >= 2

  // Fixed bytes read before the per-entry section: magic(4) ‖ version(4) ‖ nextRunSeq(8) ‖
  // highestFlushedSlot(8) ‖ count(4). Used to bound the declared entry count against the file size.
  private static final int FIXED_HEADER_BYTES = 28;

  // Minimum on-disk bytes of one entry (a zero-length name): level(4) ‖ minSlot(8) ‖ maxSlot(8) ‖
  // entryCount(8) ‖ nameLen(2). A declared count above (fileSize - header)/this cannot be honest,
  // so
  // rejecting it caps the ArrayList presize and stops a hostile count driving a startup OOM.
  private static final int MIN_ENTRY_BYTES = 30;
  private static final long MAXIMUM_BYTES = 64L * 1024 * 1024;
  private static final int MAXIMUM_CONSECUTIVE_ZERO_WRITES = 1024;

  /** A run's persisted metadata (the open handle is held separately at runtime). */
  record Entry(String name, int level, long minSlot, long maxSlot, long entryCount) {}

  /** Write the manifest to {@code dir/MANIFEST} atomically (temp + fsync + atomic rename). */
  void write(Path dir) throws IOException {
    try (RollbackUtxoStoreSupport.SecureDirectory directory =
        RollbackUtxoStoreSupport.SecureDirectory.open(dir)) {
      write(directory);
    }
  }

  void write(RollbackUtxoStoreSupport.SecureDirectory directory) {
    directory.writeAtomic( // writeAtomic, not writeAtomicRaw: it appends the CRC32C (S-LSM-RUNCRC)
        FILE,
        FILE + ".tmp",
        encode(),
        RollbackUtxoStoreSupport.FaultPoint.MANIFEST_TEMP_FSYNC,
        RollbackUtxoStoreSupport.FaultPoint.MANIFEST_PUBLISH,
        RollbackUtxoStoreSupport.FaultPoint.MANIFEST_DIRECTORY_FSYNC,
        "LSM manifest");
  }

  /** Write every byte even when the channel reports a legal short write. */
  static void writeFully(WritableByteChannel channel, ByteBuffer bytes) throws IOException {
    int zeroWrites = 0;
    while (bytes.hasRemaining()) {
      int written = channel.write(bytes);
      if (written < 0) {
        throw new EOFException("manifest channel closed during write");
      }
      if (written == 0) {
        if (++zeroWrites > MAXIMUM_CONSECUTIVE_ZERO_WRITES) {
          throw new IOException("manifest channel made no write progress");
        }
        Thread.onSpinWait();
      } else {
        zeroWrites = 0;
      }
    }
  }

  private byte[] encode() {
    ByteArrayOutputStream bos = new ByteArrayOutputStream();
    try (DataOutputStream out = new DataOutputStream(bos)) {
      out.writeInt(MAGIC);
      out.writeInt(VERSION);
      out.writeLong(nextRunSeq);
      out.writeLong(highestFlushedSlot);
      out.writeInt(runs.size());
      for (Entry e : runs) {
        out.writeInt(e.level());
        out.writeLong(e.minSlot());
        out.writeLong(e.maxSlot());
        out.writeLong(e.entryCount());
        byte[] name = e.name().getBytes(StandardCharsets.UTF_8);
        out.writeShort(name.length);
        out.write(name);
      }
    } catch (IOException impossible) {
      throw new java.io.UncheckedIOException(impossible);
    }
    return bos.toByteArray();
  }

  /**
   * Read {@code dir/MANIFEST}, or empty if it does not exist (a fresh store).
   *
   * <p>The manifest is local on-disk metadata that drives which run files are opened and deleted,
   * so a corrupt or hostile manifest must fail closed rather than escape or exhaust memory
   * (STORE-01): the declared entry count is bounded against the file size (no giant {@link
   * ArrayList} presize), every run name is validated to be a plain basename that resolves under the
   * store directory (no {@code ../} traversal into {@link UtxoRun#open}/deletion), a truncated body
   * is reported as a {@link StorageException} rather than a raw {@link EOFException}, and any
   * trailing bytes after the last entry are rejected.
   */
  static Manifest read(Path dir) throws IOException {
    Path file = dir.resolve(FILE);
    if (!Files.exists(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
      return new Manifest(0, -1, List.of());
    }
    if (!Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
      throw new StorageException("manifest " + file + " is not a regular file");
    }
    long fileSize = Files.size(file);
    if (fileSize > MAXIMUM_BYTES) {
      throw new StorageException("manifest " + file + " exceeds its fixed size bound");
    }
    byte[] encoded = Files.readAllBytes(file);
    if (encoded.length != fileSize) {
      throw new StorageException("manifest " + file + " changed while being read");
    }
    return decode(dir, file.toString(), encoded);
  }

  static Manifest read(RollbackUtxoStoreSupport.SecureDirectory directory) {
    if (!directory.exists(FILE)) {
      return new Manifest(0, -1, List.of());
    }
    byte[] encoded = directory.readRegular(FILE, 0, MAXIMUM_BYTES, "provider manifest");
    return decode(directory.root, directory.root.resolve(FILE).toString(), encoded);
  }

  static boolean inspectTemporary(RollbackUtxoStoreSupport.SecureDirectory directory) {
    String temporary = FILE + ".tmp";
    if (!directory.exists(temporary)) {
      return false;
    }
    byte[] encoded =
        directory.readRegular(temporary, 0, MAXIMUM_BYTES, "provider manifest temporary");
    decode(directory.root, directory.root.resolve(temporary).toString(), encoded);
    return true;
  }

  private static Manifest decode(Path dir, String label, byte[] rawBytes) {
    byte[] encoded = verifiedBody(label, rawBytes);
    long fileSize = encoded.length;
    try (DataInputStream in = new DataInputStream(new java.io.ByteArrayInputStream(encoded))) {
      int magic = in.readInt();
      int version = in.readInt();
      if (magic != MAGIC || (version != VERSION && version != LEGACY_VERSION_NO_CHECKSUM)) {
        throw new StorageException("manifest " + label + " bad header: " + magic + "/" + version);
      }
      long nextRunSeq = in.readLong();
      long highestFlushedSlot = in.readLong();
      int count = in.readInt();
      // Every honest entry occupies at least MIN_ENTRY_BYTES, so a count above what the file can
      // hold
      // is corrupt — reject before presizing the list (a hostile 2^31 count would otherwise OOM).
      long maxEntries = Math.max(0, (fileSize - FIXED_HEADER_BYTES) / MIN_ENTRY_BYTES);
      if (count < 0 || count > maxEntries) {
        throw new StorageException(
            "manifest " + label + " bad entry count " + count + " (max " + maxEntries + ")");
      }
      List<Entry> runs = new ArrayList<>(count);
      for (int i = 0; i < count; i++) {
        int level = in.readInt();
        long minSlot = in.readLong();
        long maxSlot = in.readLong();
        long entryCount = in.readLong();
        int nameLen = in.readUnsignedShort();
        byte[] name = new byte[nameLen];
        in.readFully(name);
        String runName = new String(name, StandardCharsets.UTF_8);
        validateRunName(dir, Path.of(label), runName);
        runs.add(new Entry(runName, level, minSlot, maxSlot, entryCount));
      }
      // A well-formed manifest ends exactly at the last entry; extra bytes mean corruption.
      if (in.read() != -1) {
        throw new StorageException(
            "manifest " + label + " has trailing bytes after " + count + " entries");
      }
      return new Manifest(nextRunSeq, highestFlushedSlot, runs);
    } catch (EOFException truncated) {
      throw new StorageException("manifest " + label + " is truncated", truncated);
    } catch (IOException impossible) {
      throw new StorageException("manifest " + label + " could not be decoded", impossible);
    }
  }

  /**
   * Strip and verify the CRC32C trailer of a version-2 manifest, returning the body the decoder
   * parses (S-LSM-RUNCRC). A version-1 manifest — written by the previous release — has no trailer
   * and is returned unchanged; the header check in {@link #decode} rejects any other version.
   */
  private static byte[] verifiedBody(String label, byte[] raw) {
    if (raw.length < 8) {
      return raw; // too short to carry a version; decode's header check reports it
    }
    int version = ByteBuffer.wrap(raw).getInt(4);
    if (version != VERSION) {
      return raw;
    }
    if (raw.length < CHECKSUM_BYTES) {
      throw new StorageException("manifest " + label + " is truncated");
    }
    byte[] body = java.util.Arrays.copyOf(raw, raw.length - CHECKSUM_BYTES);
    java.util.zip.CRC32C checksum = new java.util.zip.CRC32C();
    checksum.update(body, 0, body.length);
    int stored = ByteBuffer.wrap(raw).getInt(raw.length - CHECKSUM_BYTES);
    if ((int) checksum.getValue() != stored) {
      throw new StorageException(
          "manifest "
              + label
              + " failed its CRC32C checksum — the live run set cannot be trusted; the store must"
              + " not open against it");
    }
    return body;
  }

  /**
   * Reject any run name that is not a plain file-name element resolving directly under {@code dir}.
   * The names come from on-disk metadata and are concatenated with a suffix and passed to {@link
   * java.nio.file.Path#resolve} in {@link UtxoRun#open} and the run-file deletion paths; a name
   * such as {@code ../evil} or an absolute path would otherwise open or delete files outside the
   * store directory (STORE-01 path traversal).
   */
  private static void validateRunName(Path dir, Path file, String name) {
    if (name.isEmpty()
        || name.equals(".")
        || name.equals("..")
        || name.indexOf('/') >= 0
        || name.indexOf('\\') >= 0
        || name.indexOf('\0') >= 0) {
      throw new StorageException("manifest " + file + " has an unsafe run name: " + name);
    }
    Path root = dir.toAbsolutePath().normalize();
    Path resolved = root.resolve(name).normalize();
    if (!root.equals(resolved.getParent())) {
      throw new StorageException("manifest " + file + " run name escapes store dir: " + name);
    }
  }
}
