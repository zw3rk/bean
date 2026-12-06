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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * CN33 and CN36: served MsgRejectTx bytes of two Conway predicate failures.
 *
 * <p>CN33: {@code ZeroTreasuryWithdrawals} is {@code [15, govAction]} (cardano-ledger {@code
 * Conway/Rules/Gov.hs:291}), not the argument-less {@code [15]}. CN36: {@code
 * ReferenceInputsNotDisjointFromInputs (NonEmpty TxIn)} encodes the NonEmpty as a bare list ({@code
 * EncCBOR (NonEmpty a) = encCBOR . toList}, cardano-ledger-binary {@code EncCBOR.hs:307}), with no
 * set tag 258.
 */
final class HardForkApplyTxErrCodecCn33Cn36Test {

  private static final HexFormat HEX = HexFormat.of();
  private static final byte[] ACCOUNT_KEY = account(0xE1, 0x11);
  private static final byte[] ACCOUNT_SCRIPT = account(0xF1, 0x22);

  private static byte[] account(int header, int fill) {
    byte[] a = new byte[29];
    a[0] = (byte) header;
    java.util.Arrays.fill(a, 1, 29, (byte) fill);
    return a;
  }

  private static String tail(byte[] bytes, int n) {
    return HEX.formatHex(bytes, bytes.length - n, bytes.length);
  }

  // ---- CN33 ----

  /** (-) The failure carries its GovAction: {@code [3,[15,[2,{acct:0},null]]]}. */
  @Test
  void zeroTreasuryWithdrawalsCarriesTheGovAction() {
    byte[] bytes =
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.ZeroTreasuryWithdrawals(List.of(ACCOUNT_KEY), Optional.empty()));
    String expected = "8203" + "820f" + "8302" + "a1" + "581d" + HEX.formatHex(ACCOUNT_KEY) + "00" + "f6";
    assertEquals(expected, tail(bytes, expected.length() / 2));
  }

  /** (-) Accounts are in ledger Map order (script before key credential) with the guardrail. */
  @Test
  void accountsAreInLedgerMapOrderAndGuardrailIsKept() {
    byte[] hash = new byte[28];
    byte[] bytes =
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.ZeroTreasuryWithdrawals(
                List.of(ACCOUNT_KEY, ACCOUNT_SCRIPT), Optional.of(hash)));
    String expected =
        "8203820f8302a2"
            + "581d" + HEX.formatHex(ACCOUNT_SCRIPT) + "00"
            + "581d" + HEX.formatHex(ACCOUNT_KEY) + "00"
            + "581c" + HEX.formatHex(hash);
    assertEquals(expected, tail(bytes, expected.length() / 2));
  }

  /** (+) Round trip through the decoder, including the argument-less legacy form. */
  @Test
  void zeroTreasuryWithdrawalsRoundTrips() {
    ConwayApplyTxErr failure =
        new ConwayApplyTxErr.ZeroTreasuryWithdrawals(List.of(ACCOUNT_KEY), Optional.empty());
    byte[] bytes = HardForkApplyTxErrCodec.encode(failure);
    ConwayApplyTxErr.ZeroTreasuryWithdrawals decoded =
        assertInstanceOf(
            ConwayApplyTxErr.ZeroTreasuryWithdrawals.class,
            HardForkApplyTxErrCodec.decodeFirst(bytes).orElseThrow());
    assertEquals(1, decoded.rewardAccounts().size());
    assertArrayEquals(ACCOUNT_KEY, decoded.rewardAccounts().get(0));
    assertArrayEquals(bytes, HardForkApplyTxErrCodec.encode(decoded));
    // The no-argument form still decodes (and encodes with an empty action map).
    byte[] bare = HardForkApplyTxErrCodec.encode(new ConwayApplyTxErr.ZeroTreasuryWithdrawals());
    assertInstanceOf(
        ConwayApplyTxErr.ZeroTreasuryWithdrawals.class,
        HardForkApplyTxErrCodec.decodeFirst(bare).orElseThrow());
    assertTrue(HEX.formatHex(bare).endsWith("820f8302a0f6"), HEX.formatHex(bare));
  }

  // ---- CN36 ----

  private static byte[] contextError(String message) {
    ConwayApplyTxErr.BadTranslation bt =
        assertInstanceOf(
            ConwayApplyTxErr.BadTranslation.class,
            HardForkApplyTxErrCodec.conwayContextError(message, null, null).orElseThrow());
    return bt.contextError();
  }

  /** (-) tag 15 payload is a bare list: no D8 02 before the TxIns. */
  @Test
  void referenceInputsNotDisjointIsABareList() {
    String id0 = "aa".repeat(32);
    String id1 = "bb".repeat(32);
    byte[] ce =
        contextError(
            "CollectErrors [BadTranslation (ReferenceInputsNotDisjointFromInputs: "
                + id1 + "#1, " + id0 + "#0)] for the PlutusV3 script");
    // [15, [[id0, 0], [id1, 1]]] in canonical TxIn order.
    assertEquals(
        "820f" + "82" + "8258" + "20" + id0 + "00" + "8258" + "20" + id1 + "01",
        HEX.formatHex(ce));
  }

  /** (+/regression CN36) no tag 258 anywhere, so a stock client decodes the list. */
  @Test
  void noSetTagBeforeThePayload() {
    byte[] ce =
        contextError(
            "CollectErrors [BadTranslation (ReferenceInputsNotDisjointFromInputs: "
                + "cc".repeat(32) + "#3)] for the PlutusV3 script");
    assertEquals(0x0f, ce[1]);
    assertEquals((byte) 0x81, ce[2], "a one-element array follows the tag 15, not D8 02");
  }
}
