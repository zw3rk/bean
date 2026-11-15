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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression (deep-review LED-5 / B11): {@link LedgerValidator#applyBlockTransaction} must honour
 * the FOLLOWED block's {@code is_valid} flag for the state transition, and treat its own phase-2
 * verdict as a monitor signal only — never as a state-changing override.
 *
 * <p>For a followed block the chain's {@code is_valid} flag is authoritative and bean's live
 * phase-2 is monitor-only. The old code was {@code if (!blockTx.valid() ||
 * !phase2.valid()) applyInvalid(...)} — a bean-side phase-2 false-negative (e.g. a flat-decode
 * desync) flipped a chain-valid tx to collateral-consumption, cascading spurious {@code
 * BadInputsUTxO} on every later tx spending its outputs, and any future real-state caller would
 * inherit a silent consensus divergence.
 *
 * <p>Fix: the apply-valid/apply-invalid decision follows {@code blockTx.valid()} ALONE; the
 * disagreement {@code phase2.valid() != blockTx.valid()} is recorded as a monitor signal ({@link
 * LedgerValidator#phase2DivergenceCount()} + a logged warning), NOT enforced. Phase-2 stays
 * monitor-only.
 *
 * <p>The phase-2 {@code false} verdict is <em>simulated</em> deterministically without real UPLC
 * evaluation: a SPEND redeemer whose input carries no script credential resolves to no Plutus
 * script ({@code Phase2Validator.findScript} → {@code null}), which is exactly the {@code
 * Result.valid() == false} path.
 */
final class Regression_led5_honour_block_is_valid {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Transaction.Output output(long coin) {
    return new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(coin));
  }

  /**
   * A block tx with {@code is_valid=true} whose bean phase-2 verdict is {@code false} (an
   * unresolved SPEND redeemer) must be applied as VALID — its regular inputs are spent and outputs
   * produced, NOT collateral-consumed. Before the fix the phase-2 false forced {@code
   * applyInvalid}, which (with no collateral) threw {@code NoCollateralInputs} — a false-reject of
   * a chain-valid tx.
   */
  @Test
  void appliesAsValidWhenChainSaysValidButBeanPhase2SaysInvalid() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    // AR2-02: upstream's feesOK runs the collateral family for ANY redeemers-bearing tx, gated on
    // redeemers alone and independent of is_valid (Babbage Utxo.hs:194-196). This tx carries a
    // redeemer, so a real one on chain would pledge collateral; the fixture now does too. The
    // subject is unchanged — whether a followed is_valid=true tx is applied as valid despite bean's
    // phase-2 verdict — and the collateral is deliberately never consumed on that path.
    Transaction.Input collateral = new Transaction.Input(filled(32, 0xCC), 0);
    byte[] txId = Blake2b.hash256(new byte[] {5, 1});
    // in 1_000_000 == out 998_000 + fee 2_000. Conserves on the valid path.
    Transaction tx =
        new Transaction(
            txId,
            List.of(spent),
            List.of(output(998_000)),
            2_000,
            0,
            0,
            Certificates.NONE,
            new Transaction.Collateral(List.of(collateral), null, 0));
    // A SPEND redeemer with no matching script → bean phase-2 evaluates the tx as INVALID, while
    // the
    // block carries is_valid=true. (No vkey witness is needed: the spent output has no payment
    // credential, so no required signer.)
    WitnessSet ws =
        new WitnessSet(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(
                new WitnessSet.Redeemer(
                    WitnessSet.Redeemer.Tag.SPEND, 0, null, new byte[] {(byte) 0xf6}, 0, 0)));
    ConwayBlockBody.BlockTransaction bt =
        new ConwayBlockBody.BlockTransaction(tx, filled(10, 0), ws, filled(10, 0), null, true);

    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(spent, UtxoEntry.ofCoin(1_000_000));
    utxo.put(collateral, UtxoEntry.ofCoin(5_000_000));
    LedgerValidator validator = new LedgerValidator(utxo);

    assertDoesNotThrow(
        () -> validator.applyBlockTransaction(bt),
        "a followed is_valid=true tx must be applied as valid regardless of bean's phase-2"
            + " verdict");
    assertTrue(
        validator.contains(new Transaction.Input(txId, 0)), "the regular output is produced");
    assertFalse(validator.contains(spent), "the regular input is spent (not collateral-consumed)");
    // The chain/phase-2 disagreement is surfaced as a monitor signal, not a state override.
    assertEquals(
        1,
        validator.phase2DivergenceCount(),
        "the phase-2 vs is_valid disagreement is recorded as a monitor divergence");
  }

  /**
   * A genuine {@code is_valid=false} block tx still applies-invalid: its collateral is consumed and
   * its regular inputs are NOT spent. This must hold before and after the fix — honouring {@code
   * is_valid} means the chain flag decides both directions.
   */
  @Test
  void genuineInvalidTxStillAppliesInvalid() {
    Transaction.Input regular = new Transaction.Input(filled(32, 0x01), 0);
    Transaction.Input collateralIn = new Transaction.Input(filled(32, 0x02), 0);
    byte[] txId = Blake2b.hash256(new byte[] {5, 2});
    // A phase-2-failed tx: a real regular input (AR4-03: bad-inputs/empty-input are unconditional
    // upstream, so a genuine invalid tx has at least one existing spend input), no regular outputs;
    // collateral is consumed. No declared total/return.
    Transaction.Collateral collateral = new Transaction.Collateral(List.of(collateralIn), null, 0);
    Transaction tx =
        new Transaction(txId, List.of(regular), List.of(), 0, 0, 0, Certificates.NONE, collateral);
    ConwayBlockBody.BlockTransaction bt =
        new ConwayBlockBody.BlockTransaction(
            tx, filled(10, 0), new WitnessSet(List.of()), filled(10, 0), null, false);

    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(regular, UtxoEntry.ofCoin(2_000_000));
    utxo.put(collateralIn, UtxoEntry.ofCoin(5_000_000));
    LedgerValidator validator = new LedgerValidator(utxo);

    assertDoesNotThrow(
        () -> validator.applyBlockTransaction(bt),
        "a genuine is_valid=false tx consumes its collateral and is not rejected");
    assertFalse(validator.contains(collateralIn), "the collateral input is consumed");
    // No phase-2 artefacts on this tx, so nothing to compare → no divergence recorded.
    assertEquals(0, validator.phase2DivergenceCount(), "a non-plutus tx records no divergence");
  }
}
