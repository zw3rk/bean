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
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * NDC-5 (g): byte-exact wire vectors and round trips of the three new predicate failures, in the
 * Conway tree (era 6) and the Dijkstra tree (era 7).
 *
 * <ul>
 *   <li>UTXO Sum 8 {@code WrongNetworkWithdrawal !> To net !> To (NonEmptySet AccountAddress)} →
 *       {@code [8, net, 258([acct, ...])]} (Conway {@code Rules/Utxo.hs} :334 at {@code
 *       a8202cd7f3}, :326 at {@code cardano-ledger-conway-1.22.1.0});
 *   <li>UTXO Sum 16 {@code WrongNetworkInTxBody !> ToGroup (swapMismatch mm)} → {@code [16,
 *       expected, supplied]} (:343 / :334); Dijkstra Sum 15 {@code !> To mm} → {@code [15,
 *       [supplied, expected]]} (Dijkstra {@code Rules/Utxo.hs} :506 at {@code d93c6546});
 *   <li>GOV Sum 16 {@code ProposalReturnAccountDoesNotExist !> To AccountAddress} → {@code [16,
 *       account]} under {@code ConwayGovFailure} (Conway {@code Rules/Gov.hs} :294 / :299; Dijkstra
 *       {@code Rules/Gov.hs} :193).
 * </ul>
 */
final class Regression_ndc5_codec_wrong_network_vectors {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] account(int header, int fill) {
    byte[] a = new byte[29];
    Arrays.fill(a, (byte) fill);
    a[0] = (byte) header;
    return a;
  }

  // ---- Conway tree -----------------------------------------------------------------------------

  @Test
  @DisplayName("Conway UTXO 16 WrongNetworkInTxBody: [16, expected, supplied], byte-exact")
  void conwayWrongNetworkInTxBody() {
    byte[] wire = HardForkApplyTxErrCodec.encode(new ConwayApplyTxErr.WrongNetworkInTxBody(0, 1));
    // [Right [6, [ [1 UTXOW, [0 UTXO, [16, 0, 1]]] ]]]
    assertEquals("818206818201820083100001", HEX.formatHex(wire));
    assertEquals(
        new ConwayApplyTxErr.WrongNetworkInTxBody(0, 1),
        HardForkApplyTxErrCodec.decodeFirst(wire).orElseThrow());
  }

  @Test
  @DisplayName("Conway UTXO 8 WrongNetworkWithdrawal: [8, net, 258([accounts])], byte-exact")
  void conwayWrongNetworkWithdrawal() {
    byte[] script = account(0xF1, 0x33);
    byte[] key = account(0xE1, 0x22);
    byte[] wire =
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.WrongNetworkWithdrawal(0, List.of(script, key)));
    String expected =
        "8182068182018200" // [Right [6, [ [1, [0,
            + "830800" //  [8, 0,
            + "d90102" //  258(
            + "82" //  [2 accounts
            + "581d"
            + HEX.formatHex(script) //  bytes(29)
            + "581d"
            + HEX.formatHex(key);
    assertEquals(expected, HEX.formatHex(wire));
    ConwayApplyTxErr.WrongNetworkWithdrawal back =
        assertInstanceOf(
            ConwayApplyTxErr.WrongNetworkWithdrawal.class,
            HardForkApplyTxErrCodec.decodeFirst(wire).orElseThrow());
    assertEquals(0, back.network());
    assertEquals(2, back.rewardAccounts().size());
    assertArrayEquals(script, back.rewardAccounts().get(0));
    assertArrayEquals(key, back.rewardAccounts().get(1));
  }

  @Test
  @DisplayName("Conway GOV 16 ProposalReturnAccountDoesNotExist: [16, account], byte-exact")
  void conwayProposalReturnAccountDoesNotExist() {
    byte[] account = account(0xE0, 0x44);
    byte[] wire =
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.ProposalReturnAccountDoesNotExist(account));
    // [Right [6, [ [3 ConwayGovFailure, [16, account]] ]]]
    assertEquals("81820681820382" + "10" + "581d" + HEX.formatHex(account), HEX.formatHex(wire));
    ConwayApplyTxErr.ProposalReturnAccountDoesNotExist back =
        assertInstanceOf(
            ConwayApplyTxErr.ProposalReturnAccountDoesNotExist.class,
            HardForkApplyTxErrCodec.decodeFirst(wire).orElseThrow());
    assertArrayEquals(account, back.rewardAccount());
  }

  // ---- Dijkstra tree ---------------------------------------------------------------------------

  @Test
  @DisplayName("Dijkstra UTXO 15 WrongNetworkInTxBody: [15, [supplied, expected]], byte-exact")
  void dijkstraWrongNetworkInTxBody() {
    byte[] wire =
        HardForkApplyTxErrCodec.encodeDijkstra(new ConwayApplyTxErr.WrongNetworkInTxBody(0, 1));
    // [Right [7, [ [1 LedgerFailure, [1 UTXOW, [0 UTXO, [15, [supplied 1, expected 0]]]]] ]]]
    assertEquals("8182078182018201820082" + "0f" + "820100", HEX.formatHex(wire));
    assertEquals(
        new ConwayApplyTxErr.WrongNetworkInTxBody(0, 1),
        HardForkApplyTxErrCodec.decodeFirst(wire).orElseThrow());
  }

  @Test
  @DisplayName("Dijkstra GOV 16 ProposalReturnAccountDoesNotExist: [16, account], byte-exact")
  void dijkstraProposalReturnAccountDoesNotExist() {
    byte[] account = account(0xE0, 0x44);
    byte[] wire =
        HardForkApplyTxErrCodec.encodeDijkstra(
            new ConwayApplyTxErr.ProposalReturnAccountDoesNotExist(account));
    // [Right [7, [ [1 LedgerFailure, [3 GovFailure, [16, account]]] ]]]
    assertEquals(
        "8182078182018203" + "82" + "10" + "581d" + HEX.formatHex(account), HEX.formatHex(wire));
    ConwayApplyTxErr.ProposalReturnAccountDoesNotExist back =
        assertInstanceOf(
            ConwayApplyTxErr.ProposalReturnAccountDoesNotExist.class,
            HardForkApplyTxErrCodec.decodeFirst(wire).orElseThrow());
    assertArrayEquals(account, back.rewardAccount());
  }

  // ---- the Failure projection ------------------------------------------------------------------

  @Test
  @DisplayName("the decoded Failure projection carries all three")
  void failureProjection() {
    byte[] account = account(0xE0, 0x44);
    assertEquals(
        new LedgerApplyTxErrorDecoder.WrongNetworkInTxBody(1, 0),
        LedgerApplyTxErrorDecoder.decodeFirst(
                HardForkApplyTxErrCodec.encode(new ConwayApplyTxErr.WrongNetworkInTxBody(1, 0)))
            .orElseThrow());
    LedgerApplyTxErrorDecoder.Failure gov =
        LedgerApplyTxErrorDecoder.decodeFirst(
                HardForkApplyTxErrCodec.encode(
                    new ConwayApplyTxErr.ProposalReturnAccountDoesNotExist(account)))
            .orElseThrow();
    assertArrayEquals(
        account,
        assertInstanceOf(LedgerApplyTxErrorDecoder.ProposalReturnAccountDoesNotExist.class, gov)
            .rewardAccount());
    LedgerApplyTxErrorDecoder.Failure withdrawal =
        LedgerApplyTxErrorDecoder.decodeFirst(
                HardForkApplyTxErrCodec.encode(
                    new ConwayApplyTxErr.WrongNetworkWithdrawal(0, List.of(account))))
            .orElseThrow();
    assertEquals(
        0,
        assertInstanceOf(LedgerApplyTxErrorDecoder.WrongNetworkWithdrawal.class, withdrawal)
            .network());
  }
}
