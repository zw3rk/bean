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
package com.zw3rk.bean.node.replay;

/**
 * CN191: the {@code TxIn} index of a phase-2-failed transaction's collateral return. Upstream
 * ({@code Babbage/Collateral.hs mkCollateralTxIn}) uses {@code txIxFromIntegral (length outputs)}
 * and falls back to {@code TxIx maxBound} (65535) when the count does not fit a Word16. Identical
 * to the plain output count for every transaction under 65536 outputs.
 */
public final class CollateralReturnIndex {

  private static final int TX_IX_MAX = 0xFFFF;

  private CollateralReturnIndex() {}

  /** The collateral-return index for a transaction with {@code regularOutputs} outputs. */
  public static int of(int regularOutputs) {
    return Math.min(regularOutputs, TX_IX_MAX);
  }
}
