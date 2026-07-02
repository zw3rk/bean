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
package com.zw3rk.bean.index.ingest;

import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * The fast offline backfill (ADR-0011, Tier&nbsp;0): scan a co-located bean node's settled block
 * store ({@link ImmutableDb} — already offset-indexed on disk) in block order and roll each block
 * forward into the index, far cheaper than re-streaming over the network. The live tip + rollbacks
 * are then followed via chain-sync (the same {@link ChainEvent} pipeline). Block decode is
 * pluggable ({@link BlockDecoder}); {@link #conway()} parses the era-tagged block via {@link
 * BlockView}.
 */
public final class ImmutableDbBackfill {

  private ImmutableDbBackfill() {}

  /** Decode a stored block into an {@link IngestBlock}, or empty to skip it (e.g. non-Conway). */
  @FunctionalInterface
  public interface BlockDecoder {
    Optional<IngestBlock> decode(StoredBlock block);
  }

  /**
   * The canonical Cardano decoder: Conway plus guarded Dijkstra ranking-block carriers; older eras
   * remain the responsibility of {@link MultiEraBlockDecoder#allEras()}.
   */
  public static BlockDecoder conway() {
    return cardano();
  }

  /**
   * The canonical Cardano decoder: Conway + guarded Dijkstra ranking-block carriers via {@link
   * CardanoBlockDecode} (capturing the staged Leios ranking block), enriched with the block-producer
   * pool id (the ledger-accounting reward-calc input) so the from-genesis backfill still tallies
   * per-pool blocks-produced — the header carries it, so historical blocks get an issuer like the
   * live-follow path.
   */
  public static BlockDecoder cardano() {
    return sb ->
        CardanoBlockDecode.decode(sb.body(), new IndexPoint(sb.slotNo(), sb.hash()), sb.blockNo())
            .map(
                b ->
                    new IngestBlock(
                        b.point(),
                        b.blockNo(),
                        b.transactions(),
                        b.protoMajor(),
                        b.protoMinor(),
                        MultiEraBlockDecoder.issuerPoolId(sb.body()),
                        b.rbLeios()));
  }

  /** Backfill every settled block with the default Conway decoder; returns the count applied. */
  public static long run(ImmutableDb db, IndexIngestor ingestor) {
    return run(db, ingestor, conway());
  }

  /** Backfill every settled block in block-number order; returns the count rolled forward. */
  public static long run(ImmutableDb db, IndexIngestor ingestor, BlockDecoder decoder) {
    return run(db, ingestor, decoder, null);
  }

  /**
   * Backfill the settled blocks <b>after</b> {@code resumeAfter} (null = from the start), in
   * block-number order; returns the count rolled forward. This is the snapshot-bootstrap tail-fold:
   * when the index was seeded from a node ledger snapshot (see {@code SnapshotBootstrap}) its tip
   * is already the snapshot point, and {@link com.zw3rk.bean.index.InMemoryIndex#apply}
   * rejects a block at or before the tip — so the pre-snapshot blocks must be skipped and only the
   * local store's post-snapshot tail folded (far cheaper than re-streaming it over the network).
   */
  public static long run(
      ImmutableDb db, IndexIngestor ingestor, BlockDecoder decoder, IndexPoint resumeAfter) {
    return run(db, ingestor::ingestBackfill, decoder, resumeAfter);
  }

  /**
   * Backfill into an arbitrary {@code sink} (the off-heap from-genesis path folds straight into an
   * {@code OffHeapIndex} via {@code off::apply}, bypassing the on-heap {@link IndexIngestor}). Same
   * block-order, resume-after, and decode semantics as the {@link IndexIngestor} overload.
   */
  public static long run(
      ImmutableDb db,
      java.util.function.Consumer<IngestBlock> sink,
      BlockDecoder decoder,
      IndexPoint resumeAfter) {
    return run(db, sink, decoder, resumeAfter, null);
  }

  /**
   * As the {@code resumeAfter} overload but <b>bounded above</b>: fold only the blocks in the range
   * {@code (resumeAfter, upToInclusive]} (both nullable — {@code resumeAfter == null} folds from
   * the start, {@code upToInclusive == null} folds through the settled tip, i.e. the plain
   * overload).
   *
   * <p>The bounded form backs the accounting bootstrap catch-up ({@code
   * com.zw3rk.bean.index.AccountingBootstrapCatchup}): a persisted index already sits at a
   * tip {@code T} ahead of a freshly seeded accounting projection, so the projection is folded over
   * the settled store from its seed point <em>only up to {@code T}</em>. The index's live-follow
   * tail then continues the projection monotonically past {@code T} through the ingest bus, with no
   * double-apply. Since blocks are slot-ordered, scanning stops at the first block past {@code
   * upToInclusive}.
   */
  public static long run(
      ImmutableDb db,
      java.util.function.Consumer<IngestBlock> sink,
      BlockDecoder decoder,
      IndexPoint resumeAfter,
      IndexPoint upToInclusive) {
    Optional<StoredBlock> tip = db.tip();
    if (tip.isEmpty()) {
      return 0;
    }
    IndexPoint tipPoint = new IndexPoint(tip.get().slotNo(), tip.get().hash());
    if (resumeAfter != null && tipPoint.compareTo(resumeAfter) <= 0) {
      return 0;
    }
    long tipNo = tip.get().blockNo();
    long firstNo = tipNo - db.size() + 1; // blocks are contiguous (append enforces +1)
    long total = tipNo - firstNo + 1;
    long startNanos = System.nanoTime();
    long applied = 0;
    long lastLogged = 0;
    long lastSlot = 0;
    for (long n = firstNo; n <= tipNo; n++) {
      long scanned = n - firstNo + 1;
      if (scanned - lastLogged >= PROGRESS_BLOCKS) {
        lastLogged = scanned;
        logProgress(scanned, total, applied, lastSlot, startNanos);
      }
      Optional<StoredBlock> sb = db.atNumber(n);
      if (sb.isEmpty()) {
        continue;
      }
      Optional<IngestBlock> block = decoder.decode(sb.get());
      if (block.isPresent()) {
        IndexPoint point = block.get().point();
        if (resumeAfter != null && point.compareTo(resumeAfter) <= 0) {
          continue; // already covered by the snapshot prefix the index was seeded with
        }
        if (upToInclusive != null && point.compareTo(upToInclusive) > 0) {
          break; // reached the upper bound; the tail beyond it is the caller's to continue
        }
        sink.accept(block.get());
        applied++;
        lastSlot = point.slot();
      }
    }
    return applied;
  }

  /**
   * Fold only the canonical tail {@code (resumeAfter, stopAt]} from the settled store.
   *
   * <p>This is used to repair projection bundles whose persisted tip lags the already-durable
   * chain index. Both boundary points must be present in the retained ImmutableDB window so a
   * repair cannot silently skip a pruned gap.
   */
  public static long runUntil(
      ImmutableDb db,
      java.util.function.Consumer<IngestBlock> sink,
      BlockDecoder decoder,
      IndexPoint resumeAfter,
      IndexPoint stopAt) {
    Objects.requireNonNull(db, "db");
    Objects.requireNonNull(sink, "sink");
    Objects.requireNonNull(decoder, "decoder");
    Objects.requireNonNull(stopAt, "stopAt");
    Optional<StoredBlock> tip = db.tip();
    if (tip.isEmpty()) {
      throw new IllegalStateException("cannot fold projection tail: ImmutableDB is empty");
    }
    long tipNo = tip.get().blockNo();
    long firstNo = tipNo - db.size() + 1;
    long stopNo = requireBlockNo(db, stopAt, "target");
    if (stopNo < firstNo || stopNo > tipNo) {
      throw new IllegalStateException(
          "cannot fold projection tail to "
              + stopAt
              + ": target is outside retained ImmutableDB range "
              + firstNo
              + ".."
              + tipNo);
    }
    long startNo = firstNo;
    if (resumeAfter != null) {
      long resumeNo = requireBlockNo(db, resumeAfter, "resume");
      if (resumeNo < firstNo || resumeNo > tipNo) {
        throw new IllegalStateException(
            "cannot fold projection tail after "
                + resumeAfter
                + ": resume point is outside retained ImmutableDB range "
                + firstNo
                + ".."
                + tipNo);
      }
      if (resumeNo >= stopNo) {
        return 0;
      }
      startNo = resumeNo + 1;
    }
    long applied = 0;
    boolean reachedStop = false;
    for (long n = startNo; n <= stopNo; n++) {
      Optional<StoredBlock> sb = db.atNumber(n);
      if (sb.isEmpty()) {
        throw new IllegalStateException("ImmutableDB is missing retained block number " + n);
      }
      Optional<IngestBlock> block = decoder.decode(sb.get());
      if (block.isEmpty()) {
        continue;
      }
      sink.accept(block.get());
      applied++;
      if (block.get().point().equals(stopAt)) {
        reachedStop = true;
      }
    }
    if (!reachedStop) {
      throw new IllegalStateException(
          "cannot fold projection tail to "
              + stopAt
              + ": decoder did not produce the target block");
    }
    return applied;
  }

  private static long requireBlockNo(ImmutableDb db, IndexPoint point, String label) {
    OptionalLong blockNo = db.blockNo(point.hash());
    if (blockNo.isEmpty()) {
      throw new IllegalStateException(
          "cannot fold projection tail: " + label + " point " + point + " is not in ImmutableDB");
    }
    StoredBlock block =
        db.atNumber(blockNo.getAsLong())
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "cannot fold projection tail: "
                            + label
                            + " point "
                            + point
                            + " index entry has no block bytes"));
    IndexPoint actual = new IndexPoint(block.slotNo(), block.hash());
    if (!actual.equals(point)) {
      throw new IllegalStateException(
          "cannot fold projection tail: "
              + label
              + " point "
              + point
              + " does not match ImmutableDB block "
              + actual);
    }
    return blockNo.getAsLong();
  }

  /**
   * Live-following backfill (#129, ADR-0021): fold blocks as the {@link ImmutableDb} <b>grows</b> —
   * a concurrent {@code FromGenesisSyncMain} writes (and, with {@code --history-retention},
   * truncates <em>behind</em>) the db while this folds the window into the index. This is
   * "fold-during-sync": the index never needs the whole chain on disk at once, only the retention
   * window.
   *
   * <p>Each pass folds {@code max(lastFolded+1, firstNo) .. tip}, then re-reads the (grown) tip; it
   * returns when {@code syncing} reports the writer is done <em>and</em> the fold has caught the
   * tip. The fold is decode-only and outruns the validating writer, so with an adequate window it
   * stays ahead of the prune horizon; if it ever falls behind ({@code lastFolded+1 < firstNo}) the
   * pruned blocks are irrecoverable and it throws, telling the operator to widen the window.
   *
   * @param syncing true while the writer is still appending; once it returns false and the fold has
   *     reached the tip, the live fold completes.
   * @param pollMillis idle sleep between tip re-reads when caught up but still syncing.
   */
  public static long runLive(
      ImmutableDb db,
      java.util.function.Consumer<IngestBlock> sink,
      BlockDecoder decoder,
      java.util.function.BooleanSupplier syncing,
      long pollMillis) {
    long startNanos = System.nanoTime();
    long lastFolded = -1; // highest block number folded so far (-1 = none)
    long applied = 0;
    long lastSlot = 0;
    long lastLogged = 0;
    while (true) {
      Optional<StoredBlock> tip = db.tip();
      long tipNo = tip.map(StoredBlock::blockNo).orElse(-1L);
      if (tipNo <= lastFolded) {
        if (!syncing.getAsBoolean()) {
          return applied; // writer done and we are caught up
        }
        sleep(pollMillis); // caught up but more is coming
        continue;
      }
      long firstNo = tipNo - db.size() + 1; // blocks are contiguous (append enforces +1)
      if (lastFolded >= 0 && lastFolded + 1 < firstNo) {
        throw new IllegalStateException(
            "live backfill fell behind the prune horizon: folded through "
                + lastFolded
                + " but the db now starts at "
                + firstNo
                + " — widen --history-retention");
      }
      for (long n = Math.max(lastFolded + 1, firstNo); n <= tipNo; n++) {
        lastFolded = n;
        Optional<StoredBlock> sb = db.atNumber(n);
        if (sb.isEmpty()) {
          continue;
        }
        Optional<IngestBlock> block = decoder.decode(sb.get());
        if (block.isPresent()) {
          sink.accept(block.get());
          applied++;
          lastSlot = block.get().point().slot();
          if (applied - lastLogged >= PROGRESS_BLOCKS) {
            lastLogged = applied;
            logProgress(applied, tipNo, applied, lastSlot, startNanos);
          }
        }
      }
    }
  }

  private static void sleep(long millis) {
    if (millis <= 0) {
      return;
    }
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted while live-following the block store", e);
    }
  }

  /**
   * Log a backfill progress line every {@link #PROGRESS_BLOCKS} blocks (a from-genesis fold is
   * long).
   */
  private static final long PROGRESS_BLOCKS = 250_000;

  private static void logProgress(
      long scanned, long total, long applied, long lastSlot, long startNanos) {
    double secs = (System.nanoTime() - startNanos) / 1e9;
    long rate = (long) (scanned / Math.max(secs, 0.001));
    long etaSec = rate > 0 ? (total - scanned) / rate : 0;
    System.out.printf(
        "[backfill] %,d/%,d blocks (%.1f%%) · %,d blk/s · ETA %dm%02ds · %,d applied · slot %,d%n",
        scanned, total, 100.0 * scanned / total, rate, etaSec / 60, etaSec % 60, applied, lastSlot);
  }
}
