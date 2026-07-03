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
import com.zw3rk.bean.index.cnt.Cip25Metadata;
import com.zw3rk.bean.index.cnt.Cip68;
import com.zw3rk.bean.index.cnt.Cip68Metadata;
import com.zw3rk.bean.index.cnt.OffChainTokenMetadata;
import com.zw3rk.bean.index.cnt.OffChainTokenMetadataSource;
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
    Optional<Cip25Metadata> cip25 =
        assetMetadata == null ? Optional.empty() : assetMetadata.cip25(id);
    // CIP-68 is mutable (lives at the current reference-NFT UTxO) → resolved live, not snapshotted.
    Optional<Cip68Metadata> cip68 = cip25.isPresent() ? Optional.empty() : Cip68.resolve(index, id);
    Optional<OffChainTokenMetadata> offc = offChain.lookup(id);
    if (cip25.isEmpty() && cip68.isEmpty() && offc.isEmpty()) {
      return null; // no on-chain and no off-chain metadata for this asset
    }

    // On-chain first; off-chain (CIP-26) fills each field only when the on-chain value is absent.
    String name =
        firstNonNull(
            cip25.map(Cip25Metadata::name).orElse(null),
            cip68.map(Cip68Metadata::name).orElse(null),
            offc.map(OffChainTokenMetadata::name).orElse(null));
    String description =
        firstNonNull(
            cip25.map(Cip25Metadata::description).orElse(null),
            cip68.map(Cip68Metadata::description).orElse(null),
            offc.map(OffChainTokenMetadata::description).orElse(null));
    String image =
        firstNonNull(
            cip25.map(Cip25Metadata::image).orElse(null),
            cip68.map(Cip68Metadata::image).orElse(null));
    String mediaType =
        firstNonNull(
            cip25.map(Cip25Metadata::mediaType).orElse(null),
            cip68.map(Cip68Metadata::mediaType).orElse(null));
    // ticker/decimals may be carried inline by CIP-25 (rare) or by the CIP-26 off-chain registry.
    String ticker =
        firstNonNull(
            cip25.map(m -> asString(m.properties().get("ticker"))).orElse(null),
            offc.map(OffChainTokenMetadata::ticker).orElse(null));
    BigInteger decimals =
        firstNonNull(
            cip25.map(m -> asBigInteger(m.properties().get("decimals"))).orElse(null),
            offc.flatMap(m -> m.decimalsOpt().stream().boxed().findFirst())
                .map(BigInteger::valueOf)
                .orElse(null));
    String url =
        firstNonNull(
            cip25.map(m -> asString(m.properties().get("url"))).orElse(null),
            offc.map(OffChainTokenMetadata::url).orElse(null));
    String logo = offc.map(OffChainTokenMetadata::logo).orElse(null); // CIP-26 only (base64 PNG)

    Json.Obj o =
        Json.obj()
            .str("name", name)
            .str("description", description)
            .str("ticker", ticker)
            .str("url", url)
            .str("logo", logo)
            .str("image", image)
            .str("mediaType", mediaType);
    if (decimals == null) {
      o.nul("decimals");
    } else {
      o.num("decimals", decimals);
    }
    o.str("source", source(cip25.isPresent(), cip68.isPresent(), offc.isPresent()));
    return o.build();
  }

  /** A compact provenance tag: which on/off-chain standards contributed to the merged metadata. */
  private static String source(boolean cip25, boolean cip68, boolean cip26) {
    StringBuilder sb = new StringBuilder();
    if (cip25) {
      sb.append("cip25");
    }
    if (cip68) {
      sb.append(sb.isEmpty() ? "" : "+").append("cip68");
    }
    if (cip26) {
      sb.append(sb.isEmpty() ? "" : "+").append("cip26");
    }
    return sb.toString();
  }

  @SafeVarargs
  private static <T> T firstNonNull(T... values) {
    for (T v : values) {
      if (v != null) {
        return v;
      }
    }
    return null;
  }

  private static String asString(Object o) {
    return o instanceof String s ? s : null;
  }

  private static BigInteger asBigInteger(Object o) {
    return o instanceof BigInteger b ? b : null;
  }

  /**
   * {@code /tokenHolders/:x} + {@code /api/v1/asset/holders/byAssetId}: address → held quantity.
   */
  public String holdersByAsset(AssetId id) {
    Map<String, BigInteger> holders = AssetAnalytics.holders(index, id);
    Json.Arr arr = Json.arr();
    holders.forEach(
        (addressHex, qty) ->
            arr.raw(
                Json.obj()
                    .str("address", CardanoAddress.toBech32(HEX.parseHex(addressHex)))
                    .num("quantity", qty)
                    .build()));
    return Json.obj()
        .str("assetId", assetId(id))
        .num("holderCount", holders.size())
        .raw("holders", arr.build())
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
