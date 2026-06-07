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
 * The protocol parameters M2 phase-1 validation needs, read positionally from
 * the Conway PParams array (order per cardano-ledger {@code EncCBOR
 * (ConwayPParams Identity)}): the linear min-fee coefficients (idx 0/1), the max
 * transaction size (idx 3), the stake-key / pool deposits (idx 5/6), and
 * coins-per-UTxO-byte (idx 14).
 */
public record ProtocolParams(
    long minFeeA,
    long minFeeB,
    long keyDeposit,
    long poolDeposit,
    long maxTxSize,
    long coinsPerUtxoByte) {

  /** The min-UTxO constant overhead (20 words × 8 bytes), per babbageMinUTxOValue. */
  public static final long MIN_UTXO_OVERHEAD = 160;

  /** Convenience for tests that do not exercise deposits or size limits. */
  public ProtocolParams(long minFeeA, long minFeeB) {
    this(minFeeA, minFeeB, 0, 0, 0, 0);
  }

  /** Convenience for tests that exercise deposits but not the size/min-UTxO limits. */
  public ProtocolParams(long minFeeA, long minFeeB, long keyDeposit, long poolDeposit) {
    this(minFeeA, minFeeB, keyDeposit, poolDeposit, 0, 0);
  }

  /** Convenience for tests that exercise the size limit but not min-UTxO. */
  public ProtocolParams(
      long minFeeA, long minFeeB, long keyDeposit, long poolDeposit, long maxTxSize) {
    this(minFeeA, minFeeB, keyDeposit, poolDeposit, maxTxSize, 0);
  }

  /** Minimum fee for a transaction of {@code txSizeBytes} (linear term only). */
  public long minFee(long txSizeBytes) {
    return txSizeBytes * minFeeA + minFeeB;
  }

  /** Minimum coin an output of {@code serializedSize} bytes must hold. */
  public long minUtxo(long serializedSize) {
    return (MIN_UTXO_OVERHEAD + serializedSize) * coinsPerUtxoByte;
  }
}
