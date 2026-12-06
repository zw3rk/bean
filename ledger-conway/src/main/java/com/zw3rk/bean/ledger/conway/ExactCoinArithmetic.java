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

import java.math.BigInteger;

/** Exact, non-negative arithmetic for modeled coin values at the collateral boundary. */
final class ExactCoinArithmetic {

  private ExactCoinArithmetic() {}

  static BigInteger coin(long value, String field) {
    if (value < 0) {
      throw new ValidationException(field + " must be non-negative, was " + value);
    }
    return BigInteger.valueOf(value);
  }

  /**
   * CN85: sums unsigned 64-bit coins exactly. A coin at or above 2^63 is held as a negative {@code
   * long}; it is read as its unsigned magnitude and the sum is unbounded, like the reference's
   * {@code Integer}-backed {@code Coin} ({@code Coin.hs:93}), so the caller judges it rather than
   * failing the transaction here.
   */
  static BigInteger add(BigInteger left, long right, String field) {
    return left.add(ValueConservation.u64(right));
  }

  static BigInteger multiply(BigInteger left, long right, String field) {
    return left.multiply(coin(right, field));
  }

  static BigInteger linear(long quantity, long coefficient, long constant, String field) {
    return coin(quantity, field + " quantity")
        .multiply(coin(coefficient, field + " coefficient"))
        .add(coin(constant, field + " constant"));
  }
}
