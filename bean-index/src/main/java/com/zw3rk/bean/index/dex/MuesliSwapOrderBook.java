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
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import java.util.Optional;

/**
 * Unregistered MuesliSwap legacy order-book recognizer.
 *
 * <p>This deliberately identifies only V1/V1.1 order script outputs. It does not decode pending swap
 * intent from open-order UTxOs and does not emit fills; proven fills require full spent-order
 * transaction context via {@link DexTransactionContextOrderBookFillDecoder}.
 */
public final class MuesliSwapOrderBook implements DexDef {

  static final String ORDER_V1_CRED_HEX =
      "ea184d0a7e640c4b5daa3f2cef851e75477729c2fd89f6ffbed7874c";
  static final String ORDER_V1_1_CRED_HEX =
      "15b95fdaceeb507073a1bd198803373beeafbd82560fbf8abe9073ff";

  private static final Fee NO_POOL_FEE = new Fee(0, 1);

  @Override
  public Dex dex() {
    return Dex.MUESLISWAP_ORDERBOOK;
  }

  @Override
  public boolean requiresContextTradeDecoder() {
    return true;
  }

  @Override
  public Optional<String> poolIdOf(MultiAsset value) {
    return Optional.empty();
  }

  @Override
  public boolean isOrderAddress(byte[] address) {
    return orderVersionOf(address).isPresent();
  }

  Optional<String> orderVersionOf(byte[] address) {
    if (address == null) {
      return Optional.empty();
    }
    return CardanoAddress.paymentCredentialHex(address)
        .flatMap(
            cred -> {
              if (ORDER_V1_CRED_HEX.equals(cred)) {
                return Optional.of("v1");
              }
              if (ORDER_V1_1_CRED_HEX.equals(cred)) {
                return Optional.of("v1.1");
              }
              return Optional.empty();
            });
  }

  @Override
  public Optional<DexOrderIntent> decodeOrderIntent(
      MultiAsset value, long coin, byte[] inlineDatum) {
    return Optional.empty();
  }

  @Override
  public boolean isSystemAsset(AssetId asset) {
    return false;
  }

  @Override
  public Fee feeOf(byte[] inlineDatum) {
    return NO_POOL_FEE;
  }
}
