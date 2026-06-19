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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.util.Objects;

/**
 * The CIP-14 user-facing native-asset fingerprint ({@code asset1…}): the bech32 encoding (HRP
 * {@code asset}) of the Blake2b-160 digest of {@code policyId ‖ assetName} (ADR-0011, Tier&nbsp;1.5
 * CNT). This is the stable, collision-resistant identifier explorers key asset pages on, and the
 * key under which {@code $adahandle} and registry metadata are surfaced.
 *
 * @see <a href="https://cips.cardano.org/cip/CIP-14">CIP-14</a>
 */
public final class AssetFingerprint {

  /** The bech32 human-readable prefix for asset fingerprints. */
  public static final String HRP = "asset";

  private AssetFingerprint() {}

  /** The {@code asset1…} fingerprint of the asset {@code (policyId, assetName)}. */
  public static String of(byte[] policyId, byte[] assetName) {
    Objects.requireNonNull(policyId, "policyId");
    Objects.requireNonNull(assetName, "assetName");
    byte[] subject = new byte[policyId.length + assetName.length];
    System.arraycopy(policyId, 0, subject, 0, policyId.length);
    System.arraycopy(assetName, 0, subject, policyId.length, assetName.length);
    return Bech32.encode(HRP, Blake2b.hash160(subject));
  }

  /** The fingerprint of a decoded {@link AssetId}. */
  public static String of(AssetId asset) {
    return of(asset.policyId(), asset.assetName());
  }
}
