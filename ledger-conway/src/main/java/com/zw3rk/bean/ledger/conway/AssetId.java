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
 */
public record AssetId(byte[] policyId, byte[] assetName) {

  public AssetId {
    policyId = policyId.clone();
    assetName = assetName.clone();
  }

  @Override
  public byte[] policyId() {
    return policyId.clone();
  }

  @Override
  public byte[] assetName() {
    return assetName.clone();
  }

  /**
   * The policy id <b>without</b> the defensive copy — for read-only compare/hash/format call sites
   * that never retain the array. The record stays immutable: treat the result as read-only.
   */
  public byte[] policyIdReadOnly() {
    return policyId;
  }

  /**
   * The asset name <b>without</b> the defensive copy — for read-only compare/hash/format call sites
   * that never retain the array. The record stays immutable: treat the result as read-only.
   */
  public byte[] assetNameReadOnly() {
    return assetName;
  }

  @Override
  public boolean equals(Object o) {
    ValidationCostProbe.count(ValidationCostProbe.Work.ASSET_EQUAL);
    return o instanceof AssetId a
        && Arrays.equals(a.policyId, policyId)
        && Arrays.equals(a.assetName, assetName);
  }

  @Override
  public int hashCode() {
    ValidationCostProbe.count(ValidationCostProbe.Work.ASSET_HASH);
    return 31 * Arrays.hashCode(policyId) + Arrays.hashCode(assetName);
  }

  @Override
  public String toString() {
    HexFormat hex = HexFormat.of();
    return hex.formatHex(policyId) + "." + hex.formatHex(assetName);
  }
}
