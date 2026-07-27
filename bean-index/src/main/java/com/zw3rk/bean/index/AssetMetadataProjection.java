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
package com.zw3rk.bean.index;

import com.zw3rk.bean.index.cnt.Cip25;
import com.zw3rk.bean.index.cnt.Cip25Metadata;
import com.zw3rk.bean.kalxas.adapter.LedgerValueAdapter;
import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.api.LedgerIndexingProjection;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection;
import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BiConsumer;

/**
 * The <b>per-asset on-chain metadata index</b> backing the cardanoscan {@code /asset} / {@code
 * /token} {@code metadata} field for <b>CIP-25</b> NFTs. It folds each block's <em>minting</em>
 * transactions: for a tx that carries a label-<b>721</b> CIP-25 metadata map (any auxiliary-data
 * era shape), the metadata for each asset the tx actually mints with a <em>positive</em> quantity
 * is recorded, keyed by {@link AssetId} (policyId + assetName). This is the deterministic,
 * network-free on-chain path.
 *
 * <p><b>Latest-mint-wins &amp; anti-spoofing.</b> CIP-25's convention is "the latest mint with a
 * positive quantity wins"; blocks fold in order and a later mint overwrites the earlier record, so
 * the map always holds the most recent mint-time metadata. Metadata is only recorded for assets the
 * transaction <em>mints</em> (present in {@code tx.mint()} with a strictly positive quantity), so a
 * transaction cannot inject metadata for a policy/asset it does not mint (a burn, with a negative
 * quantity, never updates metadata). Because {@link Cip25} normalises v1 hex-text and v2
 * byte-string policy/asset keys to raw bytes, the recorded {@link AssetId} byte-matches the minted
 * one for well-formed metadata (the rare CIP-25 v1 case where an ASCII-hex asset name is ambiguous
 * — hex-decoded vs UTF-8 — simply does not match the mint and is skipped, never mis-attributed).
 *
 * <p><b>CIP-68</b> (the reference-NFT inline-datum path) is <em>not</em> folded here: that metadata
 * is <em>mutable</em> — it lives at whichever UTxO currently holds the reference NFT — so it is
 * resolved live from the index at query time ({@link
 * com.zw3rk.bean.index.cnt.Cip68#resolve}), not snapshotted at mint. The reshaper ({@code
 * ScanAssetApi}) consults both.
 *
 * <p><b>Scope / honesty:</b> like {@link TxMetadataProjection} / {@link WithdrawalTracker} this is
 * <em>not</em> persisted — it re-derives by re-folding the post-bootstrap tail on start, so on a
 * snapshot-bootstrapped index it holds metadata only for assets minted <em>after</em> the snapshot;
 * a from-genesis fold holds it all. It is rollback-aware via an inverse-op journal mirroring the
 * other trackers.
 *
 * <p>Thread-confined: folds on the single index-writer thread, exactly like {@link
 * LedgerProjection}.
 *
 * @see <a href="https://cips.cardano.org/cip/CIP-25">CIP-25</a>
 */
public final class AssetMetadataProjection implements Cip25RecordSource {

  /** AssetId → the asset's most recent positive-mint CIP-25 metadata snapshot. */
  private final Map<AssetId, Cip25Record> byAsset = new HashMap<>();

  private final Deque<Undo> undoLog = new ArrayDeque<>();
  private final int maxRollbackDepth;
  private IndexPoint tip;

  public AssetMetadataProjection() {
    this(InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);
  }

  public AssetMetadataProjection(int maxRollbackDepth) {
    if (maxRollbackDepth < 1) {
      throw new IllegalArgumentException("maxRollbackDepth must be >= 1");
    }
    this.maxRollbackDepth = maxRollbackDepth;
  }

  /** CIP-25 metadata plus the mint transaction that supplied the current snapshot. */
  public record Cip25Record(Cip25Metadata metadata, long slotNo, long blockNo, byte[] txId) {

    public Cip25Record {
      Objects.requireNonNull(metadata, "metadata");
      Objects.requireNonNull(txId, "txId");
      txId = txId.clone();
    }

    @Override
    public byte[] txId() {
      return txId.clone();
    }
  }

  // ================================ ingest ======================================================

  /**
   * Fold one block's minting transactions' CIP-25 (label 721) metadata into the per-asset index.
   */
  public void apply(IngestBlock block) {
    Objects.requireNonNull(block, "block");
    if (tip != null && block.point().compareTo(tip) <= 0) {
      throw new IllegalArgumentException(
          "non-monotonic apply: " + block.point() + " <= tip " + tip);
    }
    Undo undo = new Undo(tip);
    forEachMintedCip25(block, (id, record) -> put(undo, id, record));
    undoLog.addLast(undo);
    while (undoLog.size() > maxRollbackDepth) {
      undoLog.removeFirst();
    }
    tip = block.point();
  }

  /**
   * Emit each {@code (assetId, Cip25Record)} this block <em>mints</em> with a positive quantity, in
   * fold order (tx order, then the tx's label-721 asset-map order) — the exact sequence {@link
   * #apply} overwrites in, so a consumer that keeps the last record per asset reproduces the
   * latest-mint-wins snapshot. Shared with the on-disk spill ({@link OnDiskCip25Records}) so both
   * the heap and the export paths extract byte-identically. Malformed aux is skipped, never fatal.
   */
  public static void forEachMintedCip25(IngestBlock block, BiConsumer<AssetId, Cip25Record> sink) {
    Objects.requireNonNull(block, "block");
    for (BlockTransaction btx : block.transactions()) {
      LedgerIndexingProjection.IndexingView projected =
          LedgerIndexingProjection.fromBlockTransaction(btx);
      byte[] aux = projected.transaction().components().auxiliaryDataCbor();
      if (aux == null) {
        continue; // the tx declared no auxiliary data — no CIP-25 metadata
      }
      Map<AssetId, Cip25Metadata> cip25 = Cip25.extractAll(aux);
      if (cip25.isEmpty()) {
        continue; // aux data present but no (well-formed) label-721 asset metadata
      }
      Map<AssetId, BigInteger> minted =
          LedgerValueAdapter.multiAsset(
                  new LedgerTransactionProjection.Value(0, projected.declared().mint()))
              .quantities();
      for (Map.Entry<AssetId, Cip25Metadata> e : cip25.entrySet()) {
        BigInteger qty = minted.get(e.getKey());
        // Only record metadata for an asset this tx actually mints (positive quantity) — the
        // latest-mint-wins rule, and the anti-spoofing guard (no metadata for un-minted assets).
        if (qty != null && qty.signum() > 0) {
          sink.accept(
              e.getKey(),
              new Cip25Record(
                  e.getValue(),
                  block.point().slot(),
                  block.blockNo(),
                  projected.transaction().txId()));
        }
      }
    }
  }

  /** Store {@code record} under {@code id}, recording the prior mapping to invert on rollback. */
  private void put(Undo undo, AssetId id, Cip25Record record) {
    Cip25Record prev = byAsset.put(id, record);
    undo.add(
        () -> {
          if (prev == null) {
            byAsset.remove(id);
          } else {
            byAsset.put(id, prev);
          }
        });
  }

  // ================================ rollback ====================================================

  public void rollbackTo(IndexPoint target) {
    Objects.requireNonNull(target, "target");
    while (tip != null && tip.compareTo(target) > 0 && !undoLog.isEmpty()) {
      Undo undo = undoLog.removeLast();
      undo.undoAll();
      tip = undo.previousTip;
    }
    if (!target.equals(tip)) {
      throw new IllegalArgumentException(
          "cannot roll back to " + target + " (tip now " + tip + ")");
    }
  }

  public void rollbackToOrigin() {
    while (!undoLog.isEmpty()) {
      Undo undo = undoLog.removeLast();
      undo.undoAll();
    }
    tip = null;
  }

  // ================================ queries =====================================================

  public Optional<IndexPoint> tip() {
    return Optional.ofNullable(tip);
  }

  /**
   * The asset's mint-time CIP-25 metadata snapshot, or empty when the asset carries none/unindexed.
   */
  public Optional<Cip25Metadata> cip25(AssetId id) {
    return cip25Record(id).map(Cip25Record::metadata);
  }

  /** The asset's mint-time CIP-25 metadata snapshot plus its supplying mint provenance. */
  public Optional<Cip25Record> cip25Record(AssetId id) {
    return Optional.ofNullable(byAsset.get(id));
  }

  /** The number of assets with indexed CIP-25 metadata. */
  public int size() {
    return byAsset.size();
  }

  /** A block's inverse-op journal + the tip to restore. */
  private static final class Undo {
    private final IndexPoint previousTip;
    private final Deque<Runnable> inverse = new ArrayDeque<>();

    Undo(IndexPoint previousTip) {
      this.previousTip = previousTip;
    }

    void add(Runnable r) {
      inverse.push(r);
    }

    void undoAll() {
      while (!inverse.isEmpty()) {
        inverse.pop().run();
      }
    }
  }
}
