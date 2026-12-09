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
package com.zw3rk.bean.ledger.conway;

import java.util.Arrays;
import java.util.HexFormat;

/**
 * Identifies a native asset: a {@code policyId} (a 28-byte minting-policy script hash) and an
 * {@code assetName} (0–32 raw bytes). Two assets are the same iff both match, so this is the key
 * for per-asset value conservation.
 *
 * <p>A final class (not a record) with the same value surface — the same constructor, accessors,
 * {@code equals}, {@code hashCode} and {@code toString} — so every decoder, validator and encoder
 * keeps compiling and behaving identically. The class form caches the hash at construction: an
 * asset id is hashed on every {@code HashMap} probe (decode, conservation nets, checkpoint
 * regrouping), and rehashing the same ~60 key bytes each time was the {@code AssetId.hashCode}
 * slice of the multi-asset backfill profile. The cached value is exactly the old formula, so the
 * numeric hash is unchanged.
 */
public final class AssetId {

  private final byte[] policyId;
  private final byte[] assetName;
  private final int hash;

  public AssetId(byte[] policyId, byte[] assetName) {
    this.policyId = policyId.clone();
    this.assetName = assetName.clone();
    this.hash = hashOf(this.policyId, this.assetName);
  }

  private AssetId(byte[] policyId, byte[] assetName, int hash) {
    this.policyId = policyId;
    this.assetName = assetName;
    this.hash = hash;
  }

  /**
   * Build an id from arrays the caller hands over <b>without</b> copying: the caller must never
   * touch them again. Only for bytes freshly allocated by the decoder for this id (each
   * {@code CborSegments.bytes} copy); the defensive copy of the public constructor otherwise
   * doubled every key allocation on the output-decode hot path. The id is still immutable: the
   * accessors keep cloning, and the read-only views must not be retained or mutated.
   */
  static AssetId adopt(byte[] policyId, byte[] assetName) {
    return new AssetId(policyId, assetName, hashOf(policyId, assetName));
  }

  private static int hashOf(byte[] policyId, byte[] assetName) {
    return 31 * Arrays.hashCode(policyId) + Arrays.hashCode(assetName);
  }

  public byte[] policyId() {
    return policyId.clone();
  }

  public byte[] assetName() {
    return assetName.clone();
  }

  /**
   * The policy id <b>without</b> the defensive copy — for read-only compare/hash/format call sites
   * that never retain the array. The id stays immutable: treat the result as read-only.
   */
  public byte[] policyIdReadOnly() {
    return policyId;
  }

  /**
   * The asset name <b>without</b> the defensive copy — for read-only compare/hash/format call sites
   * that never retain the array. The id stays immutable: treat the result as read-only.
   */
  public byte[] assetNameReadOnly() {
    return assetName;
  }

  @Override
  public boolean equals(Object o) {
    ValidationCostProbe.count(ValidationCostProbe.Work.ASSET_EQUAL);
    return o instanceof AssetId a
        && a.hash == hash
        && Arrays.equals(a.policyId, policyId)
        && Arrays.equals(a.assetName, assetName);
  }

  @Override
  public int hashCode() {
    ValidationCostProbe.count(ValidationCostProbe.Work.ASSET_HASH);
    return hash;
  }

  @Override
  public String toString() {
    HexFormat hex = HexFormat.of();
    return hex.formatHex(policyId) + "." + hex.formatHex(assetName);
  }
}
