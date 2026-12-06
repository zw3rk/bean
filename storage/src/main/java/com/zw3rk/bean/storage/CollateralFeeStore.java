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
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.CRC32;

/**
 * The durable per-block <b>collateral-fee record</b> (WS44): for each block that holds a
 * phase-2-invalid transaction, the fee that transaction forfeited, keyed by the <b>block hash</b>
 * and the transaction id.
 *
 * <p><b>Why it exists.</b> For a phase-2-invalid transaction cardano-ledger adds {@code
 * collAdaBalance txBody utxoDel} to {@code utxosFees}: the coin of the collateral inputs resolved
 * in the UTxO, minus the collateral return ({@code a8202cd7f3} {@code
 * Babbage/Rules/Utxo.hs:492-499}, {@code Babbage/Collateral.hs:30-41}). Only the UTxO can answer
 * that; the σ fold holds no coin for most outputs. So the UTxO sink computes the amount while it
 * applies the block and records it here, and every σ fold — the live one right after the UTxO sink,
 * and the σ-only ones that run without a UTxO (the from-genesis boot rebuild, the settled
 * checkpointer) — reads it back.
 *
 * <p><b>Why the key is the block hash.</b> Two forks can hold different blocks at one slot; a hash
 * key cannot collide. A rolled-back block's record stays, harmless: nothing folds that hash again
 * unless the same block comes back, and then the record is still right (the amount is a function of
 * the block and its parent, and the block hash commits to the parent).
 *
 * <p><b>Only blocks with a phase-2-invalid transaction are stored.</b> A block without one needs no
 * record: the σ fold sees from the block itself that nothing was forfeited. So the store stays tiny
 * (preprod epochs 312–313: 74 invalid transactions in about 43 000 blocks).
 *
 * <p><b>Completeness.</b> A σ-only fold of the whole local chain (the from-genesis boot rebuild)
 * can trust the store only if every block it will fold went through a recording UTxO sink. {@link
 * #completeFromGenesis()} states that, and only a from-genesis fold that started at genesis sets it
 * ({@link #markCompleteFromGenesis()}). Without it the boot re-folds once through the UTxO sink to
 * write the records.
 *
 * <p><b>On-disk layout</b> ({@link #open}): a directory with an append-only data file {@value
 * #DATA_FILE} and an optional marker {@value #COMPLETE_FILE}. A record is
 *
 * <pre>{@code
 * u32  MAGIC (0x43464531 "CFE1")
 * i64  slot
 * 32   block hash
 * i32  count
 * repeat count:  32 tx id, i64 fee (lovelace)
 * i32  crc32   (over slot .. last fee)
 * }</pre>
 *
 * Each append is {@code fsync}ed before its index entry is published; a torn tail from a crash is
 * truncated at open. The marker is written to a temporary file, forced, and atomically renamed. The
 * in-memory index holds the whole store (a few dozen bytes per invalid transaction).
 *
 * <p>Thread-safe: writes are serialised on this monitor; reads use a concurrent index.
 */
public final class CollateralFeeStore implements AutoCloseable {

  private static final System.Logger LOG = System.getLogger(CollateralFeeStore.class.getName());

  /** The append-only record file inside the store directory. */
  public static final String DATA_FILE = "collateral-fees.log";

  /** Present iff every block from genesis to the recorded chain went through a recording sink. */
  public static final String COMPLETE_FILE = "complete-from-genesis";

  private static final int MAGIC = 0x43464531; // "CFE1"
  private static final int HASH_LEN = 32;
  private static final int CRC_LEN = 4;
  private static final int MAX_COUNT = 1 << 16; // far above any block's transaction count

  /** One phase-2-invalid transaction's forfeited collateral. */
  public record Fee(byte[] txId, long coin) {
    public Fee {
      if (txId == null || txId.length != HASH_LEN) {
        throw new IllegalArgumentException("tx id must be 32 bytes");
      }
      txId = txId.clone();
    }
  }

  private final Path dir; // null for an in-memory store
  // AD145: volatile reference, swapped whole by scan() — lock-free fee()/blockCount() readers must
  // never see a half-rebuilt index (a cleared-then-refilled map hid recorded fees mid-rescan).
  private volatile ConcurrentHashMap<HashKey, Map<HashKey, Long>> byBlock =
      new ConcurrentHashMap<>();
  private FileChannel channel; // guarded by this; null in memory
  private long writeOffset; // guarded by this
  private volatile boolean complete;
  private volatile boolean closed;
  private volatile boolean fsyncFailed;
  // STO13-1: whether the last scan truncated a torn tail. Read in open() before any append.
  private boolean truncatedLastScan;

  private CollateralFeeStore(Path dir) {
    this.dir = dir;
  }

  /** A store that lives only in this process (tests, offline soaks). */
  public static CollateralFeeStore inMemory() {
    return new CollateralFeeStore(null);
  }

  /** Open (creating if absent) the durable store rooted at {@code dir}. */
  public static CollateralFeeStore open(Path dir) {
    CollateralFeeStore store = new CollateralFeeStore(dir);
    try {
      Files.createDirectories(dir);
      // STO13-1: a stale complete-from-genesis marker must not survive a missing or torn data
      // file, or the startup collateral-fee backfill would be skipped on incomplete history.
      Path dataFile = dir.resolve(DATA_FILE);
      boolean dataExisted = Files.isRegularFile(dataFile, LinkOption.NOFOLLOW_LINKS);
      store.channel = openChannel(dataFile);
      store.writeOffset = store.scan();
      Path marker = dir.resolve(COMPLETE_FILE);
      if (!dataExisted || store.truncatedLastScan) {
        Files.deleteIfExists(marker);
        store.complete = false;
      } else {
        store.complete = Files.exists(marker, LinkOption.NOFOLLOW_LINKS);
      }
    } catch (IOException e) {
      throw new StorageException("opening CollateralFeeStore at " + dir + " failed", e);
    }
    return store;
  }

  /**
   * Record the fees forfeited by the phase-2-invalid transactions of block {@code blockHash} at
   * {@code slot}. Durable before it is visible. Recording the same block again with the same fees
   * is a no-op; different fees replace the earlier record (last write wins, also after a reopen).
   */
  public synchronized void record(long slot, byte[] blockHash, List<Fee> fees) {
    if (closed) {
      throw new StorageException("CollateralFeeStore is closed");
    }
    if (fsyncFailed) {
      throw new StorageException(
          "CollateralFeeStore at " + dir + " has an unrecoverable write/fsync failure");
    }
    if (blockHash == null || blockHash.length != HASH_LEN) {
      throw new IllegalArgumentException("block hash must be 32 bytes");
    }
    java.util.Objects.requireNonNull(fees, "fees");
    if (fees.size() > MAX_COUNT) {
      throw new IllegalArgumentException(
          "collateral fee count " + fees.size() + " exceeds maximum " + MAX_COUNT);
    }
    if (fees.isEmpty()) {
      return;
    }
    Map<HashKey, Long> entry = new LinkedHashMap<>();
    for (Fee f : fees) {
      entry.put(HashKey.wrap(f.txId()), f.coin());
    }
    HashKey key = new HashKey(blockHash);
    Map<HashKey, Long> prior = byBlock.get(key);
    if (entry.equals(prior)) {
      return;
    }
    if (prior != null) {
      LOG.log(
          System.Logger.Level.WARNING,
          "collateral-fee record for block "
              + key.toHex()
              + " changed from "
              + prior
              + " to "
              + entry
              + " — the later one wins");
    }
    if (channel != null) {
      byte[] bytes = encode(slot, blockHash, fees);
      try {
        append(bytes);
      } catch (ClosedChannelException channelDied) {
        // An interrupt on another path can close a FileChannel for good (see EbTxStore.put).
        // Reopen once, re-deriving the cursor from what is durably on disk, and retry.
        try {
          channel = openChannel(dir.resolve(DATA_FILE));
          // STO13-1: rebuild the whole index, not just the tail — entries recorded before the
          // channel died are otherwise lost from memory while durable on disk.
          writeOffset = scan();
          append(bytes);
        } catch (IOException | RuntimeException stillBroken) {
          fsyncFailed = true;
          healFailedAppend(stillBroken);
          stillBroken.addSuppressed(channelDied);
          throw new StorageException("appending a collateral-fee record to " + dir, stillBroken);
        }
      } catch (IOException | RuntimeException e) {
        fsyncFailed = true;
        healFailedAppend(e);
        throw new StorageException("appending a collateral-fee record to " + dir, e);
      }
    }
    byBlock.put(key, Map.copyOf(entry));
  }

  private void healFailedAppend(Throwable cause) {
    if (channel != null && channel.isOpen()) {
      try {
        channel.truncate(writeOffset);
        channel.force(true);
      } catch (IOException | RuntimeException healFailed) {
        cause.addSuppressed(healFailed);
      }
    }
  }

  /** The fee transaction {@code txId} of block {@code blockHash} forfeited, if recorded. */
  public OptionalLong fee(byte[] blockHash, byte[] txId) {
    Map<HashKey, Long> entry = byBlock.get(HashKey.wrap(blockHash));
    if (entry == null) {
      return OptionalLong.empty();
    }
    Long coin = entry.get(HashKey.wrap(txId));
    return coin == null ? OptionalLong.empty() : OptionalLong.of(coin);
  }

  /** The number of blocks with a record. */
  public int blockCount() {
    return byBlock.size();
  }

  /** Whether every block from genesis on the recorded chain went through a recording sink. */
  public boolean completeFromGenesis() {
    return complete;
  }

  /**
   * State that the store now holds a record for every block from genesis to the local chain tip
   * that needs one. Call only after the fold that wrote them started at genesis and reached the
   * tip.
   */
  public synchronized void markCompleteFromGenesis() {
    if (closed) {
      throw new StorageException("CollateralFeeStore is closed");
    }
    if (fsyncFailed) {
      throw new StorageException(
          "CollateralFeeStore at " + dir + " has an unrecoverable write/fsync failure");
    }
    if (complete) {
      return;
    }
    if (dir != null) {
      try {
        Path tmp = Files.createTempFile(dir, COMPLETE_FILE + ".", ".tmp");
        try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
          ch.write(ByteBuffer.wrap(new byte[] {1}));
          ch.force(true);
        }
        try {
          Files.move(
              tmp,
              dir.resolve(COMPLETE_FILE),
              StandardCopyOption.ATOMIC_MOVE,
              StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException atomicUnsupported) {
          Files.move(tmp, dir.resolve(COMPLETE_FILE), StandardCopyOption.REPLACE_EXISTING);
        }
        fsyncDirectory(dir);
      } catch (IOException e) {
        throw new StorageException("marking " + dir + " complete from genesis", e);
      }
    }
    complete = true;
  }

  @Override
  public synchronized void close() {
    closed = true;
    if (channel != null) {
      try {
        channel.close();
      } catch (IOException ignored) {
        // closing a read/append channel loses nothing that was not already forced
      }
    }
  }

  // ------------------------------------------------------------------------------------------

  private static FileChannel openChannel(Path file) throws IOException {
    return FileChannel.open(
        file,
        StandardOpenOption.CREATE,
        StandardOpenOption.READ,
        StandardOpenOption.WRITE,
        LinkOption.NOFOLLOW_LINKS);
  }

  /** Append one record and force it; the caller's interrupt is parked so it cannot close us. */
  private void append(byte[] record) throws IOException {
    boolean wasInterrupted = Thread.interrupted();
    try {
      long offset = writeOffset;
      ByteBuffer buf = ByteBuffer.wrap(record);
      while (buf.hasRemaining()) {
        int n = channel.write(buf, offset);
        if (n <= 0) {
          throw new IOException("short write appending collateral-fee record");
        }
        offset += n;
      }
      channel.force(true);
      writeOffset = offset;
    } finally {
      if (wasInterrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  private static byte[] encode(long slot, byte[] blockHash, List<Fee> fees) {
    int bodyLen = 8 + HASH_LEN + 4 + fees.size() * (HASH_LEN + 8);
    ByteBuffer body = ByteBuffer.allocate(bodyLen);
    body.putLong(slot).put(blockHash).putInt(fees.size());
    for (Fee f : fees) {
      body.put(f.txId()).putLong(f.coin());
    }
    CRC32 crc = new CRC32();
    crc.update(body.array());
    ByteBuffer out = ByteBuffer.allocate(4 + bodyLen + CRC_LEN);
    out.putInt(MAGIC).put(body.array()).putInt((int) crc.getValue());
    return out.array();
  }

  /** Rebuild the index from disk; truncate a torn tail; return the append offset. */
  private long scan() throws IOException {
    // AD145: rebuild into a fresh map and publish it in one volatile write; readers keep the
    // complete old index until then, and an I/O failure mid-scan leaves it untouched.
    ConcurrentHashMap<HashKey, Map<HashKey, Long>> fresh = new ConcurrentHashMap<>();
    long offset = scanTail(fresh);
    byBlock = fresh;
    return offset;
  }

  /** Extend the live index from the data file (idempotent: the same keys are put again). */
  private long scanTail() throws IOException {
    return scanTail(byBlock);
  }

  private long scanTail(ConcurrentHashMap<HashKey, Map<HashKey, Long>> into) throws IOException {
    long size = channel.size();
    if (size > Integer.MAX_VALUE) {
      throw new IOException("implausible collateral-fee store size " + size);
    }
    ByteBuffer all = ByteBuffer.allocate((int) size);
    int idleReads = 0;
    while (all.hasRemaining()) {
      int n = channel.read(all, all.position());
      if (n < 0) {
        break;
      }
      if (n == 0 && ++idleReads > 1_000) {
        throw new IOException("stalled read scanning collateral-fee store");
      }
    }
    all.flip();
    long good = 0;
    while (all.remaining() >= 4 + 8 + HASH_LEN + 4 + CRC_LEN) {
      int start = all.position();
      if (all.getInt() != MAGIC) {
        break;
      }
      all.getLong(); // the slot, kept on disk for forensics only
      byte[] hash = new byte[HASH_LEN];
      all.get(hash);
      int count = all.getInt();
      if (count < 0 || count > MAX_COUNT || all.remaining() < count * (HASH_LEN + 8L) + CRC_LEN) {
        break;
      }
      List<Fee> fees = new ArrayList<>(count);
      for (int i = 0; i < count; i++) {
        byte[] txId = new byte[HASH_LEN];
        all.get(txId);
        fees.add(new Fee(txId, all.getLong()));
      }
      int bodyEnd = all.position();
      int storedCrc = all.getInt();
      CRC32 crc = new CRC32();
      crc.update(all.array(), start + 4, bodyEnd - (start + 4));
      if ((int) crc.getValue() != storedCrc) {
        break;
      }
      Map<HashKey, Long> entry = new LinkedHashMap<>();
      for (Fee f : fees) {
        entry.put(HashKey.wrap(f.txId()), f.coin());
      }
      into.put(HashKey.wrap(hash), Map.copyOf(entry));
      good = all.position();
    }
    truncatedLastScan = good < size;
    if (truncatedLastScan) {
      LOG.log(
          System.Logger.Level.WARNING,
          "collateral-fee store "
              + dir
              + ": truncating a torn tail of "
              + (size - good)
              + " byte(s) at offset "
              + good);
      channel.truncate(good);
      channel.force(true);
    }
    return good;
  }

  private static void fsyncDirectory(Path dir) {
    try (FileChannel ch = FileChannel.open(dir, StandardOpenOption.READ)) {
      ch.force(true);
    } catch (IOException ignored) {
      // Some filesystems refuse to open a directory for fsync; the payload force is load-bearing.
    }
  }
}
