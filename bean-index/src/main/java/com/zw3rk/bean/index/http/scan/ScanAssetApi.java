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
package com.zw3rk.bean.index.http.scan;

import com.zw3rk.bean.index.AssetAnalytics;
import com.zw3rk.bean.index.AssetMetadataProjection;
import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.index.QueryIndex;
import com.zw3rk.bean.index.cnt.AssetFingerprint;
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.index.cnt.OffChainTokenMetadataSource;
import com.zw3rk.bean.index.cnt.TokenMetadata;
import com.zw3rk.bean.index.cnt.TokenMetadataResolver;
import com.zw3rk.bean.index.http.Json;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Reshapes native tokens into cardanoscan.io's token shapes (the {@code /token/:x} page + {@code
 * /api/v1/asset*}). All on-chain-derivable from the index's asset projections: supply
 * (minted−burned), holders + count, CIP-14 fingerprint, first-mint slot, and the per-policy asset
 * list.
 *
 * <p>The {@code metadata} field now serves <b>on-chain</b> asset metadata (task #66): <b>CIP-25</b>
 * NFT metadata (the mint-time label-721 snapshot, from the {@link AssetMetadataProjection}) and
 * <b>CIP-68</b> reference-NFT datum metadata (resolved live from the index via {@link Cip68}). An
 * optional <b>CIP-26</b> off-chain registry source ({@link OffChainTokenMetadataSource}) layers
 * ticker/decimals/logo where present; the default build ships no network-backed source, so those
 * off-chain fields are absent unless a deployment wires one in (see {@link ScanStubs} — {@code
 * asset.metadata} is a <em>partial</em> stub: on-chain served, off-chain a later pass). The whole
 * {@code metadata} object is {@code null} only when no source yields any metadata.
 */
public final class ScanAssetApi {

  private static final HexFormat HEX = HexFormat.of();

  /**
   * The hard ceiling on rows a single list response emits (INDEX-5 / finding C5). Bounds hostile
   * heap growth from a widely-held token whose full holder set would otherwise fold into one in-heap
   * JSON string. Kept equal to {@code Page.MAX_LIMIT} (1000; that package-private type is not
   * visible from this sub-package). Over the cap the response carries {@code "truncated":true} while
   * {@code holderCount} still reports the true total.
   */
  private static final int MAX_LIST_ITEMS = 1000;

  private final QueryIndex index;
  private final AssetMetadataProjection assetMetadata; // nullable — CIP-25 mint-time snapshots
  private final OffChainTokenMetadataSource offChain; // never null (NONE when unwired)

  public ScanAssetApi(QueryIndex index) {
    this(index, null, OffChainTokenMetadataSource.NONE);
  }

  /**
   * With the on-chain CIP-25 asset-metadata projection ({@code assetMetadata}, nullable) and the
   * optional CIP-26 off-chain source ({@code offChain}; {@link OffChainTokenMetadataSource#NONE}
   * when unwired). CIP-68 is resolved live from {@code index}, so it needs no extra wiring.
   */
  public ScanAssetApi(
      QueryIndex index,
      AssetMetadataProjection assetMetadata,
      OffChainTokenMetadataSource offChain) {
    this.index = index;
    this.assetMetadata = assetMetadata;
    this.offChain = offChain == null ? OffChainTokenMetadataSource.NONE : offChain;
  }

  /**
   * {@code /token/:x} + {@code /api/v1/asset}: one token's supply, holders, fingerprint, first
   * mint.
   */
  public String asset(AssetId id) {
    AssetAnalytics.AssetStats stats = AssetAnalytics.stats(index, id);
    // txCount ≈ distinct transactions that created or spent a UTxO carrying the asset.
    Set<String> txs = new LinkedHashSet<>();
    for (Match m : index.matchesByAsset(id)) {
      txs.add(m.ref().txIdHex());
      m.spent().ifPresent(s -> txs.add(HEX.formatHex(s.spendingTxId())));
    }

    Json.Obj o =
        Json.obj()
            .str("policyId", HEX.formatHex(id.policyId()))
            .str("assetName", HEX.formatHex(id.assetName()))
            .str("assetId", assetId(id))
            .str("fingerprint", stats.fingerprint())
            .num("totalSupply", stats.totalSupply())
            .num("txCount", txs.size())
            .num("holderCount", stats.holderCount());
    o =
        stats.firstMintSlot().isPresent()
            ? o.num("mintedOnSlot", stats.firstMintSlot().getAsLong())
            : o.nul("mintedOnSlot");
    // On-chain CIP-25/68 metadata (+ optional off-chain CIP-26 enrichment) — null when the asset
    // carries none (the field then falls back to its documented partial stub, see ScanStubs).
    String metadata = metadataJson(id);
    if (metadata == null) {
      ScanStubs.ASSET.stub(o, "metadata");
    } else {
      o.raw("metadata", metadata);
    }
    return o.build();
  }

  /**
   * The cardanoscan asset-metadata object for {@code id} merged from every on-chain source (with an
   * optional off-chain overlay), or {@code null} when no source has metadata. Precedence per field:
   * on-chain CIP-25 (the mint-time label-721 snapshot) or CIP-68 (the live reference-NFT datum) —
   * mutually exclusive in practice — then the CIP-26 off-chain registry fills the gaps
   * (ticker/decimals/logo/url and any missing name/description).
   */
  private String metadataJson(AssetId id) {
    Optional<TokenMetadata> resolved =
        new TokenMetadataResolver(index, assetMetadata, offChain).resolve(id);
    if (resolved.isEmpty()) {
      return null;
    }
    TokenMetadata metadata = resolved.get();

    Json.Obj o =
        Json.obj()
            .str("name", metadata.name())
            .str("description", metadata.description())
            .str("ticker", metadata.ticker())
            .str("url", metadata.url())
            .str("logo", metadata.logo())
            .str("image", metadata.image())
            .str("mediaType", metadata.mediaType());
    if (metadata.decimals() == null) {
      o.nul("decimals");
    } else {
      o.num("decimals", metadata.decimals());
    }
    o.str("source", metadata.source());
    return o.build();
  }

  /**
   * {@code /tokenHolders/:x} + {@code /api/v1/asset/holders/byAssetId}: address → held quantity.
   */
  public String holdersByAsset(AssetId id) {
    Map<String, BigInteger> holders = AssetAnalytics.holders(index, id);
    Json.Arr arr = Json.arr();
    int emitted = 0;
    boolean truncated = false;
    for (Map.Entry<String, BigInteger> e : holders.entrySet()) {
      if (emitted >= MAX_LIST_ITEMS) {
        truncated = true;
        break;
      }
      arr.raw(
          Json.obj()
              .str("address", CardanoAddress.toBech32(HEX.parseHex(e.getKey())))
              .num("quantity", e.getValue())
              .build());
      emitted++;
    }
    return Json.obj()
        .str("assetId", assetId(id))
        .num("holderCount", holders.size())
        .raw("holders", arr.build())
        .bool("truncated", truncated)
        .build();
  }

  /**
   * {@code /tokenPolicy/:x} + {@code /api/v1/asset/list/byPolicyId}: the assets minted under a
   * policy.
   */
  public String assetsByPolicy(byte[] policyId) {
    Set<AssetId> assets = new LinkedHashSet<>();
    for (Match m : index.matchesByPolicy(policyId)) {
      for (AssetId id : m.assets().quantities().keySet()) {
        if (Arrays.equals(id.policyId(), policyId)) {
          assets.add(id);
        }
      }
    }
    Json.Arr arr = Json.arr();
    for (AssetId id : assets) {
      arr.raw(
          Json.obj()
              .str("assetName", HEX.formatHex(id.assetName()))
              .str("fingerprint", AssetFingerprint.of(id))
              .num("supply", index.assetSupply(id))
              .build());
    }
    return Json.obj()
        .str("policyId", HEX.formatHex(policyId))
        .num("assetCount", assets.size())
        .raw("assets", arr.build())
        .build();
  }

  /** The cardanoscan asset id: {@code policyIdHex ‖ assetNameHex}. */
  private static String assetId(AssetId id) {
    return HEX.formatHex(id.policyId()) + HEX.formatHex(id.assetName());
  }
}
