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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.HardForkApplyTxErrCodec;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * Regression (#60): {@code MaxTxSizeUTxO} was encoded with the {@code Mismatch} fields swapped
 * ({@code [max, measured]}). Conway encodes it as {@code ToGroup mm} <em>without</em> swapping
 * (unlike {@code FeeTooSmallUTxO}, which uniquely {@code swapMismatch}es), and {@code
 * EncCBORGroup(Mismatch) = [mismatchSupplied, mismatchExpected] = [measured, max]}. A round-trip
 * test cannot catch the swap (encoder + decoder agreed with each other), so this asserts the actual
 * <b>wire byte order</b> against the verified ledger encoding — a real node rejection would
 * otherwise be decoded with {@code measuredTransactionSize}/{@code maximumTransactionSize} swapped.
 */
final class Regression_ogmios60_maxtxsize_mismatch_order {

  @Test
  void maxTxSizeEncodesMeasuredBeforeMaxOnTheWire() {
    byte[] wire =
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.MaxTxSize(/* measured */ 100, /* max */ 200));
    String hex = HexFormat.of().formatHex(wire);
    int measuredPos = hex.indexOf("1864"); // CBOR uint 100 (measured / mismatchSupplied) — first
    int maxPos = hex.indexOf("18c8"); // CBOR uint 200 (max / mismatchExpected) — second
    assertTrue(measuredPos >= 0 && maxPos >= 0, "both values present on the wire: " + hex);
    assertTrue(measuredPos < maxPos, "measured must precede max (ToGroup, no swap): " + hex);
  }

  @Test
  void maxTxSizeRoundTripsThroughTheCodec() {
    ConwayApplyTxErr e = new ConwayApplyTxErr.MaxTxSize(16_384, 20_000);
    assertEquals(
        e, HardForkApplyTxErrCodec.decodeFirst(HardForkApplyTxErrCodec.encode(e)).orElseThrow());
  }
}
