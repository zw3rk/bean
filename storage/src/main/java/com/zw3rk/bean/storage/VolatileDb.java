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

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A minimal append-only store for raw blocks, indexed by block number (M1). The
 * on-disk format is a sequence of {@code [u64 blockNo, u32 length, length bytes]}
 * records; the {@code blockNo -> (offset, length)} index is rebuilt by scanning
 * the file on open, so blocks survive a restart.
 *
 * <p>This is deliberately simple — the full mmap/FFM, hash-indexed, rollback-
 * aware VolatileDB (and ImmutableDB/LedgerDB) arrive in M2. It exists so M1 can
 * persist what it follows and read it back.
 */
public final class VolatileDb implements AutoCloseable {

  private static final int RECORD_HEADER = Long.BYTES + Integer.BYTES; // 12

  /** Maximum allowed block length to prevent OOM on corrupt files. */
  private static final int MAX_BLOCK_LEN = 100_000_000; // 100 MB

  private final FileChannel channel;
  private final ConcurrentHashMap<Long, long[]> index = new ConcurrentHashMap<>(); // blockNo -> {offset, len}
  private long appendOffset;

  public VolatileDb(Path file) {
    try {
      channel =
          FileChannel.open(
              file,
              StandardOpenOption.CREATE,
              StandardOpenOption.READ,
              StandardOpenOption.WRITE);
      rebuildIndex();
    } catch (IOException e) {
      throw new StorageException("opening VolatileDb at " + file + " failed", e);
    }
  }

  /**
   * Append a block, returning {@code true} if written. A {@code blockNo} already present is skipped
   * (returns {@code false}): re-appending it would orphan the old record and grow the file without
   * bound (M-10). On success the record is fsync'd so a crash/power-loss cannot lose it (C-2).
   */
  public synchronized boolean put(long blockNo, byte[] block) {
    if (index.containsKey(blockNo)) {
      return false; // already stored; do not append a duplicate on-disk record
    }
    try {
      ByteBuffer header = ByteBuffer.allocate(RECORD_HEADER);
      header.putLong(blockNo).putInt(block.length).flip();
      writeFullyAt(header, appendOffset);
      long dataOffset = appendOffset + RECORD_HEADER;
      writeFullyAt(ByteBuffer.wrap(block), dataOffset);
      appendOffset = dataOffset + block.length;
      channel.force(false);
      index.put(blockNo, new long[] {dataOffset, block.length});
      return true;
    } catch (IOException e) {
      throw new StorageException("appending block " + blockNo + " failed", e);
    }
  }

  /** Read back a stored block by number. */
  public Optional<byte[]> get(long blockNo) {
    long[] location = index.get(blockNo);
    if (location == null) {
      return Optional.empty();
    }
    try {
      ByteBuffer buffer = ByteBuffer.allocate(Math.toIntExact(location[1]));
      readFullyAt(buffer, location[0]);
      return Optional.of(buffer.array());
    } catch (IOException e) {
      throw new StorageException("reading block " + blockNo + " failed", e);
    }
  }

  /** Number of distinct blocks stored. */
  public int size() {
    return index.size();
  }

  @Override
  public void close() {
    try {
      channel.force(true);
      channel.close();
    } catch (IOException e) {
      throw new StorageException("closing VolatileDb failed", e);
    }
  }

  private void rebuildIndex() throws IOException {
    long fileSize = channel.size();
    long pos = 0;
    while (pos + RECORD_HEADER <= fileSize) {
      ByteBuffer header = ByteBuffer.allocate(RECORD_HEADER);
      readFullyAt(header, pos);
      header.flip();
      long blockNo = header.getLong();
      int length = header.getInt();
      long dataOffset = pos + RECORD_HEADER;
      if (length < 0 || length > MAX_BLOCK_LEN || dataOffset + length > fileSize) {
        break; // truncated or corrupt tail from a crash mid-append; ignore it
      }
      index.put(blockNo, new long[] {dataOffset, length});
      pos = dataOffset + length;
    }
    appendOffset = pos;
  }

  private void writeFullyAt(ByteBuffer src, long position) throws IOException {
    long p = position;
    while (src.hasRemaining()) {
      p += channel.write(src, p);
    }
  }

  private void readFullyAt(ByteBuffer dst, long position) throws IOException {
    long p = position;
    while (dst.hasRemaining()) {
      int n = channel.read(dst, p);
      if (n < 0) {
        throw new IOException("unexpected end of file at " + p);
      }
      p += n;
    }
  }
}
