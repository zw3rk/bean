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

import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Reads the CardanoTransactions tail — the settled-to-{@code bn} window — from one fork-consistent
 * snapshot of bean's selected chain (plan §5 MW3, REVIEW M4): every range {@link TxRangeRootStore}
 * does not yet hold, for a signature attempt to pass to {@link TxRangeRootStore#rootWithTail}.
 *
 * <h2>Fork consistency (M4)</h2>
 *
 * <p>{@code ChainDb}'s volatile fragment can switch forks between two calls. Reading blocks by
 * {@link ChainDb#atNumber(long)} for the tail window would risk mixing blocks from two different
 * forks if a reorg lands mid-read (REVIEW M4: "a tail read racing a fork switch can mix blocks from
 * two forks → wrong root → a 500 and a wasted beacon"). Instead, {@link #tail} samples {@link
 * ChainDb#tip()} once, then walks <b>backward by {@code prevHash}</b> from that one sampled block
 * down to {@code settledEnd} (REVIEW M4's own recommended fix) — every block visited is therefore a
 * genuine ancestor of that single tip, regardless of what the live fragment does afterward. A
 * concurrent settle (volatile block becoming immutable) is harmless either way: {@link
 * ChainDb#get(byte[])} resolves a hash in either store.
 *
 * <h2>Era scope</h2>
 *
 * <p>This only ever reads the <em>volatile</em> tail (REVIEW §5.2: at most ≈2,060 blocks on
 * mainnet, bean's {@code k} behind the live tip minus the beacon's {@code security_parameter}) —
 * always bean's current protocol era (Conway today, Dijkstra after the fork), never
 * Byron/pre-Conway history (that is {@code HistoryBackfill}'s job, MW4, reading Mithril's own
 * archives). {@link #decodeBlockSource} therefore only decodes a Conway- or Dijkstra-shaped body,
 * via the same {@link ConwayShapedBody} seam every other live-follow sink in this codebase shares
 * (REVIEW L3: pallas enumerates every transaction body including {@code is_valid=false} ones, and
 * so does {@link ConwayBlockBody#transactions()} — this class never filters on {@link
 * ConwayBlockBody.BlockTransaction#valid()}).
 *
 * <h2>Bounded walk, bounded retention (round-2 findings, Medium)</h2>
 *
 * <p>{@link #tail} refuses rather than walk an unbounded span: if the settled frontier is more than
 * {@link #MAX_TAIL_BLOCKS} behind the beacon's top block, the in-node settled-range appender this
 * plan's §5.3 describes is evidently not running (or the chain stalled), and materialising days' or
 * weeks' worth of blocks on a producer node is never the right response — it throws {@link
 * IOException}, which {@link CtxMessageBuilder#entityParts} rethrows as an {@link
 * java.io.UncheckedIOException}; S2 (the signer loop) must map that exception to {@code
 * CARDANO_TRANSACTIONS_UNAVAILABLE} for this tick. Within that bound, the walk itself retains only
 * each visited block's number and transaction hashes (an internal, lightweight record), never the
 * full {@link BlockSource} — in particular never its cloned {@code rawBlock} — so memory is bounded
 * by hash count, not by {@code (bn - settledEnd) × block size}; only the single current {@link
 * BlockSource} being decoded at each step is ever live at once. The same {@link #MAX_TAIL_BLOCKS}
 * bound also applies to the preliminary walk from the live tip down to the beacon's top block
 * (supervisor review): that span is never retained either, so an unbounded one is a CPU cost only,
 * not a memory one — but it is still unbounded, and paid in full on every attempt for an old shadow
 * beacon replayed while the live tip has moved far ahead of it.
 */
final class VolatileTxTail {

  /**
   * Round-2 findings (Medium): an upper bound on how far behind the beacon's top block the settled
   * frontier may be before {@link #tail} refuses rather than walk and retain an ever-growing span.
   * The plan's own resource bound (§6) puts the expected tail at ≈2,060 blocks (bean's {@code k} =
   * 2,160 minus the beacon's {@code security_parameter} = 100); this is twice that as a safety
   * margin against transient settlement lag, not a claim that a larger tail is ever expected in
   * normal operation.
   */
  static final long MAX_TAIL_BLOCKS = 4320;

  private VolatileTxTail() {}

  /**
   * Decode one stored block into the common {@link BlockSource} shape (interface freeze S0, I5).
   * Includes every transaction's id regardless of {@link ConwayBlockBody.BlockTransaction#valid()}
   * — REVIEW L3, matching pallas' {@code transaction_bodies} enumeration upstream signs over.
   *
   * @throws IllegalArgumentException if {@code stored} decodes to neither a Conway nor a Dijkstra
   *     block (the volatile tail must never reach pre-Conway history — see class Javadoc)
   */
  static BlockSource decodeBlockSource(StoredBlock stored) {
    BlockView view = BlockView.decode(stored.body());
    if (!view.isConway() && !view.isDijkstra()) {
      throw new IllegalArgumentException(
          "VolatileTxTail only decodes Conway/Dijkstra blocks (era index "
              + view.eraIndex()
              + ") — the volatile tail must never reach pre-Conway history");
    }
    BlockHeader header = view.header();
    ConwayBlockBody body = ConwayShapedBody.of(view);
    List<byte[]> txHashes = new ArrayList<>(body.transactions().size());
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      txHashes.add(ConwayTx.txId(bt.bodyBytes()));
    }
    return new BlockSource(
        header.blockNo(),
        header.slot(),
        view.headerHash(),
        header.prevHash(),
        txHashes,
        stored.body());
  }

  /**
   * The settled-to-{@code bn} tail as a list of {@link TxRangeRootStore.RangeRoot}s ready for
   * {@link TxRangeRootStore#rootWithTail} — every {@link
   * TxRangeRootStore#BLOCK_RANGE_LENGTH}-aligned window {@code [s, s+15)} with {@code s >=
   * settledEnd} and {@code s+15-1 <= bn}, skipping any window with zero transactions (draft §5.3,
   * matching upstream's own empty-range skip).
   *
   * @param settledEnd {@link TxRangeRootStore#settledEnd()} — must already be {@code
   *     BLOCK_RANGE_LENGTH}-aligned (the store's own invariant)
   * @param bn the beacon's already-computed {@code latest_block_number} (draft §3.2); the caller
   *     applies the {@code floor((tip-security_parameter)/step')*step'-1} formula first
   * @throws IOException if the chain is empty, has not yet reached a block numbered {@code
   *     settledEnd + BLOCK_RANGE_LENGTH - 1} or higher, or the backward hash-chain walk cannot
   *     resolve an ancestor (a reorg deeper than this store retains, or external corruption).
   *     {@link CtxMessageBuilder#entityParts} wraps it in an {@link java.io.UncheckedIOException},
   *     it is NOT turned into "no beacon right now"; S2 must map that exception to {@code
   *     CARDANO_TRANSACTIONS_UNAVAILABLE}
   * @throws IllegalArgumentException if {@code settledEnd} is not {@code
   *     BLOCK_RANGE_LENGTH}-aligned
   */
  static List<TxRangeRootStore.RangeRoot> tail(ChainDb chainDb, long settledEnd, long bn)
      throws IOException {
    if (settledEnd % TxRangeRootStore.BLOCK_RANGE_LENGTH != 0) {
      throw new IllegalArgumentException(
          "settledEnd must be BLOCK_RANGE_LENGTH-aligned, got " + settledEnd);
    }
    long lastRangeStart =
        Math.floorDiv(
                bn - TxRangeRootStore.BLOCK_RANGE_LENGTH + 1, TxRangeRootStore.BLOCK_RANGE_LENGTH)
            * TxRangeRootStore.BLOCK_RANGE_LENGTH;
    if (lastRangeStart < settledEnd) {
      return List.of(); // the store already covers everything up to and including bn
    }
    long topBlockNo = lastRangeStart + TxRangeRootStore.BLOCK_RANGE_LENGTH - 1;
    if (topBlockNo - settledEnd > MAX_TAIL_BLOCKS) {
      throw new IOException(
          "VolatileTxTail: the settled frontier ("
              + settledEnd
              + ") is "
              + (topBlockNo - settledEnd)
              + " blocks behind the beacon's top block ("
              + topBlockNo
              + "), exceeding the "
              + MAX_TAIL_BLOCKS
              + "-block bound — refusing rather than materialising an unbounded tail (round-2"
              + " findings, Medium: the in-node settled-range appender may not be running)");
    }

    Optional<StoredBlock> tipOpt = chainDb.tip();
    if (tipOpt.isEmpty()) {
      throw new IOException("VolatileTxTail: chain is empty, cannot read the tail");
    }
    BlockSource cursor = decodeBlockSource(tipOpt.get());
    if (cursor.blockNo() < topBlockNo) {
      throw new IOException(
          "VolatileTxTail: chain tip "
              + cursor.blockNo()
              + " has not reached the bn-derived block "
              + topBlockNo);
    }
    // Supervisor review (Info/non-blocking): this walk (tip down to topBlockNo) retains nothing
    // either, so an unbounded span here is a CPU cost only, never a memory one -- but it is still
    // unbounded, paid in full on every attempt for an old shadow beacon replayed while the live tip
    // has moved far ahead of it. Bound it the same way as the settled-frontier check above.
    if (cursor.blockNo() - topBlockNo > MAX_TAIL_BLOCKS) {
      throw new IOException(
          "VolatileTxTail: the live tip ("
              + cursor.blockNo()
              + ") is "
              + (cursor.blockNo() - topBlockNo)
              + " blocks ahead of the beacon's top block ("
              + topBlockNo
              + "), exceeding the "
              + MAX_TAIL_BLOCKS
              + "-block bound — refusing rather than walking an unbounded span back down to it");
    }
    // Walk down to topBlockNo without retaining blocks above it (not part of any range we need).
    while (cursor.blockNo() > topBlockNo) {
      cursor = ancestorOf(chainDb, cursor);
    }
    // Walk down from topBlockNo through settledEnd, fork-consistent by construction (each step
    // follows the previous block's own prevHash). Retains only (blockNo, txHashes) per block, never
    // the full BlockSource — in particular never its cloned rawBlock (round-2 findings, Medium: the
    // old shape retained O((bn - settledEnd) x block size) of raw bytes for the whole walk). Only
    // the single current BlockSource `cursor` is ever live at once; the previous one becomes
    // garbage the moment ancestorOf decodes its replacement.
    Map<Long, TailBlock> byNumber = new HashMap<>();
    while (true) {
      byNumber.put(cursor.blockNo(), new TailBlock(cursor.blockNo(), cursor.txHashes()));
      if (cursor.blockNo() <= settledEnd) {
        break;
      }
      cursor = ancestorOf(chainDb, cursor);
    }

    List<TxRangeRootStore.RangeRoot> result = new ArrayList<>();
    for (long s = settledEnd; s <= lastRangeStart; s += TxRangeRootStore.BLOCK_RANGE_LENGTH) {
      List<TailBlock> inRange = new ArrayList<>();
      for (long b = s; b < s + TxRangeRootStore.BLOCK_RANGE_LENGTH; b++) {
        TailBlock tb = byNumber.get(b);
        if (tb == null) {
          // ZD200: the walk covers [settledEnd, topBlockNo] by prevHash, so a missing number is a
          // gap in the chain's block numbering, not an empty block; filtering it out would sign a
          // root over fewer blocks than the range holds.
          throw new IOException(
              "VolatileTxTail: no block numbered " + b + " on the walked chain (a numbering gap)");
        }
        inRange.add(tb);
      }
      List<byte[]> leaves = leavesForBlocks(inRange);
      if (leaves.isEmpty()) {
        continue; // an empty range produces no record (draft §5.3)
      }
      result.add(new TxRangeRootStore.RangeRoot(s, MithrilMmr.computeRoot(leaves)));
    }
    return result;
  }

  /**
   * The lightweight shape {@link #tail}'s walk retains per visited block — {@code blockNo} plus
   * {@code txHashes} only, never the full {@link BlockSource} (round-2 findings, Medium: bounded
   * retention).
   */
  private record TailBlock(long blockNo, List<byte[]> txHashes) {}

  private static BlockSource ancestorOf(ChainDb chainDb, BlockSource block) throws IOException {
    byte[] prevHash = block.prevHash();
    if (prevHash.length == 0) {
      throw new IOException(
          "VolatileTxTail: reached genesis while still above the requested window — "
              + "the chain is shorter than the tail this beacon needs");
    }
    Optional<StoredBlock> prev = chainDb.get(prevHash);
    if (prev.isEmpty()) {
      throw new IOException(
          "VolatileTxTail: fork-consistent walk broke — missing ancestor "
              + HexFormat.of().formatHex(prevHash)
              + " of block "
              + block.blockNo()
              + " (deeper than this store retains, or external corruption)");
    }
    return decodeBlockSource(prev.get());
  }

  /**
   * One range's {@code MKTree} leaves: every transaction hash across {@code blocksInRange}, each as
   * the UTF-8 bytes of its lowercase-hex string (draft §3.2 "Leaf = UTF-8 of the lowercase-hex tx
   * hash"), ordered {@code (block_number, transaction_hash)} — <b>lexicographically by the hex
   * string</b> within a block, not by in-block position (verified against the real range
   * [14022495,14022510): {@code
   * internal/mithril-persistence/src/database/query/cardano_transaction/get_cardano_transaction.rs:47-58,81 @
   * 3f6cb73f}, and reproduced byte-exactly against the published sub-proof root by {@code
   * CtxRealDataVectorTest}).
   */
  static List<byte[]> leavesFor(List<BlockSource> blocksInRange) {
    List<TailBlock> converted = new ArrayList<>(blocksInRange.size());
    for (BlockSource b : blocksInRange) {
      converted.add(new TailBlock(b.blockNo(), b.txHashes()));
    }
    return leavesForBlocks(converted);
  }

  /** As {@link #leavesFor}, over the lightweight {@link TailBlock} shape {@link #tail} retains. */
  private static List<byte[]> leavesForBlocks(List<TailBlock> blocksInRange) {
    record Keyed(long blockNo, String hex) {}
    List<Keyed> keyed = new ArrayList<>();
    HexFormat hex = HexFormat.of();
    for (TailBlock b : blocksInRange) {
      for (byte[] txHash : b.txHashes()) {
        keyed.add(new Keyed(b.blockNo(), hex.formatHex(txHash)));
      }
    }
    keyed.sort(Comparator.comparingLong(Keyed::blockNo).thenComparing(Keyed::hex));
    List<byte[]> leaves = new ArrayList<>(keyed.size());
    for (Keyed k : keyed) {
      leaves.add(k.hex().getBytes(StandardCharsets.US_ASCII));
    }
    return leaves;
  }
}
