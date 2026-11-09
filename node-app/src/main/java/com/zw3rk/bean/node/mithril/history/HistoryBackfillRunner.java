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

import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.node.mithril.ImmutableBlock;
import com.zw3rk.bean.node.mithril.ImmutableChunkInfo;
import com.zw3rk.bean.node.mithril.ImmutableDigestCache;
import com.zw3rk.bean.node.mithril.ImmutableFileReconstructor;
import com.zw3rk.bean.node.mithril.TxRangeRootStore;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * The MW4 history backfill's orchestration: for each chunk in a requested span, download it (via an
 * {@link ImmutableChunkSource}), verify it against the certified digest list, hash-chain-link it to
 * the previous chunk (or the configured genesis hash for the very first), reconstruct and compare
 * its {@code .primary}/{@code .secondary} (OQ-1a, every chunk - not only Byron), append its digest
 * trio to an {@link ImmutableDigestCache}, fold its blocks' transaction hashes into a {@link
 * TxRangeRootStore} via {@link TxRangeAccumulator}, and persist a {@link BackfillCursor} (plan
 * section 5 MW4; draft section 7.5 "one archive at a time" - at most one chunk's bytes are held at
 * once). Both stores are used only through their interfaces; the CLI injects the canonical file
 * implementations, so the files this tool writes are the files the node opens.
 *
 * <p><b>Resume.</b> Chunk boundaries are not 15-aligned, so the range straddling chunk N to N+1 is
 * open when the cursor for chunk N is saved. The cursor carries that open range's entries ({@link
 * BackfillCursor}) and the runner hands them back to the accumulator on the next run, so a resumed
 * run commits the same roots as an unbroken one. Every step is idempotent after a crash between a
 * store append and the cursor save: blocks below {@code settledEnd()} are ignored by the
 * accumulator, and a digest-cache entry that already holds the chunk's trio is verified, not
 * appended again. A cursor that is ahead of the stores (lost store data) fails closed.
 */
public final class HistoryBackfillRunner {

  /**
   * Documented worst case for ONE chunk's uncompressed extraction (1,080 blocks of up to 88 KB is
   * about 95 MB; mainnet's average is 25 MB). The true maximum is not measured yet (the saved size
   * list holds compressed sizes only), so this is a floor, not a guarantee.
   */
  private static final long WORST_CASE_CHUNK_BYTES = 128L * 1024 * 1024;

  /** The outcome of one {@link #run} call, including the measured throughput (performance rule). */
  public record Result(
      long chunksProcessed,
      long blocksProcessed,
      long txHashesExtracted,
      long bytesProcessed,
      Duration elapsed) {

    public double blocksPerSecond() {
      double seconds = elapsed.toNanos() / 1_000_000_000.0;
      return seconds <= 0 ? 0 : blocksProcessed / seconds;
    }

    public double megabytesPerSecond() {
      double seconds = elapsed.toNanos() / 1_000_000_000.0;
      return seconds <= 0 ? 0 : (bytesProcessed / (1024.0 * 1024.0)) / seconds;
    }
  }

  private final ImmutableChunkSource source;
  private final Map<String, String> digestList;
  private final TxRangeRootStore rangeStore;
  private final ImmutableDigestCache digestCache;
  private final Path cursorPath;
  private final byte[] configuredGenesisHash;
  private final ImmutableChunkInfo chunkInfo;

  private BackfillTimers timers = BackfillTimers.disabled();
  private Consumer<String> progressSink = line -> {};
  private LongSupplier storeDurabilityNanos = () -> 0L;
  private int fetchSlots = 1;
  private DurableCommit commit = () -> {};

  /** Makes everything the stores took since the last call durable (batch durability). */
  @FunctionalInterface
  public interface DurableCommit {
    void commit() throws IOException;
  }

  /** Interval between progress lines when the timers are on. */
  private static final long PROGRESS_INTERVAL_NANOS = 60_000_000_000L;

  public HistoryBackfillRunner(
      ImmutableChunkSource source,
      Map<String, String> digestList,
      TxRangeRootStore rangeStore,
      ImmutableDigestCache digestCache,
      Path cursorPath,
      byte[] configuredGenesisHash,
      ImmutableChunkInfo chunkInfo) {
    this.source = source;
    this.digestList = digestList;
    this.rangeStore = rangeStore;
    this.digestCache = digestCache;
    this.cursorPath = cursorPath;
    this.configuredGenesisHash = configuredGenesisHash.clone();
    this.chunkInfo = chunkInfo;
  }

  /**
   * Switch the per-phase timers and the progress line on (they are inert when {@code timers} is
   * disabled). {@code storeDurabilityNanos} reads the range store's running durability total.
   */
  public HistoryBackfillRunner withTimers(
      BackfillTimers timers, Consumer<String> progressSink, LongSupplier storeDurabilityNanos) {
    this.timers = timers;
    this.progressSink = progressSink;
    this.storeDurabilityNanos = storeDurabilityNanos;
    return this;
  }

  /**
   * The number of archives the source may unpack at once (the {@link PrefetchingChunkSource} thread
   * count); it scales the temporary-space pre-flight. 1 is the sequential default.
   */
  public HistoryBackfillRunner withFetchSlots(int slots) {
    if (slots < 1) {
      throw new IllegalArgumentException("slots must be at least 1: " + slots);
    }
    this.fetchSlots = slots;
    return this;
  }

  /**
   * Batch durability: the range store was opened batched (appends are not durable one by one), so
   * {@code commit} is called once per chunk, after the chunk's appends and BEFORE the cursor save.
   * A kill anywhere leaves the store at its last commit and the cursor at or behind it; the
   * idempotent resume steps absorb that. Default: nothing to commit (per-append durability).
   */
  public HistoryBackfillRunner withDurableCommit(DurableCommit commit) {
    this.commit = commit;
    return this;
  }

  /**
   * Run (or resume) the backfill over {@code [fromChunk, toChunkInclusive]}. If a {@link
   * BackfillCursor} already exists past {@code fromChunk}, resumes from {@code
   * cursor.lastProcessedChunk() + 1} instead and verifies the new first chunk links to the cursor's
   * saved hash — exactly as strict a check as a from-scratch run's genesis-hash check.
   */
  public Result run(long fromChunk, long toChunkInclusive) throws IOException {
    if (toChunkInclusive < fromChunk) {
      // ZD201: an inverted span processes nothing; a zero-chunk "success" would hide the typo.
      throw new IOException(
          "inverted span: --from-chunk " + fromChunk + " > --to-chunk " + toChunkInclusive);
    }
    Instant started = Instant.now();
    Optional<BackfillCursor> cursor = BackfillCursor.load(cursorPath);
    byte[] expectedPrevHash = configuredGenesisHash;
    long startChunk = fromChunk;
    long lastBlockNo = -1;
    if (cursor.isPresent()) {
      BackfillCursor c = cursor.get();
      expectedPrevHash = c.lastBlockHash();
      lastBlockNo = c.lastBlockNo();
      startChunk = Math.max(fromChunk, c.lastProcessedChunk() + 1);
    }
    diskPreflight(toChunkInclusive - startChunk + 1);

    TxRangeAccumulator accumulator = resumeAccumulator(cursor);
    long blocksProcessed = 0;
    long txHashesExtracted = 0;
    long bytesProcessed = 0;
    byte[] lastHash = expectedPrevHash;

    for (long chunkNo = startChunk; chunkNo <= toChunkInclusive; chunkNo++) {
      long mark = timers.start();
      ImmutableFileReconstructor.Trio downloaded = source.fetch(chunkNo); // one archive at a time
      timers.stop(BackfillTimers.Phase.FETCH_WAIT, mark);

      String padded = String.format(java.util.Locale.ROOT, "%05d", chunkNo);
      byte[] chunkBytes = downloaded.chunk(); // each accessor clones: read once
      byte[] primaryBytes = downloaded.primary();
      byte[] secondaryBytes = downloaded.secondary();
      mark = timers.start();
      verifyDigest(padded + ".chunk", chunkBytes);
      verifyDigest(padded + ".primary", primaryBytes);
      verifyDigest(padded + ".secondary", secondaryBytes);
      timers.stop(BackfillTimers.Phase.SHA256_VERIFY, mark);
      bytesProcessed += chunkBytes.length + primaryBytes.length + secondaryBytes.length;

      mark = timers.start();
      List<DecodedBlock> decoded = new ArrayList<>();
      List<ImmutableBlock> forReconstruct = new ArrayList<>();
      for (ImmutableChunk.Block b : ImmutableChunk.blocks(chunkBytes)) {
        DecodedBlock block = DecodedBlock.decode(b.raw(), chunkInfo);
        if (!Arrays.equals(block.prevHash(), lastHash)) {
          throw new IOException(
              "hash-chain break at chunk "
                  + chunkNo
                  + " block "
                  + block.blockNo()
                  + ": prevHash does not link to the previous block (or the configured genesis"
                  + " hash for the very first)");
        }
        lastHash = block.hash();
        lastBlockNo = block.blockNo();
        decoded.add(block);
        forReconstruct.add(block.toImmutableBlock());
        blocksProcessed++;
        txHashesExtracted += block.txHashes().size();
      }

      timers.stop(BackfillTimers.Phase.DECODE, mark);

      // OQ-1a: reconstruct and compare byte-exact, every chunk (not only Byron).
      mark = timers.start();
      // A certified chunk with no block (a skipped chunk) is the empty-file trio: 0-byte .chunk
      // and .secondary and a sealed all-empty .primary, as IncrementalTrioDigester.extend builds
      // it. reconstruct refuses an empty list, so build that trio directly; the same byte-exact
      // comparison still applies.
      ImmutableFileReconstructor.Trio reconstructed =
          forReconstruct.isEmpty()
              ? new ImmutableFileReconstructor.Trio(
                  new byte[0],
                  ImmutableFileReconstructor.primaryBytes(List.of(), chunkInfo, true),
                  new byte[0])
              : ImmutableFileReconstructor.reconstruct(forReconstruct, chunkInfo, true);
      requireByteExact(
          chunkNo, "chunk", ByteBuffer.wrap(chunkBytes), reconstructed.chunkReadOnly());
      requireByteExact(
          chunkNo, "primary", ByteBuffer.wrap(primaryBytes), reconstructed.primaryReadOnly());
      requireByteExact(
          chunkNo, "secondary", ByteBuffer.wrap(secondaryBytes), reconstructed.secondaryReadOnly());
      timers.stop(BackfillTimers.Phase.RECONSTRUCT, mark);

      mark = timers.start();
      long durabilityBefore = storeDurabilityNanos.getAsLong();
      for (DecodedBlock block : decoded) {
        accumulator.accept(block.toBlockSource());
      }
      timers.stop(BackfillTimers.Phase.RANGE_APPEND, mark);

      mark = timers.start();
      appendDigestsOnce(
          chunkNo,
          new ImmutableDigestCache.Trio(
              sha256(chunkBytes), sha256(primaryBytes), sha256(secondaryBytes)));
      timers.stop(BackfillTimers.Phase.DIGEST_APPEND, mark);

      // Batch durability: the range store becomes durable HERE (data force, then the checkpoint),
      // before the cursor can say the chunk is done.
      mark = timers.start();
      commit.commit();
      timers.stop(BackfillTimers.Phase.RANGE_COMMIT, mark);
      timers.chargeDurability(storeDurabilityNanos, durabilityBefore);

      // Last: a crash before this line leaves the cursor one chunk behind the stores, which the
      // idempotent steps above absorb on the next run.
      mark = timers.start();
      // ZD92: no block has been seen yet (the leading chunks were all skipped/empty), so there is
      // no block number or hash to persist; the cursor stays absent and a resume re-walks the
      // empty chunks, which the idempotent digest-append step absorbs.
      if (lastBlockNo >= 0) {
        new BackfillCursor(
                chunkNo,
                lastBlockNo,
                lastHash,
                accumulator.openRangeStart(),
                accumulator.pendingSnapshot())
            .save(cursorPath);
      }
      timers.stop(BackfillTimers.Phase.CURSOR_SAVE, mark);
      timers.progress(
          progressSink,
          PROGRESS_INTERVAL_NANOS,
          chunkNo,
          chunkNo - startChunk + 1,
          blocksProcessed,
          bytesProcessed);
    }

    return new Result(
        Math.max(0, toChunkInclusive - startChunk + 1),
        blocksProcessed,
        txHashesExtracted,
        bytesProcessed,
        Duration.between(started, Instant.now()));
  }

  /**
   * The accumulator for this run. The range store's {@code settledEnd()} is the first range not yet
   * closed; the cursor's open-range entries belong to it only if the cursor was saved at exactly
   * that point. A cursor behind the store (crash before the save) holds entries of ranges the store
   * already has, which are dropped; a cursor ahead of the store means store data was lost.
   */
  private TxRangeAccumulator resumeAccumulator(Optional<BackfillCursor> cursor) throws IOException {
    long settled = rangeStore.settledEnd();
    if (cursor.isEmpty()) {
      return new TxRangeAccumulator(rangeStore, settled);
    }
    BackfillCursor c = cursor.get();
    if (c.openRangeStart() > settled) {
      throw new IOException(
          "backfill.cursor is ahead of the range store (open range "
              + c.openRangeStart()
              + " > settledEnd "
              + settled
              + "): store data was lost - refusing to guess; rebuild the store and the cursor");
    }
    return c.openRangeStart() == settled
        ? new TxRangeAccumulator(rangeStore, settled, c.openEntries())
        : new TxRangeAccumulator(rangeStore, settled);
  }

  /**
   * Append {@code trio} as chunk {@code chunkNo}, unless the cache already holds it (a crash
   * between this append and the cursor save). An existing entry must equal the computed trio.
   */
  private void appendDigestsOnce(long chunkNo, ImmutableDigestCache.Trio trio) throws IOException {
    long held = digestCache.contiguousFrom0();
    if (held < chunkNo) {
      // ZD93: the cache is behind the run; append would refuse with an IllegalArgumentException
      // that escapes the CLI's IOException handling.
      throw new IOException(
          "digest cache holds chunks [0, "
              + held
              + ") but the run reached chunk "
              + chunkNo
              + ": the cache is behind the cursor/start chunk - rebuild it or start from chunk "
              + held);
    }
    if (held == chunkNo) {
      digestCache.append(chunkNo, trio);
      return;
    }
    for (ImmutableDigestCache.DigestKind kind : ImmutableDigestCache.DigestKind.values()) {
      byte[] stored = digestCache.digest(chunkNo, kind).orElse(null);
      if (!Arrays.equals(stored, trio.digest(kind))) {
        throw new IOException(
            "digest cache already holds a different " + kind + " digest for chunk " + chunkNo);
      }
    }
  }

  private void verifyDigest(String fileName, byte[] bytes) {
    DigestList.verify(digestList, fileName, HexFormat.of().formatHex(sha256(bytes)));
  }

  private static void requireByteExact(
      long chunkNo, String what, ByteBuffer expected, ByteBuffer actual) throws IOException {
    if (!expected.equals(actual)) {
      throw new IOException(
          "chunk "
              + chunkNo
              + "'s "
              + what
              + " does not reconstruct byte-exact from its own blocks (OQ-1a check failed) —"
              + " expected "
              + expected.remaining()
              + " bytes, reconstructed "
              + actual.remaining()
              + " bytes");
    }
  }

  private static byte[] sha256(byte[] data) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(data);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 must be available on every supported JVM", e);
    }
  }

  /** Free space the work filesystem needs for the stores and the cursor (they are small). */
  private static final long WORK_FLOOR_BYTES = 64L * 1024 * 1024;

  /**
   * What the tool holds at once: one archive extracted on the temporary filesystem, sized on the
   * worst-case chunk and not on the average. It does not scale with the span, because one archive
   * is held at a time and is deleted before the next download.
   */
  static long requiredTempBytes() {
    return requiredTempBytes(1);
  }

  /** The same worst case for {@code slots} archives unpacked at once (parallel fetch). */
  static long requiredTempBytes(int slots) {
    return WORST_CASE_CHUNK_BYTES * slots;
  }

  static void requireSpace(Path dir, long usable, long needed, String what) throws IOException {
    if (usable < needed) {
      throw new IOException(
          "disk pre-flight failed: "
              + what
              + " filesystem of "
              + dir
              + " has "
              + usable
              + " usable bytes, needs "
              + needed
              + " (a floor, not a guarantee) — aborting before downloading anything");
    }
  }

  /**
   * Abort before downloading anything if the filesystems the tool writes to are too small (draft
   * §7.5 "Pre-flight free-space check before backfill. Abort below a floor."): the temporary
   * directory (one archive's extraction, {@link MithrilCdnClient}) and the cursor directory (the
   * small stores).
   */
  private void diskPreflight(long chunksToProcess) throws IOException {
    if (chunksToProcess <= 0) {
      return;
    }
    Path dir = cursorPath.toAbsolutePath().getParent();
    if (dir != null) {
      Files.createDirectories(dir);
      requireSpace(dir, Files.getFileStore(dir).getUsableSpace(), WORK_FLOOR_BYTES, "work");
    }
    Path tmp = Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath();
    requireSpace(
        tmp, Files.getFileStore(tmp).getUsableSpace(), requiredTempBytes(fetchSlots), "temporary");
  }
}
