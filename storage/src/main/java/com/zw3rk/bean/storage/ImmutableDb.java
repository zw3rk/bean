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

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;

/**
 * The append-only store for the <em>settled</em> chain (deeper than {@code k}, never rolled back),
 * organised as a directory of fixed-size {@linkplain Segment segment} files so old history can be
 * GC'd by unlinking whole segments (ADR-0020). Blocks are appended in chain order to the active
 * (tail) segment; when it reaches the {@link SealPolicy}'s limit a fresh segment is opened. The
 * in-memory indices hold only a small {@code Entry} per block — its hash, the owning segment id,
 * and the header/body offsets — <em>never the block bytes themselves</em>; those are read back from
 * disk on demand, so heap stays bounded by the block <em>count</em>, not the chain's byte size.
 *
 * <p><b>Checked fast open.</b> A writable open verifies every sidecar entry against the segment's
 * sequential record identity stream. One mmap cursor per segment compares the identity and length
 * fields, then skips header and body payloads without materialising them. A mismatch falls back to
 * the bounded recovery scan, including same-size sidecar or segment identity changes. So does a
 * sidecar whose entries break the scan's slot-order rule (P22): the fast open accepts no record run
 * the scan refuses.
 *
 * <p><b>Batched fsync.</b> {@link #append(long, long, byte[], byte[], byte[], boolean)} with {@code
 * fsync=false} lets a bulk loader (the from-genesis sync) write a whole batch and {@link #sync()}
 * once — the throughput lever for tiny Byron blocks. Reads are lock-free; a pruned segment is
 * unlinked only after its in-flight reads drain (Segment {@code inflight}/{@code retired}).
 *
 * <p><b>Content integrity (S-IMM-CRC).</b> The segment framing is length prefixes with no CRC, and
 * the index's stored hash used to be paired with the bytes without ever being checked against them
 * — so a media-decay bit flip inside a settled body was served verbatim, folded into the live UTxO
 * on the restart replay and spendable. A wired {@link SettledContentVerifier} now binds every
 * materialised read to the identity it is indexed under and fails closed on a mismatch.
 */
public final class ImmutableDb implements AutoCloseable {

  /**
   * A stored block together with its chain position. {@code header} is the verbatim ns8-tagged
   * header (as ChainSync delivered it) and {@code body} the whole block, so the relay re-serves
   * both byte-for-byte. Materialised on demand from an {@link Entry} by reading the owning segment.
   *
   * <p><b>Owned-array borrow (PERF-4/5).</b> Unlike the codebase's default record convention, this
   * compact constructor deliberately does <em>not</em> defensively clone {@code hash}/{@code
   * header}/{@code body}: it <em>borrows</em> them. A block body can be up to ~90 KB and a settled
   * block is materialised on every relay serve, so re-cloning here — on top of the fresh arrays the
   * source already allocated — was the dominant steady young-gen feeder behind the leios GC tail
   * (the 2026-07-13 deep review, PERF-4/5). The borrow is sound because {@code StoredBlock} is only
   * ever constructed from arrays the caller <em>exclusively owns and never mutates after
   * handoff</em>:
   *
   * <ul>
   *   <li>{@link #read} passes bytes freshly read from the segment ({@link Segment.HeaderBody},
   *       backed by private {@code ByteBuffer.allocate} arrays) — nothing else references them; the
   *       long-lived index {@link Entry#hash()} it also passes is cloned by the caller first, so
   *       the returned block never aliases the heap index.
   *   <li>{@code ChainDb.addBlock} passes a {@code ChainDb.Block}'s arrays, which that record
   *       already cloned at its own trust boundary (a public API caller may retain/mutate the
   *       originals) — so they are private and immutable for this block's lifetime.
   * </ul>
   *
   * <p><b>Contract:</b> arrays handed to this constructor become owned by the block and MUST NOT be
   * mutated thereafter; the accessors return the internal references (read-only, per the codebase
   * convention). Callers holding a caller-mutable array must clone before constructing.
   */
  public record StoredBlock(long blockNo, long slotNo, byte[] hash, byte[] header, byte[] body) {}

  /**
   * A stored block header together with its chain position, materialised from the owning segment
   * without reading or verifying the block body (Z-BFPREBODY).
   */
  public record StoredHeader(long blockNo, long slotNo, byte[] hash, byte[] header) {}

  /**
   * Content-integrity check for one settled block materialised from a segment (S-IMM-CRC).
   *
   * <p><b>Why a seam and not a check in here.</b> The store's framing is length prefixes only, and
   * the only authenticated digest a settled block carries is its own chain identity: {@code
   * blake2b-256(headerCbor)} for the header, and the header's {@code block_body_hash} for the body.
   * Recomputing either needs era-aware CBOR structure and Blake2b, neither of which this module has
   * — {@code storage} is a ledger-free leaf (ADR-0010) and stays one. So the binding of bytes to
   * identity is supplied by the caller, exactly as {@link ChainDb.VolatileRecoveryValidator}
   * already does for the volatile-fragment sidecar; the production implementation is {@code
   * FullNodeMain::verifySettledBlockContent}, which runs the shared {@code FetchedBlockVerifier}.
   *
   * <p>Returning {@code false} (or throwing) makes the read fail closed with a {@link
   * StorageException} naming the block — the store never hands out bytes it cannot bind to the
   * identity it indexed them under. Implementations are trusted node wiring, must be side-effect
   * free and cheap enough for the serve path, and must not mutate the block's borrowed arrays.
   */
  @FunctionalInterface
  public interface SettledContentVerifier {
    boolean verify(StoredBlock block);

    /**
     * Bind a settled <em>header</em> to the identity its index entry names it by (T100). The
     * default passes, preserving the pre-fix posture for verifiers that only check bodies; the
     * production opener overrides it. A default method keeps this a {@link FunctionalInterface}.
     */
    default boolean verifyHeader(StoredHeader header) {
      return true;
    }

    /**
     * CN68: whether this verifier can name a header's parent. When {@code true}, every scanning
     * open (no sidecar, a stale sidecar, or a read-only audit) checks that each record's {@link
     * #parentHashOf parent hash} equals the preceding record's hash — upstream's {@code
     * checkIfHashesLineUp} (ImmutableDB/Impl/Parser.hs) — and refuses the store on a mismatch. The
     * default is {@code false}: the store keeps opaque header bytes and has no era decoder of its
     * own, so linkage is checked only when the node wires one in.
     */
    default boolean linksHeaders() {
      return false;
    }

    /**
     * The previous-block hash a stored header names, or {@code null} when it has none (a chain's
     * first block). Consulted only when {@link #linksHeaders()} is {@code true}; a thrown {@link
     * RuntimeException} means the header cannot be decoded and refuses the open.
     */
    default byte[] parentHashOf(byte[] header) {
      return null;
    }
  }

  /**
   * The heap-resident index entry: chain position, owning segment id, and offsets — no bytes.
   *
   * <p>A final class rather than a record for one reason: {@link #verified}, the latch that makes
   * {@link SettledContentVerifier} a verify-on-<em>first</em>-read check instead of a per-read one
   * (see {@link #read}). It costs one padded word per retained block on top of the ~64-byte entry;
   * the alternative — a side table keyed by block number — costs more per entry, not less.
   */
  private static final class Entry {
    private final long blockNo;
    private final long slotNo;
    private final byte[] hash;
    private final int segmentId;
    private final long headerOffset;
    private final int headerLen;
    private final long bodyOffset;
    private final int bodyLen;

    /** False until this record's bytes have been bound to {@link #hash} once. Monotone. */
    private volatile boolean verified;

    /** False until this record's header has been bound to {@link #hash} once. Monotone. */
    private volatile boolean headerVerified;

    Entry(
        long blockNo,
        long slotNo,
        byte[] hash,
        int segmentId,
        long headerOffset,
        int headerLen,
        long bodyOffset,
        int bodyLen) {
      this.blockNo = blockNo;
      this.slotNo = slotNo;
      this.hash = hash;
      this.segmentId = segmentId;
      this.headerOffset = headerOffset;
      this.headerLen = headerLen;
      this.bodyOffset = bodyOffset;
      this.bodyLen = bodyLen;
    }

    long blockNo() {
      return blockNo;
    }

    long slotNo() {
      return slotNo;
    }

    byte[] hash() {
      return hash;
    }

    int segmentId() {
      return segmentId;
    }

    long headerOffset() {
      return headerOffset;
    }

    int headerLen() {
      return headerLen;
    }

    long bodyOffset() {
      return bodyOffset;
    }

    int bodyLen() {
      return bodyLen;
    }
  }

  private static final System.Logger LOG = System.getLogger(ImmutableDb.class.getName());

  private static final String SEG_PREFIX = "seg-";
  private static final String SEG_SUFFIX = ".dat";
  private static final String INDEX_NAME = "index";
  private static final int INDEX_MAGIC = 0x42454932; // "BEI2" — segment-aware index v2
  private static final int INDEX_VERSION = 2;
  private static final int MAX_HASH_LEN = 128;
  private static final int MAX_BLOCK_LEN = 100_000_000;
  private static final int MAX_SEGMENT_ID = 99_999_999;

  /** Set once per JVM so the "no content verification" banner is stated, but not per store. */
  private static final java.util.concurrent.atomic.AtomicBoolean UNVERIFIED_OPEN_ANNOUNCED =
      new java.util.concurrent.atomic.AtomicBoolean();

  private final Path dir;
  private final SealPolicy sealPolicy;
  private final boolean readOnly;
  // Null on a tooling / diagnostics / test open: the store then serves whatever bytes it finds,
  // the pre-S-IMM-CRC behaviour. The node wires one (FullNodeMain.openChainDb).
  private final SettledContentVerifier contentVerifier;
  // Keyed by HashKey (content-addressed over the raw hash bytes) rather than a hex String, so a
  // lookup allocates only a tiny wrapper instead of a 64-char String on every probe (PERF-11).
  //
  // <p>Both maps are sized up front from the open estimate ({@link #estimateOpenEntryCount}): the
  // store opens single-threaded before publication, so the constructor knows the entry count (exact
  // from the index sidecar, estimated from segment file sizes otherwise) before the first put. A
  // default-sized map would rehash ~20 times growing to a mainnet-size index (the 24-minute
  // openAndScanSegments transfer storm) and pay a redundant probe per entry (see {@link
  // #loadIndex}). Sized once here, the open performs zero resizes and one probe per entry; steady
  // appends afterwards recoup the normal amortised growth. Reassignment never happens after
  // publication — append/prune mutate in place — so lock-free readers are unaffected.
  private final ConcurrentHashMap<HashKey, Entry> byHash;
  private final ConcurrentHashMap<Long, Entry> byNumber;
  private final NavigableMap<Integer, Segment> segments = new ConcurrentSkipListMap<>();
  private Segment active; // the tail segment, the only one appended to (guarded by `this`)
  private volatile long blockCount; // explicit: CHM.size() is int-capped but size() advertises long
  private volatile Entry tip; // last appended block, null when empty
  private volatile Entry durableTip; // last block covered by a completed force, null when empty
  private volatile long firstNumber; // block number of the first retained block (chain start)
  // HC51: set first thing in close(). A block read after it throws instead of answering "absent"
  // (upstream: ClosedDBError on any read of a closed DB, ImmutableDB/Impl/State.hs at
  // ouroboros-consensus 0ce94ef21; RethrowPolicy maps it to ShutdownNode, as StorageFailures does).
  private volatile boolean closed;
  private volatile boolean durabilityFailed;

  // A valid sidecar was published only after sync. Keep its extents when record validation falls
  // back to scanning: a framing error inside that prefix must never authorize a torn-tail heal.
  private final Map<Integer, Long> committedExtents = new HashMap<>();

  // Count of fsyncs (channel.force) this store has issued — observability + the test seam that pins
  // the deferred-fsync path: settlement appends fsync=false, so fsyncs come only from sync()/close.
  private final java.util.concurrent.atomic.AtomicLong fsyncs =
      new java.util.concurrent.atomic.AtomicLong();

  // Count of block-body materialisations (a segment disk read via read()) — observability + the
  // test
  // seam that pins the index-only cursor paths (PERF-6): next()/findIntersect resolve blockNos from
  // the heap index and must NOT bump this, unlike a full get()/atNumber(). A single lock-free
  // increment against two positional file reads + two ByteBuffer allocations is noise on the hot
  // serve path.
  private final java.util.concurrent.atomic.AtomicLong bodyReads =
      new java.util.concurrent.atomic.AtomicLong();
  private long recoveryScans;
  private long recoveryRecordInspections;
  private long sidecarRecordIdentityInspections;

  /** Open with no seal policy — the whole chain stays in one segment (behaviour-preserving). */
  public ImmutableDb(Path dir) {
    this(dir, SealPolicy.unlimited(), false, Long.MAX_VALUE, null);
  }

  /** Open with a seal policy controlling when the active segment rolls over to a new one. */
  public ImmutableDb(Path dir, SealPolicy sealPolicy) {
    this(dir, sealPolicy, false, Long.MAX_VALUE, null);
  }

  /**
   * Open with no seal policy and a content verifier (S-IMM-CRC) — every materialised read is bound
   * to the identity it is indexed under before it leaves the store.
   */
  public ImmutableDb(Path dir, SettledContentVerifier contentVerifier) {
    this(dir, SealPolicy.unlimited(), false, Long.MAX_VALUE, contentVerifier);
  }

  /** The node's open: a seal policy plus the content verifier applied to every read. */
  public ImmutableDb(Path dir, SealPolicy sealPolicy, SettledContentVerifier contentVerifier) {
    this(dir, sealPolicy, false, Long.MAX_VALUE, contentVerifier);
  }

  /**
   * Open an existing immutable store for bounded diagnostics without creating, migrating, or
   * writing any file.
   *
   * <p>The sidecar's declared counts and the segment-scan fallback both enforce {@code maxBlocks}
   * before indexing a record beyond the bound. Segment and index opens do not follow symbolic
   * links.
   */
  public static ImmutableDb openReadOnly(Path dir, long maxBlocks) {
    if (maxBlocks < 1 || maxBlocks > 1_000_000_000L) {
      throw new IllegalArgumentException("maxBlocks must be in [1,1000000000]");
    }
    if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
      throw new IllegalArgumentException("immutable store is not a non-symbolic-link directory");
    }
    return new ImmutableDb(dir, SealPolicy.unlimited(), true, maxBlocks, null);
  }

  private ImmutableDb(
      Path dir,
      SealPolicy sealPolicy,
      boolean readOnly,
      long maximumBlocks,
      SettledContentVerifier contentVerifier) {
    // Pre-size before the first put (see field doc): single-threaded here, store unpublished.
    int openCapacity = initialMapCapacity(estimateOpenEntryCount(dir, readOnly, maximumBlocks));
    this.byHash = new ConcurrentHashMap<>(openCapacity);
    this.byNumber = new ConcurrentHashMap<>(openCapacity);
    this.dir = dir;
    this.sealPolicy = sealPolicy;
    this.readOnly = readOnly;
    this.contentVerifier = contentVerifier;
    if (contentVerifier == null
        && !readOnly
        && UNVERIFIED_OPEN_ANNOUNCED.compareAndSet(false, true)) {
      // Say it out loud once, like ChainDb does for a sidecar recovery with no era-aware validator:
      // a build that forgets to wire the verifier serves settled bytes it cannot bind to their
      // chain identity, which is exactly the S-IMM-CRC hole. Tools and diagnostics open this way on
      // purpose; the node must not.
      LOG.log(
          System.Logger.Level.WARNING,
          "⚠ settled store opened WITHOUT content verification — records are served as found"
              + " (expected for offline tooling and tests; the node wires a verifier)");
    }
    try {
      if (!readOnly) {
        migrateLegacyFileIfPresent(dir);
        Files.createDirectories(dir);
      }
      if (readOnly) {
        boolean indexed = loadIndex(maximumBlocks);
        if (indexed && blockCount == 0) {
          List<Integer> present = listSegmentIds(dir, true, maximumSegmentCount(maximumBlocks));
          if (!present.equals(new ArrayList<>(segments.keySet()))) {
            throw new StorageException(
                "empty immutable metadata is inconsistent with present segment files");
          }
          return; // a valid empty store is identified by its checked sidecar metadata
        }
        if (indexed) {
          clearPartialOpen(); // nonempty diagnostics audit the record bytes, never trust offsets
        }
        openAndScanSegments(maximumBlocks, true);
        if (blockCount == 0) {
          throw new StorageException(
              "read-only ImmutableDb has no valid empty-store metadata or settled records");
        }
      } else {
        if (!loadIndex(maximumBlocks)) {
          openAndScanSegments(maximumBlocks, false);
        }
      }
      durableTip = tip; // every complete record recovered at open is now the durable frontier
    } catch (IOException e) {
      clearPartialOpen();
      throw new StorageException("opening ImmutableDb at " + dir + " failed", e);
    } catch (RuntimeException e) {
      clearPartialOpen();
      throw e;
    }
  }

  /** Append the next block in the chain, fsync'd. */
  public synchronized void append(
      long blockNo, long slotNo, byte[] hash, byte[] header, byte[] body) {
    append(blockNo, slotNo, hash, header, body, true);
  }

  /**
   * Append the next block, fsync'ing only when {@code fsync} is true. The block number must be
   * exactly one more than the current tip's (the first block sets the baseline) — a gap or repeat
   * is a programming error. A batch loader appends with {@code fsync=false} and calls {@link
   * #sync()} once at the end.
   */
  public synchronized void append(
      long blockNo, long slotNo, byte[] hash, byte[] header, byte[] body, boolean fsync) {
    append(blockNo, slotNo, hash, header, body, fsync, true);
  }

  /**
   * Test seam (CN29): append WITHOUT the slot-order rule, so a test can build the corrupt store
   * whose refusal on reopen it asserts. Production code never reaches this.
   */
  synchronized void appendWithoutSlotRuleForTest(
      long blockNo, long slotNo, byte[] hash, byte[] header, byte[] body) {
    append(blockNo, slotNo, hash, header, body, true, false);
  }

  private void append(
      long blockNo,
      long slotNo,
      byte[] hash,
      byte[] header,
      byte[] body,
      boolean fsync,
      boolean enforceSlotRule) {
    requireWritable("append");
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
    if (current != null && enforceSlotRule) {
      // CN29: the slot must strictly advance. The one exception is the Byron (IsEBB, IsNotEBB)
      // transition (ouroboros-consensus ImmutableDB/Impl.hs, CompareTip): an epoch boundary block
      // may be followed by a main block at the same slot, and nothing else may share a slot.
      if (slotNo < current.slotNo()) {
        throw new StorageException(
            "out-of-order append: slot " + slotNo + " is behind the tip's slot " + current.slotNo());
      }
      if (slotNo == current.slotNo()
          && !(eraArm(body) == MAIN_ARM && tipArm(current) == BOUNDARY_ARM)) {
        throw new StorageException(
            "out-of-order append: slot "
                + slotNo
                + " repeats the tip's slot and is not a Byron epoch boundary block followed by a"
                + " main block");
      }
    }
    try {
      // Roll over to a fresh segment when the active one has reached its seal limit. The just-sealed
      // segment stays open for reads; only the tail moves.
      if (sealPolicy.shouldSeal(active.byteLen(), active.firstSlot(), slotNo)) {
        // Force the segment being sealed BEFORE the new one is published. createSegmentDurably makes
        // the new file's directory entry durable; reopen scans every segment but the highest with
        // scanComplete, which throws on a torn tail. A crash between the directory fsync and a later
        // force of the old segment would leave it a torn non-tail and the store unopenable. This runs
        // for a deferred (fsync=false) append too — that is the production settlement path; the cost
        // is one fsync per seal (512 MiB of chain by default), not per block.
        if (active.sync()) {
          fsyncs.incrementAndGet();
        }
        active = createSegmentDurably(active.id() + 1);
      }
      if (fsync) {
        // OLDER SEGMENTS FIRST (S-IMM-FORCEORDER). A forced append can follow deferred appends in a
        // segment that was just sealed, and those must be on disk BEFORE the new record, not after:
        // forcing the new segment first leaves a window in which a crash makes the newest record
        // durable while a predecessor is not — a hole in the middle of the very prefix `durableTip`
        // is about to declare whole, which recovery then meets as a discontinuity. `segments` is a
        // NavigableMap keyed by segment id, so this iterates in chain order; the active (tail)
        // segment is excluded because the append below forces it, and that force must come last.
        for (Segment segment : segments.values()) {
          if (segment != active && segment.sync()) {
            fsyncs.incrementAndGet();
          }
        }
      }
      indexLocated(active.id(), active.append(blockNo, slotNo, hash, header, body, fsync));
      if (fsync) {
        fsyncs.incrementAndGet();
        durableTip = tip;
      }
    } catch (RuntimeException failure) {
      latchDurabilityFailure();
      throw failure;
    }
  }

  /** Force buffered appends to disk — call after a batch of {@code append(..., false)}. */
  public synchronized void sync() {
    requireWritable("sync");
    syncSegments();
  }

  private void syncSegments() {
    try {
      for (Segment segment : segments.values()) {
        if (segment.sync()) {
          fsyncs.incrementAndGet();
        }
      }
      durableTip = tip;
    } catch (RuntimeException failure) {
      latchDurabilityFailure();
      throw failure;
    }
  }

  private void latchDurabilityFailure() {
    durabilityFailed |= segments.values().stream().anyMatch(Segment::durabilityFailed);
  }

  boolean durabilityFailed() {
    return durabilityFailed;
  }

  /**
   * Count of fsyncs ({@code channel.force}) this store has issued — an observability counter and
   * the test seam pinning the deferred-fsync path (settlement appends fsync=false; fsyncs come from
   * {@link #sync()} / close only).
   */
  public long fsyncCount() {
    return fsyncs.get();
  }

  /**
   * Count of block-body materialisations (a segment disk read) this store has served — the test
   * seam that pins the index-only cursor paths (PERF-6). {@link #blockNo}, and the {@link ChainDb}
   * cursor resolution built on it, answer from the heap index without bumping this; {@link
   * #get}/{@link #atNumber}/{@link #next}/{@link #tip} each read a body and bump it by one.
   */
  public long bodyReadCount() {
    return bodyReads.get();
  }

  /** Look a block up by its header hash, reading its bytes back from disk. */
  public Optional<StoredBlock> get(byte[] hash) {
    return get(new HashKey(hash));
  }

  /** Look a block up by its prebuilt hash key, reading its bytes back from disk. */
  Optional<StoredBlock> get(HashKey key) {
    return read(byHash.get(key));
  }

  /** Whether a block with header hash {@code hash} is indexed in the store (no segment read). */
  public boolean contains(byte[] hash) {
    return hash != null && contains(new HashKey(hash));
  }

  /** Whether a block with the prebuilt hash key {@code key} is indexed (no segment read). */
  boolean contains(HashKey key) {
    return byHash.containsKey(key);
  }

  /**
   * Look up a block's chain position and hash from the heap index alone without reading any segment
   * bytes (Z-BFPREBODY / ROLLSPLIT-3).
   */
  public Optional<ChainExtension.Parent> extensionParent(byte[] hash) {
    if (hash == null) {
      return Optional.empty();
    }
    Entry e = byHash.get(new HashKey(hash));
    return e == null
        ? Optional.empty()
        : Optional.of(new ChainExtension.Parent(e.blockNo(), e.slotNo(), e.hash()));
  }

  /**
   * Look a block header up by its header hash, reading only the header bytes from disk (no body
   * read or content verification).
   */
  public Optional<StoredHeader> getHeader(byte[] hash) {
    return hash == null ? Optional.empty() : getHeader(new HashKey(hash));
  }

  /** Look a block header up by its prebuilt hash key, reading only header bytes from disk. */
  Optional<StoredHeader> getHeader(HashKey key) {
    return readHeader(byHash.get(key));
  }

  /** Look a block number up by header hash without reading block bytes from disk. */
  public OptionalLong blockNo(byte[] hash) {
    return blockNo(new HashKey(hash));
  }

  /** Look a block number up by its prebuilt hash key without reading block bytes from disk. */
  OptionalLong blockNo(HashKey key) {
    Entry e = byHash.get(key);
    return e == null ? OptionalLong.empty() : OptionalLong.of(e.blockNo());
  }

  /**
   * As {@link #blockNo(HashKey)} but unboxed: the entry's block number, or {@code emptyValue} when
   * absent — for hot paths that must not allocate an {@link OptionalLong} per probe.
   */
  long blockNoOrElse(HashKey key, long emptyValue) {
    Entry e = byHash.get(key);
    return e == null ? emptyValue : e.blockNo();
  }

  /**
   * The stored body length of the block with header hash {@code hash}, from the heap index alone —
   * <b>no segment read</b>, so {@link #bodyReadCount()} is untouched (N-BFPRE, the same index-only
   * discipline as {@link #blockNo}).
   *
   * <p>BlockFetch's range preflight needs each body's size to charge a batch against its byte
   * budget. Materialising the body to measure it turned a ~70-byte {@code MsgRequestRange} into
   * thousands of disk reads for a range the responder then refused. The index already carries the
   * length; this hands it over.
   */
  public OptionalLong bodySize(byte[] hash) {
    return bodySize(new HashKey(hash));
  }

  /** The stored body length for the prebuilt hash key {@code key}, from the heap index alone. */
  OptionalLong bodySize(HashKey key) {
    Entry e = byHash.get(key);
    return e == null ? OptionalLong.empty() : OptionalLong.of(e.bodyLen());
  }

  /**
   * The block immediately after {@code afterHash} in the chain, or — when {@code afterHash} is
   * {@code null} (the origin) — the first retained block. Empty if {@code afterHash} is unknown or
   * is the tip.
   */
  public Optional<StoredBlock> next(byte[] afterHash) {
    if (afterHash == null) {
      return tip == null ? Optional.empty() : readFirst(this::read);
    }
    Entry from = byHash.get(new HashKey(afterHash));
    return from == null ? Optional.empty() : read(byNumber.get(from.blockNo() + 1));
  }

  /**
   * The block header immediately after {@code afterHash} in the chain, or — when {@code afterHash}
   * is {@code null} (the origin) — the first retained block header, reading only the header bytes
   * from disk.
   */
  public Optional<StoredHeader> nextHeader(byte[] afterHash) {
    if (afterHash == null) {
      return tip == null ? Optional.empty() : readFirst(this::readHeader);
    }
    Entry from = byHash.get(new HashKey(afterHash));
    return from == null ? Optional.empty() : readHeader(byNumber.get(from.blockNo() + 1));
  }

  /**
   * HC16: read the first retained block, consistently with a concurrent {@link #pruneBelow}. The
   * prune advances {@link #firstNumber} past a segment BEFORE it removes that segment's entries or
   * retires it, so a read that finds the old first block gone always sees the new first number on
   * its re-read, and retries there. A read that finds it gone with the number unchanged is a real
   * answer. The loop ends: the first number only moves forward, once per pruned segment.
   */
  private <T> Optional<T> readFirst(java.util.function.Function<Entry, Optional<T>> reader) {
    while (true) {
      long n = firstNumber;
      Optional<T> found = reader.apply(byNumber.get(n));
      if (found.isPresent() || firstNumber == n) {
        return found;
      }
    }
  }

  /** The latest of {@code candidates} that is on our chain — the best intersection point. */
  public Optional<byte[]> findIntersect(List<byte[]> candidates) {
    Entry best = null;
    for (byte[] candidate : candidates) {
      Entry block = byHash.get(new HashKey(candidate));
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

  /**
   * The block header with the given chain number, if present, reading only header bytes from disk.
   */
  public Optional<StoredHeader> atNumberHeader(long blockNo) {
    return readHeader(byNumber.get(blockNo));
  }

  /**
   * The block's chain position and hash at the given chain number, from the in-memory index alone
   * without reading block bytes from disk.
   */
  public Optional<ChainExtension.Parent> atNumberParent(long blockNo) {
    Entry e = byNumber.get(blockNo);
    return e == null
        ? Optional.empty()
        : Optional.of(new ChainExtension.Parent(e.blockNo(), e.slotNo(), e.hash()));
  }

  /** The most recently appended block, or empty when the store is empty. */
  public Optional<StoredBlock> tip() {
    return read(tip);
  }

  /**
   * The most recently appended block header, or empty when the store is empty, reading only header
   * bytes from disk.
   */
  public Optional<StoredHeader> tipHeader() {
    return readHeader(tip);
  }

  /**
   * The most recently appended block's position and hash from the in-memory tip entry, without
   * reading any segment bytes (IF-BFPRE-3).
   */
  public Optional<ChainExtension.Parent> tipParent() {
    Entry t = tip;
    return t == null
        ? Optional.empty()
        : Optional.of(new ChainExtension.Parent(t.blockNo(), t.slotNo(), t.hash()));
  }

  /**
   * The block number of the current tip, or empty when the store is empty — a cheap, lock-free read
   * of the in-memory tip {@code Entry} that does <em>not</em> touch disk (unlike {@link #tip()},
   * which materialises the block bytes). The {@link ChainDb} async settler reads this on every
   * cross-store lookup to place the live immutable frontier, so it must stay allocation- and
   * I/O-free.
   */
  public OptionalLong tipNumber() {
    Entry t = tip; // volatile read — monotone non-decreasing while open (appends only advance it)
    return t == null ? OptionalLong.empty() : OptionalLong.of(t.blockNo());
  }

  /**
   * The block number of the current tip, or {@link Long#MIN_VALUE} when the store is empty — the
   * same volatile read as {@link #tipNumber()} but without the {@link OptionalLong} box, for the
   * per-lookup frontier checks.
   */
  public long tipNumberOrElse(long emptyValue) {
    Entry t = tip; // volatile read — monotone non-decreasing while open (appends only advance it)
    return t == null ? emptyValue : t.blockNo();
  }

  /** The newest block covered by a completed force, or empty before the first durable append. */
  public Optional<StoredBlock> durableTip() {
    return read(durableTip);
  }

  /**
   * The slot of the newest forced block, or empty before a block becomes durable. This cheap,
   * lock-free, allocation-/I-O-free read is the store's <b>durable settled frontier</b>: the
   * highest slot that survives a non-clean (process-killed) restart, since the {@link ChainDb}
   * volatile fragment (&lt; k, in-memory) is not persisted here. The periodic UTxO-overlay
   * checkpoint bounds itself to this slot so the durable overlay checkpoint is never written ahead
   * of what the chain store can recover — otherwise the checkpoint races ahead of the recovered tip
   * and forces a deep {@code REALIGN_TO_TIP} on every restart (Option C).
   */
  public OptionalLong tipSlot() {
    Entry t = durableTip; // volatile read — only completed force operations advance this frontier
    return t == null ? OptionalLong.empty() : OptionalLong.of(t.slotNo());
  }

  /** Number of blocks stored. */
  public long size() {
    return blockCount;
  }

  /**
   * A consistent {@code [blockCount, tipNumber]} snapshot taken under the monitor, so no in-flight
   * {@link #append} can split the pair (count advanced but tip not, or vice versa). {@code
   * tipNumber} is {@link Long#MIN_VALUE} when empty. {@link ChainDb#size()} needs the frontier and
   * the count from the SAME immutable state to dedup a mid-settle overlap block exactly.
   */
  public synchronized long[] countAndTip() {
    return new long[] {blockCount, tip == null ? Long.MIN_VALUE : tip.blockNo()};
  }

  /**
   * The number of the first (oldest retained) block, or empty when the store is empty. The
   * chain-density trace needs the oldest block number, not just its slot. Same HC16 retry as
   * {@link #firstSlot}.
   */
  public OptionalLong firstNumber() {
    while (true) {
      long n = firstNumber;
      Entry first = byNumber.get(n);
      if (first != null) {
        return OptionalLong.of(n);
      }
      if (firstNumber == n) {
        return OptionalLong.empty();
      }
    }
  }

  /** The slot of the first (oldest retained) block, or empty when the store is empty. */
  public OptionalLong firstSlot() {
    while (true) { // HC16: retry on a first number a concurrent prune moved (see readFirst)
      long n = firstNumber;
      Entry first = byNumber.get(n);
      if (first != null) {
        return OptionalLong.of(first.slotNo());
      }
      if (firstNumber == n) {
        return OptionalLong.empty();
      }
    }
  }

  /**
   * True when the oldest retained block is block 0 — i.e. we hold the settled chain from its very
   * first block, so the origin is a valid intersection to serve from. A snapshot-bootstrapped or
   * front-pruned store starts above block 0 and returns {@code false} (the relay origin-intersect
   * fix, ADR-0020 §4).
   */
  public boolean holdsGenesis() {
    return tip != null && firstNumber == 0;
  }

  /**
   * Prune settled history older than {@code horizonSlot} by unlinking whole segments whose
   * <em>last</em> block is below the horizon, returning the number of blocks removed. Pruning is
   * whole-segment: a segment straddling the horizon is kept intact (retention rounds up to a
   * segment boundary). The active (tail) segment and the segments holding the tip and the newest
   * forced block are never pruned, so the tip, the durable block and the rollback window are always
   * retained.
   */
  public synchronized long pruneBelow(long horizonSlot) {
    requireWritable("prune");
    // S-PRUNE: finish any unlink an earlier prune could not complete before dropping anything
    // younger. The open requires consecutive segment ids, so unlinking seg N+1 while seg N's file
    // is still on disk would leave a layout the next start refuses. While the retry fails, prune
    // nothing: the store stays usable and the files on disk stay a contiguous run.
    unlinkLingering();
    long removed = 0;
    // The segment holding the newest block is never pruned, nor is anything younger (a hole in the
    // ids would be refused by the next open). The tip is not always in the active segment: a seal
    // whose record was never written leaves an empty tail.
    // Likewise the segment holding the newest FORCED block: a seal inside an unforced batch moves
    // the tail past it, and unlinking it would leave nothing durable if the batch is then lost.
    int protectedFrom = tip == null ? Integer.MAX_VALUE : tip.segmentId();
    Entry forced = durableTip;
    if (forced != null) {
      protectedFrom = Math.min(protectedFrom, forced.segmentId());
    }
    for (Segment seg : List.copyOf(segments.values())) { // ascending id (oldest first)
      if (seg.id() >= protectedFrom) {
        break;
      }
      if (seg == active || seg.isEmpty() || seg.lastSlot() >= horizonSlot) {
        continue; // never the tail; keep empty, straddling, or above-horizon segments whole
      }
      // HC16: publish the new first block BEFORE the unhook removes this segment's entries, so a
      // lock-free origin read (next/nextHeader/firstSlot/holdsGenesis) never finds the first
      // number pointing at a removed block. A younger non-empty segment always exists: the
      // segment holding the tip is protected above.
      advanceFirstNumberPast(seg);
      removed += unhookSegment(seg);
      unlinkLingering(); // oldest first, so a failure here stops the loop before a younger one
    }
    return removed;
  }

  /**
   * Flush the tail, persist the sidecar and close every segment. {@code synchronized} so it cannot
   * interleave with an in-flight {@link #append}/{@link #sync}/{@link #pruneBelow} (LOWLVL-7):
   * those mutate the same segments + indices under this monitor, so a concurrent close could
   * otherwise write a half-updated {@code index} sidecar or close a channel mid-{@code
   * Segment.append}. Safe to hold the monitor here — {@code sync}/{@code writeIndex}/{@code
   * Segment.close} never re-enter it — so there is no self-deadlock.
   */
  @Override
  public synchronized void close() {
    closed = true; // HC51: reads from here on fail as closed, not absent
    RuntimeException failure = null;
    try {
      if (!readOnly) {
        syncSegments();
        writeIndex(); // persist the segment-aware index so the next open skips the scan
      }
    } catch (IOException e) {
      failure = new StorageException("closing ImmutableDb at " + dir + " failed", e);
    } catch (RuntimeException e) {
      // S-IMM-FSYNCERR: an unrecoverable segment fsync failure arrives here out of sync(). The
      // index sidecar is a CLAIM that every indexed record is on disk at the recorded offsets, so
      // it must not be published for a store whose durability has failed — the next open then
      // rebuilds from what the segments actually contain. The descriptors are still released
      // below, and the failure still reaches the caller.
      failure = e;
    }
    for (Segment seg : segments.values()) {
      try {
        seg.retire();
        if (awaitInflightDrained(seg)) {
          seg.close();
        }
      } catch (RuntimeException e) {
        if (failure == null) {
          failure = e;
        } else {
          failure.addSuppressed(e);
        }
      }
    }
    if (failure != null) {
      throw failure;
    }
  }

  /**
   * Test seam (LOWLVL-12): the open segment with this id, or {@code null} — lets a test pin a
   * to-be-pruned segment's in-flight count (a wedged reader) and assert that {@link #pruneBelow}'s
   * unhook drain is bounded rather than an unbounded monitor-held spin. Never used in production.
   */
  Segment segmentForTest(int id) {
    return segments.get(id);
  }

  /** Number of existing segment files fully scanned during this open. */
  long recoveryScanCountForTest() {
    return recoveryScans;
  }

  /** Number of segment records parsed while rebuilding this open's heap index. */
  long recoveryRecordInspectionCountForTest() {
    return recoveryRecordInspections;
  }

  /** Number of sidecar entries checked against a sequential segment identity cursor. */
  long sidecarRecordIdentityInspectionCountForTest() {
    return sidecarRecordIdentityInspections;
  }

  /**
   * Test seam (BEAN-AR-20260818-20 / AR2-08): how many retained segments currently hold an open
   * file descriptor. This is the quantity the EMFILE cliff is measured in — {@code CHANNEL_OPENS}
   * counts opens over time, which cannot distinguish "one descriptor per retained segment, held for
   * the store's lifetime" from "one descriptor opened, used and released per segment". Never used
   * in production.
   */
  synchronized long heldSegmentDescriptorCountForTest() {
    long held = 0;
    for (Segment seg : segments.values()) {
      if (seg.hasOpenChannel()) {
        held++;
      }
    }
    return held;
  }

  // ---- internals --------------------------------------------------------------------------------

  private void requireWritable(String operation) {
    if (closed) {
      throw new StorageException("ImmutableDb is closed; cannot " + operation);
    }
    if (durabilityFailed) {
      throw new StorageException("ImmutableDb has an unrecoverable fsync failure; cannot " + operation);
    }
    if (readOnly) {
      throw new IllegalStateException("read-only ImmutableDb cannot " + operation);
    }
  }

  /**
   * Materialise an index entry into a {@link StoredBlock} by reading its bytes from its segment,
   * and — when a {@link SettledContentVerifier} is wired — bind those bytes to the identity the
   * index names them by before they leave the store (S-IMM-CRC).
   *
   * <p><b>Verify on FIRST read, not on every read — and why.</b> Measured on an M-series laptop
   * (200 synthetic Conway blocks per size, 20 warm-up passes, 20 timed passes, page-cache warm;
   * {@code TmpSettledVerifyCostMeasurement}, µs per block):
   *
   * <pre>
   *   block bytes     read   + full content verification
   *         963 B    2.36 µs            23.5 µs
   *       2 997 B    2.03 µs            23.4 µs
   *      22 435 B    3.88 µs            98.0 µs
   *     131 383 B   19.39 µs           614.1 µs
   * </pre>
   *
   * Verification is 10–30× the read it guards, and grows with the block at roughly 4–5 µs/KiB (CBOR
   * structural decode + the per-segment Blake2b). On the <b>restart replay</b> that is fine — ~7 s
   * over 285 000 small blocks against a fold that already takes minutes, and that path is exactly
   * the one where rotted bytes enter the live UTxO. On the <b>serve</b> path it is not: {@code
   * BlockFetchServer}'s range preflight materialises up to 4096 bodies / 8 MiB before it decides
   * anything, and then re-reads every block it streams, so a single unauthenticated ~70-byte {@code
   * MsgRequestRange} would buy ~35 ms of hashing (N-BFPRE ×25) and every served block would be
   * verified twice.
   *
   * <p>So the check is latched per index entry: a block is verified the first time its bytes are
   * materialised and skipped thereafter. The worst case an attacker can drive is one verification
   * per retained block per process — the cost of reading the chain once — while the replay, which
   * reads each block once anyway, is fully covered. What the latch gives up is decay that happens
   * <em>after</em> a block was first read in this process; in practice a re-read is served from the
   * same page-cache pages as the first, so re-hashing would not observe that flip either. A refusal
   * is never latched: a block that fails stays failing on every read.
   *
   * <p>A refusal is a hard {@link StorageException}, not an empty {@link Optional}: an empty would
   * read as "that block is not here", which for a settled block is itself a lie — the relay would
   * serve a chain with a hole and the restart replay would silently stop short. The store fails
   * closed and names the block so an operator can re-sync it.
   */
  private Optional<StoredBlock> read(Entry e) {
    requireOpenForRead();
    if (e == null) {
      return Optional.empty();
    }
    Segment seg = segments.get(e.segmentId());
    if (seg == null) {
      return Optional.empty(); // the owning segment was pruned concurrently
    }
    bodyReads.incrementAndGet(); // observability (PERF-6): an actual body materialisation from disk
    Segment.HeaderBody hb = seg.read(e.headerOffset(), e.headerLen(), e.bodyOffset(), e.bodyLen());
    if (hb == null) {
      requireOpenForRead(); // HC51: retired by close(), not by a prune — not an absent block
      return Optional.empty(); // segment retired mid-read (being pruned) — treat as absent
    }
    // Borrow the freshly-read header/body (Segment allocates them per read; nothing else holds
    // them — PERF-4/5). But CLONE the hash: e.hash() is the long-lived heap index Entry's array, so
    // handing it out raw would alias every returned block to the index — the one non-owned array on
    // this path. The 32-byte clone is negligible against the eliminated header+body copies.
    StoredBlock block =
        new StoredBlock(e.blockNo(), e.slotNo(), e.hash().clone(), hb.header(), hb.body());
    verifyContent(e, block);
    return Optional.of(block);
  }

  /** HC51: a block read on a closed store is a closed-store failure, never an absent block. */
  private void requireOpenForRead() {
    if (closed) {
      throw new StorageException("ImmutableDb at " + dir + " is closed; refusing a block read");
    }
  }

  /**
   * Materialise an index entry into a {@link StoredHeader} by reading only its header bytes from
   * its segment, without reading or verifying the block body or incrementing {@link #bodyReads}
   * (Z-BFPREBODY).
   */
  private Optional<StoredHeader> readHeader(Entry e) {
    requireOpenForRead();
    if (e == null) {
      return Optional.empty();
    }
    Segment seg = segments.get(e.segmentId());
    if (seg == null) {
      return Optional.empty(); // the owning segment was pruned concurrently
    }
    byte[] header = seg.readHeader(e.headerOffset(), e.headerLen());
    if (header == null) {
      requireOpenForRead(); // HC51: retired by close(), not by a prune — not an absent block
      return Optional.empty(); // segment retired mid-read (being pruned) — treat as absent
    }
    // CLONE the hash (as in read): e.hash() is the index entry's long-lived array.
    StoredHeader stored = new StoredHeader(e.blockNo(), e.slotNo(), e.hash().clone(), header);
    verifyHeaderContent(e, stored);
    return Optional.of(stored);
  }

  /**
   * Bind a freshly materialised header to the identity its index entry names it by, once — the
   * header-door sibling of {@link #verifyContent}. Only success latches: a refusal is re-derived
   * (and re-thrown) on every subsequent header read of that entry.
   */
  private void verifyHeaderContent(Entry e, StoredHeader header) {
    SettledContentVerifier verifier = contentVerifier;
    if (verifier == null || e.verified || e.headerVerified) {
      return;
    }
    synchronized (e) {
      if (e.verified || e.headerVerified) {
        return;
      }
      boolean ok;
      try {
        ok = verifier.verifyHeader(header);
      } catch (RuntimeException corrupt) {
        throw refusal(header.blockNo(), header.slotNo(), header.hash(), corrupt);
      }
      if (!ok) {
        throw refusal(header.blockNo(), header.slotNo(), header.hash(), null);
      }
      e.headerVerified = true;
    }
  }

  /**
   * Bind a freshly materialised block to the identity its index entry names it by, once. A verifier
   * that throws is itself a refusal — a decoder that blew up on the stored bytes is evidence
   * against them, never a reason to serve them. Only success latches: a refusal is re-derived (and
   * re-thrown) on every subsequent read of that entry.
   */
  private void verifyContent(Entry e, StoredBlock block) {
    SettledContentVerifier verifier = contentVerifier;
    if (verifier == null || e.verified) {
      return;
    }
    synchronized (e) {
      if (e.verified) {
        return;
      }
      boolean ok;
      try {
        ok = verifier.verify(block);
      } catch (RuntimeException corrupt) {
        throw refusal(block, corrupt);
      }
      if (!ok) {
        throw refusal(block, null);
      }
      e.verified = true;
    }
  }

  /**
   * The refusal names the block (number, hash, slot), why it was refused, and the remedy (WS77,
   * WS75-REVIEW F6). Two causes look alike here: bytes that no longer match the identity they are
   * indexed under (media decay, a torn write), and a block an earlier build stored that this
   * build's decoder refuses; the reason tells them apart. Either way the store cannot serve the
   * block, and the remedy is the same.
   */
  private StorageException refusal(StoredBlock block, RuntimeException cause) {
    return refusal(block.blockNo(), block.slotNo(), block.hash(), cause);
  }

  private StorageException refusal(long blockNo, long slotNo, byte[] hash, RuntimeException cause) {
    String message =
        "settled content verification failed for block "
            + blockNo
            + " (hash "
            + HexFormat.of().formatHex(hash)
            + ") at slot "
            + slotNo
            + " in "
            + dir
            + ": "
            + (cause == null
                ? "the stored bytes do not match the identity they are indexed under"
                : reasonOf(cause))
            + " — this build cannot serve the block; re-sync this store from the network or a"
            + " trusted snapshot";
    return cause == null ? new StorageException(message) : new StorageException(message, cause);
  }

  /** {@code Type: message} of {@code failure} and of each cause below it, innermost last. */
  static String reasonOf(Throwable failure) {
    StringBuilder reason = new StringBuilder();
    Throwable t = failure;
    for (int depth = 0; t != null && depth < 8; depth++, t = t.getCause()) {
      if (depth > 0) {
        reason.append(" <- ");
      }
      reason.append(t.getClass().getSimpleName()).append(": ").append(t.getMessage());
    }
    return reason.toString();
  }

  /** Publish a located record into both indices and advance the tip. */
  private void indexLocated(int segmentId, Segment.Located loc) {
    Entry entry =
        new Entry(
            loc.blockNo(),
            loc.slotNo(),
            loc.hash(),
            segmentId,
            loc.headerOffset(),
            loc.headerLen(),
            loc.bodyOffset(),
            loc.bodyLen());
    HashKey hashKey = new HashKey(entry.hash());
    if (readOnly) {
      // Single put per map instead of containsKey-then-put: a duplicate fails the open and the
      // constructor clears the partial load, so the maps are unobservable afterwards — the extra
      // probe only doubled per-entry hashing on a 13.5M-entry scan.
      if (byHash.put(hashKey, entry) != null) {
        throw new IllegalArgumentException(
            "duplicate immutable block hash at block " + entry.blockNo());
      }
      if (byNumber.put(entry.blockNo(), entry) != null) {
        throw new IllegalArgumentException("duplicate immutable block number " + entry.blockNo());
      }
      if (tip == null) {
        firstNumber = entry.blockNo();
      }
      blockCount++;
      tip = entry;
      return;
    }
    if (tip == null) {
      firstNumber = entry.blockNo();
    }
    // Writable stores historically count distinct hashes while retaining every block-number entry:
    // a repeated hash resolves to its latest use and still advances the physical-chain tip. Keep
    // that compatibility for appends and scan fallback; bounded read-only diagnostics above remain
    // strict and fail closed on either duplicate dimension.
    if (byHash.put(hashKey, entry) == null) {
      blockCount++;
    }
    byNumber.put(entry.blockNo(), entry);
    tip = entry;
  }

  // Upper bound on the inflight-drain spin in unhookSegment. A retired segment's reads are
  // lock-free
  // and finish in microseconds, so this is normally reached in a handful of iterations; the cap
  // only
  // engages when a read is wedged (e.g. a sick disk). Sized generously (~16.7M PAUSE hints, order
  // 100 ms) so a merely-slow healthy read still drains before we give up, while a truly stuck one
  // is
  // bounded rather than pinning the store monitor forever (LOWLVL-12).
  private static final int MAX_DRAIN_SPINS = 1 << 24;

  /**
   * Segments already unhooked from the store whose file is not yet unlinked, oldest first. Empty
   * except after a close or unlink failed; {@link #pruneBelow} retries them before it drops anything
   * younger (S-PRUNE). Guarded by {@code this}.
   */
  private final java.util.ArrayDeque<Segment> lingering = new java.util.ArrayDeque<>();

  /**
   * Unhook one segment: remove its blocks from the indices and the segment from the store, retire
   * it, commit removal accounting and queue its file for {@link #unlinkLingering}, then wait
   * (bounded) for its in-flight reads and close it if they drained. Returns the blocks removed.
   *
   * <p><b>The file is unlinked whether or not the reads drained</b> (S-PRUNE). A read wedged past
   * the drain bound keeps its open descriptor, and on POSIX that descriptor stays valid after the
   * name is gone, so the read still completes. Leaving the FILE behind instead — the LOWLVL-12
   * fallback — produced a hole in the segment ids as soon as the younger segments of the same prune
   * were unlinked, and the next open refused the store. Only the descriptor now leaks, until
   * process exit, and only for a wedged read.
   */
  private long unhookSegment(Segment seg) {
    Entry forced = durableTip;
    if (forced != null && forced.segmentId() == seg.id()) {
      durableTip = null;
    }
    long count = 0;
    for (long b = seg.firstBlock(); b <= seg.lastBlock(); b++) {
      Entry e = byNumber.remove(b);
      if (e != null) {
        byHash.remove(new HashKey(e.hash()), e);
        count++;
      }
    }
    segments.remove(seg.id());
    seg.retire();
    // Removal is already visible. Commit its accounting and unlink fence before close can fail.
    blockCount -= count;
    recomputeFirstNumber();
    lingering.addLast(seg);
    if (awaitInflightDrained(seg)) {
      seg.close(); // reads drained — release the fd before the unlink frees the disk space
    }
    // else: a read is wedged past the drain bound (a sick disk). Keep its descriptor open rather
    // than close the channel under an in-flight read, or spin forever here under the store monitor
    // and freeze every append (LOWLVL-12). The segment is already unhooked, so the store stays
    // consistent; the unlink below still removes the file.
    return count;
  }

  /**
   * Unlink every queued segment file, oldest first, making each unlink durable before the next.
   * Throws on the first failure and leaves that segment (and every younger one) queued.
   *
   * <p>The directory fsync after each unlink keeps the on-disk order of the unlinks equal to their
   * issue order, so a crash mid-prune leaves a suffix of the segments — never a hole.
   */
  private void unlinkLingering() {
    while (!lingering.isEmpty()) {
      Segment seg = lingering.peekFirst();
      RollbackUtxoStoreSupport.fault(RollbackUtxoStoreSupport.FaultPoint.IMMUTABLE_SEGMENT_UNLINK);
      seg.delete();
      forceDirectory(dir);
      lingering.removeFirst();
    }
  }

  /**
   * Wait, bounded, for a retired segment's in-flight reads to drain, returning whether they did.
   * {@link #unhookSegment} runs under the store monitor ({@link #pruneBelow} is {@code
   * synchronized}), so an unbounded spin would let one read stalled on a sick disk pin the monitor
   * forever and freeze every {@link #append} (LOWLVL-12). Bounded like {@link LsmUtxoStore}'s
   * run-close drain ({@code closeQuietly}): past {@link #MAX_DRAIN_SPINS} the caller leaves the
   * mapping rather than freeze the store.
   */
  private static boolean awaitInflightDrained(Segment seg) {
    for (int spins = 0; spins < MAX_DRAIN_SPINS; spins++) {
      if (seg.inflight() == 0) {
        return true; // drained — safe to close and unlink
      }
      Thread.onSpinWait(); // brief: reads are fast and no new ones can start once retired
    }
    return false; // a read is wedged; leave the mapping rather than spin forever under the monitor
  }

  /** HC16: set {@code firstNumber} to the first block of the oldest non-empty segment after seg. */
  private void advanceFirstNumberPast(Segment seg) {
    for (Segment younger : segments.tailMap(seg.id(), false).values()) { // ascending id
      if (!younger.isEmpty()) {
        firstNumber = younger.firstBlock();
        return;
      }
    }
  }

  /**
   * After pruning, advance {@code firstNumber} to the first block of the lowest retained segment.
   */
  private void recomputeFirstNumber() {
    for (Segment seg : segments.values()) { // ascending id
      if (!seg.isEmpty()) {
        firstNumber = seg.firstBlock();
        return;
      }
    }
  }

  /**
   * CN68: a record's header must name the preceding record's hash as its parent. Refuses the open
   * rather than truncating — settled data is never shortened automatically (see CN69).
   */
  private void requireHeaderLinksToPrevious(
      Segment seg, Segment.Located loc, Segment.Located previous) {
    byte[] parent;
    try {
      parent = contentVerifier.parentHashOf(seg.readHeader(loc.headerOffset(), loc.headerLen()));
    } catch (RuntimeException undecodable) {
      throw new StorageException(
          "settled record "
              + loc.blockNo()
              + " has a header that cannot be decoded for the chain-linkage check: "
              + reasonOf(undecodable),
          undecodable);
    }
    if (parent != null && !java.util.Arrays.equals(parent, previous.hash())) {
      throw new StorageException(
          "settled chain linkage broken: record "
              + loc.blockNo()
              + " (slot "
              + loc.slotNo()
              + ") names a parent other than record "
              + previous.blockNo()
              + "'s hash; refusing to open and leaving the store untouched. Operator action:"
              + " restore the affected segment from a backup or another node, or move it and every"
              + " later segment out of the store directory and restart to re-sync.");
    }
  }

  /** cardanoBlock arm of a Byron epoch boundary block in a stored {@code [arm, block]} body. */
  private static final int BOUNDARY_ARM = 0;

  /** cardanoBlock arm of a Byron main block in a stored {@code [arm, block]} body. */
  private static final int MAIN_ARM = 1;

  /**
   * The era arm of a stored body ({@code 0x82 <arm>}), or -1 when the bytes are not an era-tagged
   * block — such a body can never take part in the one admitted same-slot pair.
   */
  private static int eraArm(byte[] body) {
    return body != null && body.length >= 2 && body[0] == (byte) 0x82 && body[1] >= 0 && body[1] <= 8
        ? body[1]
        : -1;
  }

  /** Arm of the current tip's stored body, read back from its segment. */
  private int tipArm(Entry entry) {
    return armOfBody(entry.segmentId(), entry.bodyOffset(), entry.bodyLen());
  }

  /** Arm of the body at the given location, or -1 when it cannot be read as an era-tagged block. */
  private int armOfBody(int segmentId, long bodyOffset, int bodyLen) {
    Segment seg = segments.get(segmentId);
    if (seg == null || bodyLen < 2) {
      return -1;
    }
    byte[] prefix = seg.readBodyPrefix(bodyOffset, 2);
    return prefix == null ? -1 : eraArm(prefix);
  }

  /** Arm of a just-scanned record; hands the descriptor back again unless {@code keepOpen}. */
  private int armAt(Segment seg, Segment.Located loc, boolean keepOpen) {
    int arm = loc.bodyLen() < 2 ? -1 : eraArm(seg.readBodyPrefix(loc.bodyOffset(), 2));
    if (!keepOpen) {
      seg.releaseChannel();
    }
    return arm;
  }

  /** Scan every present segment (ascending id) to rebuild the indices; open the tail as active. */
  private void openAndScanSegments(long maxBlocks) throws IOException {
    openAndScanSegments(maxBlocks, false);
  }

  private void openAndScanSegments(long maxBlocks, boolean strict) throws IOException {
    List<Integer> ids = listSegmentIds(dir, readOnly, maximumSegmentCount(maxBlocks));
    if (ids.isEmpty()) {
      if (!readOnly) {
        active = createSegmentDurably(0);
      }
      return;
    }
    long attemptedRecords = 0;
    Long previousBlock = null;
    Long previousSlot = null;
    boolean previousSlotWasRepeat = false;
    Segment previousSeg = null;
    Segment.Located previousLoc = null;
    Integer previousSegment = null;
    int highestSegment = ids.get(ids.size() - 1);
    for (int id : ids) {
      if (previousSegment != null && id != previousSegment + 1) {
        throw new StorageException(
            "discontinuous immutable segment ids: " + previousSegment + " then " + id);
      }
      previousSegment = id;
      Segment seg = openSegment(id);
      recoveryScans++;
      long remaining = maxBlocks - attemptedRecords;
      List<Segment.Located> located;
      try {
        located =
            strict
                ? seg.scanStrict(remaining)
                : id == highestSegment
                    ? seg.scanRecovering(remaining, committedExtents.getOrDefault(id, 0L))
                    : seg.scanComplete(remaining);
      } catch (StorageException corrupt) {
        if (id == highestSegment) {
          throw corrupt;
        }
        // CN69: a sealed segment was complete when it was sealed, so a framing error here is
        // on-disk corruption, not a torn append. Upstream truncates to the last valid prefix; bean
        // never deletes or shortens settled data on its own (S-IMM-ENOSPC), so it refuses the open
        // with the segment and the operator action named, leaving every byte in place.
        throw new StorageException(
            "sealed settled segment "
                + id
                + " is corrupt ("
                + corrupt.getMessage()
                + "); refusing to open and leaving the store untouched. Operator action: restore"
                + " this segment file (seg "
                + id
                + ") from a backup or another node, or move it and every later segment out of the"
                + " store directory and restart so the node re-syncs from the last intact block.",
            corrupt);
      }
      recoveryRecordInspections += located.size();
      for (Segment.Located loc : located) {
        if (loc.blockNo() < 0 || loc.slotNo() < 0) {
          throw new StorageException(
              "negative immutable record identity: block="
                  + loc.blockNo()
                  + " slot="
                  + loc.slotNo());
        }
        if (previousBlock != null) {
          // A settled record is numbered by its dense storage position (ChainStore.nextBlockNo),
          // not by the chain's block number, so positions are exactly contiguous — a Byron EBB
          // occupies its own position like any other block. Reject a repeat here, in scan order,
          // rather than leaving it to the duplicate-identity guard in indexLocated: the invariant
          // belongs to the scan, and the slot rule below is only safe while it holds.
          // previousBlock == Long.MAX_VALUE is the overflow guard — there is no position after it,
          // and previousBlock + 1 would wrap to Long.MIN_VALUE and admit a bogus successor.
          if (loc.blockNo() == previousBlock) {
            throw new IllegalArgumentException("duplicate immutable block number " + loc.blockNo());
          }
          if (previousBlock == Long.MAX_VALUE || loc.blockNo() != previousBlock + 1) {
            throw new StorageException(
                "discontinuous immutable block numbers: "
                    + previousBlock
                    + " then "
                    + loc.blockNo());
          }
        }
        boolean slotRepeats = previousSlot != null && loc.slotNo() == previousSlot;
        if (previousSlot != null && loc.slotNo() < previousSlot) {
          throw new StorageException(
              "decreasing immutable slots: " + previousSlot + " then " + loc.slotNo());
        }
        // Two adjacent records may share a slot, and only two: a Byron EBB shares its slot with its
        // successor (ouroboros-consensus Byron/Ledger/HeaderValidation.hs, minimumNextSlotNo — the
        // (IsEBB, IsNotEBB) transition alone reuses the slot; every other transition, including the
        // one out of that successor, demands succ s). A longer run is corruption that contiguous
        // positions would otherwise hide from every other check.
        if (slotRepeats && previousSlotWasRepeat) {
          throw new StorageException(
              "repeated immutable slot beyond an epoch boundary pair: " + loc.slotNo());
        }
        if (previousLoc != null && contentVerifier != null && contentVerifier.linksHeaders()) {
          requireHeaderLinksToPrevious(seg, loc, previousLoc);
        }
        if (slotRepeats) {
          // CN29: the single admitted repeat is the Byron EBB then its successor main block. The
          // store keeps era-tagged bodies ([arm, block]); arm 0 is the boundary, arm 1 a main block.
          int previousArm = armAt(previousSeg, previousLoc, id == highestSegment);
          int arm = armAt(seg, loc, true);
          if (!(previousArm == BOUNDARY_ARM && arm == MAIN_ARM)) {
            throw new StorageException(
                "repeated immutable slot outside a Byron epoch boundary block followed by a main"
                    + " block: "
                    + loc.slotNo());
          }
        }
        previousSlotWasRepeat = slotRepeats;
        attemptedRecords++;
        indexLocated(id, loc);
        previousBlock = loc.blockNo();
        previousSlot = loc.slotNo();
        previousSeg = seg;
        previousLoc = loc;
      }
      if (id != highestSegment) {
        // AR2-08: the scan needed this sealed segment's descriptor and is now done with it. Nothing
        // else touches it until someone reads a block out of it, so hand it back rather than hold
        // one descriptor per retained segment for the store's lifetime — the EMFILE cliff. The tail
        // keeps its descriptor: it becomes `active`, the append target. Safe here with no inflight
        // check needed beyond releaseChannel's own — we are inside the constructor, so the store is
        // not yet published and no reader exists.
        seg.releaseChannel();
      }
    }
    active = segments.get(ids.get(ids.size() - 1)); // highest id is the tail
    // S-IMM-ENOSPC: only NOW, past every identity and continuity check above, is the torn-tail heal
    // allowed to run — it shortens the file irreversibly, and a store this open is about to reject
    // must be handed back to the operator with every byte it had. Only the tail can carry one: a
    // sealed segment is scanned with requireCompleteTail, which throws instead of recording a heal.
    active.healTornTail();
  }

  /**
   * Create segment {@code id} and make the <em>directory entry</em> that names it durable before
   * anything is written into it (S-IMM-DIRSYNC).
   *
   * <p>{@code channel.force} on the segment makes its <em>contents</em> durable; it says nothing
   * about the link that lets the file be found again. A crash after {@link #sync()} returned but
   * before the new file's directory entry reached the platter therefore loses the entire segment —
   * up to a full seal limit of settled blocks — while {@code durableTip} had already published them
   * as durable. Reopen then succeeds with a silently regressed tip, and the UTxO-overlay checkpoint
   * that was clamped to that tip sits above the store: a pointer-only {@code REALIGN_TO_TIP} with
   * no value undo. Every sibling store in the module already takes this barrier after a create or
   * an unlink ({@code UtxoRun}, {@code LsmUtxoStore}, {@code VolatileFragmentStore}, {@code
   * EbTxStore}); the settled store took it only for the index-sidecar rename.
   *
   * <p>{@link Segment#scan()} is what materialises the file — the descriptor is opened lazily (-20)
   * — so the barrier belongs after it and before the caller's first {@code append}. Cost is one
   * directory fsync per seal (512 MiB of chain by default), not per block.
   */
  private Segment createSegmentDurably(int id) {
    Segment segment = openSegment(id);
    segment.scan(); // opens the descriptor with CREATE, so the file exists from here
    forceDirectory(dir);
    RollbackUtxoStoreSupport.fault(
        RollbackUtxoStoreSupport.FaultPoint.IMMUTABLE_SEGMENT_DIRECTORY_FSYNC);
    return segment;
  }

  private Segment openSegment(int id) {
    Segment seg = new Segment(id, dir.resolve(segName(id)), readOnly);
    segments.put(id, seg);
    return seg;
  }

  private static String segName(int id) {
    if (id < 0 || id > MAX_SEGMENT_ID) {
      throw new IllegalArgumentException(
          "immutable segment id must be in [0," + MAX_SEGMENT_ID + "]");
    }
    return SEG_PREFIX + String.format(Locale.ROOT, "%08d", id) + SEG_SUFFIX;
  }

  private static List<Integer> listSegmentIds(Path dir, boolean noFollow, long maximumSegments)
      throws IOException {
    if (!Files.isDirectory(
        dir, noFollow ? new LinkOption[] {LinkOption.NOFOLLOW_LINKS} : new LinkOption[0])) {
      return List.of();
    }
    List<Integer> ids = new ArrayList<>();
    Set<Integer> uniqueIds = new HashSet<>();
    try (DirectoryStream<Path> stream =
        Files.newDirectoryStream(dir, SEG_PREFIX + "*" + SEG_SUFFIX)) {
      for (Path p : stream) {
        if (noFollow && !Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
          throw new IllegalArgumentException(
              "immutable segment is not a regular non-symbolic-link file: " + p.getFileName());
        }
        String name = p.getFileName().toString();
        String digits = name.substring(SEG_PREFIX.length(), name.length() - SEG_SUFFIX.length());
        if (digits.length() != 8 || !digits.chars().allMatch(Character::isDigit)) {
          throw new IllegalArgumentException(
              "noncanonical immutable segment filename: " + p.getFileName());
        }
        try {
          int id = Integer.parseInt(digits);
          if (!name.equals(segName(id))) {
            throw new IllegalArgumentException(
                "noncanonical immutable segment filename: " + p.getFileName());
          }
          if (!uniqueIds.add(id)) {
            throw new IllegalArgumentException("duplicate immutable segment id " + id);
          }
          if (ids.size() >= maximumSegments) {
            throw new IllegalArgumentException("immutable store exceeds its bounded segment count");
          }
          ids.add(id);
        } catch (NumberFormatException ignored) {
          throw new IllegalArgumentException(
              "noncanonical immutable segment filename: " + p.getFileName());
        }
      }
    }
    Collections.sort(ids);
    return ids;
  }

  private static long maximumSegmentCount(long maxBlocks) {
    long boundedByBlocks = maxBlocks == Long.MAX_VALUE ? Long.MAX_VALUE : maxBlocks + 1;
    return Math.min((long) MAX_SEGMENT_ID + 1, boundedByBlocks);
  }

  /**
   * The {@code ConcurrentHashMap} initial capacity for an open expecting {@code expectedEntries}
   * records. {@code ConcurrentHashMap(int)} already budgets for its 0.75 load factor, so the
   * expected count passes through — only floored (an empty store still opens cheaply) and clamped
   * to the map's maximum table size. Deterministic pure function, pinned by unit test.
   */
  static int initialMapCapacity(long expectedEntries) {
    if (expectedEntries <= 16) {
      return 16;
    }
    return (int) Math.min(expectedEntries, 1 << 30);
  }

  /**
   * Bytes assumed per settled record when no exact count is available. A mainnet record (Byron
   * header + small body with framing) averages around a kilobyte; underestimating only costs the
   * last one or two resizes, while overestimating pins an oversized table for the store's
   * lifetime — so the divisor errs towards a slight underestimate.
   */
  private static final long ESTIMATED_BYTES_PER_RECORD = 1024;

  /**
   * Hard cap for the segment-bytes fallback below: 1M entries (~8 MiB per map, 16 MiB total), so a
   * missing sidecar (crash/OOM/torn sidecar/{@code INDEX_VERSION} bump) can never pin gigabytes on
   * a mainnet store — where 1024 bytes/record overestimates post-Byron blocks ~10-15x — while
   * still saving the first 15 resizes. The exact sidecar count is NOT capped here (only by {@code
   * maxBlocks} and the map's table size): it is bounded by the store itself.
   */
  static final long FALLBACK_MAX_ENTRIES = 1 << 20;

  /**
   * How many index entries the open is about to populate, so the maps can be sized once before the
   * first put. Prefers the exact count: the index sidecar's per-segment record counts (cheap to
   * read — header plus a few dozen bytes per segment — and exact for sealed segments even when
   * the sidecar is otherwise stale; a grown tail only underestimates slightly). Without a readable
   * sidecar, falls back to total segment bytes divided by {@link #ESTIMATED_BYTES_PER_RECORD},
   * hard-capped at {@link #FALLBACK_MAX_ENTRIES}. Capped at {@code maxBlocks} so a bounded
   * diagnostic open never sizes for the whole chain, and floored at 16. Best-effort: any I/O or
   * parse failure yields the size-based estimate, then 16 — the open itself still validates
   * everything authoritatively.
   */
  static long estimateOpenEntryCount(Path dir, boolean readOnly, long maxBlocks) {
    long estimate = readSidecarEntryEstimate(dir, maxBlocks);
    if (estimate < 0) {
      estimate = readSegmentBytesEstimate(dir, readOnly);
      if (estimate > FALLBACK_MAX_ENTRIES) {
        estimate = FALLBACK_MAX_ENTRIES;
      }
    }
    if (estimate > maxBlocks) {
      estimate = maxBlocks;
    }
    return Math.max(estimate, 16);
  }

  /**
   * Sum of the per-segment record counts recorded in the index sidecar, or -1 when the sidecar is
   * absent or unreadable (the caller falls back to segment file sizes). Never throws: a corrupt
   * sidecar is the normal signal for a full scan, and the estimate must not fail the open.
   */
  private static long readSidecarEntryEstimate(Path dir, long maxBlocks) {
    Path idx = dir.resolve(INDEX_NAME);
    try {
      if (!Files.isRegularFile(idx, LinkOption.NOFOLLOW_LINKS)) {
        return -1;
      }
      try (DataInputStream in =
          new DataInputStream(
              new BufferedInputStream(
                  Files.newInputStream(idx, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)))) {
        if (in.readInt() != INDEX_MAGIC || in.readInt() != INDEX_VERSION) {
          return -1;
        }
        int segCount = in.readInt();
        if (segCount < 0 || segCount > maximumSegmentCount(maxBlocks)) {
          return -1;
        }
        long total = 0;
        for (int i = 0; i < segCount; i++) {
          in.readInt(); // id
          in.readLong(); // firstBlock
          in.readLong(); // lastBlock
          in.readLong(); // firstSlot
          in.readLong(); // lastSlot
          in.readLong(); // byteLen
          long count = in.readLong();
          if (count < 0 || total > maxBlocks - count) {
            return maxBlocks; // huge but bounded: cap, don't fail
          }
          total += count;
        }
        return total;
      }
    } catch (IOException | RuntimeException ignored) {
      return -1;
    }
  }

  /**
   * Total segment file bytes divided by {@link #ESTIMATED_BYTES_PER_RECORD}, or -1 when the
   * directory cannot be listed. Never throws, for the same reason as {@link
   * #readSidecarEntryEstimate}.
   */
  private static long readSegmentBytesEstimate(Path dir, boolean readOnly) {
    try {
      List<Integer> ids = listSegmentIds(dir, readOnly, Long.MAX_VALUE);
      long bytes = 0;
      for (int id : ids) {
        try {
          bytes += Files.size(dir.resolve(segName(id)));
        } catch (IOException | RuntimeException ignored) {
          // Sized from whatever is readable; the scan validates authoritatively.
        }
      }
      return bytes / ESTIMATED_BYTES_PER_RECORD;
    } catch (IOException | RuntimeException ignored) {
      return -1;
    }
  }

  /**
   * Load the persisted segment-aware index sidecar, verifying it against the actual segment files
   * (every recorded id present at the recorded length, and no extra segment files). On any mismatch
   * — a crash tail, or a prune/seal since the sidecar was written — discard the partial load and
   * return false so the caller rebuilds by scanning. Returns true iff loaded.
   *
   * <p>The sidecar is opened {@link LinkOption#NOFOLLOW_LINKS} and required to be a regular file
   * for <b>both</b> postures (STORE-01). The writable open used to follow a link here while the
   * read-only open refused one: the sidecar is a store-owned file that {@code writeIndex} publishes
   * by atomic rename, so a symlink in its place is a redirection attempt in either posture — and
   * the fast open trusts what it reads there to skip the authoritative segment scan.
   */
  private boolean loadIndex(long maxBlocks) throws IOException {
    Path idx = dir.resolve(INDEX_NAME);
    if (!Files.exists(idx, LinkOption.NOFOLLOW_LINKS)) {
      return false;
    }
    if (!Files.isRegularFile(idx, LinkOption.NOFOLLOW_LINKS)) {
      throw new IllegalArgumentException("immutable index is not a regular non-symbolic-link file");
    }
    List<Integer> actualIds = listSegmentIds(dir, readOnly, maximumSegmentCount(maxBlocks));
    List<Segment.IdentityCursor> cursorsToClose = new ArrayList<>();
    try (DataInputStream in =
        new DataInputStream(
            new BufferedInputStream(
                Files.newInputStream(idx, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)))) {
      if (in.readInt() != INDEX_MAGIC || in.readInt() != INDEX_VERSION) {
        return false;
      }
      int segCount = in.readInt();
      long maximumSegments = maximumSegmentCount(maxBlocks);
      if (segCount < 0) {
        throw new IOException("corrupt immutable index segment count");
      }
      if (segCount > maximumSegments) {
        throw new IllegalArgumentException(
            "immutable index segment count exceeds bounded open limit");
      }
      record SegMeta(
          int id,
          long firstBlock,
          long lastBlock,
          long firstSlot,
          long lastSlot,
          long byteLen,
          long count) {}
      List<SegMeta> metas = new ArrayList<>();
      Set<Integer> declaredSegmentIds = new HashSet<>();
      long indexedBySegments = 0;
      boolean staleLengths = false;
      for (int i = 0; i < segCount; i++) {
        int id = in.readInt();
        long firstBlock = in.readLong();
        long lastBlock = in.readLong();
        long firstSlot = in.readLong();
        long lastSlot = in.readLong();
        long byteLen = in.readLong();
        long count = in.readLong();
        SegMeta m = new SegMeta(id, firstBlock, lastBlock, firstSlot, lastSlot, byteLen, count);
        metas.add(m);
        if (m.id() < 0
            || m.id() > MAX_SEGMENT_ID
            || !declaredSegmentIds.add(m.id())
            || m.byteLen() < 0
            || m.count() < 0
            || (m.count() == 0
                && (m.firstBlock() != -1
                    || m.lastBlock() != -1
                    || m.firstSlot() != -1
                    || m.lastSlot() != -1))
            || (m.count() > 0
                && (m.firstBlock() < 0
                    || m.lastBlock() < m.firstBlock()
                    || m.firstSlot() < 0
                    || m.lastSlot() < m.firstSlot()
                    || m.lastBlock() - m.firstBlock() != m.count() - 1))) {
          throw new IOException("corrupt immutable index segment metadata");
        }
        if (indexedBySegments > maxBlocks - m.count()) {
          throw new IllegalArgumentException("immutable index exceeds maxBlocks=" + maxBlocks);
        }
        indexedBySegments += m.count();
        // verify the segment file exists at the recorded length
        Path segmentFile = dir.resolve(segName(id));
        final boolean existsOnDisk = Collections.binarySearch(actualIds, id) >= 0;
        long actualLength = existsOnDisk ? Files.size(segmentFile) : -1;
        if (!existsOnDisk
            || (readOnly && !Files.isRegularFile(segmentFile, LinkOption.NOFOLLOW_LINKS))
            || actualLength != m.byteLen()) {
          staleLengths = true; // still parse the extents before falling back to recovery
        }
      }
      List<Integer> declaredIds = metas.stream().map(SegMeta::id).sorted().toList();
      // These bounds are conservative recovery fences, not a replacement for the authoritative
      // scan. Even if later sidecar identity checks fail, never shorten its settled prefix.
      for (SegMeta meta : metas) {
        if (actualIds.contains(meta.id())) {
          committedExtents.put(meta.id(), meta.byteLen());
        }
      }
      long savedFirst = in.readLong();
      long savedCount = in.readLong();
      long tipBlockNo = in.readLong();
      if (savedCount > maxBlocks) {
        throw new IllegalArgumentException("immutable index exceeds maxBlocks=" + maxBlocks);
      }
      if (savedCount < 0 || savedCount != indexedBySegments) {
        // A writable-compatible store can contain more physical records than distinct hashes.
        // Its sidecar therefore falls back to a segment scan: writable opens reconstruct the
        // historical latest-hash index, while bounded read-only opens reject the duplicate there.
        throw new IOException("corrupt immutable index saved count");
      }
      int entryCount = in.readInt();
      if (entryCount > maxBlocks) {
        throw new IllegalArgumentException(
            "immutable index entry count exceeds maxBlocks=" + maxBlocks);
      }
      if (entryCount < 0 || entryCount != savedCount) {
        throw new IOException("corrupt immutable index entry count");
      }
      if (staleLengths || !actualIds.equals(declaredIds)) {
        return false; // append / prune / seal since the sidecar; recover beyond its committed extent
      }
      Entry tipEntry = null;
      java.util.Map<Integer, SegMeta> segmentMetadata = new HashMap<>();
      java.util.Map<Integer, Long> parsedPerSegment = new HashMap<>();
      java.util.Map<Integer, Segment.IdentityCursor> identityCursors = new HashMap<>();
      for (SegMeta meta : metas) {
        segmentMetadata.put(meta.id(), meta);
        Segment seg = openSegment(meta.id());
        seg.restore(
            meta.firstBlock(),
            meta.lastBlock(),
            meta.firstSlot(),
            meta.lastSlot(),
            meta.byteLen(),
            meta.count());
        Segment.IdentityCursor cursor = seg.openIdentityCursor();
        identityCursors.put(meta.id(), cursor);
        cursorsToClose.add(cursor);
      }
      long smallestBlockNo = Long.MAX_VALUE;
      long largestBlockNo = Long.MIN_VALUE;
      int previousSegmentId = -1;
      long previousEntryBlockNo = -1;
      long previousEntrySlot = -1; // none yet: every entry's slot is checked non-negative below
      boolean previousEntrySlotWasRepeat = false;
      int previousEntrySegment = -1;
      long previousEntryBodyOffset = -1;
      int previousEntryBodyLen = -1;
      for (int i = 0; i < entryCount; i++) {
        long blockNo = in.readLong();
        long slotNo = in.readLong();
        int hashLen = in.readInt();
        if (hashLen < 0 || hashLen > MAX_HASH_LEN) {
          throw new IOException("corrupt index entry");
        }
        byte[] hash = new byte[hashLen];
        in.readFully(hash);
        int segmentId = in.readInt();
        long headerOffset = in.readLong();
        int headerLen = in.readInt();
        long bodyOffset = in.readLong();
        int bodyLen = in.readInt();
        SegMeta segmentMeta = segmentMetadata.get(segmentId);
        long segmentLength = segmentMeta == null ? -1 : segmentMeta.byteLen();
        if (blockNo < 0
            || slotNo < 0
            || segmentMeta == null
            || blockNo < segmentMeta.firstBlock()
            || blockNo > segmentMeta.lastBlock()
            || headerOffset < 0
            || headerLen < 0
            || headerLen > MAX_BLOCK_LEN
            || bodyOffset < 0
            || bodyLen < 0
            || bodyLen > MAX_BLOCK_LEN
            || headerOffset > segmentLength - headerLen
            || bodyOffset > segmentLength - bodyLen) {
          throw new IOException("corrupt index entry bounds");
        }
        if (segmentId < previousSegmentId
            || (segmentId == previousSegmentId && blockNo <= previousEntryBlockNo)) {
          throw new IOException("immutable index entries are not in segment record order");
        }
        previousSegmentId = segmentId;
        previousEntryBlockNo = blockNo;
        // P22: the slot rule of the segment scan (openAndScanSegments): a slot never goes
        // backwards, and at most two adjacent records share one. This open exists to skip that
        // scan, so a sidecar that carries such a run is handed back to it, and the scan refuses
        // the store. Entries are in segment record order (checked just above), the scan's order.
        boolean slotRepeats = slotNo == previousEntrySlot;
        if (slotNo < previousEntrySlot || (slotRepeats && previousEntrySlotWasRepeat)) {
          throw new IOException("immutable index entries break the settled slot order");
        }
        if (slotRepeats
            && !(armOfBody(previousEntrySegment, previousEntryBodyOffset, previousEntryBodyLen)
                    == BOUNDARY_ARM
                && armOfBody(segmentId, bodyOffset, bodyLen) == MAIN_ARM)) {
          // CN29: only an EBB then a main block may share a slot; the scan refuses the store.
          throw new IOException("immutable index entries repeat a slot outside an EBB pair");
        }
        previousEntrySlotWasRepeat = slotRepeats;
        previousEntrySlot = slotNo;
        previousEntrySegment = segmentId;
        previousEntryBodyOffset = bodyOffset;
        previousEntryBodyLen = bodyLen;
        long parsedForSegment = parsedPerSegment.merge(segmentId, 1L, Long::sum);
        if (parsedForSegment > segmentMeta.count()) {
          throw new IOException("corrupt immutable index per-segment entry count");
        }
        Entry e =
            new Entry(
                blockNo, slotNo, hash, segmentId, headerOffset, headerLen, bodyOffset, bodyLen);
        sidecarRecordIdentityInspections++;
        if (!identityCursors
            .get(segmentId)
            .matches(blockNo, slotNo, hash, headerOffset, headerLen, bodyOffset, bodyLen)) {
          throw new IOException("immutable sidecar does not match segment record identity");
        }
        // Single put per map: the maps were sized for entryCount up front, and any duplicate
        // fails the open (the catch below clears the partial load), so a prior probe would only
        // double the per-entry hashing on a 13.5M-entry open.
        HashKey hashKey = new HashKey(hash);
        if (byHash.put(hashKey, e) != null || byNumber.put(blockNo, e) != null) {
          throw new IOException("duplicate immutable index entry");
        }
        if (blockNo == tipBlockNo) {
          tipEntry = e;
        }
        smallestBlockNo = Math.min(smallestBlockNo, blockNo);
        largestBlockNo = Math.max(largestBlockNo, blockNo);
      }
      for (SegMeta meta : metas) {
        if (parsedPerSegment.getOrDefault(meta.id(), 0L) != meta.count()) {
          throw new IOException("corrupt immutable index per-segment entry count");
        }
        if (!identityCursors.get(meta.id()).complete(meta.byteLen(), meta.count())) {
          throw new IOException("immutable sidecar does not cover the complete segment");
        }
      }
      if (savedCount > 0
          && (tipEntry == null || tipBlockNo != largestBlockNo || savedFirst != smallestBlockNo)) {
        throw new IOException("nonempty immutable index has no resolvable frontier");
      }
      this.firstNumber = savedFirst;
      this.blockCount = savedCount;
      this.tip = tipEntry;
      // The active (tail) segment is restored with its byteLen, so appends continue at the right
      // offset with no scan.
      this.active =
          segments.isEmpty() ? (readOnly ? null : openSegment(0)) : segments.lastEntry().getValue();
      return true;
    } catch (IOException corrupt) {
      // A corrupt sidecar is discarded and the caller rebuilds by scanning — but openSegment(...)
      // above already put a FileChannel-backed Segment into `segments` for every recorded id, so we
      // MUST close them before clearing the map, else each leaks its fd and openAndScanSegments()
      // then opens a SECOND channel per file (DEEP LOWLVL-5). Each segment is closed exactly once
      // here (then cleared), so there is no double-close. Best-effort: a secondary close failure
      // must not abort the fall-back to a full scan, which would re-surface the same I/O fault.
      clearPartialOpen();
      return false;
    } catch (RuntimeException failure) {
      clearPartialOpen();
      throw failure;
    } finally {
      for (Segment.IdentityCursor cursor : cursorsToClose) {
        cursor.close();
      }
    }
  }

  private void clearPartialOpen() {
    for (Segment seg : segments.values()) {
      try {
        seg.close();
      } catch (RuntimeException ignored) {
        // already recovering from a failed open; close every acquired descriptor best-effort
      }
    }
    byHash.clear();
    byNumber.clear();
    segments.clear();
    blockCount = 0;
    tip = null;
    durableTip = null;
    active = null;
  }

  /**
   * Persist the segment-aware index sidecar durably: write the temp file, {@code fsync} it, {@link
   * StandardCopyOption#ATOMIC_MOVE} it over the live name, then {@code fsync} the containing
   * directory so the rename itself survives a crash. Without the two forces the rename could be
   * durable while the bytes it names are not — a torn sidecar. {@link #loadIndex} fails closed on a
   * torn sidecar (and the store is rebuilt by a full segment scan), so the consequence is a very
   * slow open on a mainnet-size store rather than corruption; the barriers keep the fast open's
   * contract honest. Same shape as {@code VolatileFragmentStore.write} and the LSM manifest.
   */
  private void writeIndex() throws IOException {
    Path idx = dir.resolve(INDEX_NAME);
    Path tmp = idx.resolveSibling(INDEX_NAME + ".tmp");
    try (DataOutputStream out =
        new DataOutputStream(
            new BufferedOutputStream(
                Files.newOutputStream(
                    tmp,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING,
                    // NOFOLLOW_LINKS here too, not only on the read side. loadIndex already refuses
                    // a symlinked `index`, but the staging file it is published from was opened
                    // following links: a symlink pre-placed at `index.tmp` made this write (and
                    // TRUNCATE) the sidecar's bytes through it, anywhere the link pointed. The
                    // rename that follows moves the link itself, so the store then merely falls
                    // back
                    // to a full scan — the damage is the write, and this closes it.
                    LinkOption.NOFOLLOW_LINKS)))) {
      out.writeInt(INDEX_MAGIC);
      out.writeInt(INDEX_VERSION);
      out.writeInt(segments.size());
      for (Segment seg : segments.values()) {
        out.writeInt(seg.id());
        out.writeLong(seg.firstBlock());
        out.writeLong(seg.lastBlock());
        out.writeLong(seg.firstSlot());
        out.writeLong(seg.lastSlot());
        out.writeLong(seg.byteLen());
        out.writeLong(seg.count());
      }
      out.writeLong(firstNumber);
      out.writeLong(blockCount);
      out.writeLong(tip == null ? -1 : tip.blockNo());
      out.writeInt(byNumber.size());
      // The index is dense over [firstNumber, tip]: block numbers ascend with segment order, so
      // emitting in block-number order directly reproduces the old (segmentId, blockNo) sort with
      // no snapshot list or sort.
      long lastNumber = tip == null ? -1 : tip.blockNo();
      int written = 0;
      // Overflow-safe: when the tip sits at Long.MAX_VALUE, n++ past it wraps to MIN_VALUE and a
      // naive n <= lastNumber bound would keep going — terminate on equality instead.
      long n = firstNumber;
      while (true) {
        if (n > lastNumber) {
          break;
        }
        Entry e = byNumber.get(n);
        if (e == null) {
          throw new IllegalStateException("ImmutableDb index gap at block " + n);
        }
        out.writeLong(e.blockNo());
        out.writeLong(e.slotNo());
        out.writeInt(e.hash().length);
        out.write(e.hash());
        out.writeInt(e.segmentId());
        out.writeLong(e.headerOffset());
        out.writeInt(e.headerLen());
        out.writeLong(e.bodyOffset());
        out.writeInt(e.bodyLen());
        written++;
        if (n == lastNumber) {
          break;
        }
        n++;
      }
      if (written != byNumber.size()) {
        throw new IllegalStateException(
            "ImmutableDb index size mismatch: wrote " + written + " of " + byNumber.size());
      }
    }
    forceFile(tmp);
    RollbackUtxoStoreSupport.fault(RollbackUtxoStoreSupport.FaultPoint.IMMUTABLE_INDEX_TEMP_FSYNC);
    Files.move(tmp, idx, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    RollbackUtxoStoreSupport.fault(RollbackUtxoStoreSupport.FaultPoint.IMMUTABLE_INDEX_PUBLISH);
    forceDirectory(dir);
    RollbackUtxoStoreSupport.fault(
        RollbackUtxoStoreSupport.FaultPoint.IMMUTABLE_INDEX_DIRECTORY_FSYNC);
  }

  /** fsync one file's data (and metadata) so a crash after the rename cannot expose torn bytes. */
  private static void forceFile(Path file) throws IOException {
    try (FileChannel channel =
        FileChannel.open(file, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
      channel.force(true);
    }
  }

  /**
   * fsync a directory so a rename inside it is durable. Not every filesystem lets a directory be
   * opened as a channel; where it cannot be, the rename's durability is the filesystem's own
   * guarantee and there is nothing to force — so an unsupported open is not a failure (the same
   * "where supported" posture the store's other publications take).
   */
  private static void forceDirectory(Path directory) {
    final FileChannel channel;
    try {
      channel = FileChannel.open(directory, StandardOpenOption.READ);
    } catch (IOException | RuntimeException unsupported) {
      // directory fsync unavailable on this filesystem — the atomic rename still stands
      return;
    }
    try (channel) {
      forceChannel(channel);
    } catch (IOException forceFailed) {
      // The directory opened, so fsync was expected to work: a failed force must not be
      // swallowed — the rename's durability is unproven and the caller must hear about it.
      // CN158: classified as a storage failure (node halt), not a raw UncheckedIOException.
      throw new StorageException("forcing directory " + directory, forceFailed);
    }
  }

  /**
   * Force one open channel's data and metadata. Package-visible so the regression test can prove a
   * failed {@code force} surfaces instead of being swallowed with the open-unsupported case.
   */
  static void forceChannel(FileChannel channel) throws IOException {
    channel.force(true);
  }

  /**
   * Adopt a legacy single-file store as {@code seg-00000000.dat} of the new directory layout (and
   * drop its incompatible single-file {@code .idx} sidecar, so the new store rebuilds its own). The
   * move-aside → make-dir → move-in dance is crash-resumable.
   */
  private static void migrateLegacyFileIfPresent(Path dir) throws IOException {
    Path migrating = dir.resolveSibling(dir.getFileName().toString() + ".migrating");
    if (Files.isRegularFile(dir)) {
      Files.deleteIfExists(dir.resolveSibling(dir.getFileName().toString() + ".idx"));
      Files.move(dir, migrating, StandardCopyOption.REPLACE_EXISTING);
      LOG.log(
          System.Logger.Level.INFO,
          "↻ migrating legacy single-file block store " + dir + " → chunked segment layout");
    }
    if (Files.isRegularFile(migrating)) {
      Files.createDirectories(dir);
      Path seg0 = dir.resolve(segName(0));
      if (Files.exists(seg0)) {
        Files.delete(migrating); // already migrated on a prior run; don't clobber
      } else {
        Files.move(migrating, seg0);
      }
    }
  }
}
