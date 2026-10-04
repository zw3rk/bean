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
package com.zw3rk.bean.node.mithril.history;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.zip.CRC32;

/**
 * {@code backfill.cursor} — the resumable progress marker a {@link HistoryBackfillRunner} persists
 * after every chunk it has fully verified and folded (plan §4 I2/I3 area, §5 MW4, draft §7.3: "last
 * fully processed chunk plus its last block hash (for hash-chain linkage)").
 *
 * <p>On resume, the next chunk requested is {@code lastProcessedChunk + 1}, and its first block's
 * {@code prevHash} must equal {@code lastBlockHash} — the same hash-chain check the very first
 * chunk makes against the configured genesis hash ({@link GenesisAnchors}), so a resumed run is
 * exactly as verified as a from-scratch one.
 *
 * <p><b>The open range (version 2).</b> Chunk boundaries are not 15-aligned, so when a chunk's last
 * block is saved the range straddling into the next chunk is still open: its transaction entries
 * exist only in memory. The cursor therefore carries {@code openRangeStart} (the store's {@code
 * settledEnd()} at save time) and the open range's entries (at most 15 blocks' worth), and the
 * runner hands them back to {@link TxRangeAccumulator} on resume. Without them a resume would
 * commit that range's root from the next chunk's transactions alone. A version 1 cursor (no open
 * range) is refused: none was ever deployed.
 *
 * <p><b>Fail-closed on corruption.</b> Like the two stores it accompanies (which refuse a bad
 * checkpoint), a cursor has no independent data to re-derive from: a torn or bit-flipped cursor is
 * corruption, full stop. {@link #load} throws rather than silently restarting from chunk 0 (which
 * would re-verify safely, but silently — a resume that quietly becomes a redundant full re-run
 * should be an operator's decision, not a default).
 */
public record BackfillCursor(
    long lastProcessedChunk,
    long lastBlockNo,
    byte[] lastBlockHash,
    long openRangeStart,
    List<TxRangeAccumulator.TxEntry> openEntries) {

  private static final byte[] MAGIC = {'B', 'N', 'B', 'F', 'C', 'U', 'R', '1'};
  private static final int VERSION = 2;
  private static final int HASH_SIZE = 32;

  private static final long RANGE_LEN =
      com.zw3rk.bean.node.mithril.TxRangeRootStore.BLOCK_RANGE_LENGTH;
  private static final int ENTRY_SIZE = 8 + HASH_SIZE;
  // Far above any real open range (15 blocks); only guards the decoder against a crafted count.
  private static final int MAX_ENTRIES = 1 << 20;

  // magic(8) + version(4) + lastProcessedChunk(8) + lastBlockNo(8) + lastBlockHash(32)
  //   + openRangeStart(8) + entryCount(4) + entries(40 each) + crc32(4)
  private static final int FIXED_BODY_SIZE = 8 + 4 + 8 + 8 + HASH_SIZE + 8 + 4;

  public BackfillCursor {
    if (lastProcessedChunk < 0) {
      throw new IllegalArgumentException("lastProcessedChunk must be non-negative");
    }
    if (lastBlockNo < 0) {
      throw new IllegalArgumentException("lastBlockNo must be non-negative");
    }
    if (lastBlockHash == null || lastBlockHash.length != HASH_SIZE) {
      throw new IllegalArgumentException(
          "lastBlockHash must be "
              + HASH_SIZE
              + " bytes, got "
              + (lastBlockHash == null ? "null" : lastBlockHash.length));
    }
    lastBlockHash = lastBlockHash.clone();
    if (openRangeStart < 0 || openRangeStart % RANGE_LEN != 0) {
      throw new IllegalArgumentException(
          "openRangeStart " + openRangeStart + " is not a non-negative multiple of " + RANGE_LEN);
    }
    for (TxRangeAccumulator.TxEntry e : openEntries) {
      if (e.blockNo() < openRangeStart || e.blockNo() >= openRangeStart + RANGE_LEN) {
        throw new IllegalArgumentException(
            "open entry at block "
                + e.blockNo()
                + " is outside the open range at "
                + openRangeStart);
      }
    }
    openEntries = List.copyOf(openEntries);
  }

  @Override
  public byte[] lastBlockHash() {
    return lastBlockHash.clone();
  }

  public byte[] encode() {
    int bodySize = FIXED_BODY_SIZE + openEntries.size() * ENTRY_SIZE;
    ByteBuffer body = ByteBuffer.allocate(bodySize).order(ByteOrder.BIG_ENDIAN);
    body.put(MAGIC);
    body.putInt(VERSION);
    body.putLong(lastProcessedChunk);
    body.putLong(lastBlockNo);
    body.put(lastBlockHash);
    body.putLong(openRangeStart);
    body.putInt(openEntries.size());
    for (TxRangeAccumulator.TxEntry e : openEntries) {
      body.putLong(e.blockNo());
      body.put(e.txHash());
    }
    byte[] bodyBytes = body.array();
    CRC32 crc = new CRC32();
    crc.update(bodyBytes);
    ByteBuffer out = ByteBuffer.allocate(bodySize + 4).order(ByteOrder.BIG_ENDIAN);
    out.put(bodyBytes);
    out.putInt((int) crc.getValue());
    return out.array();
  }

  public static BackfillCursor decode(byte[] bytes) {
    if (bytes.length < FIXED_BODY_SIZE + 4) {
      throw new IllegalArgumentException("backfill.cursor is too short: " + bytes.length);
    }
    int bodySize = bytes.length - 4;
    byte[] body = Arrays.copyOfRange(bytes, 0, bodySize);
    CRC32 crc = new CRC32();
    crc.update(body);
    int expectedCrc = ByteBuffer.wrap(bytes, bodySize, 4).order(ByteOrder.BIG_ENDIAN).getInt();
    if ((int) crc.getValue() != expectedCrc) {
      throw new IllegalArgumentException("backfill.cursor: CRC32 mismatch (corrupt cursor)");
    }
    ByteBuffer buf = ByteBuffer.wrap(body).order(ByteOrder.BIG_ENDIAN);
    byte[] magic = new byte[MAGIC.length];
    buf.get(magic);
    if (!Arrays.equals(magic, MAGIC)) {
      throw new IllegalArgumentException("backfill.cursor: bad magic");
    }
    int version = buf.getInt();
    if (version != VERSION) {
      throw new IllegalArgumentException("backfill.cursor: unsupported version " + version);
    }
    long lastProcessedChunk = buf.getLong();
    long lastBlockNo = buf.getLong();
    byte[] hash = new byte[HASH_SIZE];
    buf.get(hash);
    long openRangeStart = buf.getLong();
    int count = buf.getInt();
    if (count < 0
        || count > MAX_ENTRIES
        || bodySize != FIXED_BODY_SIZE + (long) count * ENTRY_SIZE) {
      throw new IllegalArgumentException(
          "backfill.cursor: entry count " + count + " disagrees with the file length");
    }
    List<TxRangeAccumulator.TxEntry> entries = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      long blockNo = buf.getLong();
      byte[] tx = new byte[HASH_SIZE];
      buf.get(tx);
      entries.add(new TxRangeAccumulator.TxEntry(blockNo, tx));
    }
    return new BackfillCursor(lastProcessedChunk, lastBlockNo, hash, openRangeStart, entries);
  }

  /** Load the cursor at {@code path}, or empty if it does not exist yet (a fresh backfill). */
  public static Optional<BackfillCursor> load(Path path) throws IOException {
    if (!Files.exists(path)) {
      return Optional.empty();
    }
    try {
      return Optional.of(decode(Files.readAllBytes(path)));
    } catch (IllegalArgumentException e) {
      throw new IOException(
          "backfill.cursor at " + path + " is corrupt — refusing to guess a resume point", e);
    }
  }

  /** Persist this cursor to {@code path}, atomically (write-temp-then-move). */
  public void save(Path path) throws IOException {
    Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
    // fsync the temp file before the atomic move: after a power loss the renamed file must not be
    // empty (an empty cursor fails closed and needs a manual repair).
    try (FileChannel ch =
        FileChannel.open(
            tmp,
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            StandardOpenOption.TRUNCATE_EXISTING)) {
      ByteBuffer buf = ByteBuffer.wrap(encode());
      while (buf.hasRemaining()) {
        ch.write(buf);
      }
      ch.force(true);
    }
    Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    // Make the rename durable too. A filesystem that cannot force a directory is tolerated: the
    // stores absorb a cursor one chunk behind idempotently.
    try (FileChannel dir =
        FileChannel.open(path.toAbsolutePath().getParent(), StandardOpenOption.READ)) {
      dir.force(true);
    } catch (UnsupportedOperationException | java.nio.file.AccessDeniedException ignored) {
      // not forceable here
    }
  }
}
