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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * The ADA value-preservation equation ({@link ValueConservation}). Synthetic transactions exercise
 * the balance {@code Σin + withdrawals + refunds == Σout + fee + deposits + donation}, including
 * the stake-registration deposit term. The full rule is verified on 1.8M real mainnet transactions
 * by {@code MultiEraConservationIT}.
 */
final class ValueConservationTest {

  private static final long KEY_DEPOSIT = 2_000_000L;

  private static byte[] hex(String h) {
    return HexFormat.of().parseHex(h.replace(" ", ""));
  }

  // {0:[input], 1:[[h'00', 900000]], 2:100000} — a plain payment.
  private static final String PAYMENT =
      "a3"
          + "00 81 82 5820 0000000000000000000000000000000000000000000000000000000000000000 00"
          + "01 81 82 4100 1a000dbba0"
          + "02 1a000186a0";

  // {…, 4:[[0,[0,h28]]]} — payment plus a stake_registration certificate (+keyDeposit).
  private static final String PAYMENT_WITH_STAKE_REG =
      "a4"
          + "00 81 82 5820 0000000000000000000000000000000000000000000000000000000000000000 00"
          + "01 81 82 4100 1a000dbba0"
          + "02 1a000186a0"
          + "04 81 82 00 82 00 581c 11111111111111111111111111111111111111111111111111111111";

  @Test
  void plainPaymentConservesWhenInputEqualsOutputPlusFee() {
    Transaction tx = ConwayTx.decodeBody(hex(PAYMENT), false);
    // output 900000 + fee 100000 = 1000000.
    assertEquals(1_000_000, ValueConservation.produced(tx, KEY_DEPOSIT), "produced = out + fee");
    assertTrue(
        ValueConservation.isConserved(1_000_000, tx, KEY_DEPOSIT),
        "input 1_000_000 conserves exactly");
    assertFalse(
        ValueConservation.isConserved(999_999, tx, KEY_DEPOSIT), "a short input is not conserved");
  }

  // {0:[input], 1:[[h'00',900000]], 2:100000, 20:[[100000000, reward_account, [6 info], anchor]]}
  // — a payment that also tables a Conway governance proposal (deposit 100,000,000).
  private static final String PAYMENT_WITH_PROPOSAL =
      "a4"
          + "00 81 82 5820 0000000000000000000000000000000000000000000000000000000000000000 00"
          + "01 81 82 4100 1a000dbba0"
          + "02 1a000186a0"
          + "14 81 84 1a05f5e100"
          + " 581d e100000000000000000000000000000000000000000000000000000000"
          + " 8106 826040";

  @Test
  void governanceProposalDepositEntersTheProducedSide() {
    // The full from-genesis replay caught this: Conway proposal txs were the only conservation
    // outliers because the proposal deposit (body key 20) was not on the produced side.
    Transaction tx = ConwayTx.decodeBody(hex(PAYMENT_WITH_PROPOSAL), false);
    assertEquals(1, tx.governanceProposals().size(), "one tabled proposal");
    assertEquals(
        100_000_000L, tx.governanceProposals().get(0).deposit(), "the proposal deposit decodes");
    // produced = output 900000 + fee 100000 + proposal deposit 100000000.
    assertEquals(
        101_000_000L, ValueConservation.produced(tx, KEY_DEPOSIT), "proposal deposit is produced");
    assertTrue(
        ValueConservation.isConserved(101_000_000L, tx, KEY_DEPOSIT),
        "input must also cover the proposal deposit");
    assertFalse(
        ValueConservation.isConserved(1_000_000L, tx, KEY_DEPOSIT),
        "without the deposit the balance fails (the bug the replay found)");
  }

  @Test
  void stakeRegistrationAddsAKeyDepositToTheProducedSide() {
    Transaction tx = ConwayTx.decodeBody(hex(PAYMENT_WITH_STAKE_REG), false);
    assertEquals(1, tx.certificates().keyRegistrations(), "one stake registration");
    // produced = output 900000 + fee 100000 + keyDeposit 2_000_000.
    assertEquals(3_000_000, ValueConservation.produced(tx, KEY_DEPOSIT), "deposit enters produced");
    assertTrue(
        ValueConservation.isConserved(3_000_000, tx, KEY_DEPOSIT),
        "input must also cover the deposit");
    assertFalse(
        ValueConservation.isConserved(1_000_000, tx, KEY_DEPOSIT),
        "without the deposit the balance fails");
  }
}
