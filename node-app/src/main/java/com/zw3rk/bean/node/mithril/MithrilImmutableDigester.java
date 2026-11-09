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

import com.zw3rk.bean.storage.ImmutableDb;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * The bean-native Mithril <b>immutable digester</b>: reconstructs each cardano-node {@code
 * ImmutableDB} chunk trio from bean's own settled store, SHA-256s the three files, and folds the
 * per-file digests into the {@code CardanoDatabaseMerkleRoot} — the produce side of what bean's
 * client already verifies ({@link CardanoDatabaseDigests} + {@link MithrilMmr}). This is design
 * phase S2 ({@code lode/plan/bean-native-mithril.md} §2), the last data gap before bean can sign a
 * {@code CardanoDatabase} beacon without a cardano-node-format immutable DB.
 *
 * <h2>What it computes (upstream {@code cardano_immutable_digester::compute_merkle_tree})</h2>
 *
 * For every immutable file {@code ≤ beacon.immutable_file_number} — {@code NNNNN.chunk}, {@code
 * NNNNN.primary}, {@code NNNNN.secondary} — the leaf is {@code hex(SHA-256(file_bytes))}; leaves
 * are ordered by {@code (number, .chunk < .primary < .secondary)} and combined by the MMR into the
 * signed root. bean reconstructs the file bytes from its store ({@link ImmutableFileReconstructor})
 * rather than reading a cardano-node directory, so it needs no second on-disk copy.
 *
 * <h2>Coverage &amp; completeness</h2>
 *
 * The digester reconstructs a <b>contiguous</b> range of chunks it holds <b>every</b> block for. A
 * from-genesis store satisfies this by construction; a snapshot-bootstrapped store that starts
 * mid-history holds only chunks above its first block and must not be digested from chunk 0 (a
 * partial first chunk would hash to the wrong bytes — {@link #reconstructChunk} rejects any block
 * that does not belong to the requested chunk, and {@link #digest} refuses a range whose first
 * bucket is missing its opening block). EBB classification of a deep Byron chunk needs the Byron
 * codec (an S2 residual, {@code lode/research/mithril/REVIEW.md} OQ-1a); for the Conway-and-later
 * blocks bean's store holds, every block is a regular block.
 */
public final class MithrilImmutableDigester {

  private final ImmutableChunkInfo info;

  public MithrilImmutableDigester(ImmutableChunkInfo info) {
    this.info = info;
  }

  /**
   * The result of a range digest: the per-file digests and the {@code CardanoDatabaseMerkleRoot}.
   */
  public record Result(Map<String, String> digests, String rootHex) {
    public Result {
      digests = Map.copyOf(digests);
    }
  }

  /**
   * The immutable file name {@code NNNNN.<ext>} (at least 5 zero-padded digits, upstream's format).
   */
  public static String fileName(long chunkNo, String ext) {
    return String.format(java.util.Locale.ROOT, "%05d", chunkNo) + "." + ext;
  }

  /**
   * Reconstruct one chunk's trio from an explicit block list (chain order). Every block must belong
   * to {@code chunkNo}; a block from another chunk is a programming error (a mis-bucketed block
   * would silently corrupt the file).
   *
   * @param sealed whether the chunk is complete (below the tip) — a Mithril beacon only digests
   *     sealed chunks, so this is {@code true} for the digest path; the open tip chunk uses {@code
   *     false}
   */
  public ImmutableFileReconstructor.Trio reconstructChunk(
      long chunkNo, List<ImmutableBlock> blocks, boolean sealed) {
    for (ImmutableBlock b : blocks) {
      long owner = b.chunkNo(info);
      if (owner != chunkNo) {
        throw new IllegalArgumentException(
            "block (slot " + b.slot() + ") belongs to chunk " + owner + ", not " + chunkNo);
      }
    }
    return ImmutableFileReconstructor.reconstruct(blocks, info, sealed);
  }

  /**
   * Reconstruct one chunk's trio directly from bean's settled store: collect every block whose slot
   * lands in {@code chunkNo} (in chain order) and frame the three files. Completeness of a single
   * chunk is the caller's concern (an open tip chunk must pass {@code sealed = false}; a
   * front-pruned partial chunk would hash wrong) — {@link #digest} is the guarded, range-oriented
   * entry point.
   *
   * @throws IllegalArgumentException if the store holds no block for {@code chunkNo}
   */
  public ImmutableFileReconstructor.Trio reconstructChunk(
      ImmutableDb db, long chunkNo, boolean sealed) {
    List<ImmutableBlock> blocks = new ArrayList<>();
    byte[] cursor = null;
    while (true) {
      Optional<ImmutableDb.StoredBlock> next = db.next(cursor);
      if (next.isEmpty()) {
        break;
      }
      ImmutableDb.StoredBlock block = next.get();
      cursor = block.hash();
      long owner = info.chunkNoOfSlot(block.slotNo());
      if (owner < chunkNo) {
        continue;
      }
      if (owner > chunkNo) {
        break; // slots are ascending — past the chunk
      }
      blocks.add(IncrementalTrioDigester.classify(block));
    }
    if (blocks.isEmpty()) {
      throw new IllegalArgumentException("no blocks for chunk " + chunkNo + " in the store");
    }
    return reconstructChunk(chunkNo, blocks, sealed);
  }

  /**
   * The three {@code {fileName -> lowercase-hex SHA-256}} entries for one reconstructed chunk trio,
   * inserted into {@code into} in {@code chunk, primary, secondary} order.
   */
  public void putChunkDigests(
      long chunkNo, ImmutableFileReconstructor.Trio trio, Map<String, String> into) {
    into.put(fileName(chunkNo, "chunk"), hex(trio.sha256Chunk()));
    into.put(fileName(chunkNo, "primary"), hex(trio.sha256Primary()));
    into.put(fileName(chunkNo, "secondary"), hex(trio.sha256Secondary()));
  }

  /**
   * Digest a contiguous chunk range {@code [fromChunk, toChunk]} of bean's settled store into a
   * {@link Result}: reconstruct every chunk, SHA-256 its three files, and fold the digests into the
   * root. {@code toChunk} is the Mithril beacon's {@code immutable_file_number}. All chunks in
   * range are treated as sealed.
   *
   * <p><b>Completeness is checked, not assumed.</b> bean's {@link ImmutableDb} is append-only and
   * contiguous by block number (an {@code append} of anything but {@code tip+1} throws) and prunes
   * only whole segments off the <em>front</em>, so the only way a chunk in range can be partial is
   * a front-prune/snapshot-bootstrap that dropped its earlier blocks, or a settled frontier that
   * has not yet reached the end of {@code toChunk}. Both are rejected up front from the store's
   * frontier.
   *
   * @throws IllegalStateException if the store does not fully cover the requested range
   */
  public Result digest(ImmutableDb db, long fromChunk, long toChunk) {
    if (toChunk < fromChunk) {
      throw new IllegalArgumentException("empty chunk range: " + fromChunk + " > " + toChunk);
    }
    requireCovers(db, fromChunk, toChunk);
    long firstChunk = info.chunkNoOfSlot(db.firstSlot().orElseThrow());
    Map<Long, List<ImmutableBlock>> byChunk = collect(db, fromChunk, toChunk);
    Map<String, String> digests = new TreeMap<>();
    for (long chunkNo = fromChunk; chunkNo <= toChunk; chunkNo++) {
      List<ImmutableBlock> blocks = byChunk.get(chunkNo);
      // ZD21: a chunk the chain skipped (no block landed in it) is an empty-file trio, exactly as
      // IncrementalTrioDigester.extend builds it; requireCovers already proved the store brackets
      // the range, so an interior empty bucket is a skipped chunk, not a gap.
      boolean empty = blocks == null || blocks.isEmpty();
      if (empty && chunkNo <= firstChunk) {
        // Nothing precedes this chunk, so it is not a skipped chunk but a store that does not
        // start where the range does.
        throw new IllegalStateException(
            "no blocks for chunk " + chunkNo + " in range [" + fromChunk + ", " + toChunk + "]");
      }
      ImmutableFileReconstructor.Trio trio =
          empty
              ? new ImmutableFileReconstructor.Trio(
                  new byte[0],
                  ImmutableFileReconstructor.primaryBytes(List.of(), info, true),
                  new byte[0])
              : reconstructChunk(chunkNo, blocks, true);
      putChunkDigests(chunkNo, trio, digests);
    }
    return new Result(digests, CardanoDatabaseDigests.rootHexFromDigests(digests));
  }

  /**
   * Verify bean's store fully covers {@code [fromChunk, toChunk]} from its retained frontier. The
   * opening chunk is complete iff the store retains from at or before its first slot ({@code
   * fromChunk == 0} needs genesis; else the first retained block must sit in an earlier chunk). The
   * closing chunk is complete iff the settled tip has advanced past {@code toChunk}.
   */
  private void requireCovers(ImmutableDb db, long fromChunk, long toChunk) {
    if (db.tipSlot().isEmpty()) {
      throw new IllegalStateException("store is empty — nothing to digest");
    }
    long firstChunk = info.chunkNoOfSlot(db.firstSlot().orElseThrow());
    long tipChunk = info.chunkNoOfSlot(db.tipSlot().orElseThrow());
    if (fromChunk == 0) {
      if (!db.holdsGenesis()) {
        throw new IllegalStateException(
            "cannot digest from chunk 0: the store does not hold genesis (front-pruned/snapshot"
                + " bootstrap) — its first retained block is in chunk "
                + firstChunk);
      }
    } else if (firstChunk >= fromChunk) {
      throw new IllegalStateException(
          "chunk "
              + fromChunk
              + " is partial: the store's earliest block is in chunk "
              + firstChunk
              + " (need an earlier block to guarantee the opening chunk is complete)");
    }
    if (tipChunk <= toChunk) {
      throw new IllegalStateException(
          "chunk "
              + toChunk
              + " is not fully settled: the store's settled tip is in chunk "
              + tipChunk
              + " (need the tip beyond "
              + toChunk
              + " so the closing chunk is complete)");
    }
  }

  /**
   * Walk bean's settled store in chain order and bucket the blocks of chunks {@code [fromChunk,
   * toChunk]}. Contiguity + whole-segment front-pruning (guarded by {@link #requireCovers}) make
   * every in-range chunk complete, so a straight bucketing is sound.
   */
  private Map<Long, List<ImmutableBlock>> collect(ImmutableDb db, long fromChunk, long toChunk) {
    Map<Long, List<ImmutableBlock>> byChunk = new LinkedHashMap<>();
    byte[] cursor = null; // null → first retained block
    while (true) {
      Optional<ImmutableDb.StoredBlock> next = db.next(cursor);
      if (next.isEmpty()) {
        break;
      }
      ImmutableDb.StoredBlock block = next.get();
      cursor = block.hash();
      long chunkNo = info.chunkNoOfSlot(block.slotNo());
      if (chunkNo < fromChunk) {
        continue; // below the range — skip
      }
      if (chunkNo > toChunk) {
        break; // past the range — done (blocks are slot-ascending)
      }
      byChunk
          .computeIfAbsent(chunkNo, k -> new ArrayList<>())
          .add(IncrementalTrioDigester.classify(block));
    }
    return byChunk;
  }

  private static String hex(byte[] digest) {
    return HexFormat.of().formatHex(digest);
  }
}
