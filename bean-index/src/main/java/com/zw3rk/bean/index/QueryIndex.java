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

import com.zw3rk.bean.index.InMemoryIndex.MetadataEntry;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.Credential;
import java.math.BigInteger;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * The read surface the interop servers (Kupo / Ogmios / UtxoRPC / Rich) query — the seam that lets
 * them serve from either the on-heap {@link InMemoryIndex} (the default, rollback-aware live path)
 * or the off-heap {@link OffHeapIndex} (the {@code --from-genesis} genesis-scale fold, #115). Both
 * implement it identically (a differential test pins the equivalence); ingest (apply/rollback) is
 * the writer's concern and stays off this read interface.
 */
public interface QueryIndex {

  Optional<IndexPoint> tip();

  int matchCount();

  Optional<Match> getMatch(OutputRef ref);

  List<Match> matchesByAddress(byte[] address);

  List<Match> matchesByPaymentCredential(Credential cred);

  List<Match> matchesByStakeCredential(Credential cred);

  List<Match> matchesByAsset(AssetId asset);

  List<Match> matchesByPolicy(byte[] policyId);

  List<Match> createdBy(byte[] txId);

  List<Match> spentBy(byte[] txId);

  Optional<byte[]> datum(byte[] hash);

  Optional<ScriptEntry> script(byte[] hash);

  List<MetadataEntry> metadata(long slot);

  /**
   * Stream every indexed transaction-metadata entry (its slot-keyed aux-data bytes + tx id). Backs
   * the Koios {@code tx_metalabels} / {@code tx_by_metalabel} label views, which decode each entry's
   * top-level labels at query time. Defaults to a no-op for minimal test stubs; the four real
   * backends override it.
   */
  default void forEachMetadata(java.util.function.Consumer<MetadataEntry> consumer) {}

  Optional<TxRecord> tx(byte[] txId);

  BigInteger assetSupply(AssetId asset);

  OptionalLong assetFirstMintSlot(AssetId asset);

  /** One mint/burn event of an asset: the slot, the minting tx id, and the signed quantity. */
  record MintEvent(long slot, byte[] txId, BigInteger quantity) {
    public MintEvent {
      txId = txId == null ? new byte[0] : txId.clone();
    }

    /** The minting tx id. <b>Returns a copy.</b> */
    public byte[] txId() {
      return txId.clone();
    }
  }

  /**
   * The full mint/burn history of an asset (Koios {@code asset_history}), oldest first — every
   * signed-quantity event with its slot + tx. Empty for an asset the index never saw minted.
   *
   * <p>Defaults to empty so minimal test stubs need not implement it; the four real backends
   * (InMemory / OffHeap / LayeredLsm / RocksDb) all override it with the indexed history.
   */
  default List<MintEvent> assetMintHistory(AssetId asset) {
    return List.of();
  }

  /**
   * All assets the index has minted/seen — the incremental asset registry (the {@code assetSupply}
   * keys), O(assets) with no UTxO scan. May include fully-burned (supply 0) assets; rank/filter
   * downstream. Backs the token leaderboard ({@link AssetAnalytics#leaderboard}).
   */
  List<AssetId> mintedAssets();

  /**
   * One page of distinct used addresses (Koios {@code address_list}) — up to {@code limit} address
   * byte-strings, in unsigned-ascending key order, strictly greater than {@code after} ({@code null}
   * ⇒ from the start). Defaults to empty for minimal test stubs; the four backends override it.
   * Cursor = the last returned key. (The OffHeap path streams; the optional RocksDb path sorts in
   * memory and is not mainnet-scale.)
   */
  default List<byte[]> pageDistinctAddresses(byte[] after, int limit) {
    return List.of();
  }

  /**
   * One page of distinct stake-credential keys (Koios {@code account_list}) — up to {@code limit}
   * {@code credKey} byte-strings ({@code isScript ‖ hash28}), unsigned-ascending, {@code > after}.
   * Defaults to empty; the four backends override it.
   */
  default List<byte[]> pageDistinctStakeCredKeys(byte[] after, int limit) {
    return List.of();
  }

  List<Match> allMatches();
}
