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
package com.zw3rk.bean.ledger.dijkstra;

import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.filled;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.payCred;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.viewOf;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * T18: on the {@code is_valid = false} arm, stake/DRep registration deposits and governance
 * proposal deposits are priced from {@code pparams} — even when governed to {@code 0} — rather than
 * falling back to the wire-declared coins, mirroring the valid arm (L-DEP0).
 */
final class Regression_t18_invalid_arm_zero_deposits_priced_from_pparams {

  private static final Credential CRED = payCred();
  private static final Cert.Delegatee DELEGATEE = new Cert.Delegatee.Stake(filled(28, 0x01));

  private static Transaction txWithNonZeroWireDeposits() {
    List<Cert> certs =
        List.of(
            new Cert.RegStaking(CRED, OptionalLong.of(500L)),
            new Cert.RegDeleg(CRED, DELEGATEE, 500L),
            new Cert.RegDRep(CRED, 500L));
    Governance.ProposalProcedure proposal =
        new Governance.ProposalProcedure(
            700L, com.zw3rk.bean.testkit.TestAddresses.enterprise(0x02), new Governance.GovAction.NoConfidence(Optional.empty()));
    return new Transaction(
        filled(32, 0x18),
        List.of(),
        List.of(),
        100L, // fee
        0L, // withdrawals
        0L, // donation
        new Certificates(0, 0, false, 0, 0, certs),
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(),
        1, // networkId
        -1L, // currentTreasuryValue (undeclared)
        List.of(),
        List.of(),
        List.of(),
        true, // hasGovernanceActions
        new Governance.TxGovernance(List.of(proposal), Map.of()),
        false); // currentTreasuryValuePresent
  }

  private static BigInteger producedBigInvalidArm(
      DijkstraLedgerValidator validator, Transaction tx, long keyDeposit) throws Exception {
    Method m =
        DijkstraLedgerValidator.class.getDeclaredMethod(
            "producedBigInvalidArm", Transaction.class, long.class);
    m.setAccessible(true);
    try {
      return (BigInteger) m.invoke(validator, tx, keyDeposit);
    } catch (InvocationTargetException e) {
      Throwable cause = e.getCause();
      if (cause instanceof RuntimeException re) {
        throw re;
      }
      throw new AssertionError(cause);
    }
  }

  @Test
  void governedZeroDepositsPriceZeroOnTheInvalidArm() throws Exception {
    DijkstraLedgerValidator validator =
        new DijkstraLedgerValidator(viewOf(Map.of()), new ProtocolParams(0, 0));
    assertEquals(
        BigInteger.valueOf(100L),
        producedBigInvalidArm(validator, txWithNonZeroWireDeposits(), 0L),
        "with pparams deposits governed to 0, the invalid arm prices 0 — not the wire"
            + " 500/500/500/700");
  }

  @Test
  void absentPparamsKeepsWireDeclaredProposalDeposit() throws Exception {
    // Sanity: the fixture really does carry a non-zero wire proposal deposit, so the test above
    // is not vacuous — without pparams the wire coins price the arm (100 fee + 700 proposal).
    DijkstraLedgerValidator noParams = new DijkstraLedgerValidator(viewOf(Map.of()));
    assertEquals(
        BigInteger.valueOf(100L + 700L),
        producedBigInvalidArm(noParams, txWithNonZeroWireDeposits(), 0L),
        "without pparams the wire-declared proposal deposit still prices the arm");
  }
}
