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

import com.zw3rk.bean.node.mithril.BlockSource;
import com.zw3rk.bean.node.mithril.MithrilMmr;
import com.zw3rk.bean.node.mithril.TxRangeRootStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;

/**
 * Folds a stream of {@link BlockSource}s (I5 - the same seam the archive backfill and bean's own
 * store both produce) into {@link TxRangeRootStore#BLOCK_RANGE_LENGTH}-block CardanoTransactions
 * ranges and appends each one's root as soon as it closes (research draft section 3.2 "Per-range
 * root", section 5.3 "Range finalisation rule").
 *
 * <p>Upstream citations are at Mithril commit 3f6cb73f491eb3195d02318643e40836fb093acc, under
 * {@code mithril-common/src/entities}, {@code internal/mithril-merkle-tree/src}, {@code
 * internal/cardano-node/mithril-cardano-node-chain/src/chain_importer} and {@code
 * internal/mithril-persistence/src/database/query/cardano_transaction}.
 *
 * <p><b>Leaf order</b> is upstream's {@code (block_number, transaction_hash)}
 * (cardano_transaction.rs:48-51; get_cardano_transaction.rs:81): <em>within</em> one block number,
 * transaction hashes sort lexicographically by their lowercase-hex string, not by on-chain position
 * (draft section 1.3, real mainnet ranges reproduce their published sub-roots).
 *
 * <p><b>Empty windows</b> are not leaves (as upstream: block_ranges_importer.rs:62-64, 127-129),
 * but they are not skipped silently either: {@link TxRangeRootStore#appendEmpty} advances {@link
 * TxRangeRootStore#settledEnd()} across them, so after every closed window {@code settledEnd() ==
 * openRangeStart()} and the store alone says where to resume (plan section 8 item 2). <b>A
 * one-transaction range</b> has the raw 64-byte ASCII leaf as its root (upstream {@code MKTree}
 * with one leaf has no merge step: merkle_tree.rs:404-410); the v2 store holds it (plan section 8
 * item 1).
 *
 * <p><b>Open range.</b> The range still open when the block stream ends is never force-closed (a
 * not-yet-seen block may still land in it). Its entries are exposed by {@link #pendingSnapshot()}
 * so a caller can persist them and later hand them back through the restoring constructor: a resume
 * at a chunk boundary that is not 15-aligned must continue the straddling range, not start it again
 * from the next chunk's blocks (that would commit a wrong root without any error). A block numbered
 * below the open range is already settled and is ignored, which makes re-feeding a chunk after a
 * crash between a store append and the cursor save idempotent.
 */
public final class TxRangeAccumulator {

  private static final long LEN = TxRangeRootStore.BLOCK_RANGE_LENGTH;
  private static final int TX_HASH_SIZE = 32;

  /** One transaction of the open range: its block number and 32-byte transaction hash. */
  public record TxEntry(long blockNo, byte[] txHash) {
    public TxEntry {
      if (blockNo < 0) {
        throw new IllegalArgumentException("blockNo must be non-negative: " + blockNo);
      }
      if (txHash == null || txHash.length != TX_HASH_SIZE) {
        throw new IllegalArgumentException("txHash must be " + TX_HASH_SIZE + " bytes");
      }
      txHash = txHash.clone();
    }

    @Override
    public byte[] txHash() {
      return txHash.clone();
    }
  }

  private record Entry(long blockNo, String hashHex) {}

  private final TxRangeRootStore store;
  private long rangeStart;
  private final List<Entry> pending = new ArrayList<>();

  /**
   * @param startAt the first not-yet-covered range's start (typically {@code store.settledEnd()})
   */
  public TxRangeAccumulator(TxRangeRootStore store, long startAt) {
    this(store, startAt, List.of());
  }

  /**
   * Continue an open range: {@code restored} are the entries {@link #pendingSnapshot()} returned
   * when the earlier run stopped, all inside {@code [startAt, startAt + 15)}.
   */
  public TxRangeAccumulator(TxRangeRootStore store, long startAt, List<TxEntry> restored) {
    if (startAt % LEN != 0) {
      throw new IllegalArgumentException("startAt " + startAt + " is not " + LEN + "-aligned");
    }
    this.store = store;
    this.rangeStart = startAt;
    HexFormat hex = HexFormat.of();
    for (TxEntry e : restored) {
      if (e.blockNo() < startAt || e.blockNo() >= startAt + LEN) {
        throw new IllegalArgumentException(
            "restored entry at block "
                + e.blockNo()
                + " is outside ["
                + startAt
                + ", +"
                + LEN
                + ")");
      }
      pending.add(new Entry(e.blockNo(), hex.formatHex(e.txHash())));
    }
  }

  /**
   * Feed one block, in ascending block-number order. Closes (and appends, or marks empty) every
   * range strictly below {@code block}'s own range before adding its transactions. A block below
   * the open range belongs to an already-settled range and is ignored.
   */
  public void accept(BlockSource block) throws IOException {
    if (block.blockNo() < rangeStart) {
      return;
    }
    while (block.blockNo() >= rangeStart + LEN) {
      closeCurrentRange();
    }
    HexFormat hex = HexFormat.of();
    for (byte[] txHash : block.txHashes()) {
      pending.add(new Entry(block.blockNo(), hex.formatHex(txHash)));
    }
  }

  private void closeCurrentRange() throws IOException {
    if (pending.isEmpty()) {
      store.appendEmpty(rangeStart);
    } else {
      pending.sort(Comparator.comparingLong(Entry::blockNo).thenComparing(Entry::hashHex));
      List<byte[]> leaves = new ArrayList<>(pending.size());
      for (Entry e : pending) {
        leaves.add(e.hashHex().getBytes(StandardCharsets.US_ASCII));
      }
      store.append(rangeStart, MithrilMmr.computeRoot(leaves));
      pending.clear();
    }
    rangeStart += LEN;
  }

  /** The start of the range currently being accumulated (not yet closed). */
  public long openRangeStart() {
    return rangeStart;
  }

  /**
   * Whether the currently-open range has any transactions queued (for a handover-boundary check).
   */
  public boolean hasPendingTxs() {
    return !pending.isEmpty();
  }

  /** The open range's entries, for persisting across a restart (at most 15 blocks' worth). */
  public List<TxEntry> pendingSnapshot() {
    HexFormat hex = HexFormat.of();
    List<TxEntry> out = new ArrayList<>(pending.size());
    for (Entry e : pending) {
      out.add(new TxEntry(e.blockNo(), hex.parseHex(e.hashHex())));
    }
    return out;
  }
}
