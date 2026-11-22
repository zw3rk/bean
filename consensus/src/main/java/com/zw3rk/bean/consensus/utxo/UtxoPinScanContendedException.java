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
package com.zw3rk.bean.consensus.utxo;

/**
 * HC21 R3-2: a scan at a {@link UtxoPin} ({@code GetUTxOByAddress}, {@code GetUTxOWhole}) that a
 * settle kept overtaking: every one of its bounded attempts saw a fold log new priors into the pin
 * while it ran, so none of them is known to be the pin's answer. The query fails rather than run
 * again without bound or hold the folds off (a held fold stalls block adoption for the scan). Not a
 * storage failure: it ends only the client's connection, and the client can ask again.
 */
public final class UtxoPinScanContendedException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  public UtxoPinScanContendedException(String message) {
    super(message);
  }
}
