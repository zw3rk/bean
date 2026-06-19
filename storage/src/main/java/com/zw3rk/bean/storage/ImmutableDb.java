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
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The append-only store for the <em>settled</em> chain (deeper than {@code k}, never rolled back).
 * Blocks are appended in chain order; the store is indexed by header hash and by block number so
 * the relay can find an intersection point, stream forward from any point, and report its tip.
 *
 * <p>On-disk format: a sequence of {@code [u64 blockNo, u64 slotNo, u32 hashLen, hash, u32 hdrLen,
 * header, u32 bodyLen, body]} records. The in-memory indices hold only a small {@link Entry} per
 * block — its hash and the file offsets/lengths of the header and body — <em>never the block bytes
 * themselves</em>; those are read back from disk on demand. So heap stays bounded by the block
 * <em>count</em>, not the chain's byte size, which is the small-footprint / off-heap goal for the
 * block store (ADR-0006; the UTxO/LedgerDb off-heap store is the larger, still-pending part).
 *
 * <p>The indices are rebuilt by scanning the file on open, so the chain survives a restart; a
 * half-written tail record (a crash mid-append) is dropped. Reads use {@link ConcurrentHashMap}s
 * and {@code volatile} fields, and the bytes a published entry points at were written and fsync'd
 * before the entry was published, so a relay can serve concurrently with a settling append. Our own
 * format — we don't interoperate with a node-produced on-disk store, so no epoch chunking or EBBs.
 */
public final class ImmutableDb implements AutoCloseable {

  /**
   * A stored block together with its chain position. {@code header} is the verbatim ns8-tagged
   * header (as ChainSync delivered it) and {@code body} the whole block, so the relay re-serves
   * both byte-for-byte. Materialised on demand from an {@link Entry} by reading the file.
   */
  public record StoredBlock(long blockNo, long slotNo, byte[] hash, byte[] header, byte[] body) {
    public StoredBlock {
      hash = hash.clone();
      header = header.clone();
      body = body.clone();
    }
  }

  /** The heap-resident index entry: chain position + file offsets, never the header/body bytes. */
  private record Entry(
      long blockNo,
      long slotNo,
      byte[] hash,
      long headerOffset,
      int headerLen,
      long bodyOffset,
      int bodyLen) {}

  private static final int RECORD_PREFIX =
      Long.BYTES + Long.BYTES + Integer.BYTES; // blockNo+slotNo+hashLen

  /** Maximum allowed header/body length to prevent OOM on corrupt files. */
  private static final int MAX_BLOCK_LEN = 100_000_000; // 100 MB

  /** Maximum allowed hash length (Blake2b-256 is 32 bytes; allow generous margin). */
  private static final int MAX_HASH_LEN = 128;

  private static final HexFormat HEX = HexFormat.of();

  private final FileChannel channel;
  private final ConcurrentHashMap<String, Entry> byHash = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Long, Entry> byNumber = new ConcurrentHashMap<>();
  // An explicit block count: ConcurrentHashMap.size() is int-capped, but size() advertises long.
  // Written under the append lock / single-threaded rebuild; volatile for visibility to readers.
  private volatile long blockCount;
  private volatile Entry tip; // last appended block, null when empty
  private volatile long firstNumber; // block number of the first block (chain start)
  private long appendOffset;

  public ImmutableDb(Path file) {
    try {
      channel =
          FileChannel.open(
              file, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
      rebuildIndex();
    } catch (IOException e) {
      throw new StorageException("opening ImmutableDb at " + file + " failed", e);
    }
  }

  /**
   * Append the next block in the chain. The block number must be exactly one more than the current
   * tip's (the first block of an empty store sets the baseline) — a gap or repeat is a programming
   * error.
   */
  public synchronized void append(
      long blockNo, long slotNo, byte[] hash, byte[] header, byte[] body) {
    append(blockNo, slotNo, hash, header, body, true);
  }

  /**
   * Append a block, fsync'ing only when {@code fsync} is true. A bulk loader (the from-genesis
   * sync) appends a whole batch with {@code fsync=false} and calls {@link #sync()} once at the end
   * — one fsync per batch instead of per block, the throughput lever for tiny (Byron) blocks. Still
   * crash-safe: a power loss drops the un-fsync'd tail (the half-written record is dropped on the
   * next open by {@link #rebuildIndex}), and the sync resumes by re-fetching from the last stored
   * block. Use {@code fsync=true} (the {@link #append(long, long, byte[], byte[], byte[])}
   * overload) for a settling tip block that must be individually durable.
   */
  public synchronized void append(
      long blockNo, long slotNo, byte[] hash, byte[] header, byte[] body, boolean fsync) {
    if (blockNo < 0) {
      throw new StorageException("negative block number: " + blockNo);
    }
    if (hash == null || header == null || body == null) {
      throw new StorageException(
          "null argument: hash="
              + (hash == null)
              + " header="
              + (header == null)
              + " body="
              + (body == null));
    }
    Entry current = tip;
    if (current != null && blockNo != current.blockNo() + 1) {
      throw new StorageException(
          "out-of-order append: expected block " + (current.blockNo() + 1) + " but got " + blockNo);
    }
    try {
      ByteBuffer prefix = ByteBuffer.allocate(RECORD_PREFIX);
      prefix.putLong(blockNo).putLong(slotNo).putInt(hash.length).flip();
      long p = writeFullyAt(prefix, appendOffset);
      p = writeFullyAt(ByteBuffer.wrap(hash), p);
      long headerOffset = p + Integer.BYTES;
      long bodyOffset = headerOffset + header.length + Integer.BYTES;
      ByteBuffer suffix =
          ByteBuffer.allocate(Integer.BYTES + header.length + Integer.BYTES + body.length);
      suffix.putInt(header.length).put(header).putInt(body.length).put(body).flip();
      appendOffset = writeFullyAt(suffix, p);
      if (fsync) {
        channel.force(false); // fsync the settled block so a crash/power-loss cannot lose it (C-2)
      }
      // Publish the entry only after the bytes it points at are on disk (and fsync'd when asked).
      indexBlock(
          new Entry(blockNo, slotNo, hash, headerOffset, header.length, bodyOffset, body.length));
    } catch (IOException e) {
      throw new StorageException("appending block " + blockNo + " failed", e);
    }
  }

  /** Look a block up by its header hash, reading its bytes back from disk. */
  public Optional<StoredBlock> get(byte[] hash) {
    return read(byHash.get(HEX.formatHex(hash)));
  }

  /**
   * The block immediately after {@code afterHash} in the chain, or — when {@code afterHash} is
   * {@code null} (the origin) — the first block. Empty if {@code afterHash} is unknown or is the
   * tip.
   */
  public Optional<StoredBlock> next(byte[] afterHash) {
    if (afterHash == null) {
      return tip == null ? Optional.empty() : read(byNumber.get(firstNumber));
    }
    Entry from = byHash.get(HEX.formatHex(afterHash));
    return from == null ? Optional.empty() : read(byNumber.get(from.blockNo() + 1));
  }

  /** The latest of {@code candidates} that is on our chain — the best intersection point. */
  public Optional<byte[]> findIntersect(List<byte[]> candidates) {
    Entry best = null;
    for (byte[] candidate : candidates) {
      Entry block = byHash.get(HEX.formatHex(candidate));
      if (block != null && (best == null || block.blockNo() > best.blockNo())) {
        best = block;
      }
    }
    return best == null ? Optional.empty() : Optional.of(best.hash());
  }

  /** The block with the given chain number, if present. */
  public Optional<StoredBlock> atNumber(long blockNo) {
    return read(byNumber.get(blockNo));
  }

  /** The most recently appended block, or empty when the store is empty. */
  public Optional<StoredBlock> tip() {
    return read(tip);
  }

  /** Number of blocks stored. */
  public long size() {
    return blockCount;
  }

  /** Force any buffered appends to disk — call after a batch of {@code append(..., false)}. */
  public synchronized void sync() {
    try {
      channel.force(false);
    } catch (IOException e) {
      throw new StorageException("fsync failed", e);
    }
  }

  @Override
  public void close() {
    try {
      channel.force(true);
      channel.close();
    } catch (IOException e) {
      throw new StorageException("closing ImmutableDb failed", e);
    }
  }

  /** Materialise an index entry into a {@link StoredBlock} by reading its header/body from disk. */
  private Optional<StoredBlock> read(Entry e) {
    if (e == null) {
      return Optional.empty();
    }
    try {
      ByteBuffer header = ByteBuffer.allocate(e.headerLen());
      readFullyAt(header, e.headerOffset());
      ByteBuffer body = ByteBuffer.allocate(e.bodyLen());
      readFullyAt(body, e.bodyOffset());
      return Optional.of(
          new StoredBlock(e.blockNo(), e.slotNo(), e.hash(), header.array(), body.array()));
    } catch (IOException ex) {
      throw new StorageException("reading block " + e.blockNo() + " failed", ex);
    }
  }

  /** Publish a block into both indices and advance the tip. */
  private void indexBlock(Entry block) {
    if (tip == null) {
      firstNumber = block.blockNo();
    }
    if (byHash.put(HEX.formatHex(block.hash()), block) == null) {
      blockCount++;
    }
    byNumber.put(block.blockNo(), block);
    tip = block;
  }

  private void rebuildIndex() throws IOException {
    long fileSize = channel.size();
    long pos = 0;
    while (pos + RECORD_PREFIX <= fileSize) {
      ByteBuffer prefix = ByteBuffer.allocate(RECORD_PREFIX);
      readFullyAt(prefix, pos);
      prefix.flip();
      long blockNo = prefix.getLong();
      long slotNo = prefix.getLong();
      int hashLen = prefix.getInt();
      long hashAt = pos + RECORD_PREFIX;
      if (hashLen < 0 || hashLen > MAX_HASH_LEN || hashAt + hashLen + Integer.BYTES > fileSize) {
        break; // truncated or corrupt tail
      }
      ByteBuffer hashBuf = ByteBuffer.allocate(hashLen);
      readFullyAt(hashBuf, hashAt);
      int headerLen = readInt(hashAt + hashLen);
      long headerAt = hashAt + hashLen + Integer.BYTES;
      if (headerLen < 0
          || headerLen > MAX_BLOCK_LEN
          || headerAt + headerLen + Integer.BYTES > fileSize) {
        break; // truncated or corrupt tail
      }
      int bodyLen = readInt(headerAt + headerLen);
      long bodyAt = headerAt + headerLen + Integer.BYTES;
      if (bodyLen < 0 || bodyLen > MAX_BLOCK_LEN || bodyAt + bodyLen > fileSize) {
        break; // truncated or corrupt tail
      }
      indexBlock(new Entry(blockNo, slotNo, hashBuf.array(), headerAt, headerLen, bodyAt, bodyLen));
      pos = bodyAt + bodyLen;
    }
    appendOffset = pos;
  }

  private int readInt(long position) throws IOException {
    ByteBuffer buf = ByteBuffer.allocate(Integer.BYTES);
    readFullyAt(buf, position);
    return buf.flip().getInt();
  }

  private long writeFullyAt(ByteBuffer src, long position) throws IOException {
    long p = position;
    while (src.hasRemaining()) {
      p += channel.write(src, p);
    }
    return p;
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
