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
package com.zw3rk.bean.wallet.core;

/**
 * The outcome of building a wallet transaction: either a {@link Built} transaction or a specific,
 * distinguishable failure. {@link TransactionBuilder} previously collapsed all failures into a bare
 * {@code null}, so the UI could not tell "insufficient funds" apart from "the fee did not
 * stabilise" or "the change would be dust" — and mislabelled the latter two as insufficient funds.
 * Modelling the failures as a sealed hierarchy lets callers match exhaustively and report the real
 * cause.
 */
public sealed interface BuildResult {

  /** The transaction was built successfully. */
  record Built(BuiltTransaction transaction) implements BuildResult {}

  /**
   * The inputs cannot cover the recipient amount plus the network fee. {@code available} is the
   * total value of the inputs considered; {@code required} the amount that had to be covered.
   */
  record InsufficientFunds(long available, long required) implements BuildResult {}

  /**
   * A partial send would leave non-zero change below the min-UTxO floor (dust the node would
   * reject). The caller must send more, send all, or select fewer inputs.
   */
  record DustChange(long change, long minUtxo) implements BuildResult {}

  /** The fee-sizing fixpoint iteration did not stabilise within its bound. */
  record FeeDidNotConverge() implements BuildResult {}
}
