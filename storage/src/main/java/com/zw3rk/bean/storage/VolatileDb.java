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
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A minimal append-only store for raw blocks, indexed by block number (M1). The on-disk format is a
 * sequence of {@code [u64 blockNo, u32 length, length bytes]} records; the {@code blockNo ->
 * (offset, length)} index is rebuilt by scanning the file on open, so blocks survive a restart. The
 * latest record for a number wins, in memory and on the rescan: after a reorg the new chain's block
 * at a height replaces the old fork's (HC52). Upstream's VolatileDB is hash-keyed and keeps both
 * forks (ouroboros-consensus 0ce94ef21 Storage/VolatileDB/API.hs); a number-keyed store can hold
 * one body per height, so it holds the most recent one.
 *
 * <p>This is deliberately simple — the full mmap/FFM, hash-indexed, rollback- aware VolatileDB (and
 * ImmutableDB/LedgerDB) arrive in M2. It exists so M1 can persist what it follows and read it back.
 */
public final class VolatileDb implements AutoCloseable {

  private static final int RECORD_HEADER = Long.BYTES + Integer.BYTES; // 12

  /** Maximum allowed block length to prevent OOM on corrupt files. */
  private static final int MAX_BLOCK_LEN = 100_000_000; // 100 MB

  /**
   * Cap on consecutive zero-progress channel operations in {@link #writeFullyAt} / {@link
   * #readFullyAt}: a channel that returns {@code 0} forever without making progress (or a short
   * count stuck at zero) would otherwise wedge the calling thread in an unbounded busy-spin. Past
   * the cap the operation fails loudly instead (same posture as {@code Manifest.writeFully}).
   */
  private static final int MAX_CONSECUTIVE_ZERO_PROGRESS = 1024;

  private final FileChannel channel;
  private final ConcurrentHashMap<Long, long[]> index =
      new ConcurrentHashMap<>(); // blockNo -> {offset, len}
  private long appendOffset;
  private boolean fsyncFailed;

  /** Test seam: simulate an unrecoverable fsync failure so the poison posture is exercisable. */
  void poisonDurabilityForTest() {
    this.fsyncFailed = true;
  }

  public VolatileDb(Path file) {
    try {
      // NOFOLLOW_LINKS: a store-owned file, so a symlink standing where it belongs is a
      // redirection attempt, not a layout (STORE-01, as ImmutableDb/EbTxStore). CREATE still
      // creates a genuinely absent file; this only refuses an existing path that is a link.
      channel =
          FileChannel.open(
              file,
              StandardOpenOption.CREATE,
              StandardOpenOption.READ,
              StandardOpenOption.WRITE,
              LinkOption.NOFOLLOW_LINKS);
      rebuildIndex();
    } catch (IOException e) {
      throw new StorageException("opening VolatileDb at " + file + " failed", e);
    }
  }

  /**
   * Append a block, returning {@code true} if written. A {@code blockNo} already present with the
   * same bytes is skipped (returns {@code false}): re-appending it would orphan the old record and
   * grow the file without bound (M-10). A {@code blockNo} present with DIFFERENT bytes is a reorged
   * replacement (HC52): it is appended and served from then on, and the rescan on the next open
   * keeps it too (the later record wins). It used to be skipped, so {@link #get} kept serving the
   * abandoned fork's body. On success the record is fsync'd so a crash/power-loss cannot lose it
   * (C-2).
   */
  public synchronized boolean put(long blockNo, byte[] block) {
    if (fsyncFailed) {
      throw new StorageException(
          "VolatileDb at " + channel + " has an unrecoverable fsync failure");
    }
    // Reject at the door what the scan would reject on the next open. A negative number can never
    // come back (rebuildIndex refuses it), and a block past MAX_BLOCK_LEN writes a length the scan
    // treats as a corrupt tail — silently dropping that record AND every record appended after it.
    if (blockNo < 0) {
      throw new StorageException("negative block number: " + blockNo);
    }
    if (block == null) {
      throw new StorageException("null block for block number " + blockNo);
    }
    if (block.length > MAX_BLOCK_LEN) {
      throw new StorageException(
          "block "
              + blockNo
              + " is "
              + block.length
              + " bytes, past the "
              + MAX_BLOCK_LEN
              + " cap");
    }
    long[] existing = index.get(blockNo);
    if (existing != null && sameBytesAt(existing, block)) {
      return false; // already stored; do not append a duplicate on-disk record
    }
    try {
      ByteBuffer header = ByteBuffer.allocate(RECORD_HEADER);
      header.putLong(blockNo).putInt(block.length).flip();
      writeFullyAt(header, appendOffset);
      long dataOffset = appendOffset + RECORD_HEADER;
      writeFullyAt(ByteBuffer.wrap(block), dataOffset);
      appendOffset = dataOffset + block.length;
      try {
        channel.force(false);
      } catch (IOException | RuntimeException e) {
        fsyncFailed = true;
        throw e;
      }
      index.put(blockNo, new long[] {dataOffset, block.length});
      return true;
    } catch (IOException e) {
      // Best-effort torn-tail heal: a failure between the header write and the force leaves a
      // partial record past appendOffset that the next scan would treat as a corrupt tail.
      try {
        channel.truncate(appendOffset);
        channel.force(true);
      } catch (Throwable healFailure) {
        e.addSuppressed(healFailure);
      }
      throw new StorageException("appending block " + blockNo + " failed", e);
    }
  }

  /** Whether the record at {@code location} holds exactly {@code block}. */
  private boolean sameBytesAt(long[] location, byte[] block) {
    if (location[1] != block.length) {
      return false;
    }
    try {
      ByteBuffer buffer = ByteBuffer.allocate(block.length);
      readFullyAt(buffer, location[0]);
      return Arrays.equals(buffer.array(), block);
    } catch (IOException e) {
      throw new StorageException("reading stored block for comparison failed", e);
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

  /** Number of distinct block numbers stored. */
  public int size() {
    return index.size();
  }

  /**
   * Force and close the file. {@code synchronized} so it cannot interleave with an in-flight {@link
   * #put}, which would close the channel mid-append (LOWLVL-7, as {@code ImmutableDb.close}).
   */
  @Override
  public synchronized void close() {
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
      if (blockNo < 0 || length < 0 || length > MAX_BLOCK_LEN || dataOffset + length > fileSize) {
        break; // truncated or corrupt tail from a crash mid-append; ignore it
      }
      index.put(blockNo, new long[] {dataOffset, length});
      pos = dataOffset + length;
    }
    appendOffset = pos;
    // Heal the torn tail ON DISK, not only in memory (BEAN-AR-20260818-07, as Segment.scan and
    // EbTxStore.scan). Setting appendOffset alone leaves the half-written bytes past pos in the
    // file, and re-appending does not reliably cover them: a shorter record leaves stale bytes
    // between its end and the old end, which the NEXT open parses as a record header — resurrecting
    // a bogus (blockNo, length) pair from garbage. force(true) because the length is metadata, so
    // the shortened file must be durable before anything is appended past it.
    if (pos < fileSize) {
      channel.truncate(pos);
      channel.force(true);
    }
  }

  private void writeFullyAt(ByteBuffer src, long position) throws IOException {
    long p = position;
    int zeroProgress = 0;
    while (src.hasRemaining()) {
      int n = channel.write(src, p);
      if (n < 0) {
        throw new IOException("unexpected end of file at " + p);
      }
      if (n == 0) {
        if (++zeroProgress > MAX_CONSECUTIVE_ZERO_PROGRESS) {
          throw new IOException("channel made no write progress at " + p);
        }
        Thread.onSpinWait();
      } else {
        zeroProgress = 0;
      }
      p += n;
    }
  }

  private void readFullyAt(ByteBuffer dst, long position) throws IOException {
    long p = position;
    int zeroProgress = 0;
    while (dst.hasRemaining()) {
      int n = channel.read(dst, p);
      if (n < 0) {
        throw new IOException("unexpected end of file at " + p);
      }
      if (n == 0) {
        if (++zeroProgress > MAX_CONSECUTIVE_ZERO_PROGRESS) {
          throw new IOException("channel made no read progress at " + p);
        }
        Thread.onSpinWait();
      } else {
        zeroProgress = 0;
      }
      p += n;
    }
  }
}
