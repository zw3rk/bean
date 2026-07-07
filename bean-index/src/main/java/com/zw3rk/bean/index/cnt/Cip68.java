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

import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.index.QueryIndex;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * CIP-68 datum-metadata resolution (ADR-0011, Tier&nbsp;1.5 CNT). A user token ({@code 222}/{@code
 * 333}/{@code 444}) shares its inner asset name with a reference NFT ({@code 100}); the metadata
 * lives in that reference NFT's inline datum. {@link #resolve} follows the reference NFT to its
 * <em>current</em> UTxO in the live index and decodes the datum — so metadata updates (a moved/
 * re-minted reference NFT) are reflected, unlike CIP-25's mint-time snapshot.
 *
 * @see <a href="https://cips.cardano.org/cip/CIP-68">CIP-68</a>
 */
public final class Cip68 {

  private Cip68() {}

  /** CIP-68 metadata plus the live reference-NFT UTxO that supplied it. */
  public record Resolved(
      Cip68Metadata metadata, long referenceSlot, byte[] referenceTxId, long referenceIndex) {

    public Resolved {
      if (metadata == null) {
        throw new IllegalArgumentException("metadata must be non-null");
      }
      if (referenceTxId == null) {
        throw new IllegalArgumentException("referenceTxId must be non-null");
      }
      referenceTxId = referenceTxId.clone();
    }

    @Override
    public byte[] referenceTxId() {
      return referenceTxId.clone();
    }
  }

  /** The reference-NFT (label 100) asset name for a CIP-67-labelled user-token asset name. */
  public static byte[] referenceAssetName(byte[] userTokenAssetName) {
    byte[] inner = Cip67.nameWithoutLabel(userTokenAssetName); // throws if not labelled
    return Cip67.withLabel(Cip67.LABEL_REFERENCE_NFT, inner);
  }

  /** The reference NFT asset for a user-token asset (same policy, label swapped to 100). */
  public static AssetId referenceAsset(AssetId userToken) {
    return new AssetId(userToken.policyId(), referenceAssetName(userToken.assetName()));
  }

  /** Decode a reference NFT's inline datum {@code #6.121([metadata, version, extra])}. */
  public static Optional<Cip68Metadata> parseDatum(byte[] datumCbor) {
    PlutusData data;
    try {
      data = PlutusData.decode(datumCbor);
    } catch (RuntimeException malformed) {
      return Optional.empty(); // untrusted datum bytes: no metadata, never a crash
    }
    if (!(data instanceof PlutusData.Constr c) || c.alternative() != 0 || c.fields().size() < 2) {
      return Optional.empty();
    }
    if (!(c.fields().get(0) instanceof PlutusData.DataMap metadata)) {
      return Optional.empty();
    }
    long version = c.fields().get(1) instanceof PlutusData.DataInt v ? v.value().longValue() : 1L;

    Map<String, PlutusData> props = new LinkedHashMap<>();
    for (PlutusData.Entry e : metadata.entries()) {
      if (e.key() instanceof PlutusData.DataBytes key) {
        props.put(new String(key.bytes(), StandardCharsets.UTF_8), e.value());
      }
    }
    return Optional.of(
        new Cip68Metadata(
            version,
            utf8(props.get("name")),
            utf8(props.get("image")),
            utf8(props.get("mediaType")),
            utf8(props.get("description")),
            props));
  }

  /** The current CIP-68 metadata for {@code userToken}, via the reference NFT's live UTxO datum. */
  public static Optional<Cip68Metadata> resolve(QueryIndex index, AssetId userToken) {
    return resolveWithProvenance(index, userToken).map(Resolved::metadata);
  }

  /** The current CIP-68 metadata plus reference-NFT UTxO provenance. */
  public static Optional<Resolved> resolveWithProvenance(QueryIndex index, AssetId userToken) {
    return resolveWithProvenance(index, userToken, null);
  }

  /**
   * As {@link #resolveWithProvenance(QueryIndex, AssetId)}, but when {@code referencePresent} is
   * non-null the potentially disk-bound {@link QueryIndex#matchesByAsset} lookup is skipped for a
   * reference NFT the predicate reports absent from the index.
   *
   * <p>This is a <em>result-preserving</em> gate: {@code matchesByAsset} on an asset the index
   * never minted returns no matches, so short-circuiting to {@link Optional#empty()} is
   * byte-identical to running the lookup — but it avoids a random point read into a hundreds-of-GB
   * off-heap index for every asset. A bulk export builds {@code referencePresent} once, in memory,
   * from the minted reference NFTs (CIP-67 label 100) and reuses it across every asset (see {@code
   * CntAssetMetadataSnapshotProjection}).
   */
  public static Optional<Resolved> resolveWithProvenance(
      QueryIndex index, AssetId userToken, java.util.function.Predicate<AssetId> referencePresent) {
    AssetId reference;
    try {
      reference = referenceAsset(userToken);
    } catch (IllegalArgumentException notLabelled) {
      return Optional.empty();
    }
    // The reference NFT was never minted ⇒ matchesByAsset is empty ⇒ result is unchanged; skip the
    // off-heap lookup entirely rather than fault its bloom/index pages for nothing.
    if (referencePresent != null && !referencePresent.test(reference)) {
      return Optional.empty();
    }
    // matchesByAsset returns the reference NFT's UTxOs in ascending refKey order (OffHeapIndex →
    // byAsset.getAll's TreeSet); the first that resolves wins — "first unspent inline datum wins".
    for (Match m : index.matchesByAsset(reference)) {
      Optional<Resolved> resolved = resolvedFrom(m);
      if (resolved.isPresent()) {
        return resolved;
      }
    }
    return Optional.empty();
  }

  /**
   * Build a {@link Resolved} from a reference-NFT UTxO match, if it is an <b>unspent</b> output
   * carrying an <b>inline</b> datum that <b>parses</b> — the exact accept test {@link
   * #resolveWithProvenance}'s loop applies per match. Extracted so the sort-merge export path
   * (which walks {@code matches ⋈ spentAt} once, in ascending {@code refKey} order) selects the
   * identical winner as the random per-asset point join, keeping the emitted rows byte-for-byte the
   * same. See {@code OffHeapIndex.forEachCip68ReferenceMatch} and {@code
   * CntAssetMetadataSnapshotProjection}.
   */
  public static Optional<Resolved> resolvedFrom(Match m) {
    if (m.isUnspent() && m.datum().kind() == Match.DatumRef.Kind.INLINE) {
      Optional<Cip68Metadata> md = parseDatum(m.datum().inline());
      if (md.isPresent()) {
        return Optional.of(
            new Resolved(md.get(), m.createdAt().slot(), m.ref().txId(), m.ref().index()));
      }
    }
    return Optional.empty();
  }

  /**
   * As {@link #resolveWithProvenance(QueryIndex, AssetId)}, but reads the current reference-NFT
   * metadata from a <b>precomputed</b> {@code referenceAsset → Resolved} table (built once by a
   * batched sort-merge over the index) instead of a random {@link QueryIndex#matchesByAsset} point
   * read. For a table that already holds every present reference NFT's ascending-refKey winner (as
   * {@code OffHeapIndex.forEachCip68ReferenceMatch} produces), this is byte-identical to {@code
   * resolveWithProvenance} for the same reference set: the derived reference asset is looked up,
   * and an absent entry (never minted, or no live unspent-inline-parseable UTxO) yields empty
   * exactly as the point path would.
   */
  public static Optional<Resolved> resolveFromPrecomputed(
      AssetId userToken, Map<AssetId, Resolved> byReferenceAsset) {
    AssetId reference;
    try {
      reference = referenceAsset(userToken);
    } catch (IllegalArgumentException notLabelled) {
      return Optional.empty();
    }
    return Optional.ofNullable(byReferenceAsset.get(reference));
  }

  private static String utf8(PlutusData value) {
    return value instanceof PlutusData.DataBytes b
        ? new String(b.bytes(), StandardCharsets.UTF_8)
        : null;
  }
}
