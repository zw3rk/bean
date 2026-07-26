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
import com.zw3rk.bean.dex.pending.DexOrderDef;
import com.zw3rk.bean.dex.pending.DexOrderIntent;
import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import java.math.BigInteger;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Per-DEX <b>identification</b> (ADR-0028): recognise a pool / order UTxO and extract the pool id —
 * the first, version-specific step before any datum decoding (the pool/order datum decoders are
 * layered on top, per {@code lode/plan/bean-cnt-dex-analytics.md} P1.T1.2 / P2.T2.1). Each DEX
 * version implements this its own way (e.g. Minswap V1 carries the pool id in its pool-NFT asset
 * name, while V2 marks pools with a shared {@code MSP} NFT and puts the pool id on the LP token),
 * so the registry is a list of these rather than one switch. Pure + stateless.
 */
public interface DexDef extends DexOrderDef {

  Dex dex();

  default String displayName() {
    return dex().displayName();
  }

  /**
   * True when reserve-delta-only swap reconstruction is not production-safe for this DEX. These
   * protocols must emit trades through a transaction-context decoder, or fail closed with no trade.
   */
  default boolean requiresContextTradeDecoder() {
    return false;
  }

  /**
   * If {@code value} is a pool UTxO of this DEX, its pool id as lowercase hex (the per-pool
   * identifier — the pool-NFT/LP asset name); otherwise empty. Robust identification is by the
   * pool's identity NFT in the value, not by address (stake parts vary across pools).
   */
  Optional<String> poolIdOf(MultiAsset value);

  /** Whether {@code address} is one of this DEX's order/batcher script addresses. */
  boolean isOrderAddress(byte[] address);

  /**
   * Decode a pending order's normalized swap intent from its output pieces. Empty means either this
   * DEX has no production-safe order decoder yet, the datum is missing/malformed, or the order is
   * not a supported swap variant.
   */
  default Optional<DexOrderIntent> decodeOrderIntent(
      MultiAsset value, long coin, byte[] inlineDatum) {
    return Optional.empty();
  }

  /**
   * Whether {@code asset} is one of this DEX's system assets (pool-identity NFT / LP token /
   * factory) — excluded when reading the pool's two reserves out of the UTxO value.
   */
  boolean isSystemAsset(AssetId asset);

  /**
   * The pool's trading fee — a protocol constant (V1) or read from the inline pool datum bytes (V2;
   * {@code null} when the pool UTxO carries no inline datum).
   */
  Fee feeOf(byte[] inlineDatum);

  /** A trading fee as numerator/denominator (e.g. 3/1000 = 0.3%). */
  record Fee(int numerator, int denominator) {}

  /**
   * Decode a pool from its raw UTxO pieces: the pool id from the identity NFT in {@code value}, the
   * two reserves from {@code value} (the non-system assets; an ADA side, if any, is {@code coin}),
   * and the fee from {@link #feeOf}. Empty unless this is a well-formed two-asset pool of this DEX.
   * Reserves are sorted deterministically (ADA first, else by asset id) so {@code assetA} is stable
   * across blocks. This raw form lets a fold read block outputs directly (no index Match needed).
   */
  default Optional<PoolState> decodePool(
      MultiAsset value, long coin, byte[] inlineDatum, long slot, long blockNo, String txId) {
    Optional<String> id = poolIdOf(value);
    if (id.isEmpty()) {
      return Optional.empty();
    }
    List<Map.Entry<AssetId, BigInteger>> tokens =
        value.quantities().entrySet().stream()
            .filter(e -> e.getValue().signum() > 0 && !isSystemAsset(e.getKey()))
            .sorted(
                Comparator.comparing((Map.Entry<AssetId, BigInteger> e) -> e.getKey().toString()))
            .toList();
    Optional<AssetId> a;
    BigInteger ra;
    Optional<AssetId> b;
    BigInteger rb;
    if (tokens.size() == 2) {
      a = Optional.of(tokens.get(0).getKey());
      ra = tokens.get(0).getValue();
      b = Optional.of(tokens.get(1).getKey());
      rb = tokens.get(1).getValue();
    } else if (tokens.size() == 1) {
      a = Optional.empty(); // the other side is ADA (the coin)
      ra = BigInteger.valueOf(coin);
      b = Optional.of(tokens.get(0).getKey());
      rb = tokens.get(0).getValue();
    } else {
      return Optional.empty();
    }
    Fee fee = feeOf(inlineDatum);
    return Optional.of(
        new PoolState(
            dex(),
            id.get(),
            a,
            ra,
            b,
            rb,
            fee.numerator(),
            fee.denominator(),
            slot,
            blockNo,
            txId));
  }

  /**
   * Decode a pool with the output address available. Most DEXs identify pools by identity asset
   * only, but some protocols also need the payment credential to reject spoofed value-only matches.
   */
  default Optional<PoolState> decodePool(
      MultiAsset value,
      long coin,
      byte[] inlineDatum,
      byte[] address,
      long slot,
      long blockNo,
      String txId) {
    return decodePool(value, coin, inlineDatum, slot, blockNo, txId);
  }

  /** Convenience: decode a pool from an index {@link Match}. */
  default Optional<PoolState> decodePool(Match poolUtxo, long slot, long blockNo) {
    byte[] inline =
        poolUtxo.datum().kind() == Match.DatumRef.Kind.INLINE ? poolUtxo.datum().inline() : null;
    return decodePool(
        poolUtxo.assets(),
        poolUtxo.coin(),
        inline,
        poolUtxo.address(),
        slot,
        blockNo,
        poolUtxo.ref().txIdHex());
  }
}
