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
package com.zw3rk.bean.node.mithril;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.ledger.byron.ByronBlock;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Extends an {@link ImmutableDigestCache} by exactly the newly-sealed immutable files bean's own
 * settled store ({@link ImmutableDb}) can reconstruct right now — the incremental counterpart to
 * the off-box history backfill (plan §5 MW4): where the backfill fills the cache from Mithril's own
 * archives for history bean may not retain, this class keeps the cache current going forward,
 * purely from bean's own blocks (plan §5 MW5 "reconstruct each newly sealed chunk's trio from
 * bean's own blocks and append 3 digests").
 *
 * <p>Reuses {@link MithrilImmutableDigester#reconstructChunk(long, List, boolean)} / {@link
 * ImmutableFileReconstructor} for the actual byte-exact reconstruction (proven against real data by
 * {@link MithrilImmutableTrioByteExactTest}) rather than re-deriving chunk-file framing here; this
 * class is only the "which chunk, from where, append it" orchestration around that proven core —
 * plus two things the generic digester cannot do on its own, both round-2 review findings (plan §8
 * item 3's "fix every finding"):
 *
 * <ul>
 *   <li>{@link #collectChunkBlocks} reads only {@code chunkNo}'s own blocks from {@code db} (binary
 *       search + a bounded forward walk), never the whole retained store — the generic digester's
 *       db-walking overload starts at the store's first retained block on every call, which is
 *       O(history) per sealed chunk on an archival from-genesis node.
 *   <li>{@link #classify} tells a real Byron epoch-boundary block (EBB) from a regular block by
 *       decoding its own stored bytes ({@link ByronBlock}), instead of assuming every block is
 *       regular — true only for the Conway-and-later blocks a snapshot-bootstrapped store holds,
 *       false the moment this class runs against a from-genesis store spanning the Byron era (M6).
 * </ul>
 *
 * <h2>Empty chunks</h2>
 *
 * A chunk the chain skipped (no block landed in it) is appended as an empty-file trio: {@code
 * .chunk} and {@code .secondary} empty, {@code .primary} the zero-offset index ({@link
 * ImmutableFileReconstructor#primaryBytes}). See {@link #collectChunkBlocks} for the consensus
 * source and the real preprod evidence.
 *
 * <h2>The M6 contiguity gate</h2>
 *
 * {@link ImmutableDigestCache#append} requires its {@code chunkNo} to equal the cache's current
 * {@link ImmutableDigestCache#contiguousFrom0()} exactly. The chunk bean's store can reconstruct
 * for that slot is reconstructable only when:
 *
 * <ul>
 *   <li>it is <b>sealed</b> — fully below the store's durable settled tip (an open tip chunk would
 *       hash wrong, and isn't a valid Mithril beacon target yet); and
 *   <li>bean's store actually <b>retains every block</b> in it — chunk 0 needs {@link
 *       ImmutableDb#holdsGenesis()}; any later chunk needs the store's earliest retained block to
 *       sit in an <em>earlier</em> chunk (so the opening block of the target chunk is present).
 * </ul>
 *
 * <p>M6: "CDB/backfill on a node with history truncation (ADR-0020) requires {@code holdsGenesis()}
 * or the digest cache" — i.e. a front-pruned/snapshot-bootstrapped node can still extend the cache
 * incrementally for every chunk <em>within its own retained window</em>; it simply cannot fill the
 * gap <em>before</em> that window itself.
 *
 * <p><b>MW4 handover contract (the CDB analogue of M3).</b> Because of the {@code firstChunk <
 * chunkNo} test, the off-box seed must contain chunk {@code chunkNoOfSlot(db.firstSlot())}
 * <em>inclusive</em> (cache {@code contiguousFrom0() > F}, where F is the chunk holding bean's
 * first retained block). A seed ending exactly at F-1 (so the next needed chunk is F) leaves the
 * gate closed forever: bean's store cannot prove chunk F's opening block is present. {@link
 * #gateState} / {@link #gateClosedReason} report that wedge as {@link
 * GateState#STORE_STARTS_AT_OR_AFTER_NEXT_CHUNK}, distinct from the ordinary "waiting for the next
 * seal" ({@link GateState#NEXT_CHUNK_UNSEALED}), so the signer can log it once at WARNING. {@link
 * #canAppendNext} is the boolean form; {@link #extend} uses the gate to stop cleanly rather than
 * throw when it is not open.
 *
 * <h2>Per-tick budget</h2>
 *
 * The live signer path must call {@link #extend(ImmutableDb, ImmutableDigestCache, long)} with a
 * small budget (1-2 chunks per tick): each append re-reads and hashes a whole chunk, and a
 * from-genesis node with an empty or lagging cache would otherwise spend the signer thread on the
 * whole backlog (232.8 GB on mainnet) before returning. Do not bound a call by interrupting the
 * thread: that closes the cache's channel (see {@link FileImmutableDigestCache}). The unbounded
 * {@link #extend(ImmutableDb, ImmutableDigestCache)} is for {@link
 * FileImmutableDigestCache#rebuild} and tests only.
 */
public final class IncrementalTrioDigester {

  private final ImmutableChunkInfo info;
  private final MithrilImmutableDigester digester;

  public IncrementalTrioDigester(ImmutableChunkInfo info) {
    if (info == null) {
      throw new IllegalArgumentException("info must not be null");
    }
    this.info = info;
    this.digester = new MithrilImmutableDigester(info);
  }

  /**
   * True iff {@code db} can reconstruct {@code cache}'s next-needed chunk ({@link
   * ImmutableDigestCache#contiguousFrom0()}) right now — sealed below the settled tip, and fully
   * within bean's retained window (the M6 gate, see class javadoc). Never throws for a merely
   * not-yet-ready state, mirroring {@link EntityMessageBuilder#beaconFor}'s contract.
   */
  public boolean canAppendNext(ImmutableDb db, ImmutableDigestCache cache) {
    if (db == null || cache == null) {
      throw new IllegalArgumentException("db and cache must not be null");
    }
    return gateState(db, cache) == GateState.READY;
  }

  /** Why {@link #canAppendNext} is false (or {@link #READY}); see the class javadoc contract. */
  public enum GateState {
    /** The cache's next chunk is sealed and fully within bean's retained window. */
    READY,
    /** The store holds no settled block (or its first retained block cannot be read). */
    STORE_EMPTY,
    /** The next chunk is still the open tip chunk: ordinary waiting for the next seal. */
    NEXT_CHUNK_UNSEALED,
    /**
     * The store starts in a chunk {@code >=} the next needed one (or lacks genesis for chunk 0):
     * bean cannot reconstruct it and never will. The off-box seed must include the chunk holding
     * the store's first block, inclusive.
     */
    STORE_STARTS_AT_OR_AFTER_NEXT_CHUNK
  }

  /** The M6 gate state for the cache's next-needed chunk. Cheap: no body reads. */
  public GateState gateState(ImmutableDb db, ImmutableDigestCache cache) {
    if (db == null || cache == null) {
      throw new IllegalArgumentException("db and cache must not be null");
    }
    return gateState(db, cache.contiguousFrom0());
  }

  /**
   * Empty when the gate is {@link GateState#READY}; otherwise a one-line operator message naming
   * the cause (for the signer to log once at WARNING when the state is a permanent wedge).
   */
  public Optional<String> gateClosedReason(ImmutableDb db, ImmutableDigestCache cache) {
    long b = cache.contiguousFrom0();
    switch (gateState(db, cache)) {
      case READY:
        return Optional.empty();
      case STORE_EMPTY:
        return Optional.of("store is empty; waiting for settled blocks (cache ends at " + b + ")");
      case NEXT_CHUNK_UNSEALED:
        return Optional.of("chunk " + b + " is not sealed yet (waiting for the next seal)");
      default:
        String store =
            db.firstSlot().isPresent()
                ? "store starts in chunk " + info.chunkNoOfSlot(db.firstSlot().getAsLong())
                : "store does not hold genesis";
        long f = db.firstSlot().isPresent() ? info.chunkNoOfSlot(db.firstSlot().getAsLong()) : b;
        return Optional.of(
            "cache ends at "
                + b
                + ", "
                + store
                + " >= "
                + b
                + ": backfill must include chunk "
                + f
                + " (the chunk holding the store's first block, inclusive)");
    }
  }

  private volatile long lastExtendNanos = -1;

  /**
   * Unbounded {@link #extend(ImmutableDb, ImmutableDigestCache, long)}: appends every
   * reconstructable sealed chunk. For {@link FileImmutableDigestCache#rebuild} and tests; the live
   * signer path must pass a small budget instead (class javadoc).
   */
  public int extend(ImmutableDb db, ImmutableDigestCache cache) throws IOException {
    return extend(db, cache, Long.MAX_VALUE);
  }

  /**
   * Append up to {@code maxChunks} chunks {@code cache} is missing that {@code db} can currently
   * reconstruct, in ascending chunk order, stopping early at the first chunk the M6 gate does not
   * yet allow (never a partial/best-effort append of a chunk that did not pass the gate). Returns
   * how many chunks were appended; when it equals {@code maxChunks} the gate may still be open
   * ({@link #canAppendNext}).
   *
   * @throws IllegalArgumentException if {@code maxChunks < 0}
   */
  public int extend(ImmutableDb db, ImmutableDigestCache cache, long maxChunks) throws IOException {
    if (db == null || cache == null) {
      throw new IllegalArgumentException("db and cache must not be null");
    }
    if (maxChunks < 0) {
      throw new IllegalArgumentException("maxChunks must be >= 0: " + maxChunks);
    }
    int appended = 0;
    while (appended < maxChunks) {
      long next = cache.contiguousFrom0();
      if (!isSealedAndReconstructable(db, next)) {
        break;
      }
      long start = System.nanoTime();
      Optional<ImmutableDigestCache.Trio> trio = reconstructTrio(db, next);
      if (trio.isEmpty()) {
        break; // a prune landed during the read: append nothing for this chunk
      }
      cache.append(next, trio.get());
      lastExtendNanos = System.nanoTime() - start;
      appended++;
    }
    return appended;
  }

  /**
   * Reconstruct {@code chunkNo}'s trio from {@code db}, or empty when the M6 gate is closed for it
   * (before or after the read: a prune may land during it). Reads only that chunk's blocks.
   */
  Optional<ImmutableDigestCache.Trio> reconstructTrio(ImmutableDb db, long chunkNo) {
    return reconstructTrio(db, chunkNo, this::collectChunkBlocks);
  }

  /** The block read of {@link #reconstructTrio}; a seam so a mid-read prune is testable (AD60). */
  @FunctionalInterface
  interface ChunkReader {
    List<ImmutableBlock> read(ImmutableDb db, long chunkNo);
  }

  Optional<ImmutableDigestCache.Trio> reconstructTrio(
      ImmutableDb db, long chunkNo, ChunkReader reader) {
    if (!isSealedAndReconstructable(db, chunkNo)) {
      return Optional.empty();
    }
    List<ImmutableBlock> blocks;
    try {
      blocks = reader.read(db, chunkNo);
    } catch (IllegalStateException readFailed) {
      // AD60: a retention prune landing between the gate and the walk surfaces as a gap here; the
      // documented contract is empty when the gate is closed afterwards, else it is a real fault.
      if (!isSealedAndReconstructable(db, chunkNo)) {
        return Optional.empty();
      }
      throw readFailed;
    }
    if (!isSealedAndReconstructable(db, chunkNo)) {
      return Optional.empty();
    }
    // An empty chunk (no block landed in it) is an empty-file trio, not a gap — see
    // collectChunkBlocks. reconstructChunk rejects an empty list, so build that trio directly.
    ImmutableFileReconstructor.Trio raw =
        blocks.isEmpty()
            ? new ImmutableFileReconstructor.Trio(
                new byte[0],
                ImmutableFileReconstructor.primaryBytes(List.of(), info, true),
                new byte[0])
            : digester.reconstructChunk(chunkNo, blocks, true);
    return Optional.of(toCacheTrio(raw));
  }

  /**
   * True iff {@code db} can reconstruct {@code chunkNo} right now and its trio equals the one
   * {@code cache} holds. Any reconstruction failure counts as a mismatch (the caller then drops
   * whatever it was about to trust).
   */
  boolean matches(ImmutableDb db, ImmutableDigestCache cache, long chunkNo) {
    try {
      Optional<ImmutableDigestCache.Trio> have = reconstructTrio(db, chunkNo);
      if (have.isEmpty()) {
        return false;
      }
      for (ImmutableDigestCache.DigestKind kind : ImmutableDigestCache.DigestKind.values()) {
        byte[] cached = cache.digest(chunkNo, kind).orElse(null);
        byte[] fresh =
            switch (kind) {
              case CHUNK -> have.get().chunk();
              case PRIMARY -> have.get().primary();
              case SECONDARY -> have.get().secondary();
            };
        if (cached == null || !java.util.Arrays.equals(cached, fresh)) {
          return false;
        }
      }
      return true;
    } catch (RuntimeException e) {
      return false;
    }
  }

  /**
   * The wall-clock cost, in nanoseconds, of the most recent single-chunk reconstruct-and-append
   * inside {@link #extend} — the per-attempt timer the round-2 review found missing for this, the
   * expensive half of a signing attempt's cost ({@link CdbMessageBuilder#lastAttemptNanos} already
   * times the cheap, cache-only half: entity-message building never touches {@code db}). {@code -1}
   * before this instance's first successful append.
   */
  public long lastExtendNanos() {
    return lastExtendNanos;
  }

  /**
   * Collect exactly {@code chunkNo}'s blocks from {@code db}, in chain order, reading no other
   * chunk's body bytes (round-2 review, High: the previous db-walking reconstruction started at the
   * store's <em>first retained block</em> on every single call and walked forward to {@code
   * chunkNo} — O(history) body reads per sealed chunk, unbounded on an archival from-genesis store,
   * where a sealed mainnet chunk every ~6h would otherwise re-read up to hundreds of GB each time).
   *
   * <p>Block numbers are dense and contiguous and slots are monotone non-decreasing ({@link
   * ImmutableDb}'s own append contract), so {@link ImmutableChunkInfo#chunkNoOfSlot} is monotone
   * non-decreasing over block number too: binary-search {@code [firstRetainedBlockNo, tipBlockNo]}
   * for the first block landing in {@code chunkNo} (~log2(N) body reads), then walk forward only
   * while the block is still inside it (~the chunk's own block count more reads) — never the blocks
   * before it.
   *
   * @return the chunk's blocks; EMPTY when no block landed in {@code chunkNo}, and only when the
   *     store positively holds the range around it (else {@link IllegalStateException}). That is a
   *     valid chunk, not a gap: the node writes an empty-file trio for a skipped chunk
   *     (ouroboros-consensus {@code Storage/ImmutableDB/Impl.hs:530-536} "possibly skipping some
   *     chunks" and {@code :625-670}, read at 259e00754b), and real preprod has 164 of them
   *     (00166..00489: {@code .chunk}/{@code .secondary} 0 B, {@code .primary} 86,409 B), whose
   *     digests the public aggregator publishes (00169.chunk = 00169.secondary = sha256 of empty).
   *     Proven by {@link IncrementalTrioDigesterEmptyChunkTest} on vendored real preprod chunks
   *     167, 168 and 170.
   */
  List<ImmutableBlock> collectChunkBlocks(ImmutableDb db, long chunkNo) {
    Optional<ImmutableDb.StoredBlock> first = db.next(null);
    if (first.isEmpty()) {
      // An empty store, or a prune retiring the first segment mid-read: never proof of an empty
      // chunk. Fail closed.
      throw new IllegalStateException("store has no readable first block; cannot place chunk");
    }
    long tipNo =
        db.tipNumber()
            .orElseThrow(() -> new IllegalStateException("store has a first block but no tip"));
    long lo = first.get().blockNo();
    long hi = tipNo; // narrowed by the search below to the first block landing in chunkNo
    while (lo < hi) {
      long mid = lo + (hi - lo) / 2;
      if (info.chunkNoOfSlot(atNumberOrThrow(db, mid).slotNo()) < chunkNo) {
        lo = mid + 1;
      } else {
        hi = mid;
      }
    }
    // lo is now the first block landing in chunkNo (or past it, if chunkNo is an empty gap) — walk
    // forward from there to the store's actual tip, not to the (now collapsed) search bound `hi`.
    if (info.chunkNoOfSlot(atNumberOrThrow(db, lo).slotNo()) < chunkNo) {
      throw new IllegalStateException("tip lies before chunk " + chunkNo);
    }
    // Positive evidence that the store holds the range up to the chunk: the block before `lo` is
    // retained and lies in an earlier chunk (chunk 0: the store starts at block 0). Without it
    // `lo` is merely the store's front, and an empty or short result is a pruned store, not an
    // empty or complete chunk.
    if (lo == 0) {
      if (!db.holdsGenesis()) {
        throw new IllegalStateException("store does not hold block 0; cannot place chunk");
      }
    } else if (info.chunkNoOfSlot(atNumberOrThrow(db, lo - 1).slotNo()) >= chunkNo) {
      throw new IllegalStateException("block before " + lo + " is not in an earlier chunk");
    }
    List<ImmutableBlock> blocks = new ArrayList<>();
    for (long n = lo; n <= tipNo; n++) {
      ImmutableDb.StoredBlock block = atNumberOrThrow(db, n);
      long owner = info.chunkNoOfSlot(block.slotNo());
      if (owner < chunkNo) {
        continue; // defensive: the binary search already lands at or past chunkNo's first block
      }
      if (owner > chunkNo) {
        break; // slots are ascending — past the chunk
      }
      blocks.add(classify(block));
    }
    return blocks;
  }

  private static ImmutableDb.StoredBlock atNumberOrThrow(ImmutableDb db, long blockNo) {
    return db.atNumber(blockNo)
        .orElseThrow(() -> new IllegalStateException("gap at retained block number " + blockNo));
  }

  /**
   * Classify one stored block for chunk reconstruction from its own stored bytes (round-2 review,
   * High finding #2: the previous code always built {@link ImmutableBlock#regular}, correct only
   * for the Conway-and-later blocks a snapshot-bootstrapped store holds — silently wrong the moment
   * this class runs against a from-genesis store spanning the Byron era, M6's "holdsGenesis() or
   * the digest cache" case). A block's leading on-disk arm (the {@code [arm, eraBlock]} HFC
   * envelope; {@code 0}/{@code 1} is Byron EBB/main, {@code arm < 2} being {@link
   * com.zw3rk.bean.node.sync.ChainStore}'s own ingest-time Byron test) decides: a Byron block
   * decodes via {@link ByronBlock} so a real epoch-boundary block lands at relative slot 0 under
   * its own epoch (== chunk) number; every later-era block is a regular block.
   */
  static ImmutableBlock classify(ImmutableDb.StoredBlock block) {
    if (leadingArm(block.body()) < 2) {
      ByronBlock b = ByronBlock.decode(block.body());
      return ImmutableBlock.fromStored(block, b.ebb(), b.epoch());
    }
    return ImmutableBlock.regular(block);
  }

  /**
   * The first element of a stored block's {@code [arm, eraBlock]} body, without decoding either.
   * NOD30-3: saturate out-of-int 64-bit era tags at {@link Integer#MAX_VALUE} instead of narrowing:
   * a bare {@code (int)} cast aliases {@code 2^32 + k} to {@code k} and wraps tags {@code >= 2^31}
   * negative.
   */
  private static int leadingArm(byte[] body) {
    CborReader r = new CborReader(MemorySegment.ofArray(body));
    r.readArrayHeader();
    long raw = r.readUInt();
    if (Long.compareUnsigned(raw, Integer.MAX_VALUE) > 0) {
      return Integer.MAX_VALUE;
    }
    return (int) raw;
  }

  private boolean isSealedAndReconstructable(ImmutableDb db, long chunkNo) {
    return gateState(db, chunkNo) == GateState.READY;
  }

  private GateState gateState(ImmutableDb db, long chunkNo) {
    if (db.tipSlot().isEmpty()) {
      return GateState.STORE_EMPTY; // nothing settled yet
    }
    long tipChunk = info.chunkNoOfSlot(db.tipSlot().getAsLong());
    if (tipChunk <= chunkNo) {
      return GateState.NEXT_CHUNK_UNSEALED; // chunkNo is the open tip chunk (or beyond)
    }
    if (chunkNo == 0) {
      return db.holdsGenesis() ? GateState.READY : GateState.STORE_STARTS_AT_OR_AFTER_NEXT_CHUNK;
    }
    if (db.firstSlot().isEmpty()) {
      return GateState.STORE_EMPTY;
    }
    long firstChunk = info.chunkNoOfSlot(db.firstSlot().getAsLong());
    // the store's retained window must start strictly before this chunk
    return firstChunk < chunkNo ? GateState.READY : GateState.STORE_STARTS_AT_OR_AFTER_NEXT_CHUNK;
  }

  /**
   * One {@code SHA-256(file bytes)} digest per physical file (upstream {@code
   * ImmutableFile::compute_raw_hash}, pinned commit {@code 3f6cb73f}, {@code
   * internal/cardano-node/mithril-cardano-node-internal-database/src/entities/
   * immutable_file.rs:126-134}: {@code hasher.finalize()} over the whole file's bytes, no framing)
   * — {@code chunk}, {@code primary}, {@code secondary} each hashed independently, in that order
   * ({@link ImmutableDigestCache.DigestKind}).
   */
  private static ImmutableDigestCache.Trio toCacheTrio(ImmutableFileReconstructor.Trio raw) {
    return new ImmutableDigestCache.Trio(
        raw.sha256Chunk(), raw.sha256Primary(), raw.sha256Secondary());
  }
}
