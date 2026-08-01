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
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.CRC32;

/**
 * A durable, <b>keyed-by-(announce slot, EB hash)</b> sidecar for Linear-Leios <b>Endorser-Block
 * transaction bodies</b> (#193). It sits alongside the {@link ImmutableDb} under a node's {@code
 * --db-dir} and persists the EB tx bodies that were folded into an adopted ranking block, so they
 * survive a restart.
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
 * <p><b>Why the key is (slot, EB hash), not the slot alone</b> (P1, {@code
 * lode/plan/leios-fork-recovery.md}). Two Endorser Blocks can share an announce slot — a slot
 * battle, an equivocating announcer, or two announcing ranking blocks on competing branches. A
 * slot-only key resolved <b>last-write-wins</b>, so a certified EB's closure could silently be
 * served as some other EB's transactions: the fold then applies state the CertRB never certified
 * (divergence), or Gate B phase-1-rejects a perfectly good CertRB (the fork factory of {@code
 * lode/research/leios/eb-park-cascade.md}). The EB hash is part of the key end-to-end.
 *
 * <p><b>On-disk layout &amp; the storage idiom.</b> A directory containing one append-only data
 * file ({@link #DATA_FILE}). Each {@code put} appends one self-describing record and {@code fsync}s
 * it; an in-memory index maps {@code (slot, ebHash) → (offset, length)} — <em>never</em> the tx
 * bytes themselves, so the heap stays bounded by the record <em>count</em> and {@link #get} reads
 * bytes back from disk on demand (the {@link ImmutableDb} pattern). A record is:
 *
 * <pre>{@code
 * u32  MAGIC (0x45425432 "EBT2")
 * i64  slot
 * i32  ebHashLen, ebHashLen bytes    (the announced EB hash — 32 B in practice)
 * i32  txCount
 * repeat txCount:  i32 len, len bytes
 * i32  crc32   (CRC-32 over slot .. last tx byte)
 * }</pre>
 *
 * <p><b>Legacy v1 records</b> ({@code MAGIC 0x45425458 "EBTX"}, no EB hash) written by an older
 * bean are still scanned and indexed under a <em>hash-unknown</em> key so an in-place upgrade does
 * not throw away a from-genesis node's EB history. They are reachable only through {@link
 * #getLegacyBySlot}, whose sole caller must log loudly — a slot-only resolution is exactly the
 * defect this store now fixes. Records are self-delimiting, so no sidecar index file is needed: a
 * reopen scans the data file to rebuild the index, stopping at the first torn / truncated /
 * CRC-mismatched record (a crash tail) and truncating the file to the last complete record — so the
 * in-memory index always matches disk. A repeated {@code (slot, ebHash)} resolves
 * <b>last-write-wins</b> (the newest complete record); an EB at a given point is immutable, so that
 * is a rewrite of identical content.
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

  private static final int MAGIC_V1 = 0x45425458; // "EBTX" — legacy, slot-keyed (read-only)
  private static final int MAGIC = 0x45425432; // "EBT2" — (slot, ebHash)-keyed
  private static final int V1_HEADER_LEN = 4 + 8 + 4; // MAGIC + slot + txCount
  private static final int CRC_LEN = 4;

  // Sanity bounds so a torn record can never drive an absurd allocation during a scan/read. An EB
  // carries whole transactions; a Cardano tx body is well under a few MiB, and an EB references far
  // fewer than a million of them — anything past these is a corrupt / half-written record.
  private static final int MAX_TX_COUNT = 1 << 20;
  private static final int MAX_TX_LEN = 32 << 20; // 32 MiB
  private static final int MAX_EB_HASH_LEN = 64;

  /** The index key: an EB's announce slot plus its hash (hex; empty for a legacy v1 record). */
  private record EbKey(long slot, String ebHashHex) {}

  private final Path dir;
  private final Path dataFile;
  private final FileChannel channel;

  /** (slot, ebHash) → {offset, byteLen} of its latest complete record. Never holds the tx bytes. */
  private final ConcurrentHashMap<EbKey, long[]> index = new ConcurrentHashMap<>();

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
   * Persist the transaction bodies of the Endorser Block {@code ebHash} announced at {@code slot}.
   * Appends one record and fsyncs it, then publishes the index entry (last-write-wins for a
   * repeated {@code (slot, ebHash)}). The bodies are copied into the record, so a later caller
   * mutation cannot corrupt the store.
   */
  public synchronized void put(long slot, byte[] ebHash, List<byte[]> txBodies) {
    byte[] hash = ebHash == null ? new byte[0] : ebHash.clone();
    if (hash.length > MAX_EB_HASH_LEN) {
      throw new StorageException("implausible EB hash length " + hash.length + " at slot " + slot);
    }
    byte[] record = encode(slot, hash, txBodies);
    try {
      long offset = writeOffset;
      ByteBuffer buf = ByteBuffer.wrap(record);
      while (buf.hasRemaining()) {
        offset += channel.write(buf, offset);
      }
      channel.force(true); // durability is the whole point — the record must survive a crash
      writeOffset = offset;
      index.put(key(slot, hash), new long[] {writeOffset - record.length, record.length});
    } catch (IOException e) {
      throw new StorageException("appending EB tx bodies at slot " + slot + " to " + dir, e);
    }
  }

  /**
   * The transaction bodies persisted for the Endorser Block {@code ebHash} announced at {@code
   * slot}, read fresh from disk, or empty if that exact EB was never stored. The returned list is
   * immutable and each {@code byte[]} is a fresh copy (safe to hand to a fold).
   */
  public Optional<List<byte[]>> get(long slot, byte[] ebHash) {
    return read(key(slot, ebHash == null ? new byte[0] : ebHash), slot);
  }

  /**
   * A <b>legacy v1</b> (slot-only) record, if this store was written by a bean that predates the P1
   * (slot, EB hash) key. Present only for records the upgrade inherited; never written. The caller
   * <b>must log loudly</b> — a slot-only resolution cannot distinguish two EBs announced at the
   * same slot, which is exactly the defect the hash key closes.
   */
  public Optional<List<byte[]>> getLegacyBySlot(long slot) {
    return read(new EbKey(slot, ""), slot);
  }

  private Optional<List<byte[]>> read(EbKey key, long slot) {
    long[] loc = index.get(key);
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
   * Whether a record has been persisted for the EB {@code ebHash} announced at {@code slot} (a
   * lock-free index check, no disk read).
   */
  public boolean contains(long slot, byte[] ebHash) {
    return index.containsKey(key(slot, ebHash == null ? new byte[0] : ebHash));
  }

  /** Number of distinct (slot, EB hash) records stored. */
  public long size() {
    return index.size();
  }

  private static EbKey key(long slot, byte[] ebHash) {
    return new EbKey(slot, HexFormat.of().formatHex(ebHash));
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
   * Serialise one v2 record for {@code (slot, ebHash)} + {@code txBodies} (see the class doc).
   */
  private static byte[] encode(long slot, byte[] ebHash, List<byte[]> txBodies) {
    int bodyLen = 4 + ebHash.length + 4; // ebHashLen + hash + txCount
    for (byte[] tx : txBodies) {
      bodyLen += 4 + tx.length;
    }
    ByteBuffer buf = ByteBuffer.allocate(4 + 8 + bodyLen + CRC_LEN);
    buf.putInt(MAGIC);
    int crcStart = buf.position();
    buf.putLong(slot);
    buf.putInt(ebHash.length);
    buf.put(ebHash);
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

  /**
   * Parse a complete record (already validated during scan) into its tx bodies — v2 ({@code EBT2},
   * with the EB hash) or a legacy v1 ({@code EBTX}) record.
   */
  private static List<byte[]> decode(ByteBuffer buf, long expectedSlot) {
    int magic = buf.getInt();
    long slot = buf.getLong();
    if ((magic != MAGIC && magic != MAGIC_V1) || slot != expectedSlot) {
      throw new StorageException(
          "corrupt EB record: magic/slot mismatch (expected slot " + expectedSlot + ")");
    }
    if (magic == MAGIC) {
      buf.get(new byte[buf.getInt()]); // the EB hash — already the index key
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
    while (offset + V1_HEADER_LEN + CRC_LEN <= fileSize) {
      ByteBuffer magicSlot = readAt(offset, 4 + 8);
      if (magicSlot == null) {
        break;
      }
      int magic = magicSlot.getInt();
      if (magic != MAGIC && magic != MAGIC_V1) {
        break; // torn / not a record boundary — stop at the last good offset
      }
      long slot = magicSlot.getLong();
      // v2 records carry the EB hash between the slot and the tx count; v1 records do not.
      byte[] ebHash = new byte[0];
      long cursor = offset + 4 + 8;
      if (magic == MAGIC) {
        ByteBuffer hashLenBuf = readAt(cursor, 4);
        if (hashLenBuf == null) {
          break;
        }
        int hashLen = hashLenBuf.getInt();
        if (hashLen < 0 || hashLen > MAX_EB_HASH_LEN || cursor + 4 + hashLen > fileSize) {
          break; // implausible hash length ⇒ a half-written record
        }
        ByteBuffer hashBuf = readAt(cursor + 4, hashLen);
        if (hashBuf == null) {
          break;
        }
        ebHash = new byte[hashLen];
        hashBuf.get(ebHash);
        cursor += 4 + hashLen;
      }
      if (cursor + 4 + CRC_LEN > fileSize) {
        break;
      }
      ByteBuffer countBuf = readAt(cursor, 4);
      if (countBuf == null) {
        break;
      }
      int txCount = countBuf.getInt();
      if (txCount < 0 || txCount > MAX_TX_COUNT) {
        break; // implausible count ⇒ a half-written record
      }
      long pos = cursor + 4;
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
      // last-write-wins per (slot, ebHash): a later duplicate overwrites. A legacy v1 record lands
      // under the hash-unknown key, reachable only through getLegacyBySlot.
      index.put(key(slot, ebHash), new long[] {offset, recordLen});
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
