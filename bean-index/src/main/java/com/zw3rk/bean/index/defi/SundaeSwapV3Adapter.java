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
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * SundaeSwap V3 pool adapter (ADR-0011, Tier&nbsp;3). Unlike Minswap V2, SundaeSwap V3 holds the
 * two pool assets as <em>actual tokens in the UTxO value</em>; the datum carries metadata, not
 * reserves. The datum is {@code PoolDatum = Constr(alt=0, [ identifier, assets, circulatingLp,
 * bidFeesPer10k, askFeesPer10k, feeManagerOpt, marketOpen, protocolFees ])} (8 fields). For the ADA
 * leg the tradable reserve is the UTxO coin <em>minus {@code protocolFees} (field&nbsp;7)</em> —
 * the ADA set aside as collected protocol fees, which is not part of the pool. Source: {@code
 * SundaeSwap-finance/sundae-contracts} {@code lib/types/pool.ak}.
 *
 * <p>This adapter reads reserves from the value rather than decoding the {@code assets} tuple
 * (field&nbsp;1): the pool value is ADA, the traded token, <em>and</em> the pool-identity NFT —
 * which is minted under the pool script, so its policy id equals the pool credential. We drop that
 * NFT and take the single remaining asset as the token (the {@code tokenReserve}). It recognises a
 * pool by its payment-script credential.
 *
 * <p>The pool script hash {@code e0302560…f51c312b} is <b>confirmed live on mainnet</b> (epoch 638:
 * pool {@code 2905ba86…#0} sits at its script-payment+script-stake address holding the {@code
 * e0302560…} pool NFT) — it is <em>not</em> parameterized away, contrary to the earlier caution;
 * the repo {@code plutus.json} hash is the deployed one.
 */
public final class SundaeSwapV3Adapter implements PoolAdapter {

  /**
   * Pool {@code spend}/{@code mint} script hash — the live mainnet hash (also the pool-NFT policy).
   */
  public static final String REPO_POOL_SCRIPT_HASH =
      "e0302560ced2fdcbfcb2602697df970cd0d6a38f94b32703f51c312b";

  /** Datum field index of {@code protocolFees} (the ADA set aside, subtracted from the ADA leg). */
  private static final int PROTOCOL_FEES_FIELD = 7;

  private final String poolPaymentCredHex;

  public SundaeSwapV3Adapter(String poolPaymentCredHex) {
    this.poolPaymentCredHex =
        Objects.requireNonNull(poolPaymentCredHex, "poolPaymentCredHex").toLowerCase();
  }

  /** The adapter configured with the live mainnet pool script hash. */
  public static SundaeSwapV3Adapter mainnet() {
    return new SundaeSwapV3Adapter(REPO_POOL_SCRIPT_HASH);
  }

  @Override
  public String protocol() {
    return "sundaeswap-v3";
  }

  @Override
  public boolean isPool(Match utxo) {
    return utxo.isUnspent()
        && CardanoAddress.paymentCredentialHex(utxo.address())
            .map(poolPaymentCredHex::equals)
            .orElse(false)
        && utxo.datum().hasInline()
        && tradedToken(utxo).isPresent();
  }

  @Override
  public Optional<DexPool> decode(Match utxo) {
    if (!isPool(utxo)) {
      return Optional.empty();
    }
    Optional<Map.Entry<AssetId, BigInteger>> token = tradedToken(utxo);
    if (token.isEmpty()) {
      return Optional.empty();
    }
    long protocolFees = protocolFees(utxo);
    long adaReserve = utxo.coin() - protocolFees;
    BigInteger tokenReserve = token.get().getValue();
    if (adaReserve < 0 || tokenReserve.signum() <= 0) {
      return Optional.empty();
    }
    return Optional.of(
        new DexPool(
            protocol(), BigInteger.valueOf(adaReserve), token.get().getKey(), tokenReserve));
  }

  /**
   * The single traded token in the pool value — every asset except the pool-identity NFT (which is
   * minted under the pool script, so its policy id equals the pool credential). Empty unless
   * exactly one such asset remains (an ADA/token pool).
   */
  private Optional<Map.Entry<AssetId, BigInteger>> tradedToken(Match utxo) {
    Map.Entry<AssetId, BigInteger> token = null;
    for (Map.Entry<AssetId, BigInteger> e : utxo.assets().quantities().entrySet()) {
      if (HexFormat.of().formatHex(e.getKey().policyId()).equals(poolPaymentCredHex)) {
        continue; // the pool NFT (policy == pool script hash) — not the traded token
      }
      if (token != null) {
        return Optional.empty(); // more than one traded asset — not a simple ADA/token pool
      }
      token = e;
    }
    return Optional.ofNullable(token);
  }

  /** {@code protocolFees} (datum field 7), or 0 if the datum is malformed/shorter. */
  private static long protocolFees(Match utxo) {
    try {
      PlutusData data = PlutusData.decode(utxo.datum().inline());
      if (data instanceof PlutusData.Constr c
          && c.alternative() == 0
          && c.fields().size() > PROTOCOL_FEES_FIELD
          && c.fields().get(PROTOCOL_FEES_FIELD) instanceof PlutusData.DataInt fees
          && fees.value().signum() >= 0) {
        return fees.value().longValueExact();
      }
    } catch (RuntimeException ignored) {
      // malformed datum → treat protocol fees as zero (conservative; full coin counts as reserve)
    }
    return 0L;
  }
}
