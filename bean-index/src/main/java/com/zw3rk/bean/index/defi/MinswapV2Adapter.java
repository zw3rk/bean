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
package com.zw3rk.bean.index.defi;

import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.index.cnt.PlutusData;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;

/**
 * Minswap V2 pool adapter (ADR-0011, Tier&nbsp;3). Minswap V2 carries the tradable reserves <em>in
 * the pool's inline datum</em> (not derived from the UTxO value), so the price is exact and free of
 * the min-UTxO/batching-ADA padding the value-based shape must subtract.
 *
 * <p>The datum is {@code Constr(alt=0, [ batchingStakeCred, assetA, assetB, totalLiquidity,
 * reserveA, reserveB, baseFeeA, baseFeeB, feeSharingOpt, allowDynamicFee ])} (10 fields), where
 * each asset is {@code Constr(0, [ policyId(bstr), assetName(bstr) ])} and ADA is the empty policy
 * + empty name. We read {@code reserveA = field[4]}, {@code reserveB = field[5]}, and the asset
 * identities from {@code field[1]}/{@code field[2]}. Source: {@code minswap/sdk} {@code
 * src/types/pool.ts} ({@code PoolV2.Datum}) + {@code amm-v2-specs.md} §3.3.5.2.
 *
 * <p>Authentication (so a forged datum at the script address cannot spoof a pool): a genuine pool
 * UTxO sits at the pool payment-script credential <em>and</em> holds exactly the
 * pool-authentication NFT (policy {@code f5808c…96b4c}, asset name {@code "MSP"}). Mainnet
 * identifiers are baked into {@link #mainnet()} from {@code minswap/sdk} {@code
 * src/types/constants.ts}.
 *
 * <p>{@link DexPool} models an ADA/token pool, so this adapter decodes pools where one leg is ADA
 * (the price-in-ADA case); a token/token pool yields {@link Optional#empty()}.
 */
public final class MinswapV2Adapter implements PoolAdapter {

  /** Mainnet pool payment-script hash (bech32 {@code script1agrmwv7…}). */
  public static final String MAINNET_POOL_SCRIPT_HASH =
      "ea07b733d932129c378af627436e7cbc2ef0bf96e0036bb51b3bde6b";

  /** Mainnet pool-authentication / LP / factory policy id. */
  public static final String MAINNET_AUTH_POLICY =
      "f5808c2c990d86da54bfc97d89cee6efa20cd8461616359478d96b4c";

  /** The pool-authentication NFT asset name {@code "MSP"} (every genuine pool UTxO holds one). */
  public static final byte[] AUTH_ASSET_NAME = {0x4d, 0x53, 0x50};

  private final String poolPaymentCredHex;
  private final AssetId authNft;

  public MinswapV2Adapter(String poolPaymentCredHex, byte[] authPolicyId, byte[] authAssetName) {
    this.poolPaymentCredHex =
        Objects.requireNonNull(poolPaymentCredHex, "poolPaymentCredHex").toLowerCase();
    this.authNft = new AssetId(authPolicyId, authAssetName);
  }

  /** The adapter configured with the verified mainnet identifiers. */
  public static MinswapV2Adapter mainnet() {
    return new MinswapV2Adapter(
        MAINNET_POOL_SCRIPT_HASH, HexFormat.of().parseHex(MAINNET_AUTH_POLICY), AUTH_ASSET_NAME);
  }

  @Override
  public String protocol() {
    return "minswap-v2";
  }

  @Override
  public boolean isPool(Match utxo) {
    return utxo.isUnspent()
        && CardanoAddress.paymentCredentialHex(utxo.address())
            .map(poolPaymentCredHex::equals)
            .orElse(false)
        && utxo.assets().quantities().containsKey(authNft)
        && utxo.datum().hasInline();
  }

  @Override
  public Optional<DexPool> decode(Match utxo) {
    if (!isPool(utxo)) {
      return Optional.empty();
    }
    PlutusData data;
    try {
      data = PlutusData.decode(utxo.datum().inline());
    } catch (RuntimeException malformed) {
      return Optional.empty();
    }
    if (!(data instanceof PlutusData.Constr c) || c.alternative() != 0 || c.fields().size() < 6) {
      return Optional.empty();
    }
    Optional<AssetId> assetA = parseAsset(c.fields().get(1));
    Optional<AssetId> assetB = parseAsset(c.fields().get(2));
    Optional<BigInteger> reserveA = asInt(c.fields().get(4));
    Optional<BigInteger> reserveB = asInt(c.fields().get(5));
    if (assetA.isEmpty() || assetB.isEmpty() || reserveA.isEmpty() || reserveB.isEmpty()) {
      return Optional.empty();
    }
    // Orient ADA/token: ADA is the empty-policy, empty-name asset.
    if (isAda(assetA.get())) {
      return pool(reserveA.get(), assetB.get(), reserveB.get());
    }
    if (isAda(assetB.get())) {
      return pool(reserveB.get(), assetA.get(), reserveA.get());
    }
    return Optional.empty(); // token/token pool — DexPool models ADA/token
  }

  private Optional<DexPool> pool(BigInteger adaReserve, AssetId token, BigInteger tokenReserve) {
    if (adaReserve.signum() < 0 || tokenReserve.signum() <= 0) {
      return Optional.empty();
    }
    return Optional.of(new DexPool(protocol(), adaReserve, token, tokenReserve));
  }

  /** Decode {@code Constr(0, [policyId(bstr), assetName(bstr)])} into an {@link AssetId}. */
  private static Optional<AssetId> parseAsset(PlutusData d) {
    if (d instanceof PlutusData.Constr c
        && c.alternative() == 0
        && c.fields().size() == 2
        && c.fields().get(0) instanceof PlutusData.DataBytes policy
        && c.fields().get(1) instanceof PlutusData.DataBytes name) {
      return Optional.of(new AssetId(policy.bytes(), name.bytes()));
    }
    return Optional.empty();
  }

  private static Optional<BigInteger> asInt(PlutusData d) {
    return d instanceof PlutusData.DataInt i ? Optional.of(i.value()) : Optional.empty();
  }

  private static boolean isAda(AssetId a) {
    return a.policyId().length == 0 && a.assetName().length == 0;
  }
}
