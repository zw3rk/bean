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

  Optional<TxRecord> tx(byte[] txId);

  BigInteger assetSupply(AssetId asset);

  OptionalLong assetFirstMintSlot(AssetId asset);

  /**
   * All assets the index has minted/seen — the incremental asset registry (the {@code assetSupply}
   * keys), O(assets) with no UTxO scan. May include fully-burned (supply 0) assets; rank/filter
   * downstream. Backs the token leaderboard ({@link AssetAnalytics#leaderboard}).
   */
  List<AssetId> mintedAssets();

  List<Match> allMatches();
}
