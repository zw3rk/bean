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
import com.zw3rk.bean.storage.api.SettledBlockReader;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * The fast offline backfill (ADR-0011, Tier&nbsp;0): scan a co-located bean node's settled block
 * store (already offset-indexed on disk) in block order and roll each block forward into the index,
 * far cheaper than re-streaming over the network. The live tip + rollbacks are then followed via
 * chain-sync (the same {@link ChainEvent} pipeline). Block decode is pluggable ({@link
 * BlockDecoder}); {@link #conway()} parses the era-tagged block via {@link BlockView}.
 */
public final class ImmutableDbBackfill {

  private ImmutableDbBackfill() {}

  /** Decode a stored block into an {@link IngestBlock}, or empty to skip it (e.g. non-Conway). */
  @FunctionalInterface
  public interface BlockDecoder {
    Optional<IngestBlock> decode(SettledBlockReader.Block block);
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
   * CardanoBlockDecode} (capturing the staged Leios ranking block), enriched with the
   * block-producer pool id (the ledger-accounting reward-calc input) so the from-genesis backfill
   * still tallies per-pool blocks-produced — the header carries it, so historical blocks get an
   * issuer like the live-follow path.
   */
  public static BlockDecoder cardano() {
    return block -> {
      byte[] body = block.bodyCbor();
      return CardanoBlockDecode.decode(
              body, new IndexPoint(block.point().slot(), block.point().hash()), block.blockNumber())
          .map(
              decoded ->
                  new IngestBlock(
                      decoded.point(),
                      decoded.blockNo(),
                      decoded.transactions(),
                      decoded.protoMajor(),
                      decoded.protoMinor(),
                      MultiEraBlockDecoder.issuerPoolId(body),
                      decoded.rbLeios()));
    };
  }

  /** Backfill every settled block with the default Conway decoder; returns the count applied. */
  public static long run(SettledBlockReader reader, IndexIngestor ingestor) {
    return run(reader, ingestor, conway());
  }

  /** Backfill every settled block in block-number order; returns the count rolled forward. */
  public static long run(SettledBlockReader reader, IndexIngestor ingestor, BlockDecoder decoder) {
    return run(reader, ingestor, decoder, null);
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
      SettledBlockReader reader,
      IndexIngestor ingestor,
      BlockDecoder decoder,
      IndexPoint resumeAfter) {
    return run(reader, ingestor::ingestBackfill, decoder, resumeAfter);
  }

  /**
   * Backfill into an arbitrary {@code sink} (the off-heap from-genesis path folds straight into an
   * {@code OffHeapIndex} via {@code off::apply}, bypassing the on-heap {@link IndexIngestor}). Same
   * block-order, resume-after, and decode semantics as the {@link IndexIngestor} overload.
   */
  public static long run(
      SettledBlockReader reader,
      java.util.function.Consumer<IngestBlock> sink,
      BlockDecoder decoder,
      IndexPoint resumeAfter) {
    return run(reader, sink, decoder, resumeAfter, null);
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
      SettledBlockReader reader,
      java.util.function.Consumer<IngestBlock> sink,
      BlockDecoder decoder,
      IndexPoint resumeAfter,
      IndexPoint upToInclusive) {
    Optional<SettledBlockReader.Block> tip = reader.tip();
    if (tip.isEmpty()) {
      return 0;
    }
    IndexPoint tipPoint =
        new IndexPoint(tip.orElseThrow().point().slot(), tip.orElseThrow().point().hash());
    if (resumeAfter != null && tipPoint.compareTo(resumeAfter) <= 0) {
      return 0;
    }
    long total = reader.size();
    long startNanos = System.nanoTime();
    long applied = 0;
    long scanned = 0;
    long lastLogged = 0;
    long lastSlot = 0;
    SettledBlockReader.Cursor cursor = reader.firstCursor();
    while (true) {
      SettledBlockReader.CursorRead cursorRead = reader.read(cursor);
      SettledBlockReader.Block stored;
      SettledBlockReader.Cursor following = null;
      if (cursorRead instanceof SettledBlockReader.Next next) {
        stored = next.block();
        following = next.nextCursor();
      } else if (cursorRead instanceof SettledBlockReader.TerminalBlock terminal) {
        stored = terminal.block();
      } else if (cursorRead instanceof SettledBlockReader.EndOfStream) {
        break;
      } else {
        throw new IllegalStateException("settled scan started before its retained floor");
      }
      scanned++;
      if (scanned - lastLogged >= PROGRESS_BLOCKS) {
        lastLogged = scanned;
        logProgress(scanned, total, applied, lastSlot, startNanos);
      }
      Optional<IngestBlock> block = decoder.decode(stored);
      if (block.isPresent()) {
        IndexPoint point = block.get().point();
        if (resumeAfter != null && point.compareTo(resumeAfter) <= 0) {
          // already covered by the snapshot prefix the index was seeded with
        } else if (upToInclusive != null && point.compareTo(upToInclusive) > 0) {
          break; // reached the upper bound; the tail beyond it is the caller's to continue
        } else {
          sink.accept(block.get());
          applied++;
          lastSlot = point.slot();
        }
      }
      if (following == null) {
        break;
      }
      cursor = following;
    }
    return applied;
  }

  /**
   * Fold only the canonical tail {@code (resumeAfter, stopAt]} from the settled store.
   *
   * <p>This is used to repair projection bundles whose persisted tip lags the already-durable chain
   * index. Both boundary points must be present in the retained ImmutableDB window so a repair
   * cannot silently skip a pruned gap.
   */
  public static long runUntil(
      SettledBlockReader reader,
      java.util.function.Consumer<IngestBlock> sink,
      BlockDecoder decoder,
      IndexPoint resumeAfter,
      IndexPoint stopAt) {
    Objects.requireNonNull(reader, "reader");
    Objects.requireNonNull(sink, "sink");
    Objects.requireNonNull(decoder, "decoder");
    Objects.requireNonNull(stopAt, "stopAt");
    Optional<SettledBlockReader.Block> tip = reader.tip();
    if (tip.isEmpty()) {
      throw new IllegalStateException("cannot fold projection tail: ImmutableDB is empty");
    }
    long tipNo = tip.orElseThrow().blockNumber();
    long firstNo = reader.firstCursor().nextBlockNumber();
    long stopNo = requireBlockNo(reader, stopAt, "target");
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
      long resumeNo = requireBlockNo(reader, resumeAfter, "resume");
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
    long blockNumber = startNo;
    while (true) {
      long currentBlockNumber = blockNumber;
      SettledBlockReader.Block stored =
          reader
              .read(currentBlockNumber)
              .orElseThrow(
                  () ->
                      new IllegalStateException(
                          "ImmutableDB is missing retained block number " + currentBlockNumber));
      Optional<IngestBlock> block = decoder.decode(stored);
      if (block.isEmpty()) {
        // The target still has to be produced by the decoder; intermediate unsupported blocks skip.
      } else {
        sink.accept(block.get());
        applied++;
        if (block.get().point().equals(stopAt)) {
          reachedStop = true;
        }
      }
      if (blockNumber == stopNo) {
        break;
      }
      blockNumber = Math.addExact(blockNumber, 1);
    }
    if (!reachedStop) {
      throw new IllegalStateException(
          "cannot fold projection tail to "
              + stopAt
              + ": decoder did not produce the target block");
    }
    return applied;
  }

  private static long requireBlockNo(SettledBlockReader reader, IndexPoint point, String label) {
    OptionalLong blockNo = reader.blockNumber(point.hash());
    if (blockNo.isEmpty()) {
      throw new IllegalStateException(
          "cannot fold projection tail: " + label + " point " + point + " is not in ImmutableDB");
    }
    SettledBlockReader.Block block =
        reader
            .read(blockNo.getAsLong())
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "cannot fold projection tail: "
                            + label
                            + " point "
                            + point
                            + " index entry has no block bytes"));
    IndexPoint actual = new IndexPoint(block.point().slot(), block.point().hash());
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
