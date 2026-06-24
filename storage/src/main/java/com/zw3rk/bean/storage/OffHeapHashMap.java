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
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * A <b>mutable</b> off-heap hash map / multimap over file-backed memory-mapped segments (ADR-0006,
 * the off-heap footprint goal). Unlike {@link IndexSegment}/{@link RawUtxoStore} — immutable sorted
 * segments built once, with an O(n) in-heap sort — this map is mutable in place (put / update / add
 * a value to a key) and never holds an entry on the Java heap: keys and values live in the mmap'd
 * {@code .dat} file, the open-addressing slot table in the mmap'd {@code .tbl} file. Heap is O(1)
 * per operation, so a genesis-scale index folds with bounded heap; the OS pages the (sparse) files
 * in and out. This is the primitive {@code bean-index}'s {@code OffHeapIndex} is built from.
 *
 * <ul>
 *   <li><b>{@code .tbl}</b> — a 32-byte header ({@code magic ‖ version ‖ capacity ‖ count ‖
 *       dataEnd}) then {@code capacity} 32-byte slots {@code fpHi(u64) ‖ fpLo(u64) ‖ headPtr(u64) ‖
 *       chainHeadPtr(u64)} (v2, #148). {@code headPtr == 0} marks an empty slot; otherwise
 *       headPtr/chainHeadPtr are {@code recordOffset + 1} into {@code .dat} (0 == none). A matching
 *       128-bit fingerprint identifies the key with no {@code .dat} comparison. Capacity is a power
 *       of two; linear probing resolves collisions. The table GROWS (doubles + rehashes) at 0.75
 *       load, so capacity is an initial size, not a cap.
 *   <li><b>{@code .dat}</b> — append-only records. A <em>head</em> record {@code keyLen(u32) ‖ key
 *       ‖ valLen(u32) ‖ value ‖ nextPtr(u64)} carries a key with its first value ({@link #put}
 *       writes one; {@link #add} writes one for a key's first value). For a multimap, every
 *       <em>further</em> value is a key-less {@code valLen ‖ value ‖ nextPtr} record. The chain
 *       head lives in the <b>slot</b> ({@code chainHeadPtr}), not the head record — so an {@link
 *       #add} never reads {@code .dat} (#148). The key is stored <b>once</b>, not per value (#136);
 *       {@link #put} replaces (empty chain).
 * </ul>
 *
 * Both files start small and <b>grow on demand</b> (ADR-0024): the {@code .tbl} doubles + rehashes
 * at 0.75 load; the append-only {@code .dat} remaps larger when an append overflows it (records
 * never move, so no rehash). So the {@link #create} sizes are seeds, not caps — the map self-sizes
 * from nothing. Files are sparse (only touched pages use disk). Not thread-safe — a single folding
 * thread owns it (a grow swaps the live mapping).
 */
public final class OffHeapHashMap implements AutoCloseable {

  private static final int MAGIC = 0x4F484850; // "OHHP"
  private static final int VERSION = 2; // v2 (#148): 128-bit fingerprint + in-slot chain head
  private static final int HEADER_BYTES = 32; // magic ‖ version ‖ capacity ‖ count ‖ dataEnd
  // A 32-byte slot: fpHi ‖ fpLo ‖ headPtr ‖ chainHeadPtr. The 128-bit fingerprint replaces a key
  // comparison (collisions ~0 at 400M keys), and the chain head lives in the slot — so a multimap
  // add never reads the .dat head record, making the fold's writes page-fault-free (#148). headPtr
  // ==
  // 0 marks an empty slot; otherwise headPtr/chainHeadPtr are recordOffset+1 into .dat (0 == none).
  private static final int SLOT_BYTES = 32;
  private static final int S_FPHI = 0;
  private static final int S_FPLO = 8;
  private static final int S_HEAD = 16; // head record (key + first value)
  private static final int S_CHAIN = 24; // most-recent value-only record, or 0
  private static final long DATA_BASE = 8; // .dat byte 0..7 reserved so a record offset is never 0

  private static final ValueLayout.OfLong LONG_BE =
      ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);
  private static final ValueLayout.OfInt INT_BE =
      ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);

  private static final String TBL = "map.tbl";
  private static final String DAT = "map.dat";

  private static final double GROW_LOAD = 0.75; // double the table once it is this full

  // madvise(MADV_RANDOM) on every mapping: the table is probed at random and the record arena's
  // head
  // records are scattered, so the kernel's default readahead amplifies each page fault ~20×
  // (measured
  // ~80 KB read per ~4 KB needed) and saturates the SSD. MADV_RANDOM disables readahead. #147.
  private static final int MADV_RANDOM = 1; // POSIX: Linux + macOS both use 1
  private static final MethodHandle MADVISE = madviseHandle();

  private static MethodHandle madviseHandle() {
    try {
      Linker linker = Linker.nativeLinker();
      return linker.downcallHandle(
          linker.defaultLookup().find("madvise").orElseThrow(),
          FunctionDescriptor.of(
              ValueLayout.JAVA_INT,
              ValueLayout.ADDRESS,
              ValueLayout.JAVA_LONG,
              ValueLayout.JAVA_INT));
    } catch (Throwable t) {
      return null; // madvise unavailable on this platform — the advice is best-effort
    }
  }

  private final Path dir;
  private Arena datArena; // holds the .dat mapping — replaced on grow (records are NOT moved)
  private Arena tblArena; // holds the .tbl mapping — replaced on grow (the slot table is rehashed)
  private MemorySegment tbl; // the slot table; doubled + rehashed when load reaches GROW_LOAD
  private MemorySegment dat; // the record arena; remapped larger when an append overflows it
  private long capacity; // slot count (power of two) — doubles on grow
  private long capMask; // capacity - 1
  private long count;
  private long dataEnd; // next free byte in .dat

  private OffHeapHashMap(
      Path dir,
      Arena tblArena,
      Arena datArena,
      MemorySegment tbl,
      MemorySegment dat,
      long capacity,
      long count,
      long dataEnd) {
    this.dir = dir;
    this.tblArena = tblArena;
    this.datArena = datArena;
    this.tbl = tbl;
    this.dat = dat;
    this.capacity = capacity;
    this.capMask = capacity - 1;
    this.count = count;
    this.dataEnd = dataEnd;
  }

  /**
   * Create a map at {@code dir} seeded with {@code capacity} slots (rounded up to a power of two)
   * and {@code dataBytes} of record storage. Both are <b>initial</b> sizes — the table grows +
   * rehashes and the data arena remaps larger on demand (ADR-0024), so these are seeds, not caps.
   * Mapped sparse, so only touched pages use disk.
   */
  public static OffHeapHashMap create(Path dir, long capacity, long dataBytes) throws IOException {
    Files.createDirectories(dir);
    long cap = Long.highestOneBit(Math.max(2, capacity - 1)) << 1; // next power of two ≥ capacity
    long tblBytes = HEADER_BYTES + cap * SLOT_BYTES;
    // Separate arenas: the .tbl is re-mapped (and the old mapping freed) on grow; the .dat is not.
    Arena tblArena = Arena.ofShared();
    MemorySegment tbl = map(tblArena, dir.resolve(TBL), tblBytes);
    // Version stamping (#148): the header carries MAGIC ‖ VERSION. If a file already exists with
    // our
    // magic but a different version, fail loudly rather than silently misreading an older/newer
    // on-disk format. (A fresh/zeroed file has magic 0 and is initialised clean below.)
    int priorMagic = tbl.get(INT_BE, 0);
    int priorVersion = tbl.get(INT_BE, 4);
    if (priorMagic == MAGIC && priorVersion != VERSION) {
      tblArena.close();
      throw new StorageException(
          "off-heap map "
              + dir
              + " is format v"
              + priorVersion
              + " but this build writes v"
              + VERSION
              + " — delete and rebuild the index");
    }
    Arena datArena = Arena.ofShared();
    MemorySegment dat = map(datArena, dir.resolve(DAT), Math.max(DATA_BASE + 1, dataBytes));
    tbl.set(INT_BE, 0, MAGIC);
    tbl.set(INT_BE, 4, VERSION);
    tbl.set(LONG_BE, 8, cap);
    tbl.set(LONG_BE, 16, 0L); // count
    tbl.set(LONG_BE, 24, DATA_BASE); // dataEnd
    return new OffHeapHashMap(dir, tblArena, datArena, tbl, dat, cap, 0, DATA_BASE);
  }

  private static MemorySegment map(Arena arena, Path file, long size) throws IOException {
    try (FileChannel ch =
        FileChannel.open(
            file, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
      MemorySegment seg = ch.map(FileChannel.MapMode.READ_WRITE, 0, size, arena);
      adviseRandom(seg);
      return seg;
    }
  }

  /**
   * Tell the kernel this mapping is random-access ({@code madvise(MADV_RANDOM)}), disabling
   * readahead (#147). Best-effort — a no-op if {@code madvise} is unavailable; the map works
   * regardless.
   */
  private static void adviseRandom(MemorySegment seg) {
    if (MADVISE == null || seg.byteSize() == 0) {
      return;
    }
    try {
      MADVISE.invoke(seg, seg.byteSize(), MADV_RANDOM); // return code ignorable — it is only a hint
    } catch (Throwable ignored) {
      // madvise failed (unlikely) — best-effort
    }
  }

  /** Number of distinct keys. */
  public long size() {
    return count;
  }

  /**
   * Bytes appended to the data arena (the off-heap footprint of keys + values, excluding the
   * table).
   */
  public long bytesUsed() {
    return dataEnd - DATA_BASE;
  }

  /**
   * Set {@code key}'s value to {@code value}, replacing any existing value(s) for the key (the
   * single-valued / primary case). The replaced value bytes become dead space in {@code .dat}.
   */
  public void put(byte[] key, byte[] value) {
    maybeGrow();
    long fpHi = fpHi(key);
    long fpLo = fpLo(key);
    long slot = findSlot(fpHi, fpLo);
    long o = slotOff(slot);
    if (tbl.get(LONG_BE, o + S_HEAD) == 0) {
      count++;
    }
    long rec = append(key, value, 0L);
    tbl.set(LONG_BE, o + S_FPHI, fpHi);
    tbl.set(LONG_BE, o + S_FPLO, fpLo);
    tbl.set(LONG_BE, o + S_HEAD, rec + 1);
    tbl.set(LONG_BE, o + S_CHAIN, 0L); // put replaces all values → one head, empty chain
    // The header (count/dataEnd) is NOT written per op (#130) — that was a redundant write to the
    // same header page on every put/add. It is persisted on {@link #close} (and {@link #flush});
    // the
    // live count/dataEnd fields stay correct in-process, so the only cost of skipping it is that a
    // crash mid-fold leaves a stale header (re-fold rather than resume — a fold is rebuildable).
  }

  /**
   * Append {@code value} to {@code key}'s value list (the multi-valued / secondary-index case): a
   * later {@link #getAll} returns every added value.
   *
   * <p><b>Key-dedup (#136):</b> the key is stored <b>once</b>, in the head record (which also
   * carries the first value, exactly like a {@link #put} record). Every subsequent value is a
   * value-only record {@code valLen ‖ value ‖ nextPtr} prepended to the head's chain — the key is
   * never repeated per value. So a key with N values costs one key + N values, not N×(key+value).
   * Single-valued keys pay no overhead at all (their head record is identical to a put record).
   */
  public void add(byte[] key, byte[] value) {
    maybeGrow();
    long fpHi = fpHi(key);
    long fpLo = fpLo(key);
    long slot = findSlot(fpHi, fpLo);
    long o = slotOff(slot);
    if (tbl.get(LONG_BE, o + S_HEAD) == 0) {
      long head = append(key, value, 0L); // a head record: key + first value
      tbl.set(LONG_BE, o + S_FPHI, fpHi);
      tbl.set(LONG_BE, o + S_FPLO, fpLo);
      tbl.set(LONG_BE, o + S_HEAD, head + 1);
      tbl.set(LONG_BE, o + S_CHAIN, 0L);
      count++;
    } else {
      // Existing key: prepend a value-only record whose next is the current chain head — which
      // lives
      // in the SLOT, so this never reads the .dat head record. The fold's adds are page-fault-free
      // (#148): no key comparison (the 128-bit fingerprint already matched) and no head-record
      // read.
      long vrec = appendValueOnly(value, tbl.get(LONG_BE, o + S_CHAIN));
      tbl.set(LONG_BE, o + S_CHAIN, vrec + 1);
    }
  }

  /**
   * Persist the header (count/dataEnd) so the map can be reopened — call periodically for resume.
   */
  public void flush() {
    writeHeader();
  }

  /** The (first / most-recent) value for {@code key}, or empty. */
  public Optional<byte[]> get(byte[] key) {
    long slot = probe(key);
    if (slot < 0) {
      return Optional.empty();
    }
    return Optional.of(readValue(tbl.get(LONG_BE, slotOff(slot) + S_HEAD) - 1));
  }

  public boolean containsKey(byte[] key) {
    return probe(key) >= 0;
  }

  /** Every value for {@code key}, or an empty list. */
  public List<byte[]> getAll(byte[] key) {
    long slot = probe(key);
    if (slot < 0) {
      return List.of();
    }
    List<byte[]> out = new ArrayList<>();
    long o = slotOff(slot);
    out.add(readValue(tbl.get(LONG_BE, o + S_HEAD) - 1)); // the head record's first value
    long next = tbl.get(LONG_BE, o + S_CHAIN); // then the in-slot value-only chain (#148)
    while (next != 0) {
      long voff = next - 1;
      out.add(readValueOnly(voff));
      next = readNextOnly(voff);
    }
    return out;
  }

  /**
   * Iterate every (key, value) record in insertion order — a full scan over {@code .dat}. Valid
   * only when every key is single-valued (a {@link #put} map, or an {@link #add} map whose keys
   * each got exactly one value): a key-deduped multimap (#136) has key-less value-only records this
   * linear scan cannot attribute to a key — use {@link #forEachLive} / {@link #getAll} there.
   */
  public void forEach(EntryConsumer consumer) {
    long off = DATA_BASE;
    while (off < dataEnd) {
      int keyLen = dat.get(INT_BE, off);
      byte[] key = new byte[keyLen];
      MemorySegment.copy(dat, ValueLayout.JAVA_BYTE, off + 4, key, 0, keyLen);
      long vOff = off + 4 + keyLen;
      int valLen = dat.get(INT_BE, vOff);
      byte[] val = new byte[valLen];
      MemorySegment.copy(dat, ValueLayout.JAVA_BYTE, vOff + 4, val, 0, valLen);
      consumer.accept(key, val);
      off = vOff + 4 + valLen + 8; // + nextPtr
    }
  }

  /**
   * Visit each <b>live</b> key with its current (head) value — one entry per key, iterating the
   * slot table rather than the append log, so superseded values left by {@link #put} are skipped.
   * (For a multimap built with {@link #add}, this yields the most-recent value per key.)
   */
  public void forEachLive(EntryConsumer consumer) {
    for (long slot = 0; slot < capacity; slot++) {
      long head = tbl.get(LONG_BE, slotOff(slot) + S_HEAD);
      if (head != 0) {
        long recOffset = head - 1;
        int keyLen = dat.get(INT_BE, recOffset);
        byte[] key = new byte[keyLen];
        MemorySegment.copy(dat, ValueLayout.JAVA_BYTE, recOffset + 4, key, 0, keyLen);
        consumer.accept(key, readValue(recOffset));
      }
    }
  }

  /** A (key, value) visitor for {@link #forEach}. */
  @FunctionalInterface
  public interface EntryConsumer {
    void accept(byte[] key, byte[] value);
  }

  // -------------------------------------------------------------------- internals

  /**
   * A head record {@code keyLen ‖ key ‖ valLen ‖ value ‖ nextPtr} (a put, or a key's first add).
   */
  private long append(byte[] key, byte[] value, long nextPtr) {
    long rec = dataEnd;
    long need = 4L + key.length + 4L + value.length + 8L;
    ensureCapacity(rec, need);
    dat.set(INT_BE, rec, key.length);
    MemorySegment.copy(key, 0, dat, ValueLayout.JAVA_BYTE, rec + 4, key.length);
    long vOff = rec + 4 + key.length;
    dat.set(INT_BE, vOff, value.length);
    MemorySegment.copy(value, 0, dat, ValueLayout.JAVA_BYTE, vOff + 4, value.length);
    dat.set(LONG_BE, vOff + 4 + value.length, nextPtr);
    dataEnd = rec + need;
    return rec;
  }

  /**
   * A value-only chain record {@code valLen ‖ value ‖ nextPtr} (no key — see {@link #add}, #136).
   */
  private long appendValueOnly(byte[] value, long nextPtr) {
    long rec = dataEnd;
    long need = 4L + value.length + 8L;
    ensureCapacity(rec, need);
    dat.set(INT_BE, rec, value.length);
    MemorySegment.copy(value, 0, dat, ValueLayout.JAVA_BYTE, rec + 4, value.length);
    dat.set(LONG_BE, rec + 4 + value.length, nextPtr);
    dataEnd = rec + need;
    return rec;
  }

  private void ensureCapacity(long rec, long need) {
    if (rec + need > dat.byteSize()) {
      growData(rec + need);
    }
  }

  /**
   * Grow the append-only record arena to hold at least {@code required} bytes by remapping the SAME
   * {@code .dat} file larger. Records are addressed by absolute offset and never move, so — unlike
   * the slot table — there is NO rehash and NO data copy: the existing bytes stay put and every
   * recPtr / nextPtr stays valid. The page cache is shared across mappings of one file, so writes
   * through the old mapping are visible through the new one. Growth is chunked (double up to 1 GB,
   * then +1 GB) to bound apparent over-allocation. So the map's capacity AND its data are both
   * hints, not caps — it grows from nothing. See ADR-0024.
   */
  private void growData(long required) {
    long newSize = dat.byteSize();
    while (newSize < required) {
      newSize += Math.min(newSize, 1L << 30);
    }
    Arena newArena = Arena.ofShared();
    MemorySegment newDat;
    try {
      newDat = map(newArena, dir.resolve(DAT), newSize);
    } catch (IOException e) {
      newArena.close();
      throw new StorageException("off-heap map data grow: cannot remap " + dir.resolve(DAT), e);
    }
    datArena.close(); // free the old (smaller) mapping; the .dat file content is unchanged
    dat = newDat;
    datArena = newArena;
  }

  /**
   * Find the slot for a key's 128-bit fingerprint (existing or the empty slot to insert into);
   * never negative. A matching fingerprint <em>is</em> the key — at a 128-bit width the collision
   * rate is ~0 even at hundreds of millions of keys — so there is no {@code .dat} key comparison
   * and thus no page fault on the insert path (#148).
   */
  private long findSlot(long fpHi, long fpLo) {
    long slot = fpLo & capMask;
    for (long probes = 0; probes < capacity; probes++) {
      long o = slotOff(slot);
      if (tbl.get(LONG_BE, o + S_HEAD) == 0) {
        return slot; // empty — insert here
      }
      if (tbl.get(LONG_BE, o + S_FPHI) == fpHi && tbl.get(LONG_BE, o + S_FPLO) == fpLo) {
        return slot; // matching 128-bit fingerprint = the key
      }
      slot = (slot + 1) & capMask;
    }
    throw new StorageException("off-heap map table full (capacity " + capacity + ")");
  }

  /** Locate {@code key}'s slot, or -1 if absent (read path — no insertion). */
  private long probe(byte[] key) {
    long fpHi = fpHi(key);
    long fpLo = fpLo(key);
    long slot = fpLo & capMask;
    for (long probes = 0; probes < capacity; probes++) {
      long o = slotOff(slot);
      if (tbl.get(LONG_BE, o + S_HEAD) == 0) {
        return -1;
      }
      if (tbl.get(LONG_BE, o + S_FPHI) == fpHi && tbl.get(LONG_BE, o + S_FPLO) == fpLo) {
        return slot;
      }
      slot = (slot + 1) & capMask;
    }
    return -1;
  }

  private byte[] readValue(long recOffset) {
    int keyLen = dat.get(INT_BE, recOffset);
    long vOff = recOffset + 4 + keyLen;
    int valLen = dat.get(INT_BE, vOff);
    byte[] val = new byte[valLen];
    MemorySegment.copy(dat, ValueLayout.JAVA_BYTE, vOff + 4, val, 0, valLen);
    return val;
  }

  /** Read the value of a value-only chain record {@code valLen ‖ value ‖ nextPtr} (#136). */
  private byte[] readValueOnly(long recOffset) {
    int valLen = dat.get(INT_BE, recOffset);
    byte[] val = new byte[valLen];
    MemorySegment.copy(dat, ValueLayout.JAVA_BYTE, recOffset + 4, val, 0, valLen);
    return val;
  }

  /** Read the {@code nextPtr} of a value-only chain record. */
  private long readNextOnly(long recOffset) {
    int valLen = dat.get(INT_BE, recOffset);
    return dat.get(LONG_BE, recOffset + 4 + valLen);
  }

  private long slotOff(long slot) {
    return HEADER_BYTES + slot * SLOT_BYTES;
  }

  private void writeHeader() {
    tbl.set(LONG_BE, 16, count);
    tbl.set(LONG_BE, 24, dataEnd);
  }

  /** Low 64 bits of the key's 128-bit fingerprint (FNV-1a) — also the slot index. */
  private static long fpLo(byte[] key) {
    long h = 0xcbf29ce484222325L;
    for (byte b : key) {
      h ^= (b & 0xFF);
      h *= 0x100000001b3L;
    }
    return h;
  }

  /**
   * High 64 bits — an independent polynomial hash, so the 128-bit pair has ~full entropy and a
   * matching pair reliably identifies the key with no {@code .dat} comparison (#148).
   */
  private static long fpHi(byte[] key) {
    long h = 1125899906842597L;
    for (byte b : key) {
      h = 31 * h + (b & 0xFF);
    }
    return h;
  }

  @Override
  public void close() {
    writeHeader();
    tblArena.close();
    datArena.close();
  }

  /**
   * Double the slot table and rehash into it once it reaches {@link #GROW_LOAD}, so a map's initial
   * capacity is a sizing HINT, not a hard cap. The {@code .dat} (records + #136 value-only chains)
   * is untouched — only the slot array is rebuilt — so every record pointer stays valid. The old
   * table's arena is closed (its pages freed, so a small map never holds a large dead table).
   * Single-threaded, like the rest of the map.
   */
  private void maybeGrow() {
    if (count >= (long) (capacity * GROW_LOAD)) {
      grow();
    }
  }

  private void grow() {
    long newCap = capacity << 1;
    long newTblBytes = HEADER_BYTES + newCap * SLOT_BYTES;
    Path tmp = dir.resolve(TBL + ".grow");
    Arena newArena = Arena.ofShared();
    MemorySegment newTbl;
    try {
      Files.deleteIfExists(tmp); // a fresh, zero-filled table (no stale slots from a prior grow)
      newTbl = map(newArena, tmp, newTblBytes);
    } catch (IOException e) {
      newArena.close();
      throw new StorageException("off-heap map grow: cannot map " + tmp, e);
    }
    newTbl.set(INT_BE, 0, MAGIC);
    newTbl.set(INT_BE, 4, VERSION);
    newTbl.set(LONG_BE, 8, newCap);
    newTbl.set(LONG_BE, 16, count);
    newTbl.set(LONG_BE, 24, dataEnd);
    long newMask = newCap - 1;
    for (long s = 0; s < capacity; s++) {
      long base = slotOff(s);
      long head = tbl.get(LONG_BE, base + S_HEAD);
      if (head == 0) {
        continue;
      }
      long fpHi = tbl.get(LONG_BE, base + S_FPHI);
      long fpLo = tbl.get(LONG_BE, base + S_FPLO);
      long chain = tbl.get(LONG_BE, base + S_CHAIN);
      long ns = fpLo & newMask;
      while (newTbl.get(LONG_BE, HEADER_BYTES + ns * SLOT_BYTES + S_HEAD) != 0) {
        ns = (ns + 1) & newMask;
      }
      long nbase = HEADER_BYTES + ns * SLOT_BYTES;
      newTbl.set(LONG_BE, nbase + S_FPHI, fpHi);
      newTbl.set(LONG_BE, nbase + S_FPLO, fpLo);
      newTbl.set(LONG_BE, nbase + S_HEAD, head);
      newTbl.set(LONG_BE, nbase + S_CHAIN, chain);
    }
    tblArena.close(); // free the old table; the .dat (datArena) is untouched
    try {
      Files.move(tmp, dir.resolve(TBL), StandardCopyOption.REPLACE_EXISTING);
    } catch (IOException e) {
      throw new StorageException("off-heap map grow: cannot promote " + tmp, e);
    }
    tbl = newTbl;
    tblArena = newArena;
    capacity = newCap;
    capMask = newMask;
  }
}
