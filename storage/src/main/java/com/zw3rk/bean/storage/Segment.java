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
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * One segment file of the chunked {@link ImmutableDb} (ADR-0013). Holds a contiguous run of settled
 * blocks in the store's record format — {@code [u64 blockNo, u64 slotNo, u32 hashLen, hash, u32
 * headerLen, header, u32 bodyLen, body]} — and tracks its own first/last block and slot so the
 * manager can route reads and decide pruning without a separate manifest (the directory of segment
 * files is self-describing). Only the <em>active</em> (tail) segment is appended to; sealed
 * segments are immutable and, once below the retention horizon, unlinked whole.
 *
 * <p>Reads are guarded by an {@link #inflight} counter so the manager can safely {@link #delete}
 * (unlink) a pruned segment while a relay read is in flight: on POSIX the open fd stays valid after
 * unlink, and the manager closes the channel only once {@code inflight} drains to zero. Package
 * private — an implementation detail of {@link ImmutableDb}.
 */
final class Segment implements AutoCloseable {

  private static final System.Logger LOG = System.getLogger(Segment.class.getName());

  /** A record's identity and byte locations within this segment, handed to the manager's index. */
  record Located(
      long blockNo,
      long slotNo,
      byte[] hash,
      long headerOffset,
      int headerLen,
      long bodyOffset,
      int bodyLen) {}

  /**
   * Materialised header + body bytes read back from the segment. A zero-copy owned-array carrier
   * (PERF-4/5): the arrays are freshly allocated per {@link #read} ({@code ByteBuffer.allocate})
   * and exclusively owned by the returned instance, so the caller ({@link ImmutableDb#read})
   * borrows them straight into a {@code StoredBlock} without a further clone. No defensive copy on
   * construction or accessor — treat the arrays as read-only after handoff.
   */
  record HeaderBody(byte[] header, byte[] body) {}

  private static final int RECORD_PREFIX =
      Long.BYTES + Long.BYTES + Integer.BYTES; // blockNo + slotNo + hashLen
  private static final int MAX_BLOCK_LEN = 100_000_000; // 100 MB — guard against a corrupt length
  private static final int MAX_HASH_LEN = 128; // Blake2b-256 is 32 B; generous margin
  private static final ValueLayout.OfLong LONG_BE =
      ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);
  private static final ValueLayout.OfInt INT_BE =
      ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);

  private final int id;
  private final Path file;
  private volatile FileChannel channel;
  private final boolean readOnly;
  private final AtomicInteger inflight = new AtomicInteger();

  private long appendOffset;
  private long pendingHealOffset = -1; // S-IMM-ENOSPC: torn-tail length recorded by #scan, or -1
  private long count;
  private long firstBlock = -1;
  private long lastBlock = -1;
  private long firstSlot = -1;
  private long lastSlot = -1;
  private volatile boolean retired;
  private boolean dirty;

  /**
   * S-IMM-FSYNCERR — set once a durability force on this segment has failed, and never cleared.
   *
   * <p>A failed {@code fsync} is not a transient condition to retry. Since Linux 4.13 the kernel
   * reports a writeback error <em>once</em> and then drops the dirty pages; a second {@code force}
   * therefore returns success on data that no longer exists anywhere. Leaving {@code dirty} set and
   * letting the next cadence retry — which is what this did — converts "the disk lost your blocks"
   * into "everything is durable", and {@code ImmutableDb.sync()} then publishes {@code durableTip =
   * tip} for records that are not on disk. That is the frontier the UTxO-overlay checkpoint is
   * clamped to. Durability for this segment cannot be re-established in this process, so it is
   * refused from here on and an operator has to intervene.
   */
  private volatile boolean fsyncFailed;

  /** Open (creating if absent) the segment file. The caller must {@link #scan} before appending. */
  Segment(int id, Path file) {
    this(id, file, false);
  }

  /**
   * Open an existing segment without following links, and without acquiring write capability when
   * {@code readOnly}. Both postures pass {@link LinkOption#NOFOLLOW_LINKS} (STORE-01): a segment is
   * a store-owned regular file, so a symlink standing where one belongs is a redirection attempt,
   * not a layout — the writable open must refuse it too, or a settle append would follow it out of
   * the store directory. With {@code CREATE} this still creates a genuinely absent segment; it only
   * rejects an existing path that is a link.
   */
  Segment(int id, Path file, boolean readOnly) {
    this.id = id;
    this.file = file;
    this.readOnly = readOnly;
    // The descriptor is opened lazily (see channel()), but the SYMLINK refusal stays here, at
    // construction, where it has always been. A symlink standing where a segment belongs is a
    // redirection attempt, and deferring that verdict to the first read would mean a store could
    // open, look healthy, and only refuse when someone finally touched the segment. The
    // LinkOption.NOFOLLOW_LINKS on the real open below still closes the TOCTOU window; this makes
    // the failure immediate and diagnosable, which is what it was before laziness (-20).
    if (Files.isSymbolicLink(file)) {
      throw new StorageException("segment path is a symbolic link, refusing to follow it: " + file);
    }
  }

  /**
   * BEAN-AR-20260818-20 — the descriptor is opened on FIRST USE, not at construction.
   *
   * <p>{@code ImmutableDb} constructs a {@code Segment} for every retained segment when the store
   * opens, and each one used to open its {@code FileChannel} in the constructor and hold it for the
   * store's lifetime. Under the archival default ({@code RetentionPolicy.none()}) with 512 MiB
   * segments, that is one descriptor per 512 MiB of chain held permanently — an EMFILE crash-loop
   * once the retained count passes the process limit (256 by default on macOS, so roughly 128 GiB).
   * The store could not even open.
   *
   * <p>Opening lazily bounds descriptors by the segments actually READ rather than the segments
   * retained, which for a node serving recent blocks is a small and roughly constant set, while a
   * from-genesis replay still opens each one exactly once as it walks forward.
   *
   * <p>Deliberately no eviction on the READ path. An LRU that closes descriptors would have to
   * exclude a channel that a concurrent reader is mid-{@code read} on, and getting that wrong
   * yields {@code ClosedChannelException} on the block-fetch path — trading a bounded, diagnosable
   * startup failure for an intermittent one under load. Lazy opening removes the startup cliff
   * without introducing a close race; a hard bound needs reference counting and belongs with its
   * own tests. The open path, which is single-threaded by construction, does hand its descriptors
   * back — see {@link #releaseChannel()} (AR2-08).
   */
  private FileChannel channel() {
    FileChannel c = channel;
    if (c != null && c.isOpen()) {
      return c;
    }
    return openChannelSynchronized();
  }

  private synchronized FileChannel openChannelSynchronized() {
    FileChannel c = channel;
    if (c != null && c.isOpen()) {
      return c;
    }
    if (c != null) {
      // E43: a cached channel that is no longer open was closed by the JDK, not by us (close() and
      // releaseChannel() both clear the field first): some thread was interrupted inside a read
      // or write on this shared FileChannel, which closes the channel for every user
      // (ClosedByInterruptException). Drop the dead one and reopen, so one interrupted reader
      // (shutdown, a cancelled fetch task) does not fail every later read of this segment.
      channel = null;
      CHANNELS_REOPENED_AFTER_INTERRUPT.incrementAndGet();
    }
    if (retired) {
      // S-PRUNE: a retired segment's file is about to be (or already is) unlinked. A reader that
      // passed read()'s retired check before the prune began must not open it lazily now: the
      // writable open carries CREATE and would recreate an empty seg file behind the prune — a
      // stray segment the next open would have to make sense of. delete() takes this monitor too,
      // so the check and the open cannot straddle the unlink.
      throw new StorageException("segment " + file + " was pruned");
    }
    try {
      c =
          readOnly
              ? FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
              : FileChannel.open(
                  file,
                  StandardOpenOption.CREATE,
                  StandardOpenOption.READ,
                  StandardOpenOption.WRITE,
                  LinkOption.NOFOLLOW_LINKS);
    } catch (IOException e) {
      throw new StorageException("opening segment " + file + " failed", e);
    }
    channel = c;
    CHANNEL_OPENS.incrementAndGet();
    return c;
  }

  /**
   * AR2-08 — hand this segment's descriptor back, returning whether one was actually closed.
   *
   * <p>The -20 laziness above was defeated at the store level: every {@code ImmutableDb} open walks
   * <em>every</em> retained segment — the sidecar identity walk ({@link #openIdentityCursor()}) on
   * the fast path, the recovery scan on the fallback — and each walk forced the channel open and
   * left it cached for the store's lifetime. One descriptor per retained segment is exactly the
   * EMFILE cliff -20 set out to close. The walks genuinely need the descriptor; they do not need to
   * keep it, so they release it here and the segment falls back to costing nothing until it is
   * read.
   *
   * <p><b>Safe only where nothing can be using the channel.</b> Reads are lock-free once {@link
   * #channel()} has handed the descriptor out, so the {@code inflight} guard below is the one that
   * matters: a reader increments {@code inflight} <em>before</em> its first {@code channel()} call
   * and holds it for the whole read, so a non-zero count means "someone may be mid-read" and this
   * declines. If the count is zero, any reader that starts afterwards must take this monitor in
   * {@code channel()} and will simply re-open. The remaining channel users ({@link #scan}, {@link
   * #append}, {@link #sync}) do not use {@code inflight} because they all run under {@code
   * ImmutableDb}'s monitor or during its construction — so callers must release under that same
   * discipline, which the two open paths do.
   */
  synchronized boolean releaseChannel() {
    FileChannel c = channel;
    if (c == null) {
      return false; // never opened, or already released
    }
    if (inflight.get() != 0) {
      return false; // a read may be mid-flight on this descriptor — never close under it
    }
    try {
      if (!readOnly && dirty) {
        // Deferred appends must not outlive the descriptor that buffered them: force with the same
        // durability close() would have given them, so releasing is never weaker than closing.
        try {
          c.force(true);
        } catch (IOException | RuntimeException failure) {
          poisonDurability(failure); // S-IMM-FSYNCERR: still unrecoverable when it happens here
          throw failure;
        }
        dirty = false;
      }
      channel = null;
      c.close();
      return true;
    } catch (IOException e) {
      throw new StorageException("releasing segment " + file + " failed", e);
    }
  }

  /** Descriptors opened process-wide — the test seam that pins the laziness (-20). */
  static final java.util.concurrent.atomic.AtomicLong CHANNEL_OPENS =
      new java.util.concurrent.atomic.AtomicLong();

  /**
   * Test seam (S-IMM-FORCEORDER): when non-null, every durability force records the segment id it
   * just made durable, in order. Null in production — a volatile null check per fsync, which is
   * free next to the fsync itself — and the only way to observe a barrier whose whole content is
   * the ORDER of two syscalls.
   */
  @SuppressWarnings("NonFinalStaticField")
  static volatile java.util.function.IntConsumer forceRecorderForTest;

  /**
   * The one place a durability force is issued (S-IMM-FSYNCERR). Refuses outright once a previous
   * force on this segment has failed, and poisons the segment when this one does.
   */
  private void forceForDurability() throws IOException {
    requireDurable();
    try {
      RollbackUtxoStoreSupport.fault(RollbackUtxoStoreSupport.FaultPoint.IMMUTABLE_SEGMENT_FSYNC);
      channel().force(false);
    } catch (IOException | RuntimeException failure) {
      poisonDurability(failure);
      throw failure;
    }
  }

  /** Force append cleanup metadata, retaining the permanent poison even if a later retry succeeds. */
  private void forceCleanupForDurability() throws IOException {
    try {
      // Cleanup must still be attempted after the original append force poisoned the segment.
      RollbackUtxoStoreSupport.fault(RollbackUtxoStoreSupport.FaultPoint.IMMUTABLE_SEGMENT_FSYNC);
      channel().force(true);
    } catch (IOException | RuntimeException failure) {
      poisonDurability(failure);
      throw failure;
    }
  }

  /** Refuse any durability claim on a segment whose force has already failed once. */
  private void requireDurable() {
    if (fsyncFailed) {
      throw new StorageException(
          "segment "
              + file
              + " has an unrecoverable fsync failure; its durability cannot be re-established"
              + " (S-IMM-FSYNCERR) — the settled store must not advance its durable frontier");
    }
  }

  boolean durabilityFailed() {
    return fsyncFailed;
  }

  /** Mark durability permanently lost for this segment, loudly and exactly once. */
  private void poisonDurability(Throwable cause) {
    if (fsyncFailed) {
      return;
    }
    fsyncFailed = true;
    LOG.log(
        System.Logger.Level.ERROR,
        "✗ fsync of settled segment "
            + file
            + " FAILED — the pages it covered may have been dropped by the kernel and cannot be"
            + " re-written; this store will not advance its durable frontier again"
            + " (S-IMM-FSYNCERR)",
        cause);
  }

  /**
   * Raise the {@link IOException} a failing filesystem would have raised, when the module's fault
   * harness has armed {@link
   * RollbackUtxoStoreSupport.FaultPoint#IMMUTABLE_SEGMENT_APPEND_WRITE_FAILURE}. A no-op otherwise.
   */
  private static void injectedWriteFailure() throws IOException {
    try {
      RollbackUtxoStoreSupport.fault(
          RollbackUtxoStoreSupport.FaultPoint.IMMUTABLE_SEGMENT_APPEND_WRITE_FAILURE);
    } catch (RuntimeException injected) {
      throw new IOException("injected segment write failure", injected);
    }
  }

  /** Note a completed durability force for {@link #forceRecorderForTest}. */
  private void recordForce() {
    java.util.function.IntConsumer recorder = forceRecorderForTest;
    if (recorder != null) {
      recorder.accept(id);
    }
  }

  /** How many times a channel closed by an interrupted thread had to be reopened (E43). */
  static final java.util.concurrent.atomic.AtomicLong CHANNELS_REOPENED_AFTER_INTERRUPT =
      new java.util.concurrent.atomic.AtomicLong();

  /** Test seam (E43): close the cached channel the way an interrupted reader does. */
  synchronized void closeChannelForTest() throws IOException {
    FileChannel c = channel;
    if (c != null) {
      c.close();
    }
  }

  /** Whether this segment currently holds an open descriptor (test seam, -20). */
  synchronized boolean hasOpenChannel() {
    return channel != null;
  }

  int id() {
    return id;
  }

  long count() {
    return count;
  }

  boolean isEmpty() {
    return count == 0;
  }

  long firstBlock() {
    return firstBlock;
  }

  long lastBlock() {
    return lastBlock;
  }

  long firstSlot() {
    return firstSlot;
  }

  long lastSlot() {
    return lastSlot;
  }

  /** Current byte length (= append offset) — used by the seal policy. */
  long byteLen() {
    return appendOffset;
  }

  int inflight() {
    return inflight.get();
  }

  /**
   * Restore this segment's metadata from the persisted index sidecar instead of scanning the file —
   * the dominant startup cost for a large store. The caller has already verified the sidecar's
   * recorded {@code byteLen} matches the file size, so the records are exactly those the sidecar
   * carries.
   */
  void restore(
      long firstBlock, long lastBlock, long firstSlot, long lastSlot, long byteLen, long count) {
    this.firstBlock = firstBlock;
    this.lastBlock = lastBlock;
    this.firstSlot = firstSlot;
    this.lastSlot = lastSlot;
    this.appendOffset = byteLen;
    this.count = count;
  }

  /**
   * Open one sequential, read-only identity cursor over this segment. The cursor maps the file once
   * and touches only each record's identity and length fields; it advances across header and body
   * payloads without materialising them. This lets {@link ImmutableDb} authenticate a persisted
   * sidecar against the authoritative record stream without the per-record allocations made by a
   * recovery scan.
   *
   * <p>AR2-08 — the descriptor is handed straight back once the mapping exists. {@code ImmutableDb}
   * holds one cursor per retained segment simultaneously (they are consumed interleaved, in sidecar
   * entry order), so a cursor that kept its channel would put one descriptor per retained segment
   * on every store open. It does not have to: a mapping, once established, is independent of the
   * channel that created it ({@code FileChannel.map} — "Closing the channel, in particular, has no
   * effect upon the validity of the mapping"), and the mapping's lifetime is the confined {@link
   * Arena} the cursor closes. A channel the caller already held is left alone.
   */
  IdentityCursor openIdentityCursor() throws IOException {
    Arena arena = Arena.ofConfined();
    try {
      IdentityCursor cursor;
      boolean borrowedAnAlreadyOpenChannel;
      synchronized (this) {
        borrowedAnAlreadyOpenChannel = channel != null;
        FileChannel c = channel();
        long size = c.size();
        MemorySegment mapping =
            size == 0 ? MemorySegment.NULL : c.map(FileChannel.MapMode.READ_ONLY, 0, size, arena);
        cursor = new IdentityCursor(arena, mapping, size);
      }
      if (!borrowedAnAlreadyOpenChannel) {
        releaseChannel();
      }
      return cursor;
    } catch (IOException | RuntimeException failure) {
      arena.close();
      throw failure;
    }
  }

  /** A no-allocation cursor used only while loading and validating the persisted sidecar. */
  static final class IdentityCursor implements AutoCloseable {
    private final Arena arena;
    private final MemorySegment mapping;
    private final long fileSize;
    private long position;
    private long records;

    private IdentityCursor(Arena arena, MemorySegment mapping, long fileSize) {
      this.arena = arena;
      this.mapping = mapping;
      this.fileSize = fileSize;
    }

    boolean matches(
        long blockNo,
        long slotNo,
        byte[] hash,
        long headerOffset,
        int headerLen,
        long bodyOffset,
        int bodyLen) {
      if (!fits(position, RECORD_PREFIX, fileSize)
          || mapping.get(LONG_BE, position) != blockNo
          || mapping.get(LONG_BE, position + Long.BYTES) != slotNo) {
        return false;
      }
      int actualHashLen = mapping.get(INT_BE, position + 2L * Long.BYTES);
      long hashOffset = position + RECORD_PREFIX;
      if (actualHashLen != hash.length || !fits(hashOffset, actualHashLen, fileSize)) {
        return false;
      }
      for (int i = 0; i < actualHashLen; i++) {
        if (mapping.get(ValueLayout.JAVA_BYTE, hashOffset + i) != hash[i]) {
          return false;
        }
      }
      long headerLengthOffset = hashOffset + actualHashLen;
      if (!fits(headerLengthOffset, Integer.BYTES, fileSize)) {
        return false;
      }
      int actualHeaderLen = mapping.get(INT_BE, headerLengthOffset);
      long actualHeaderOffset = headerLengthOffset + Integer.BYTES;
      if (actualHeaderLen != headerLen
          || actualHeaderOffset != headerOffset
          || !fits(actualHeaderOffset, actualHeaderLen, fileSize)) {
        return false;
      }
      long bodyLengthOffset = actualHeaderOffset + actualHeaderLen;
      if (!fits(bodyLengthOffset, Integer.BYTES, fileSize)) {
        return false;
      }
      int actualBodyLen = mapping.get(INT_BE, bodyLengthOffset);
      long actualBodyOffset = bodyLengthOffset + Integer.BYTES;
      if (actualBodyLen != bodyLen
          || actualBodyOffset != bodyOffset
          || !fits(actualBodyOffset, actualBodyLen, fileSize)) {
        return false;
      }
      position = actualBodyOffset + actualBodyLen;
      records++;
      return true;
    }

    boolean complete(long expectedLength, long expectedRecords) {
      return fileSize == expectedLength && position == expectedLength && records == expectedRecords;
    }

    @Override
    public void close() {
      arena.close();
    }

    private static boolean fits(long offset, long length, long limit) {
      return offset >= 0 && length >= 0 && offset <= limit - length;
    }
  }

  /**
   * Scan the file on open, returning its records in chain order and setting metadata + the append
   * offset. A half-written tail record (a crash mid-append) is dropped — the append offset is set
   * to the end of the last intact record, so the next append overwrites the garbage tail.
   */
  List<Located> scan() {
    return scan(Long.MAX_VALUE, false);
  }

  /**
   * Bounded read-only-friendly scan. The first record beyond {@code maximumRecords} fails before
   * allocating its prefix/hash or publishing it to the caller.
   */
  List<Located> scan(long maximumRecords) {
    return scan(maximumRecords, false);
  }

  /**
   * Read-only audit scan: unlike writable crash recovery, any bytes after the last complete record
   * are corruption rather than a tail to discard.
   */
  List<Located> scanStrict(long maximumRecords) {
    return scan(maximumRecords, true, true, 0);
  }

  /** Writable recovery scan for a sealed segment: every byte must form a complete record. */
  List<Located> scanComplete(long maximumRecords) {
    return scan(maximumRecords, true, true, 0);
  }

  private List<Located> scan(long maximumRecords, boolean strict) {
    return scan(maximumRecords, strict, strict, 0);
  }

  /** Tail repair may discard bytes only beyond the persisted sidecar's committed extent. */
  List<Located> scanRecovering(long maximumRecords, long committedExtent) {
    return scan(maximumRecords, false, false, committedExtent);
  }

  private List<Located> scan(
      long maximumRecords,
      boolean strictIdentity,
      boolean requireCompleteTail,
      long committedExtent) {
    if (maximumRecords < 0) {
      throw new IllegalArgumentException("maximumRecords must be non-negative");
    }
    List<Located> out = new ArrayList<>();
    try {
      FileChannel ch = channel();
      long fileSize = ch.size();
      long pos = 0;
      ByteBuffer prefix = null;
      ByteBuffer intBuf = null;
      while (pos + RECORD_PREFIX <= fileSize) {
        if (out.size() >= maximumRecords) {
          throw new IllegalArgumentException("immutable store exceeds maxBlocks=" + maximumRecords);
        }
        if (prefix == null) {
          prefix = ByteBuffer.allocate(RECORD_PREFIX);
          intBuf = ByteBuffer.allocate(Integer.BYTES);
        }
        prefix.clear();
        readFullyAt(ch, prefix, pos);
        prefix.flip();
        long blockNo = prefix.getLong();
        long slotNo = prefix.getLong();
        int hashLen = prefix.getInt();
        if (strictIdentity && (blockNo < 0 || slotNo < 0 || hashLen != 32)) {
          throw new StorageException(
              "invalid settled record identity in "
                  + file
                  + " at "
                  + pos
                  + ": block="
                  + blockNo
                  + " slot="
                  + slotNo
                  + " hashLen="
                  + hashLen);
        }
        long hashAt = pos + RECORD_PREFIX;
        if (hashLen < 0 || hashLen > MAX_HASH_LEN) {
          throw new StorageException("invalid settled hash length in " + file + " at " + pos);
        }
        if (hashAt > fileSize - hashLen - Integer.BYTES) {
          break; // incomplete trailing append
        }
        ByteBuffer hashBuf = ByteBuffer.allocate(hashLen);
        readFullyAt(ch, hashBuf, hashAt);
        int headerLen = readInt(ch, hashAt + hashLen, intBuf);
        long headerAt = hashAt + hashLen + Integer.BYTES;
        if (headerLen < 0 || headerLen > MAX_BLOCK_LEN) {
          throw new StorageException("invalid settled header length in " + file + " at " + pos);
        }
        if (headerAt > fileSize - headerLen - Integer.BYTES) {
          break;
        }
        int bodyLen = readInt(ch, headerAt + headerLen, intBuf);
        long bodyAt = headerAt + headerLen + Integer.BYTES;
        if (bodyLen < 0 || bodyLen > MAX_BLOCK_LEN) {
          throw new StorageException("invalid settled body length in " + file + " at " + pos);
        }
        if (bodyAt > fileSize - bodyLen) {
          break;
        }
        out.add(
            new Located(blockNo, slotNo, hashBuf.array(), headerAt, headerLen, bodyAt, bodyLen));
        observe(blockNo, slotNo);
        pos = bodyAt + bodyLen;
      }
      if (pos < committedExtent || (requireCompleteTail && pos != fileSize)) {
        throw new StorageException(
            "truncated or corrupt settled record tail in " + file + " at " + pos + "/" + fileSize);
      }
      appendOffset = pos;
      // The torn tail must be healed ON DISK, not only in memory. Setting appendOffset alone leaves
      // the half-written bytes past pos in the file: while this segment is still the tail nothing
      // notices (this scan is the lenient one), but the moment it is SEALED every later open scans
      // it with requireCompleteTail and throws above — on every boot, forever, until an operator
      // deletes the segment by hand. Re-appending does not reliably cover them either: a shorter
      // record leaves stale bytes between the new end and the old one (BEAN-AR-20260818-07).
      //
      // S-IMM-ENOSPC: the heal is only RECORDED here, not performed. Shortening a file is
      // irreversible, and this scan runs BEFORE the caller checks record identity and block
      // continuity — so a store that is about to be rejected would have been silently shortened
      // first, leaving the operator with less data than they had and an open that still fails.
      // {@link #healTornTail} performs it, and the caller runs it once it has accepted the scan.
      // {@link #append} also runs it first, so no writer can ever land a record in front of one.
      if (!readOnly && pos < fileSize) {
        pendingHealOffset = pos;
      }
      return out;
    } catch (IOException e) {
      throw new StorageException("scanning segment " + file + " failed", e);
    }
  }

  /** Append a record, fsync it, and return its location. The manager guarantees chain order. */
  Located append(long blockNo, long slotNo, byte[] hash, byte[] header, byte[] body) {
    return append(blockNo, slotNo, hash, header, body, true);
  }

  /**
   * Append a record, fsync'ing only when {@code fsync} is true. A bulk loader (the from-genesis
   * sync) appends a whole batch with {@code fsync=false} and calls {@link #sync()} once at the end
   * — one fsync per batch instead of per block, the throughput lever for tiny (Byron) blocks. Still
   * crash-safe: a power loss drops the un-fsync'd tail (dropped on the next {@link #scan}).
   */
  Located append(
      long blockNo, long slotNo, byte[] hash, byte[] header, byte[] body, boolean fsync) {
    if (readOnly) {
      throw new IllegalStateException("read-only immutable segment cannot append");
    }
    // The settled identity is exactly 32 bytes (scanStrict/scanComplete refuse anything else):
    // admitting any other length writes a record no strict open can ever read back.
    if (hash == null || hash.length != 32) {
      throw new IllegalArgumentException(
          "block hash length must be 32: " + (hash == null ? "null" : hash.length));
    }
    if (header == null || header.length > MAX_BLOCK_LEN) {
      throw new IllegalArgumentException(
          "block header length must be in [0, "
              + MAX_BLOCK_LEN
              + "]: "
              + (header == null ? "null" : header.length));
    }
    if (body == null || body.length > MAX_BLOCK_LEN) {
      throw new IllegalArgumentException(
          "block body length must be in [0, "
              + MAX_BLOCK_LEN
              + "]: "
              + (body == null ? "null" : body.length));
    }
    requireDurable(); // deferred writes must not extend a poisoned segment either
    healTornTail(); // never write a record in front of a recorded torn tail (S-IMM-ENOSPC)
    try {
      ByteBuffer prefix = ByteBuffer.allocate(RECORD_PREFIX);
      prefix.putLong(blockNo).putLong(slotNo).putInt(hash.length).flip();
      long p = writeFullyAt(prefix, appendOffset);
      p = writeFullyAt(ByteBuffer.wrap(hash), p);
      // Fault seam (the module's existing harness): a crash HERE is the torn tail — a record
      // identity on disk with no header/body behind it, and `appendOffset` still naming the end of
      // the last complete record. Recovery must heal that on disk, not only in memory (see #scan).
      RollbackUtxoStoreSupport.fault(
          RollbackUtxoStoreSupport.FaultPoint.IMMUTABLE_SEGMENT_APPEND_IDENTITY);
      injectedWriteFailure(); // S-IMM-ENOSPC seam: a filesystem error with the record part-written
      long headerOffset = p + Integer.BYTES;
      long bodyOffset = headerOffset + header.length + Integer.BYTES;
      // No full-record copy: reuse the 20-byte prefix buffer for the two 4-byte length prefixes
      // and write the header/body arrays directly. The byte sequence is unchanged.
      prefix.clear();
      prefix.limit(Integer.BYTES);
      prefix.putInt(header.length).flip();
      p = writeFullyAt(prefix, p);
      p = writeFullyAt(ByteBuffer.wrap(header), p);
      prefix.clear();
      prefix.limit(Integer.BYTES);
      prefix.putInt(body.length).flip();
      p = writeFullyAt(prefix, p);
      long endOffset = writeFullyAt(ByteBuffer.wrap(body), p);
      if (fsync) {
        try {
          forceForDurability(); // fsync the settled block so a crash cannot lose it (C-2)
        } catch (RuntimeException e) {
          try {
            channel().truncate(appendOffset);
            forceCleanupForDurability();
          } catch (IOException | RuntimeException healFailed) {
            poisonDurability(healFailed);
            e.addSuppressed(healFailed);
          }
          throw e;
        }
        dirty = false;
        recordForce();
      } else {
        dirty = true;
      }
      appendOffset = endOffset;
      observe(blockNo, slotNo);
      // Clone the hash into the Located (→ the long-lived heap index Entry). This IS a true trust
      // boundary (PERF-4/5): `hash` is the caller's transient array, but the Entry it seeds lives
      // for the block's entire retained lifetime, so the index must own an independent copy — the
      // header/body are written to disk here, not retained, so they are never copied on append.
      return new Located(
          blockNo, slotNo, hash.clone(), headerOffset, header.length, bodyOffset, body.length);
    } catch (IOException e) {
      // S-IMM-ENOSPC: the write or force failed with THIS PROCESS STILL RUNNING, so the append
      // cleans up after itself. `appendOffset` is only advanced after both the write and any
      // durability force succeed above, so shortening the file to `appendOffset` undoes the
      // partial or unforced record entirely.
      StorageException failure =
          new StorageException("appending block " + blockNo + " to " + file + " failed", e);
      try {
        channel().truncate(appendOffset);
        forceCleanupForDurability();
      } catch (IOException | RuntimeException healFailed) {
        // A failed truncate leaves the partial record on disk; no later append may reuse it.
        poisonDurability(healFailed);
        failure.addSuppressed(healFailed);
      }
      throw failure;
    }
  }

  /**
   * Perform the torn-tail heal {@link #scan} recorded, if any: shorten the file to its last
   * complete record and make that length durable. A no-op when nothing is pending or the segment is
   * read-only.
   *
   * <p>Separate from {@code scan} on purpose (S-IMM-ENOSPC): truncation cannot be undone, so it
   * must not happen until the caller has accepted the records the scan returned. {@link
   * ImmutableDb} calls it once its identity and continuity checks have passed; {@link #append}
   * calls it before writing, so the heal can never be skipped by a writer.
   */
  void healTornTail() {
    if (readOnly || pendingHealOffset < 0) {
      return;
    }
    long healTo = pendingHealOffset;
    try {
      channel().truncate(healTo);
      channel().force(true); // the length is metadata: durable before anything is appended past it
    } catch (IOException e) {
      throw new StorageException("healing the torn tail of segment " + file + " failed", e);
    }
    pendingHealOffset = -1;
  }

  /** Force buffered appends to disk — call after a batch of {@code append(..., false)}. */
  boolean sync() {
    if (readOnly) {
      throw new IllegalStateException("read-only immutable segment cannot sync");
    }
    requireDurable(); // refuse before the dirty check: a poisoned segment is never "clean"
    if (!dirty) {
      return false;
    }
    try {
      forceForDurability();
    } catch (IOException e) {
      throw new StorageException("fsync of segment " + file + " failed", e);
    }
    dirty = false;
    recordForce();
    return true;
  }

  /**
   * Read back a located record's header and body bytes, or {@code null} if the segment has been
   * {@linkplain #retire retired} (the manager is pruning it) — the caller then treats the block as
   * absent. The {@code inflight}-then-{@code retired} ordering pairs with the manager's {@code
   * retired}-then-{@code inflight} check so a read never touches a channel the manager is about to
   * close: if the manager observes {@code inflight == 0} it has already set {@code retired}, which
   * this read (having incremented {@code inflight}) is then guaranteed to see.
   */
  HeaderBody read(long headerOffset, int headerLen, long bodyOffset, int bodyLen) {
    inflight.incrementAndGet();
    try {
      if (retired) {
        return null; // being pruned — caller treats the block as absent
      }
      ByteBuffer header = ByteBuffer.allocate(headerLen);
      readFullyAt(header, headerOffset);
      ByteBuffer body = ByteBuffer.allocate(bodyLen);
      readFullyAt(body, bodyOffset);
      return new HeaderBody(header.array(), body.array());
    } catch (IOException e) {
      if (retired) {
        return null; // raced with the prune close — treat as absent rather than surfacing the IO
      }
      throw new StorageException("reading from segment " + file + " failed", e);
    } catch (StorageException pruned) {
      if (retired) {
        return null; // channel() refused to reopen a pruned segment — the block is absent
      }
      throw pruned;
    } finally {
      inflight.decrementAndGet();
    }
  }

  /**
   * The first {@code n} bytes of a located record's body (CN29: the era arm of a stored body), or
   * {@code null} when the segment is retired. Same {@code inflight}/{@code retired} discipline as
   * {@link #readHeader}.
   */
  byte[] readBodyPrefix(long bodyOffset, int n) {
    inflight.incrementAndGet();
    try {
      if (retired) {
        return null;
      }
      ByteBuffer prefix = ByteBuffer.allocate(n);
      readFullyAt(prefix, bodyOffset);
      return prefix.array();
    } catch (IOException e) {
      if (retired) {
        return null;
      }
      throw new StorageException("reading from segment " + file + " failed", e);
    } catch (StorageException pruned) {
      if (retired) {
        return null;
      }
      throw pruned;
    } finally {
      inflight.decrementAndGet();
    }
  }

  /**
   * Read back a located record's header bytes alone, without reading its body (Z-BFPREBODY). Same
   * {@code inflight}/{@code retired} discipline as {@link #read}.
   */
  byte[] readHeader(long headerOffset, int headerLen) {
    inflight.incrementAndGet();
    try {
      if (retired) {
        return null;
      }
      ByteBuffer header = ByteBuffer.allocate(headerLen);
      readFullyAt(header, headerOffset);
      return header.array();
    } catch (IOException e) {
      if (retired) {
        return null;
      }
      throw new StorageException("reading from segment " + file + " failed", e);
    } catch (StorageException pruned) {
      if (retired) {
        return null;
      }
      throw pruned;
    } finally {
      inflight.decrementAndGet();
    }
  }

  /** Mark the segment retired so the manager stops issuing new reads against it (before unlink). */
  void retire() {
    retired = true;
  }

  /**
   * Test seam (LOWLVL-12): simulate a read wedged mid-access (e.g. on a sick disk) by leaving one
   * in-flight count permanently un-drained, so {@link ImmutableDb}'s drop-segment drain wait must
   * bound itself instead of spinning forever under the store monitor. Never called in production.
   */
  void pinInflightForTest() {
    inflight.incrementAndGet();
  }

  /**
   * Unlink the file. On POSIX an open fd stays valid, so an in-flight read still completes. Takes
   * the segment monitor so a lazy {@link #channel()} open cannot interleave with the unlink.
   */
  synchronized void delete() {
    try {
      Files.deleteIfExists(file);
    } catch (IOException e) {
      throw new StorageException("deleting segment " + file + " failed", e);
    }
  }

  @Override
  public void close() {
    FileChannel c;
    synchronized (this) {
      retired = true;
      c = channel;
      channel = null;
    }
    // Never opened (a sealed segment nobody read), or already released — either way there is
    // nothing buffered behind a descriptor we do not hold, so there is nothing to force. Opening
    // one here purely to force() it would be an open+fsync per retained segment at every store
    // close, and worse: the writable open carries CREATE, so it would recreate a segment file
    // unlinked in the meantime. #releaseChannel forces before it lets go, so this stays exactly as
    // durable as the unconditional force it replaces.
    if (c == null) {
      return;
    }
    try (c) { // release the descriptor even when force fails; preserve suppressed close failures
      if (!readOnly) {
        try {
          c.force(true);
        } catch (ClosedChannelException closedUnderUs) {
          // E43: a reader's interrupt may have closed this descriptor after its last use — e.g.
          // an abandoned seal worker the shutdown runner interrupted mid-walk, with no later
          // read to trigger the read-path reopen. A closed descriptor cannot be forced, and the
          // close below is a no-op on it; the bytes already written stay in the page cache for
          // the exiting process. Deliberately not S-IMM-FSYNCERR: the force never ran, so there
          // is no failed durability claim to poison — only a skipped one, logged here.
          LOG.log(
              System.Logger.Level.WARNING,
              "skipping force of settled segment "
                  + file
                  + ": its channel was closed under us (interrupted reader); closing it as-is",
              closedUnderUs);
        } catch (IOException | RuntimeException failure) {
          poisonDurability(failure); // S-IMM-FSYNCERR
          throw failure;
        }
      }
    } catch (IOException e) {
      throw new StorageException("closing segment " + file + " failed", e);
    }
  }

  private void observe(long blockNo, long slotNo) {
    if (count == 0) {
      firstBlock = blockNo;
      firstSlot = slotNo;
    }
    lastBlock = blockNo;
    lastSlot = slotNo;
    count++;
  }

  private static int readInt(FileChannel ch, long position, ByteBuffer intBuf) throws IOException {
    intBuf.clear();
    readFullyAt(ch, intBuf, position);
    return intBuf.flip().getInt();
  }

  /**
   * Cap on consecutive zero-progress channel operations in {@link #writeFullyAt} / {@link
   * #readFullyAt}: a channel that returns {@code 0} forever without making progress would otherwise
   * wedge the calling thread in an unbounded busy-spin. Past the cap the operation fails loudly
   * instead (same posture as {@code VolatileDb}).
   */
  static final int MAX_CONSECUTIVE_ZERO_PROGRESS = 1024;

  private long writeFullyAt(ByteBuffer src, long position) throws IOException {
    long p = position;
    int zeroProgress = 0;
    while (src.hasRemaining()) {
      int n = channel().write(src, p);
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
    return p;
  }

  /**
   * Read {@code dst} fully at {@code position} through the shared channel without letting a
   * reader's interrupt close it for everyone (E43). A thread whose interrupt flag is set would get
   * {@code ClosedByInterruptException} and the JDK would close the channel under every other
   * reader, so the flag is cleared for the read and restored after it: the read of an already
   * interrupted thread completes and the interrupt is still delivered to its caller. An interrupt
   * that lands during the read, or another thread's, can still close the channel; a reader that
   * finds it closed (and the segment not retired) reopens it and retries once.
   */
  private void readFullyAt(ByteBuffer dst, long position) throws IOException {
    boolean interrupted = Thread.interrupted();
    try {
      int start = dst.position();
      try {
        readFullyAt(channel(), dst, position);
      } catch (ClosedByInterruptException ourOwn) {
        throw ourOwn; // this thread was interrupted mid-read: it is the one that is cancelled
      } catch (ClosedChannelException closedUnderUs) {
        if (retired) {
          throw closedUnderUs; // pruned or closed: the callers treat that as absent
        }
        dst.position(start);
        readFullyAt(channel(), dst, position); // reopens: another reader's interrupt closed it
      }
    } finally {
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  private static void readFullyAt(FileChannel ch, ByteBuffer dst, long position)
      throws IOException {
    long p = position;
    int zeroProgress = 0;
    while (dst.hasRemaining()) {
      int n = ch.read(dst, p);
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
