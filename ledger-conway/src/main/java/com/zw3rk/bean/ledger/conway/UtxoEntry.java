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
package com.zw3rk.bean.ledger.conway;

/**
 * A resolved UTxO entry: the lovelace {@code coin} held by an output and its {@code
 * paymentCredential} (the key or script hash that must authorise spending it). The credential is
 * {@code null} for Byron/bootstrap outputs, which are witnessed differently and are not required to
 * produce a Shelley vkey witness.
 *
 * <p>Note (footprint): the forward-validation path currently materialises every snapshot entry —
 * including its 28-byte credential hash — in an on-heap map. The production path should resolve
 * credentials on demand from the off-heap store (the {@code storage} module's LedgerDB), so the
 * resident set does not scale with the UTxO size.
 *
 * <p>{@code refScriptSize} is the {@code originalBytes} size of the output's reference script
 * (Conway TxOut key 3 {@code script_ref}), or 0 when it carries none — the per-input contribution
 * to the Conway reference-script min-fee surcharge (TX-3, cardano-ledger {@code
 * txNonDistinctRefScriptsSize}).
 */
public record UtxoEntry(
    long coin, Credential paymentCredential, MultiAsset assets, int refScriptSize) {

  /** An entry without a reference script (the common case). */
  public UtxoEntry(long coin, Credential paymentCredential, MultiAsset assets) {
    this(coin, paymentCredential, assets, 0);
  }

  /** An entry with a coin but no resolved credential or assets (e.g. a synthetic test input). */
  public static UtxoEntry ofCoin(long coin) {
    return new UtxoEntry(coin, null, MultiAsset.EMPTY, 0);
  }
}
