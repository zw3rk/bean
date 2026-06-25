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
package com.zw3rk.bean.index.dex;

import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;

/**
 * Minswap V1 (classic AMM) identification. A V1 pool UTxO carries a unique pool-NFT under {@link
 * #POOL_NFT_POLICY}, and that NFT's <b>asset name is the pool id</b> (the LP token shares the same
 * name under the LP policy). Reserves are the assetA/assetB quantities in the pool UTxO value; the
 * fee is a fixed protocol constant 0.3% (= 3/1000). See {@code lode/research/dex/minswap.md}.
 *
 * <p>Order identification is deferred to the swap decoder (P2.T2.1): the SDK exposes V1 orders only
 * by a bech32 address (no hex hash), so {@link #isOrderAddress} is conservatively {@code false}
 * here rather than guessing.
 */
public final class MinswapV1 implements DexDef {

  static final byte[] POOL_NFT_POLICY =
      HexFormat.of().parseHex("0be55d262b29f564998ff81efe21bdc0022621c12f15af08d0f2ddb1");
  static final byte[] LP_POLICY =
      HexFormat.of().parseHex("e4214b7cce62ac6fbba385d164df48e157eae5863521b4b67ca71d86");
  static final byte[] FACTORY_POLICY =
      HexFormat.of().parseHex("13aa2accf2e1561723aa26871e071fdf32c867cff7e7d50ad470d62f");
  public static final int FEE_NUMERATOR = 3;
  public static final int FEE_DENOMINATOR = 1000;

  @Override
  public Dex dex() {
    return Dex.MINSWAP_V1;
  }

  @Override
  public Optional<String> poolIdOf(MultiAsset value) {
    for (Map.Entry<AssetId, java.math.BigInteger> e : value.quantities().entrySet()) {
      AssetId a = e.getKey();
      if (e.getValue().signum() > 0 && Arrays.equals(a.policyId(), POOL_NFT_POLICY)) {
        return Optional.of(HexFormat.of().formatHex(a.assetName())); // V1 pool-NFT name = pool id
      }
    }
    return Optional.empty();
  }

  @Override
  public boolean isOrderAddress(byte[] address) {
    return false; // V1 order address has no hex hash in the SDK; resolved in the swap decoder (P2)
  }

  @Override
  public boolean isSystemAsset(AssetId asset) {
    return Arrays.equals(asset.policyId(), POOL_NFT_POLICY)
        || Arrays.equals(asset.policyId(), LP_POLICY)
        || Arrays.equals(asset.policyId(), FACTORY_POLICY);
  }

  @Override
  public Fee feeOf(Match poolUtxo) {
    return new Fee(FEE_NUMERATOR, FEE_DENOMINATOR); // V1 fee is a 0.3% protocol constant
  }
}
