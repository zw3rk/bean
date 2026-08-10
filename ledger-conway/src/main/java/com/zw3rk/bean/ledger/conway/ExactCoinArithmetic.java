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

  static BigInteger add(BigInteger left, long right, String field) {
    BigInteger result = left.add(coin(right, field));
    if (result.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0) {
      throw new ValidationException(field + " sum exceeds the modeled coin domain: " + result);
    }
    return result;
  }

  static BigInteger subtract(BigInteger left, BigInteger right, String field) {
    BigInteger result = left.subtract(right);
    if (result.signum() < 0) {
      throw new ValidationException(field + " must be non-negative, was " + result);
    }
    return result;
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
