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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.HardForkApplyTxErrCodec;
import com.zw3rk.bean.ledger.conway.api.LedgerApplyTxErrorDecoder;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * NDC-4 (vectors 00117-00119): the wire form of {@code TreasuryWithdrawalReturnAccountsDoNotExist}
 * (GOV Sum 17, {@code NonEmpty AccountAddress}), in the Conway and the Dijkstra {@code
 * HardForkApplyTxErr} trees, and through the owner-neutral decoder.
 *
 * <p>cardano-ledger {@code a8202cd7f3}, {@code Rules/Gov.hs:215, 254, 296}: {@code
 * TreasuryWithdrawalReturnAccountsDoNotExist accounts -> Sum ... 17 !> To accounts}; the relays'
 * {@code cardano-ledger-conway-1.22.1.0}: {@code :218, 259, 301}. A {@code NonEmpty} is a plain
 * list, as for {@code GovActionsDoNotExist}.
 */
final class Regression_ndc4_treasury_accounts_codec_round_trip {

  private static final byte[] A = account(0xE0, 0x11);
  private static final byte[] B = account(0xF1, 0x22);

  private static byte[] account(int header, int fill) {
    byte[] out = new byte[29];
    java.util.Arrays.fill(out, (byte) fill);
    out[0] = (byte) header;
    return out;
  }

  private static ConwayApplyTxErr.TreasuryWithdrawalReturnAccountsDoNotExist failure() {
    return new ConwayApplyTxErr.TreasuryWithdrawalReturnAccountsDoNotExist(List.of(A, B));
  }

  /** The Conway tree: {@code [Right [6, [[3, [17, [acct, acct]]]]]]}. */
  @Test
  void theConwayEncodingIsGovSum17AndRoundTrips() {
    byte[] wire = HardForkApplyTxErrCodec.encode(failure());

    // [ [6, [ [3, [17, [A, B]]] ]] ]
    String hex = HexFormat.of().formatHex(wire);
    String expected =
        "81" // [Right a]
            + "82"
            + "06" // [era 6, ApplyTxError]
            + "81" // one failure
            + "82"
            + "03" // ConwayGovFailure
            + "82"
            + "11" // [17, accounts]
            + "82" // NonEmpty as a 2-element list
            + "581d"
            + HexFormat.of().formatHex(A)
            + "581d"
            + HexFormat.of().formatHex(B);
    assertEquals(expected, hex);

    ConwayApplyTxErr.TreasuryWithdrawalReturnAccountsDoNotExist back =
        assertInstanceOf(
            ConwayApplyTxErr.TreasuryWithdrawalReturnAccountsDoNotExist.class,
            HardForkApplyTxErrCodec.decodeFirst(wire).orElseThrow());
    assertEquals(2, back.rewardAccounts().size());
    assertArrayEquals(A, back.rewardAccounts().get(0));
    assertArrayEquals(B, back.rewardAccounts().get(1));
  }

  /** The Dijkstra tree carries the same GOV failure at the same tags (Gov.hs:220 reuses it). */
  @Test
  void theDijkstraTreeEncodesAndDecodesTheSameGovFailure() {
    byte[] wire = HardForkApplyTxErrCodec.encodeDijkstra(failure());

    ConwayApplyTxErr.TreasuryWithdrawalReturnAccountsDoNotExist back =
        assertInstanceOf(
            ConwayApplyTxErr.TreasuryWithdrawalReturnAccountsDoNotExist.class,
            HardForkApplyTxErrCodec.decodeFirst(wire).orElseThrow());
    assertEquals(2, back.rewardAccounts().size());
    assertArrayEquals(A, back.rewardAccounts().get(0));
  }

  /** The owner-neutral decoder projects it with copied accounts. */
  @Test
  void theOwnerNeutralDecoderProjectsIt() {
    LedgerApplyTxErrorDecoder.TreasuryWithdrawalReturnAccountsDoNotExist projected =
        assertInstanceOf(
            LedgerApplyTxErrorDecoder.TreasuryWithdrawalReturnAccountsDoNotExist.class,
            LedgerApplyTxErrorDecoder.decodeFirst(HardForkApplyTxErrCodec.encode(failure()))
                .orElseThrow());
    assertEquals(2, projected.rewardAccounts().size());
    projected.rewardAccounts().get(0)[0] = 0;
    assertArrayEquals(A, projected.rewardAccounts().get(0));
  }
}
