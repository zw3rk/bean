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
package com.zw3rk.bean.kalxas.model;

import java.util.Arrays;
import java.util.HexFormat;

/**
 * Kalxas's immutable identifier for a Cardano native asset.
 *
 * <p>The policy and asset-name bytes are intentionally not length-validated here. This preserves
 * the historical value behavior while wire and persistence adapters enforce their own formats.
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

  @Override
  public boolean equals(Object other) {
    return other instanceof AssetId asset
        && Arrays.equals(policyId, asset.policyId)
        && Arrays.equals(assetName, asset.assetName);
  }

  @Override
  public int hashCode() {
    return 31 * Arrays.hashCode(policyId) + Arrays.hashCode(assetName);
  }

  @Override
  public String toString() {
    HexFormat hex = HexFormat.of();
    return hex.formatHex(policyId) + "." + hex.formatHex(assetName);
  }
}
