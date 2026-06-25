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
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.index.cnt.PlutusData;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;

/**
 * Minswap V2 identification. All V2 NFTs/LP tokens share one "authen" policy ({@link
 * #AUTHEN_POLICY}), distinguished by asset name: a pool UTxO is marked by the shared {@code MSP}
 * NFT, while the <b>pool id is the LP token's asset name</b> ({@code SHA256(SHA256(A)‖SHA256(B))})
 * — the only authen-policy asset that isn't one of the system names ({@code MSP}/{@code MSF}/{@code
 * MSGS}). Orders are posted to a single order script ({@link #ORDER_CRED_HEX}); the fee is per-pool
 * (in the pool datum, denominator 10000). See {@code lode/research/dex/minswap.md}.
 */
public final class MinswapV2 implements DexDef {

  static final byte[] AUTHEN_POLICY =
      HexFormat.of().parseHex("f5808c2c990d86da54bfc97d89cee6efa20cd8461616359478d96b4c");
  static final byte[] MSP = HexFormat.of().parseHex("4d5350"); // pool NFT
  static final byte[] MSF = HexFormat.of().parseHex("4d5346"); // factory
  static final byte[] MSGS = HexFormat.of().parseHex("4d534753"); // global setting

  /** Order/batcher script payment-credential hash (hex). */
  static final String ORDER_CRED_HEX = "c3e28c36c3447315ba5a56f33da6a6ddc1770a876a8d9f0cb3a97c4c";

  public static final int FEE_DENOMINATOR = 10_000;
  static final int DEFAULT_FEE_NUMERATOR = 30; // 0.3% — used if the datum's fee can't be read
  private static final int FEE_FIELD_INDEX = 6; // baseFeeANumerator in the V2 pool datum

  @Override
  public Dex dex() {
    return Dex.MINSWAP_V2;
  }

  @Override
  public Optional<String> poolIdOf(MultiAsset value) {
    boolean hasPoolNft = false;
    String lpName = null;
    for (Map.Entry<AssetId, BigInteger> e : value.quantities().entrySet()) {
      AssetId a = e.getKey();
      if (e.getValue().signum() <= 0 || !Arrays.equals(a.policyId(), AUTHEN_POLICY)) {
        continue;
      }
      byte[] n = a.assetName();
      if (Arrays.equals(n, MSP)) {
        hasPoolNft = true;
      } else if (!Arrays.equals(n, MSF) && !Arrays.equals(n, MSGS)) {
        lpName = HexFormat.of().formatHex(n); // the LP token — its name is the pool id
      }
    }
    if (!hasPoolNft) {
      return Optional.empty();
    }
    return Optional.of(lpName != null ? lpName : HexFormat.of().formatHex(MSP));
  }

  @Override
  public boolean isOrderAddress(byte[] address) {
    return CardanoAddress.paymentCredentialHex(address).map(ORDER_CRED_HEX::equals).orElse(false);
  }

  @Override
  public boolean isSystemAsset(AssetId asset) {
    return Arrays.equals(asset.policyId(), AUTHEN_POLICY); // covers MSP/MSF/MSGS + LP (one policy)
  }

  @Override
  public Fee feeOf(Match poolUtxo) {
    int numerator = DEFAULT_FEE_NUMERATOR;
    Match.DatumRef datum = poolUtxo.datum();
    if (datum.kind() == Match.DatumRef.Kind.INLINE) {
      try {
        PlutusData d = PlutusData.decode(datum.inline());
        if (d instanceof PlutusData.Constr c
            && c.fields().size() > FEE_FIELD_INDEX
            && c.fields().get(FEE_FIELD_INDEX) instanceof PlutusData.DataInt fee) {
          numerator = fee.value().intValueExact(); // baseFeeANumerator
        }
      } catch (RuntimeException e) {
        // malformed datum ⇒ fall back to the default fee (fail-soft, never throws into the fold)
      }
    }
    return new Fee(numerator, FEE_DENOMINATOR);
  }
}
