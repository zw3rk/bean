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
 * <p>On-disk format: a sequence of {@code [u64 blockNo, u64 slotNo, u32 hashLen, hash, u32 bodyLen,
 * body]} records. The two in-memory indices are rebuilt by scanning the file on open, so the chain
 * survives a restart; a half-written tail record (a crash mid-append) is dropped. Reads use {@link
 * ConcurrentHashMap}s and {@code volatile} fields so the relay can serve concurrently with a
 * settling append. Our own format — we don't interoperate with a node-produced on-disk store, so no
 * epoch chunking or EBBs are needed.
 */
public final class ImmutableDb implements AutoCloseable {

  /**
   * A stored block together with its chain position. {@code header} is the verbatim ns8-tagged
   * header (as ChainSync delivered it) and {@code body} the whole block, so the relay re-serves
   * both byte-for-byte.
   */
  public record StoredBlock(long blockNo, long slotNo, byte[] hash, byte[] header, byte[] body) {}

  private static final int RECORD_PREFIX =
      Long.BYTES + Long.BYTES + Integer.BYTES; // blockNo+slotNo+hashLen

  private final FileChannel channel;
  private final ConcurrentHashMap<String, StoredBlock> byHash = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Long, StoredBlock> byNumber = new ConcurrentHashMap<>();
  private volatile StoredBlock tip; // last appended block, null when empty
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
    StoredBlock current = tip;
    if (current != null && blockNo != current.blockNo() + 1) {
      throw new StorageException(
          "out-of-order append: expected block " + (current.blockNo() + 1) + " but got " + blockNo);
    }
    try {
      ByteBuffer prefix = ByteBuffer.allocate(RECORD_PREFIX);
      prefix.putLong(blockNo).putLong(slotNo).putInt(hash.length).flip();
      ByteBuffer suffix =
          ByteBuffer.allocate(Integer.BYTES + header.length + Integer.BYTES + body.length);
      suffix.putInt(header.length).put(header).putInt(body.length).put(body).flip();
      appendOffset = writeFullyAt(prefix, appendOffset);
      appendOffset = writeFullyAt(ByteBuffer.wrap(hash), appendOffset);
      appendOffset = writeFullyAt(suffix, appendOffset);
      channel.force(false); // fsync the settled block so a crash/power-loss cannot lose it (C-2)
    } catch (IOException e) {
      throw new StorageException("appending block " + blockNo + " failed", e);
    }
    indexBlock(new StoredBlock(blockNo, slotNo, hash, header, body));
  }

  /** Look a block up by its header hash. */
  public Optional<StoredBlock> get(byte[] hash) {
    return Optional.ofNullable(byHash.get(HexFormat.of().formatHex(hash)));
  }

  /**
   * The block immediately after {@code afterHash} in the chain, or — when {@code afterHash} is
   * {@code null} (the origin) — the first block. Empty if {@code afterHash} is unknown or is the
   * tip.
   */
  public Optional<StoredBlock> next(byte[] afterHash) {
    if (afterHash == null) {
      return tip == null ? Optional.empty() : Optional.ofNullable(byNumber.get(firstNumber));
    }
    StoredBlock from = byHash.get(HexFormat.of().formatHex(afterHash));
    return from == null ? Optional.empty() : Optional.ofNullable(byNumber.get(from.blockNo() + 1));
  }

  /** The latest of {@code candidates} that is on our chain — the best intersection point. */
  public Optional<byte[]> findIntersect(List<byte[]> candidates) {
    StoredBlock best = null;
    for (byte[] candidate : candidates) {
      StoredBlock block = byHash.get(HexFormat.of().formatHex(candidate));
      if (block != null && (best == null || block.blockNo() > best.blockNo())) {
        best = block;
      }
    }
    return best == null ? Optional.empty() : Optional.of(best.hash());
  }

  /** The block with the given chain number, if present. */
  public Optional<StoredBlock> atNumber(long blockNo) {
    return Optional.ofNullable(byNumber.get(blockNo));
  }

  /** The most recently appended block, or empty when the store is empty. */
  public Optional<StoredBlock> tip() {
    return Optional.ofNullable(tip);
  }

  /** Number of blocks stored. */
  public long size() {
    return byHash.size();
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

  /** Publish a block into both indices and advance the tip. */
  private void indexBlock(StoredBlock block) {
    if (tip == null) {
      firstNumber = block.blockNo();
    }
    byHash.put(HexFormat.of().formatHex(block.hash()), block);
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
      if (hashLen < 0 || hashAt + hashLen + Integer.BYTES > fileSize) {
        break; // truncated tail
      }
      ByteBuffer hashBuf = ByteBuffer.allocate(hashLen);
      readFullyAt(hashBuf, hashAt);
      ByteBuffer headerLenBuf = ByteBuffer.allocate(Integer.BYTES);
      readFullyAt(headerLenBuf, hashAt + hashLen);
      headerLenBuf.flip();
      int headerLen = headerLenBuf.getInt();
      long headerAt = hashAt + hashLen + Integer.BYTES;
      if (headerLen < 0 || headerAt + headerLen + Integer.BYTES > fileSize) {
        break; // truncated tail
      }
      ByteBuffer headerBuf = ByteBuffer.allocate(headerLen);
      readFullyAt(headerBuf, headerAt);
      ByteBuffer bodyLenBuf = ByteBuffer.allocate(Integer.BYTES);
      readFullyAt(bodyLenBuf, headerAt + headerLen);
      bodyLenBuf.flip();
      int bodyLen = bodyLenBuf.getInt();
      long bodyAt = headerAt + headerLen + Integer.BYTES;
      if (bodyLen < 0 || bodyAt + bodyLen > fileSize) {
        break; // truncated tail
      }
      ByteBuffer bodyBuf = ByteBuffer.allocate(bodyLen);
      readFullyAt(bodyBuf, bodyAt);
      indexBlock(
          new StoredBlock(blockNo, slotNo, hashBuf.array(), headerBuf.array(), bodyBuf.array()));
      pos = bodyAt + bodyLen;
    }
    appendOffset = pos;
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
