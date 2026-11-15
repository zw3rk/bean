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

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * T84 (S4-R6-C1) — a governed-zero deposit still judges value conservation on an {@code is_valid =
 * false} transaction. {@code keyDeposit} is governed to {@code 0} while {@code poolDeposit} stays
 * present, so the parameter set is governed (not defaulted): the {@code RegStaking} certificate
 * prices {@code 0} and the one-lovelace imbalance is refused, instead of the whole comparison being
 * skipped as "unpriced".
 */
final class Regression_r6_governed_zero_deposit_judged {

  private static final Credential STAKER = Credential.keyHash(filled(28, 0x11));

  private static final Transaction.Input SPENT = input(0x01);
  private static final Transaction.Input COLLATERAL = input(0x02);
  private static final long FUNDED = 12_000_000L;
  private static final long COLLATERAL_COIN = 5_000_000L;

  @Test
  void aGovernedZeroKeyDepositStillJudgesAnUnbalancedInvalidTx() {
    LedgerValidator v = validator(UtxoEntry.ofCoin(FUNDED));
    v.setBlockEnforce(MonitoredRule.INVALID_TX_RULES, true);
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> v.applyBlockTransaction(blockTx(FUNDED + 1, registration(0))),
            "a governed-0 deposit prices as 0; the imbalance must not slip through unjudged");
    assertInstanceOf(
        ConwayApplyTxErr.ValueNotConserved.class,
        rejected.structuredError().orElse(null),
        rejected.getMessage());
  }

  private static Certificates registration(long declaredDeposit) {
    return new Certificates(
        0, 0, false, 0, 0, List.of(new Cert.RegStaking(STAKER, OptionalLong.of(declaredDeposit))));
  }

  private static LedgerValidator validator(UtxoEntry spent) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(SPENT, spent);
    utxo.put(COLLATERAL, UtxoEntry.ofCoin(COLLATERAL_COIN));
    LedgerValidator v =
        new LedgerValidator(
            utxo,
            new ProtocolParams(
                0,
                0,
                0,
                500_000_000,
                0,
                0,
                Ratio.ZERO,
                0,
                0,
                0,
                0,
                0,
                0,
                null,
                Ratio.ZERO,
                Ratio.ZERO,
                0,
                0,
                0,
                0,
                18));
    v.setCertState(CertState.EMPTY);
    return v;
  }

  private static ConwayBlockBody.BlockTransaction blockTx(long out, Certificates certs) {
    Transaction tx =
        new Transaction(
            filled(32, 0x5B),
            List.of(SPENT),
            List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(out))),
            0,
            0,
            0,
            certs,
            new Transaction.Collateral(List.of(COLLATERAL), null, 0));
    return new ConwayBlockBody.BlockTransaction(
        tx, filled(20, 0), new WitnessSet(List.of()), filled(10, 0), null, false);
  }

  private static Transaction.Input input(int fill) {
    return new Transaction.Input(filled(32, fill), 0);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
