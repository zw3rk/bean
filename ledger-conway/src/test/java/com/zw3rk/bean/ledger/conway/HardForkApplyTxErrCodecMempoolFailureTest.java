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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.api.LedgerApplyTxErrorDecoder;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * NDC-B5: the wire form of {@code ConwayMempoolFailure Text} (LEDGER Sum 7), the structured error
 * of the mempool-only refusal of unelected committee voters below protocol major 11. cardano-ledger
 * {@code a8202cd7f3} {@code Conway/Rules/Ledger.hs:129} (constructor), {@code :254} ({@code Sum
 * ConwayMempoolFailure 7 !> To t}), {@code :273} (decoder); the relays' tag {@code :145, 267, 286}.
 */
final class HardForkApplyTxErrCodecMempoolFailureTest {

  private static final String TEXT =
      ConwayApplyTxErr.MempoolFailure.UNELECTED_VOTERS_PREFIX + "[KeyHashObj]";

  /** {@code [7, text]} under the Conway ledger failure: array(2), 7, text(len) bytes. */
  @Test
  void conwayEncodesLedgerSumSevenWithTheText() {
    String hex =
        HexFormat.of()
            .formatHex(HardForkApplyTxErrCodec.encode(new ConwayApplyTxErr.MempoolFailure("abc")));
    // [6 (Conway), [ [1 LedgerFailure? ...]]]: the tail is the failure itself: 82 07 63 616263
    assertTrue(hex.endsWith("8207" + "63" + "616263"), hex);
  }

  @Test
  void roundTripsTheTextExactly() {
    ConwayApplyTxErr failure = new ConwayApplyTxErr.MempoolFailure(TEXT);
    ConwayApplyTxErr back =
        HardForkApplyTxErrCodec.decodeFirst(HardForkApplyTxErrCodec.encode(failure)).orElseThrow();
    assertEquals(failure, back);
    assertTrue(((ConwayApplyTxErr.MempoolFailure) back).isUnelectedVotersPolicy());
  }

  @Test
  void onlyTheUnelectedVotersTextIsThePolicy() {
    assertTrue(new ConwayApplyTxErr.MempoolFailure(TEXT).isUnelectedVotersPolicy());
    assertFalse(
        new ConwayApplyTxErr.MempoolFailure(
                "All inputs are spent. Transaction has probably already been included")
            .isUnelectedVotersPolicy());
  }

  @Test
  void theApiProjectionCarriesTheText() {
    ConwayApplyTxErr failure = new ConwayApplyTxErr.MempoolFailure(TEXT);
    LedgerApplyTxErrorDecoder.MempoolFailure projected =
        assertInstanceOf(
            LedgerApplyTxErrorDecoder.MempoolFailure.class,
            LedgerApplyTxErrorDecoder.decodeFirst(HardForkApplyTxErrCodec.encode(failure))
                .orElseThrow());
    assertEquals(TEXT, projected.text());
  }
}
