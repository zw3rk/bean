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

import com.zw3rk.bean.ledger.conway.AssetId;
import java.util.Optional;

/**
 * A point-lookup of an asset's latest positive-mint CIP-25 record — the CIP-25 half of {@link
 * com.zw3rk.bean.index.cnt.TokenMetadataResolver}'s merge.
 *
 * <p>Two implementations back it: {@link AssetMetadataProjection} keeps the whole {@code AssetId →
 * Cip25Record} map on-heap (the live index / rollback-aware serving path), while {@link
 * OnDiskCip25Records} spills it to an LSM store so the settled-chain export folds ~10M assets'
 * mint-time metadata in <b>bounded</b> heap. Both return an identical {@link
 * AssetMetadataProjection.Cip25Record} so the resolver — and the emitted {@code cnt_asset_metadata}
 * rows — are byte-for-byte the same regardless of which source is wired.
 */
public interface Cip25RecordSource {

  /** The asset's latest positive-mint CIP-25 record, or empty when it carries none/unindexed. */
  Optional<AssetMetadataProjection.Cip25Record> cip25Record(AssetId id);
}
