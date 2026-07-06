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

import com.zw3rk.bean.index.AssetMetadataProjection;
import com.zw3rk.bean.index.Cip25RecordSource;
import com.zw3rk.bean.index.QueryIndex;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;

/**
 * Shared Cardano token-metadata merge policy.
 *
 * <p>Current policy matches {@code ScanAssetApi}: CIP-25 mint-time metadata is considered before
 * mutable CIP-68 reference-NFT metadata, and CIP-68 is skipped when CIP-25 exists. CIP-26 off-chain
 * registry fields fill gaps only. CIP-68 decimals are deliberately not inferred from raw properties
 * until a parser/export contract exists.
 */
public final class TokenMetadataResolver {

  private static final HexFormat HEX = HexFormat.of();

  private final QueryIndex index;
  private final Cip25RecordSource assetMetadata;
  private final OffChainTokenMetadataSource offChain;
  private final java.util.function.Predicate<AssetId> cip68ReferencePresent;

  public TokenMetadataResolver(
      QueryIndex index, Cip25RecordSource assetMetadata, OffChainTokenMetadataSource offChain) {
    this(index, assetMetadata, offChain, null);
  }

  /**
   * As the three-argument constructor, but gates the CIP-68 reference-NFT lookup on {@code
   * cip68ReferencePresent}: when non-null, {@link Cip68#resolveWithProvenance} skips the (possibly
   * disk-bound) {@code matchesByAsset} read for a reference NFT the predicate reports absent from
   * the index. The predicate must report {@code true} for exactly the minted reference NFTs, so the
   * emitted metadata is byte-identical to the ungated resolver (see {@link
   * Cip68#resolveWithProvenance(QueryIndex, AssetId, java.util.function.Predicate)}). {@code null}
   * restores the ungated behaviour.
   */
  public TokenMetadataResolver(
      QueryIndex index,
      Cip25RecordSource assetMetadata,
      OffChainTokenMetadataSource offChain,
      java.util.function.Predicate<AssetId> cip68ReferencePresent) {
    this.index = index;
    this.assetMetadata = assetMetadata;
    this.offChain = offChain == null ? OffChainTokenMetadataSource.NONE : offChain;
    this.cip68ReferencePresent = cip68ReferencePresent;
  }

  public Optional<TokenMetadata> resolve(AssetId id) {
    Optional<AssetMetadataProjection.Cip25Record> cip25Record =
        assetMetadata == null ? Optional.empty() : assetMetadata.cip25Record(id);
    Optional<Cip25Metadata> cip25 = cip25Record.map(AssetMetadataProjection.Cip25Record::metadata);
    Optional<Cip68.Resolved> cip68Resolved =
        cip25.isPresent() || index == null
            ? Optional.empty()
            : Cip68.resolveWithProvenance(index, id, cip68ReferencePresent);
    Optional<Cip68Metadata> cip68 = cip68Resolved.map(Cip68.Resolved::metadata);
    Optional<OffChainTokenMetadata> cip26 = offChain.lookup(id);
    if (cip25.isEmpty() && cip68.isEmpty() && cip26.isEmpty()) {
      return Optional.empty();
    }

    SourceValue<String> name =
        first(
            source("cip25", cip25.map(Cip25Metadata::name).orElse(null)),
            source("cip68", cip68.map(Cip68Metadata::name).orElse(null)),
            source("cip26", cip26.map(OffChainTokenMetadata::name).orElse(null)));
    SourceValue<String> description =
        first(
            source("cip25", cip25.map(Cip25Metadata::description).orElse(null)),
            source("cip68", cip68.map(Cip68Metadata::description).orElse(null)),
            source("cip26", cip26.map(OffChainTokenMetadata::description).orElse(null)));
    SourceValue<String> ticker =
        first(
            source("cip25", cip25.map(m -> asString(m.properties().get("ticker"))).orElse(null)),
            source("cip26", cip26.map(OffChainTokenMetadata::ticker).orElse(null)));
    SourceValue<BigInteger> decimals =
        first(
            source(
                "cip25", cip25.map(m -> asBigInteger(m.properties().get("decimals"))).orElse(null)),
            source(
                "cip26",
                cip26
                    .flatMap(m -> m.decimalsOpt().stream().boxed().findFirst())
                    .map(BigInteger::valueOf)
                    .orElse(null)));
    SourceValue<String> url =
        first(
            source("cip25", cip25.map(m -> asString(m.properties().get("url"))).orElse(null)),
            source("cip26", cip26.map(OffChainTokenMetadata::url).orElse(null)));
    SourceValue<String> logo = source("cip26", cip26.map(OffChainTokenMetadata::logo).orElse(null));
    SourceValue<String> image =
        first(
            source("cip25", cip25.map(Cip25Metadata::image).orElse(null)),
            source("cip68", cip68.map(Cip68Metadata::image).orElse(null)));
    SourceValue<String> mediaType =
        first(
            source("cip25", cip25.map(Cip25Metadata::mediaType).orElse(null)),
            source("cip68", cip68.map(Cip68Metadata::mediaType).orElse(null)));

    Set<String> propertySources = new LinkedHashSet<>();
    cip25.filter(m -> !m.properties().isEmpty()).ifPresent(ignored -> propertySources.add("cip25"));
    cip68.filter(m -> !m.properties().isEmpty()).ifPresent(ignored -> propertySources.add("cip68"));

    return Optional.of(
        new TokenMetadata(
            name.value(),
            name.source(),
            description.value(),
            description.source(),
            ticker.value(),
            ticker.source(),
            decimals.value(),
            decimals.source(),
            url.value(),
            url.source(),
            logo.value(),
            logo.source(),
            image.value(),
            image.source(),
            mediaType.value(),
            mediaType.source(),
            source(cip25.isPresent(), cip68.isPresent(), cip26.isPresent()),
            propertySources,
            cip25Record
                .<Long>map(AssetMetadataProjection.Cip25Record::slotNo)
                .or(() -> cip68Resolved.map(Cip68.Resolved::referenceSlot))
                .orElse(null),
            cip25Record.<Long>map(AssetMetadataProjection.Cip25Record::blockNo).orElse(null),
            cip25Record.map(r -> HEX.formatHex(r.txId())).orElse(""),
            cip68Resolved.map(r -> HEX.formatHex(r.referenceTxId())).orElse(""),
            cip68Resolved.<Long>map(Cip68.Resolved::referenceIndex).orElse(null)));
  }

  private record SourceValue<T>(String source, T value) {}

  private static <T> SourceValue<T> source(String source, T value) {
    return new SourceValue<>(value == null ? "" : source, value);
  }

  @SafeVarargs
  private static <T> SourceValue<T> first(SourceValue<T>... values) {
    for (SourceValue<T> value : values) {
      if (value.value() != null) {
        return value;
      }
    }
    return new SourceValue<>("", null);
  }

  /** Compact provenance tag: which on/off-chain standards contributed to the merged metadata. */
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

  private static String asString(Object o) {
    return o instanceof String s ? s : null;
  }

  private static BigInteger asBigInteger(Object o) {
    return o instanceof BigInteger b ? b : null;
  }
}
