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
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.CRC32;

/**
 * A durable, <b>keyed-by-slot</b> sidecar for Linear-Leios <b>Endorser-Block transaction bodies</b>
 * (#193). It sits alongside the {@link ImmutableDb} under a node's {@code --db-dir} and persists
 * the EB tx bodies that were folded into an adopted ranking block, so they survive a restart.
 *
 * <p><b>Why it exists (RCA #189).</b> On a from-genesis Leios node the boot re-fold rebuilds the
 * CertState / delegation map by replaying the local chain — but the {@link ImmutableDb} holds only
 * <em>ranking blocks</em>, and on Linear Leios most stake / pool / delegation certs are confirmed
 * inside an <em>Endorser Block</em>, whose tx bodies live only in memory (the live {@code
 * LeiosProducerService.ebTxsForSlot} / {@code LeiosRelayStore.txsForSlot} maps). So every restart
 * dropped all EB-carried delegations → pools read {@code delegators=0 / liveStake=0} → σ=0 → the
 * node would not VRF-elect them → ~45% of forging capacity non-deterministically disabled between
 * restarts. This store closes the gap: the live fold writes each adopted RB's EB tx bodies here
 * (keyed by the RB slot), and the boot re-fold reads them back through {@code
 * FromGenesisCertStateReplay.rebuild(chainDb, tracker, ebTxsForSlot)} — deterministic and stable
 * across restarts.
 *
 * <p><b>On-disk layout &amp; the storage idiom.</b> A directory containing one append-only data
 * file ({@link #DATA_FILE}). Each {@code put} appends one self-describing record and {@code fsync}s
 * it; an in-memory index maps {@code slot → (offset, length)} — <em>never</em> the tx bytes
 * themselves, so the heap stays bounded by the slot <em>count</em> and {@link #get} reads bytes
 * back from disk on demand (the {@link ImmutableDb} pattern). A record is:
 *
 * <pre>{@code
 * u32  MAGIC (0x45425458 "EBTX")
 * i64  slot
 * i32  txCount
 * repeat txCount:  i32 len, len bytes
 * i32  crc32   (CRC-32 over slot .. last tx byte)
 * }</pre>
 *
 * Records are self-delimiting, so no sidecar index file is needed: a reopen scans the data file to
 * rebuild the index, stopping at the first torn / truncated / CRC-mismatched record (a crash tail)
 * and truncating the file to the last complete record — so the in-memory index always matches disk.
 * A repeated slot resolves <b>last-write-wins</b> (the newest complete record).
 *
 * <p><b>Concurrency.</b> {@link #put} is {@code synchronized} (append + fsync + index publish under
 * the monitor); {@link #get} is lock-free — it reads an index entry (published only after the
 * record's {@code fsync}) and does a positional {@link FileChannel} read, which does not disturb
 * the append offset. {@code byte[]} in and out are defensively copied by construction: {@code put}
 * serialises the caller's bytes into the record, and {@code get} materialises fresh arrays from
 * disk.
 */
public final class EbTxStore implements AutoCloseable {

  /** The single append-only data file inside the store directory. */
  public static final String DATA_FILE = "eb-txs.dat";

  private static final int MAGIC = 0x45425458; // "EBTX"
  private static final int HEADER_LEN = 4 + 8 + 4; // MAGIC + slot + txCount
  private static final int CRC_LEN = 4;

  // Sanity bounds so a torn record can never drive an absurd allocation during a scan/read. An EB
  // carries whole transactions; a Cardano tx body is well under a few MiB, and an EB references far
  // fewer than a million of them — anything past these is a corrupt / half-written record.
  private static final int MAX_TX_COUNT = 1 << 20;
  private static final int MAX_TX_LEN = 32 << 20; // 32 MiB

  private final Path dir;
  private final Path dataFile;
  private final FileChannel channel;

  /** slot → {offset, byteLen} of its latest complete on-disk record. Never holds the tx bytes. */
  private final ConcurrentHashMap<Long, long[]> index = new ConcurrentHashMap<>();

  /**
   * The append cursor: byte offset of the end of the last complete record (guarded by {@code
   * this}).
   */
  private long writeOffset;

  /** Open (creating if absent) the store rooted at {@code dir}, scanning any existing records. */
  public EbTxStore(Path dir) {
    this.dir = dir;
    this.dataFile = dir.resolve(DATA_FILE);
    try {
      Files.createDirectories(dir);
      this.channel =
          FileChannel.open(
              dataFile,
              StandardOpenOption.CREATE,
              StandardOpenOption.READ,
              StandardOpenOption.WRITE);
      this.writeOffset = scan();
    } catch (IOException e) {
      throw new StorageException("opening EbTxStore at " + dir + " failed", e);
    }
  }

  /**
   * Persist the transaction bodies of the Endorser Block anchored at {@code slot} (the adopted
   * ranking block's slot). Appends one record and fsyncs it, then publishes the index entry
   * (last-write-wins for a repeated slot). The bodies are copied into the record, so a later caller
   * mutation cannot corrupt the store.
   */
  public synchronized void put(long slot, List<byte[]> txBodies) {
    byte[] record = encode(slot, txBodies);
    try {
      long offset = writeOffset;
      ByteBuffer buf = ByteBuffer.wrap(record);
      while (buf.hasRemaining()) {
        offset += channel.write(buf, offset);
      }
      channel.force(true); // durability is the whole point — the record must survive a crash
      writeOffset = offset;
      index.put(slot, new long[] {writeOffset - record.length, record.length});
    } catch (IOException e) {
      throw new StorageException("appending EB tx bodies at slot " + slot + " to " + dir, e);
    }
  }

  /**
   * The transaction bodies persisted for {@code slot}, read fresh from disk, or empty if none. The
   * returned list is immutable and each {@code byte[]} is a fresh copy (safe to hand to a fold).
   */
  public Optional<List<byte[]>> get(long slot) {
    long[] loc = index.get(slot);
    if (loc == null) {
      return Optional.empty();
    }
    try {
      ByteBuffer buf = ByteBuffer.allocate((int) loc[1]);
      long pos = loc[0];
      while (buf.hasRemaining()) {
        int n = channel.read(buf, pos);
        if (n < 0) {
          return Optional.empty(); // truncated under us — treat as absent
        }
        pos += n;
      }
      buf.flip();
      return Optional.of(decode(buf, slot));
    } catch (IOException e) {
      throw new StorageException("reading EB tx bodies at slot " + slot + " from " + dir, e);
    }
  }

  /**
   * Whether a record has been persisted for {@code slot} (a lock-free index check, no disk read).
   */
  public boolean contains(long slot) {
    return index.containsKey(slot);
  }

  /** Number of distinct slots stored. */
  public long size() {
    return index.size();
  }

  /** The current durable length of the data file (a test seam for the torn-tail path). */
  public synchronized long dataFileLength() {
    return writeOffset;
  }

  @Override
  public void close() {
    try {
      channel.force(true);
      channel.close();
    } catch (IOException e) {
      throw new StorageException("closing EbTxStore at " + dir + " failed", e);
    }
  }

  // ---- internals --------------------------------------------------------------------------------

  /**
   * Serialise one record for {@code slot} + {@code txBodies} (see the class doc for the layout).
   */
  private static byte[] encode(long slot, List<byte[]> txBodies) {
    int bodyLen = 4; // txCount
    for (byte[] tx : txBodies) {
      bodyLen += 4 + tx.length;
    }
    ByteBuffer buf = ByteBuffer.allocate(4 + 8 + bodyLen + CRC_LEN);
    buf.putInt(MAGIC);
    int crcStart = buf.position();
    buf.putLong(slot);
    buf.putInt(txBodies.size());
    for (byte[] tx : txBodies) {
      buf.putInt(tx.length);
      buf.put(tx);
    }
    CRC32 crc = new CRC32();
    crc.update(buf.array(), crcStart, buf.position() - crcStart);
    buf.putInt((int) crc.getValue());
    return buf.array();
  }

  /** Parse a complete record (already validated during scan) into its tx bodies. */
  private static List<byte[]> decode(ByteBuffer buf, long expectedSlot) {
    int magic = buf.getInt();
    long slot = buf.getLong();
    if (magic != MAGIC || slot != expectedSlot) {
      throw new StorageException(
          "corrupt EB record: magic/slot mismatch (expected slot " + expectedSlot + ")");
    }
    int txCount = buf.getInt();
    List<byte[]> txs = new ArrayList<>(txCount);
    for (int i = 0; i < txCount; i++) {
      int len = buf.getInt();
      byte[] tx = new byte[len];
      buf.get(tx);
      txs.add(tx);
    }
    return List.copyOf(txs);
  }

  /**
   * Scan the data file from the start, rebuilding the in-memory index and returning the offset of
   * the end of the last complete record. Stops at the first torn / short / CRC-mismatched record (a
   * crash tail) and truncates the file to that offset, so the store's on-disk state and its index
   * always agree and the next append lands cleanly.
   */
  private long scan() throws IOException {
    long fileSize = channel.size();
    long offset = 0;
    while (offset + HEADER_LEN + CRC_LEN <= fileSize) {
      ByteBuffer header = readAt(offset, HEADER_LEN);
      if (header == null || header.getInt() != MAGIC) {
        break; // torn / not a record boundary — stop at the last good offset
      }
      long slot = header.getLong();
      int txCount = header.getInt();
      if (txCount < 0 || txCount > MAX_TX_COUNT) {
        break; // implausible count ⇒ a half-written record
      }
      long pos = offset + HEADER_LEN;
      boolean torn = false;
      for (int i = 0; i < txCount; i++) {
        if (pos + 4 > fileSize) {
          torn = true;
          break;
        }
        ByteBuffer lenBuf = readAt(pos, 4);
        if (lenBuf == null) {
          torn = true;
          break;
        }
        int len = lenBuf.getInt();
        if (len < 0 || len > MAX_TX_LEN || pos + 4 + len > fileSize) {
          torn = true;
          break;
        }
        pos += 4 + len;
      }
      if (torn || pos + CRC_LEN > fileSize) {
        break;
      }
      // Verify the CRC over slot..last-tx-byte before trusting the record.
      int bodyLen = (int) (pos - (offset + 4));
      ByteBuffer body = readAt(offset + 4, bodyLen);
      ByteBuffer crcBuf = readAt(pos, CRC_LEN);
      if (body == null || crcBuf == null) {
        break;
      }
      CRC32 crc = new CRC32();
      crc.update(body);
      if ((int) crc.getValue() != crcBuf.getInt()) {
        break; // torn write — the record body does not match its checksum
      }
      long recordLen = pos + CRC_LEN - offset;
      index.put(slot, new long[] {offset, recordLen}); // last-write-wins: a later dup overwrites
      offset += recordLen;
    }
    if (offset < fileSize) {
      channel.truncate(offset); // drop the torn tail so appends resume cleanly
    }
    return offset;
  }

  /** Read exactly {@code len} bytes at {@code pos} into a flipped buffer, or null on short read. */
  private ByteBuffer readAt(long pos, int len) throws IOException {
    ByteBuffer buf = ByteBuffer.allocate(len);
    long at = pos;
    while (buf.hasRemaining()) {
      int n = channel.read(buf, at);
      if (n < 0) {
        return null;
      }
      at += n;
    }
    buf.flip();
    return buf;
  }
}
