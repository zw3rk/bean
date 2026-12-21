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
package com.zw3rk.bean.consensus.peras;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.CRC32C;

/**
 * Shared framed-append-log primitives for the Peras durable stores (own-vote WAL, cert store):
 * {@code magic(4) + version(1) + length(4) + payload + CRC32C(4)} records, single-writer file
 * lock, parent-directory fsync, and recovery scans that distinguish a torn final tail (safe to
 * truncate) from mid-file corruption (fail closed, never truncate committed records).
 * Package-private; the stores own their payload codecs and keying semantics.
 */
final class PerasWalSupport {

  static final byte VERSION = 1;
  static final int HEADER_LEN = 9; // magic + version + length
  static final int CRC_LEN = 4;
  // 4 MiB: large-committee certs must never write successfully and then be rejected on restart.
  static final int MAX_PAYLOAD = 4 * 1024 * 1024;

  /**
   * JVM-static registry of lock paths held by this JVM, keyed by canonical (real) path. Checked
   * and inserted BEFORE opening a second FD on a locked inode: on POSIX, closing any FD referring
   * to a locked inode releases all process locks on it, so a duplicate same-JVM open must throw
   * without ever opening/closing a second FD.
   */
  private static final Set<Path> HELD_LOCK_PATHS = ConcurrentHashMap.newKeySet();

  /** A lock channel plus its canonical registration key (released on close/cleanup). */
  record LockRegistration(FileChannel channel, Path canonicalPath) {}

  private PerasWalSupport() {}

  /** Fail-closed single-writer acquisition on {@code lockChannel}. */
  static FileLock acquireLock(FileChannel lockChannel, Path lockPath) throws IOException {
    FileLock lock;
    try {
      lock = lockChannel.tryLock();
    } catch (OverlappingFileLockException sameJvm) {
      throw new PerasOwnVoteWal.SingleWriterLockException(
          "Peras store single-writer lock already held in this JVM: " + lockPath, sameJvm);
    }
    if (lock == null) {
      throw new PerasOwnVoteWal.SingleWriterLockException(
          "Peras store single-writer lock held by another process: " + lockPath);
    }
    return lock;
  }

  /**
   * Open the lock channel for {@code dir/lockFileName}, registering its canonical path in {@link
   * #HELD_LOCK_PATHS} BEFORE opening the FD. Duplicate same-JVM opens throw {@code
   * SingleWriterLockException} without touching the locked inode's FDs.
   */
  static LockRegistration openLockChannel(Path dir, String lockFileName) throws IOException {
    Path lockPath = dir.resolve(lockFileName);
    boolean created = Files.notExists(lockPath);
    if (created) {
      Files.createFile(lockPath);
    }
    Path canonical = lockPath.toRealPath();
    if (!HELD_LOCK_PATHS.add(canonical)) {
      throw new PerasOwnVoteWal.SingleWriterLockException(
          "Peras store single-writer lock already held in this JVM: " + lockPath);
    }
    try {
      FileChannel channel =
          FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
      if (created) {
        syncDir(dir);
      }
      return new LockRegistration(channel, canonical);
    } catch (IOException | RuntimeException e) {
      HELD_LOCK_PATHS.remove(canonical);
      throw e;
    }
  }

  /** Remove a lock-path registration (call on close and on every open-failure cleanup path). */
  static void releaseLockRegistration(Path canonicalPath) {
    if (canonicalPath != null) {
      HELD_LOCK_PATHS.remove(canonicalPath);
    }
  }

  /** fsync the parent directory so a file creation/rename itself is durable. */
  static void syncDir(Path dir) throws IOException {
    try (FileChannel dirChannel = FileChannel.open(dir, StandardOpenOption.READ)) {
      dirChannel.force(true);
    }
  }

  static byte[] frame(int magic, byte[] payload) {
    if (payload.length > MAX_PAYLOAD) {
      throw new IllegalArgumentException(
          "peras WAL payload " + payload.length + " exceeds MAX_PAYLOAD " + MAX_PAYLOAD);
    }
    ByteBuffer buf = ByteBuffer.allocate(HEADER_LEN + payload.length + CRC_LEN);
    buf.putInt(magic);
    buf.put(VERSION);
    buf.putInt(payload.length);
    buf.put(payload);
    CRC32C crc = new CRC32C();
    crc.update(buf.array(), 0, HEADER_LEN + payload.length);
    buf.putInt((int) crc.getValue());
    return buf.array();
  }

  /**
   * Append one framed record at the channel end and fsync data + metadata before returning.
   *
   * <p>On a partial-write failure the channel is truncated back to {@code startSize}. If that
   * truncation fails, or {@code force(true)} fails (a complete CRC-valid frame may sit on disk
   * while the caller believes the append failed — retrying could equivocate), {@code taint} is
   * latched so all subsequent mutations fail closed until reopen/recovery.
   */
  static void appendFramed(FileChannel channel, int magic, byte[] payload, AtomicBoolean taint)
      throws IOException {
    byte[] framed = frame(magic, payload);
    ByteBuffer buf = ByteBuffer.wrap(framed);
    long startSize = channel.size();
    long pos = startSize;
    try {
      while (buf.hasRemaining()) {
        int written = channel.write(buf, pos);
        if (written <= 0) {
          throw new IOException("peras WAL write made no progress at offset " + pos);
        }
        pos += written;
      }
    } catch (IOException writeFailure) {
      try {
        channel.truncate(startSize);
      } catch (IOException truncateFailure) {
        taint.set(true);
        writeFailure.addSuppressed(truncateFailure);
      }
      throw writeFailure;
    }
    try {
      channel.force(true);
    } catch (IOException forceFailure) {
      taint.set(true);
      throw forceFailure;
    }
  }

  /** Scan outcome: verified payloads in file order plus the offset just past the last good one. */
  record Scan(List<byte[]> payloads, long lastGoodOffset) {}

  /**
   * Sequentially scan complete CRC-valid records from {@code channel}.
   *
   * <p>A strictly final torn tail — {@code size - offset < HEADER_LEN + CRC_LEN}, {@code
   * recordEnd > size}, or {@code recordEnd == size} with a bad CRC on the sole trailing record —
   * ends the scan cleanly (caller truncates it). Mid-file corruption — a bad CRC with {@code
   * recordEnd < size}, or a bad header whose remaining bytes exceed a single torn frame or
   * contain a subsequent valid frame — throws {@link IOException} and the caller must NOT
   * truncate (committed records after the corruption would be silently lost otherwise).
   */
  static Scan scan(FileChannel channel, int magic) throws IOException {
    List<byte[]> payloads = new ArrayList<>();
    long size = channel.size();
    long offset = 0L;
    ByteBuffer header = ByteBuffer.allocate(HEADER_LEN);
    while (offset + HEADER_LEN + CRC_LEN <= size) {
      header.clear();
      readFullyAt(channel, header, offset);
      if (header.hasRemaining()) {
        break; // torn tail: header itself incomplete
      }
      header.flip();
      int foundMagic = header.getInt();
      byte version = header.get();
      int len = header.getInt();
      if (foundMagic != magic || version != VERSION || len < 0 || len > MAX_PAYLOAD) {
        if (isMidFileCorruption(channel, size, offset, magic)) {
          throw new IOException(
              "peras WAL mid-file corruption at offset " + offset + " (bad header); refusing to truncate");
        }
        break; // torn tail
      }
      long recordEnd = offset + HEADER_LEN + (long) len + CRC_LEN;
      if (recordEnd > size) {
        if (containsSubsequentValidFrame(channel, size, offset + 1, magic)) {
          throw new IOException(
              "peras WAL mid-file corruption at offset " + offset + " (length overruns file with following records); refusing to truncate");
        }
        break; // torn tail: final frame incomplete
      }
      ByteBuffer body = ByteBuffer.allocate(len + CRC_LEN);
      readFullyAt(channel, body, offset + HEADER_LEN);
      if (body.hasRemaining()) {
        break; // torn tail
      }
      body.flip();
      byte[] payload = new byte[len];
      body.get(payload);
      int storedCrc = body.getInt();
      CRC32C crc = new CRC32C();
      crc.update(header.array(), 0, HEADER_LEN);
      crc.update(payload);
      if ((int) crc.getValue() != storedCrc) {
        if (recordEnd < size) {
          throw new IOException(
              "peras WAL mid-file corruption at offset " + offset + " (CRC mismatch with following records); refusing to truncate");
        }
        break; // sole trailing record with bad CRC: torn tail
      }
      payloads.add(payload);
      offset = recordEnd;
    }
    return new Scan(payloads, offset);
  }

  private static boolean isMidFileCorruption(FileChannel channel, long size, long offset, int magic)
      throws IOException {
    long remaining = size - offset;
    if (remaining > (long) HEADER_LEN + MAX_PAYLOAD + CRC_LEN) {
      return true; // exceeds a single torn frame
    }
    return containsSubsequentValidFrame(channel, size, offset + 1, magic);
  }

  /** Whether a complete CRC-valid frame for {@code magic} exists at or after {@code from}. */
  private static boolean containsSubsequentValidFrame(
      FileChannel channel, long size, long from, int magic) throws IOException {
    byte[] magicBytes = ByteBuffer.allocate(4).putInt(magic).array();
    byte[] chunk = new byte[8192];
    byte[] tail = new byte[0];
    long pos = from;
    while (pos < size) {
      int toRead = (int) Math.min(chunk.length, size - pos);
      ByteBuffer buf = ByteBuffer.wrap(chunk, 0, toRead);
      readFullyAt(channel, buf, pos);
      if (buf.hasRemaining()) {
        break;
      }
      long combinedStart = pos - tail.length;
      byte[] combined = new byte[tail.length + toRead];
      System.arraycopy(tail, 0, combined, 0, tail.length);
      System.arraycopy(chunk, 0, combined, tail.length, toRead);
      for (int i = 0; i + 4 <= combined.length; i++) {
        if (combined[i] == magicBytes[0]
            && combined[i + 1] == magicBytes[1]
            && combined[i + 2] == magicBytes[2]
            && combined[i + 3] == magicBytes[3]) {
          if (isValidFrameAt(channel, size, combinedStart + i, magic)) {
            return true;
          }
        }
      }
      int tailLen = Math.min(3, combined.length);
      tail = Arrays.copyOfRange(combined, combined.length - tailLen, combined.length);
      pos += toRead;
    }
    return false;
  }

  private static boolean isValidFrameAt(FileChannel channel, long size, long at, int magic)
      throws IOException {
    if (at < 0 || at + HEADER_LEN + CRC_LEN > size) {
      return false;
    }
    ByteBuffer header = ByteBuffer.allocate(HEADER_LEN);
    readFullyAt(channel, header, at);
    if (header.hasRemaining()) {
      return false;
    }
    header.flip();
    if (header.getInt() != magic || header.get() != VERSION) {
      return false;
    }
    int len = header.getInt();
    if (len < 0 || len > MAX_PAYLOAD) {
      return false;
    }
    long recordEnd = at + HEADER_LEN + (long) len + CRC_LEN;
    if (recordEnd > size) {
      return false;
    }
    ByteBuffer body = ByteBuffer.allocate(len + CRC_LEN);
    readFullyAt(channel, body, at + HEADER_LEN);
    if (body.hasRemaining()) {
      return false;
    }
    body.flip();
    byte[] payload = new byte[len];
    body.get(payload);
    int storedCrc = body.getInt();
    CRC32C crc = new CRC32C();
    crc.update(header.array(), 0, HEADER_LEN);
    crc.update(payload);
    return (int) crc.getValue() == storedCrc;
  }

  private static void readFullyAt(FileChannel channel, ByteBuffer buf, long pos) throws IOException {
    long p = pos;
    while (buf.hasRemaining()) {
      int read = channel.read(buf, p);
      if (read < 0) {
        break;
      }
      p += read;
    }
  }
}
