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
 * The protocol parameters M2 phase-1 validation needs: the linear min-fee
 * coefficients (idx 0/1), the max transaction size (idx 3), and the stake-key /
 * pool deposits (idx 5/6), read positionally from the Conway PParams array.
 */
public record ProtocolParams(
    long minFeeA, long minFeeB, long keyDeposit, long poolDeposit, long maxTxSize) {

  /** Convenience for tests that do not exercise deposits or size limits. */
  public ProtocolParams(long minFeeA, long minFeeB) {
    this(minFeeA, minFeeB, 0, 0, 0);
  }

  /** Convenience for tests that exercise deposits but not the size limit. */
  public ProtocolParams(long minFeeA, long minFeeB, long keyDeposit, long poolDeposit) {
    this(minFeeA, minFeeB, keyDeposit, poolDeposit, 0);
  }

  /** Minimum fee for a transaction of {@code txSizeBytes} (linear term only). */
  public long minFee(long txSizeBytes) {
    return txSizeBytes * minFeeA + minFeeB;
  }
}
