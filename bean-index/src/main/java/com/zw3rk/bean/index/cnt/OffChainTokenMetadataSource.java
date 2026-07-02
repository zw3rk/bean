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
package com.zw3rk.bean.index.cnt;

import com.zw3rk.bean.ledger.conway.AssetId;
import java.util.Optional;

/**
 * The <b>CIP-26 off-chain token-registry seam</b>: a pluggable source of off-chain
 * ticker/decimals/logo enrichment for a native asset, keyed by {@link AssetId}. This is the single
 * clean extension point for the off-chain metadata path — the reshaper ({@code ScanAssetApi})
 * consults it after the deterministic on-chain CIP-25/68 metadata, layering the off-chain fields
 * (ticker, decimals, logo, url) where the on-chain metadata is silent.
 *
 * <p><b>Scope — deliberately not implemented in-node.</b> The authoritative off-chain registry is
 * the GitHub {@code cardano-foundation/cardano-token-registry}, whose entries are mappings files
 * fetched over the network. Pulling and validating those is an <em>external integration</em>
 * (network I/O, a sync/cache lifecycle, signature checks) — out of scope for the on-chain,
 * deterministic, network-free deliverable of this component. bean-index therefore ships only {@link
 * #NONE}: a deployment that wants off-chain enrichment provides its own implementation (e.g. backed
 * by a locally-synced mirror of the registry, or a ClickHouse/HTTP lookup) and wires it into the
 * server, with <em>no</em> change to the reshaper. Keeping this an interface preserves the
 * determinism of the default build while leaving the door open for that later pass.
 *
 * @see OffChainTokenMetadata
 * @see <a href="https://cips.cardano.org/cip/CIP-26">CIP-26</a>
 * @see <a
 *     href="https://github.com/cardano-foundation/cardano-token-registry">cardano-token-registry</a>
 */
@FunctionalInterface
public interface OffChainTokenMetadataSource {

  /** The off-chain registry entry for {@code asset}, or empty when the registry has none. */
  Optional<OffChainTokenMetadata> lookup(AssetId asset);

  /** The default, network-free source: no off-chain enrichment (the on-chain path stands alone). */
  OffChainTokenMetadataSource NONE = asset -> Optional.empty();
}
