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
package com.zw3rk.bean.dex.pending;

/** A DEX protocol or protocol-row family. See {@code lode/research/dex/} for identifiers. */
public enum Dex {
  MINSWAP_V1("Minswap V1"),
  MINSWAP_V2("Minswap V2"),
  SUNDAESWAP_V3("SundaeSwap V3"),
  WINGRIDERS_V2("WingRiders V2"),
  MUESLISWAP_AMM("MuesliSwap AMM"),
  MUESLISWAP_ORDERBOOK("MuesliSwap order-book"),
  GENIUSYIELD("GeniusYield"),
  SPECTRUM_LEGACY_CFMM("Spectrum legacy CFMM"),
  SPLASH_CURRENT_CFMM("Splash current CFMM"),
  SPLASH_WEIGHTED_V2("Splash weighted v2");

  private final String displayName;

  Dex(String displayName) {
    this.displayName = displayName;
  }

  public String displayName() {
    return displayName;
  }
}
