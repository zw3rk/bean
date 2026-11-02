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
 * <p>{@link #txWireSize} is the per-era size: the standalone transaction length plus the tag-24
 * CBOR-in-CBOR wrapper (two tag bytes and the canonical byte-string length header). It is
 * consensus's Shelley-based {@code txWireSize = wrapCBORinCBOROverhead (tx ^. wireSizeTxF)}
 * (ouroboros-consensus {@code 2416493b}, {@code Shelley/Ledger/Mempool.hs:550-563, 966, 987}).
 *
 * <p>{@link #hfcTxWireSize} adds the HardFork era arm {@code [eraIndex, …]}: the size of the {@code
 * GenTx (HardForkBlock xs)} that cardano-node both advertises ({@code NodeKernel.hs:1117-1123}) and
 * re-derives from a delivered body ({@code Network/NodeToNode.hs:555-563}, {@code
 * HardFork/Combinator/Mempool.hs:342-354}). A provider advertises that one.
 */
public final class TxSubmission2WireSizes {

  /**
   * The HardFork era arm: a 2-element array header and the era index as a small unsigned integer, 2
   * bytes for every era index up to 23 ({@code HardFork/Combinator/Mempool.hs:347-349}). Cardano
   * has eight eras, so this is always 2.
   */
  public static final long HFC_ERA_ARM = 2L;

  private TxSubmission2WireSizes() {}

  /**
   * The size a provider advertises in {@code MsgReplyTxIds}, byte-exact with cardano-node: {@link
   * #txWireSize} plus {@link #HFC_ERA_ARM}. A V2 inbound peer compares it with the same quantity
   * computed from the body it receives.
   *
   * @param innerLength non-negative standalone transaction length
   * @throws IllegalArgumentException when {@code innerLength} is negative
   * @throws ArithmeticException when the represented wire size exceeds {@link Long#MAX_VALUE}
   */
  public static long hfcTxWireSize(long innerLength) {
    return Math.addExact(txWireSize(innerLength), HFC_ERA_ARM);
  }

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
