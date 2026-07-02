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
package com.zw3rk.bean.index.http.scan;

import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.LedgerAccountingProjection;
import com.zw3rk.bean.index.cnt.AssetFingerprint;
import com.zw3rk.bean.index.cnt.Bech32;
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.index.http.Json;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;

/**
 * Shared JSON fragment builders for the cardanoscan-compat reshapers — the small pieces that recur
 * across block outputs, transaction inputs/outputs, mint bundles, and asset rows: a native-token
 * array (policy id, asset name, CIP-14 fingerprint, quantity), an output {@code value} object
 * (lovelace + tokens), and the id encoders (bech32 address / pool id, hex). Keeping these in one
 * place means every cardanoscan value renders identically regardless of which resource emitted it.
 */
public final class ScanJson {

  private static final HexFormat HEX = HexFormat.of();

  private ScanJson() {}

  /** A native-token array: one {@code {policyId, assetName, fingerprint, quantity}} per asset. */
  public static String tokens(MultiAsset assets) {
    Json.Arr arr = Json.arr();
    for (Map.Entry<AssetId, BigInteger> e : assets.quantities().entrySet()) {
      arr.raw(token(e.getKey(), e.getValue()));
    }
    return arr.build();
  }

  /** A single native-token object with its CIP-14 fingerprint and signed quantity. */
  public static String token(AssetId id, BigInteger quantity) {
    return Json.obj()
        .str("policyId", HEX.formatHex(id.policyId()))
        .str("assetName", HEX.formatHex(id.assetName()))
        .str("fingerprint", AssetFingerprint.of(id))
        .num("quantity", quantity)
        .build();
  }

  /** An output {@code value}: {@code {coin, tokens[]}} (cardanoscan's lovelace + native assets). */
  public static String value(long coin, MultiAsset assets) {
    return Json.obj().num("coin", coin).raw("tokens", tokens(assets)).build();
  }

  /** Bech32-encode a payment/stake address, or {@code null} for a null/empty address. */
  public static String addressBech32(byte[] address) {
    return (address == null || address.length == 0) ? null : CardanoAddress.toBech32(address);
  }

  /** Bech32-encode a 28-byte pool operator key hash as {@code pool1…} (CIP-5). */
  public static String poolBech32(byte[] poolIdHash) {
    return Bech32.encode("pool", poolIdHash);
  }

  /** Hex, or {@code null} for a null/empty byte array (so an absent field renders as JSON null). */
  public static String hexOrNull(byte[] bytes) {
    return (bytes == null || bytes.length == 0) ? null : HEX.formatHex(bytes);
  }

  /**
   * Emit the ledger-accounting <b>staleness marker</b> onto an accounting-derived response so a
   * client can tell whether the served ada-pots / pool stake / epoch σ / reward balances are
   * current or FROZEN. Three schema-stable fields:
   *
   * <ul>
   *   <li>{@code stale} — {@code true} when the {@link LedgerAccountingProjection} has degraded
   *       (frozen at a consistent-but-stale tip {@code T'} after a fold gap; see {@link
   *       LedgerAccountingProjection#isDegraded()}), else {@code false} (also {@code false} when no
   *       accounting is wired).
   *   <li>{@code asOf} — the slot the served accounting is as-of: the frozen tip when stale, the
   *       live tip otherwise; {@code null} before any block or when accounting is absent.
   *   <li>{@code staleReason} — why it froze (from {@link
   *       LedgerAccountingProjection#degradedReason()}) when stale, else {@code null}.
   * </ul>
   *
   * <p>A degraded projection deliberately keeps serving its (correct-but-stale) values rather than
   * null-stubbing them, so this marker is the only signal that the numbers trail the chain tip.
   */
  public static void accountingStaleness(Json.Obj o, LedgerAccountingProjection accounting) {
    boolean stale = accounting != null && accounting.isDegraded();
    o.bool("stale", stale);
    Optional<IndexPoint> tip = accounting == null ? Optional.empty() : accounting.tip();
    if (tip.isPresent()) {
      o.num("asOf", tip.get().slot());
    } else {
      o.nul("asOf");
    }
    if (stale) {
      o.str(
          "staleReason", accounting.degradedReason().orElse("accounting frozen after a fold gap"));
    } else {
      o.nul("staleReason");
    }
  }
}
