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
import com.zw3rk.bean.kalxas.model.AssetId;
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

  /**
   * Run {@code read} under this index's shared read lock so it runs concurrently with other reads
   * but never overlaps a writer or {@code close()} (see {@link IndexLock}; bean-index 100k-scaling,
   * step 1). The default is a pass-through for read-only / single-threaded-test indexes that have
   * no concurrent writer; the live backends (snapshot / lsm / rocksdb) override it.
   */
  default <T> T read(java.util.function.Supplier<T> read) {
    return read.get();
  }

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
   * the Koios {@code tx_metalabels} / {@code tx_by_metalabel} label views, which decode each
   * entry's top-level labels at query time. Defaults to a no-op for minimal test stubs; the four
   * real backends override it.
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

  /** One stake-account update event (Koios {@code account_updates}): a reg/dereg/delegation. */
  record AccountUpdate(byte type, long slot, byte[] txId, byte[] target) {
    public AccountUpdate {
      txId = txId == null ? new byte[0] : txId.clone();
      target = target == null ? new byte[0] : target.clone();
    }

    /** The tx id. <b>Returns a copy.</b> */
    public byte[] txId() {
      return txId.clone();
    }

    /** The delegation target pool id (empty otherwise). <b>Returns a copy.</b> */
    public byte[] target() {
      return target.clone();
    }

    /**
     * The Koios action name for the {@code type} byte (0 registration, 1 deregistration, 2
     * delegation).
     */
    public String typeName() {
      return switch (type) {
        case 0 -> "registration";
        case 1 -> "deregistration";
        case 2 -> "delegation";
        default -> "unknown";
      };
    }
  }

  /**
   * The update history of a stake account (Koios {@code account_updates} / {@code
   * account_update_history}), oldest first — each registration/deregistration/delegation event.
   * Defaults to empty; the four backends override it. (Withdrawals need reward state, not here.)
   */
  default List<AccountUpdate> accountUpdates(Credential stake) {
    return List.of();
  }

  /**
   * One page of outputs created within the half-open slot range {@code [fromSlot, toSlot)} (Koios
   * {@code tx_outs_epoch} via the route's epoch→slot mapping), sorted by {@code (slot, output
   * ref)}, strictly after the {@code after} composite cursor ({@code slotRefKey}; {@code null} =
   * from {@code fromSlot}), up to {@code limit}. Defaults to empty; the four backends override it.
   * The next-page cursor is {@code slotRefKey(last.createdAt().slot(), last.ref())}.
   */
  default List<Match> outputsBySlotRange(long fromSlot, long toSlot, byte[] after, int limit) {
    return List.of();
  }

  /** Per-(major, minor) block counts within a slot range (Koios {@code epoch_block_protocols}). */
  record BlockProtoCount(int major, int minor, long count) {}

  /**
   * Block counts per protocol version within the half-open slot range {@code [fromSlot, toSlot)}
   * (Koios {@code epoch_block_protocols} via the route's epoch→slot mapping). Defaults to empty;
   * the four backends override it. (Populated only for blocks whose header proto version was
   * captured at ingest — the live-follow path; from-genesis blocks have no recorded version.)
   */
  default List<BlockProtoCount> blockProtocols(long fromSlot, long toSlot) {
    return List.of();
  }

  /**
   * The opaque pagination cursor for an output in {@link #outputsBySlotRange} — its {@code (slot,
   * ref)} composite key. Public so the HTTP layer (a sub-package that cannot see the internal
   * codec) can render the {@code next_cursor}.
   */
  static byte[] outputCursor(Match m) {
    return IndexCodecs.slotRefKey(m.createdAt().slot(), m.ref());
  }

  /**
   * All assets the index has minted/seen — the incremental asset registry (the {@code assetSupply}
   * keys), O(assets) with no UTxO scan. May include fully-burned (supply 0) assets; rank/filter
   * downstream. Backs the token leaderboard ({@link AssetAnalytics#leaderboard}).
   */
  List<AssetId> mintedAssets();

  /**
   * One page of distinct used addresses (Koios {@code address_list}) — up to {@code limit} address
   * byte-strings, in unsigned-ascending key order, strictly greater than {@code after} ({@code
   * null} ⇒ from the start). Defaults to empty for minimal test stubs; the four backends override
   * it. Cursor = the last returned key. (The OffHeap path streams; the optional RocksDb path sorts
   * in memory and is not mainnet-scale.)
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
