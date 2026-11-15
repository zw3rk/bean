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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression (A-HIGH-13): a {@code treasury_withdrawals_action} whose per-account coins fold to
 * more than {@code int64} must keep its true, non-zero total — never wrap to {@code 0} and
 * false-trip the {@code ZeroTreasuryWithdrawals} gate.
 *
 * <p>A {@code coin} is a uint64 on the wire, and at decoder version ≥ 9 (Conway) upstream's {@code
 * DecCBOR Coin} is {@code Coin . fromIntegral <$> decodeWord64} into an <b>unbounded</b> {@code
 * Integer} (cardano-ledger {@code Coin.hs}) — so a coin ≥ 2^63 is legal to decode and two entries
 * of {@code 0x8000000000000000} fold to {@code 2^64}. That is a perfectly non-zero {@code F.fold
 * wdrls}, so the GOV rule passes and the proposal goes on chain. bean summed the map into a plain
 * {@code long}, which wraps that to exactly {@code 0}, so {@code
 * LedgerValidator.requireGovernanceProposals} threw {@code ZeroTreasuryWithdrawals} — from {@code
 * applyBlockTransaction}, not merely mempool admission. bean therefore <b>rejected a block the
 * network accepted</b> and the live block producer forked off, for the price of one {@code
 * govActionDeposit}. Sibling of {@code Regression_value_conservation_coin_overflow}: the same
 * unsigned-{@code BigInteger} treatment {@code requireValueConservation} already had, applied to
 * the governance path that never got it.
 *
 * <p>The second test is the guard against over-loosening: an all-zero withdrawals map must still be
 * rejected, because upstream really does require {@code F.fold wdrls /= mempty}.
 */
final class Regression_treasury_withdrawal_uint64_sum_overflow {

  /** {@code 0x8000000000000000} — the smallest uint64 that reads back as a negative Java long. */
  private static final long TWO_POW_63 = Long.MIN_VALUE;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * A transaction body {@code {0: [input], 1: [output], 2: 0, 20: [proposal]}} whose single
   * proposal is a {@code treasury_withdrawals_action} over two distinct reward accounts.
   */
  private static byte[] bodyWithTwoWithdrawals(long firstCoin, long secondCoin) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0) // inputs
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(filled(32, 0x01))
        .writeUInt(0)
        .writeUInt(1) // outputs
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00))
        .writeUInt(1)
        .writeUInt(1000)
        .writeUInt(2) // fee
        .writeUInt(0)
        .writeUInt(20) // proposal_procedures
        .writeArrayHeader(1)
        .writeArrayHeader(4)
        .writeUInt(0) // deposit (govActionDeposit unset below, so 0 is accepted)
        .writeBytes(filled(29, 0xE0)) // proposal return account
        .writeArrayHeader(3) // gov_action = [2, {reward_account => coin}, guardrail/nil]
        .writeUInt(2)
        .writeMapHeader(2)
        .writeBytes(filled(29, 0xE1))
        .writeUInt(firstCoin) // written unsigned
        .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0xE2))
        .writeUInt(secondCoin)
        .writeNull() // guardrails_script_hash
        .writeNull() // anchor
        .toByteArray();
  }

  private static ConwayBlockBody.BlockTransaction blockTx(byte[] body) {
    return new ConwayBlockBody.BlockTransaction(
        ConwayTx.decodeBody(body), body, new WitnessSet(List.of()), filled(20, 0), null, true);
  }

  private static LedgerValidator validator() {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    // No credential on the entry ⇒ no witness required; networkId defaults to -1 ⇒ the network
    // checks are skipped, isolating the zero-sum decision.
    utxo.put(new Transaction.Input(filled(32, 0x01), 0), UtxoEntry.ofCoin(1000));
    return new LedgerValidator(utxo, new ProtocolParams(0, 0));
  }

  @Test
  void twoCoinsAtTwoPow63FoldToTwoPow64AndTheBlockIsAccepted() {
    byte[] body = bodyWithTwoWithdrawals(TWO_POW_63, TWO_POW_63);

    Governance.GovAction.TreasuryWithdrawals decoded =
        (Governance.GovAction.TreasuryWithdrawals)
            ConwayTx.decodeBody(body).governanceProposals().get(0).action();
    assertEquals(
        BigInteger.ONE.shiftLeft(64),
        decoded.totalWithdrawal(),
        "the fold of two uint64 2^63 coins is 2^64, exactly as upstream's unbounded Coin computes");
    assertEquals(
        List.of(TWO_POW_63, TWO_POW_63),
        decoded.coins(),
        "per-account coins keep their raw unsigned uint64 wire value");

    LedgerValidator validator = validator();
    validator.applyBlockTransaction(blockTx(body));
    assertFalse(
        validator.contains(new Transaction.Input(filled(32, 0x01), 0)),
        "the chain-valid proposal block must apply, not be rejected as ZeroTreasuryWithdrawals");
  }

  @Test
  void anAllZeroWithdrawalsMapIsStillRejected() {
    byte[] body = bodyWithTwoWithdrawals(0, 0);
    assertEquals(
        BigInteger.ZERO,
        ((Governance.GovAction.TreasuryWithdrawals)
                ConwayTx.decodeBody(body).governanceProposals().get(0).action())
            .totalWithdrawal());
    ValidationException e =
        assertThrows(
            ValidationException.class, () -> validator().applyBlockTransaction(blockTx(body)));
    assertTrue(e.getMessage().contains("ZeroTreasuryWithdrawals"), e.getMessage());
  }
}
