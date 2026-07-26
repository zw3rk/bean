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

import com.zw3rk.bean.dex.pending.Dex;
import com.zw3rk.bean.dex.pending.DexOrderIntent;
import com.zw3rk.bean.dex.pending.MinswapV1OrderDef;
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
 * <p>Orders are posted to one payment script, but live outputs can carry different staking parts,
 * so identification matches only the payment credential decoded from the documented mainnet order
 * address.
 */
public final class MinswapV1 implements DexDef {

  static final byte[] POOL_NFT_POLICY =
      HexFormat.of().parseHex("0be55d262b29f564998ff81efe21bdc0022621c12f15af08d0f2ddb1");
  static final byte[] LP_POLICY =
      HexFormat.of().parseHex("e4214b7cce62ac6fbba385d164df48e157eae5863521b4b67ca71d86");
  static final byte[] FACTORY_POLICY =
      HexFormat.of().parseHex("13aa2accf2e1561723aa26871e071fdf32c867cff7e7d50ad470d62f");
  static final String ORDER_CRED_HEX = "a65ca58a4e9c755fa830173d2a5caed458ac0c73f97db7faae2e7e3b";
  public static final int FEE_NUMERATOR = 3;
  public static final int FEE_DENOMINATOR = 1000;
  private final MinswapV1OrderDef orderDef = new MinswapV1OrderDef();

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
    return orderDef.isOrderAddress(address);
  }

  @Override
  public Optional<DexOrderIntent> decodeOrderIntent(
      MultiAsset value, long coin, byte[] inlineDatum) {
    return orderDef.decodeOrderIntent(value, coin, inlineDatum);
  }

  @Override
  public boolean isSystemAsset(AssetId asset) {
    return Arrays.equals(asset.policyId(), POOL_NFT_POLICY)
        || Arrays.equals(asset.policyId(), LP_POLICY)
        || Arrays.equals(asset.policyId(), FACTORY_POLICY);
  }

  @Override
  public Fee feeOf(byte[] inlineDatum) {
    return new Fee(FEE_NUMERATOR, FEE_DENOMINATOR); // V1 fee is a 0.3% protocol constant
  }
}
