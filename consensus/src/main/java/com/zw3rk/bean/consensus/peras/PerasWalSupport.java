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
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32C;

/**
 * Shared framed-append-log primitives for the Peras durable stores (own-vote WAL, cert store):
 * {@code magic(4) + version(1) + length(4) + payload + CRC32C(4)} records, single-writer file
 * lock, parent-directory fsync, and torn-tail-tolerant recovery scans. Package-private; the
 * stores own their payload codecs and keying semantics.
 */
final class PerasWalSupport {

  static final byte VERSION = 1;
  static final int HEADER_LEN = 9; // magic + version + length
  static final int CRC_LEN = 4;
  static final int MAX_PAYLOAD = 1_000_000;

  private PerasWalSupport() {}

  /** Fail-closed single-writer acquisition on {@code lockPath}'s channel. */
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

  static FileChannel openLockChannel(Path dir, String lockFileName) throws IOException {
    Path lockPath = dir.resolve(lockFileName);
    boolean created = Files.notExists(lockPath);
    FileChannel channel =
        FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
    if (created) {
      syncDir(dir);
    }
    return channel;
  }

  /** fsync the parent directory so a file creation/rename itself is durable. */
  static void syncDir(Path dir) throws IOException {
    try (FileChannel dirChannel = FileChannel.open(dir, StandardOpenOption.READ)) {
      dirChannel.force(true);
    }
  }

  static void syncDirUnchecked(Path dir) {
    try {
      syncDir(dir);
    } catch (IOException e) {
      throw new UncheckedIOException("parent directory fsync failed for " + dir, e);
    }
  }

  static byte[] frame(int magic, byte[] payload) {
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

  /** Append one framed record at the channel end and fsync data + metadata before returning. */
  static void appendFramed(FileChannel channel, int magic, byte[] payload) throws IOException {
    byte[] framed = frame(magic, payload);
    ByteBuffer buf = ByteBuffer.wrap(framed);
    long pos = channel.size();
    while (buf.hasRemaining()) {
      int written = channel.write(buf, pos);
      pos += written;
    }
    channel.force(true);
  }

  /** Scan outcome: verified payloads in file order plus the offset just past the last good one. */
  record Scan(List<byte[]> payloads, long lastGoodOffset) {}

  /**
   * Sequentially scan complete CRC-valid records from {@code channel}; stop (without throwing) at
   * the first incomplete/corrupt record — a torn tail from a mid-write crash.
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
        break;
      }
      header.flip();
      int foundMagic = header.getInt();
      byte version = header.get();
      int len = header.getInt();
      if (foundMagic != magic || version != VERSION || len < 0 || len > MAX_PAYLOAD) {
        break;
      }
      long recordEnd = offset + HEADER_LEN + (long) len + CRC_LEN;
      if (recordEnd > size) {
        break;
      }
      // header buffer was flipped before reading fields; rewind payload read needs header bytes for CRC.
      ByteBuffer body = ByteBuffer.allocate(len + CRC_LEN);
      readFullyAt(channel, body, offset + HEADER_LEN);
      if (body.hasRemaining()) {
        break;
      }
      body.flip();
      byte[] payload = new byte[len];
      body.get(payload);
      int storedCrc = body.getInt();
      CRC32C crc = new CRC32C();
      crc.update(header.array(), 0, HEADER_LEN);
      crc.update(payload);
      if ((int) crc.getValue() != storedCrc) {
        break;
      }
      payloads.add(payload);
      offset = recordEnd;
    }
    return new Scan(payloads, offset);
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
