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
package com.zw3rk.bean.network.protocols.txsubmission2;

/**
 * Storage- and codec-independent TxSubmission2 wire-size arithmetic for transaction providers.
 *
 * <p>The advertised size is the standalone transaction length plus the tag-24 CBOR-in-CBOR wrapper:
 * two tag bytes and the canonical byte-string length header. The surrounding HardFork era arm is
 * not part of the ledger transaction size.
 */
public final class TxSubmission2WireSizes {

  private TxSubmission2WireSizes() {}

  /**
   * Return the bytes occupied by a standalone transaction inside its tag-24 CBOR-in-CBOR wrapper.
   *
   * @param innerLength non-negative standalone transaction length
   * @throws IllegalArgumentException when {@code innerLength} is negative
   * @throws ArithmeticException when the represented wire size exceeds {@link Long#MAX_VALUE}
   */
  public static long txWireSize(long innerLength) {
    return Math.addExact(innerLength, cborInCborOverhead(innerLength));
  }

  static long cborInCborOverhead(long innerLength) {
    if (innerLength < 0) {
      throw new IllegalArgumentException("innerLength must be >= 0");
    }
    long lengthHeader =
        innerLength <= 0x17L ? 1L : innerLength <= 0xFFL ? 2L : innerLength <= 0xFFFFL ? 3L : 5L;
    return 2L + lengthHeader;
  }
}
