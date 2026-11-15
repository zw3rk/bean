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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MempoolTxs;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;

/**
 * Regression for LED-1 / C2 / POOL-02 (2026-07-15 review): a mempool-path DoS from evaluating
 * phase-2 <em>before</em> the exec-units cap.
 *
 * <p>{@code Mempool.validate} ran {@code validatePhase2(tx)} before {@code applyTransaction} (whose
 * {@code requireExUnits} clamp to {@code maxTxExUnits} runs late). {@code
 * Phase2Validator.evaluateScripts} evaluates each redeemer within the <b>attacker-declared</b>
 * {@code ExBudget(redeemer.exUnitsSteps(), redeemer.exUnitsMem())} — unclamped — so a
 * non-terminating script declaring {@code exUnitsSteps = 2^63} spins in the CEK under the mempool's
 * {@code synchronized} monitor, wedging all mempool traffic. This is not a consensus verdict change
 * (a well-formed tx is rejected either way); it removes an unbounded-work vector.
 *
 * <p>The block path ({@code LedgerValidator.applyBlockTransaction}) is already ordered correctly —
 * {@code requireExUnits} before {@code evaluatePhase2}. The fix makes the mempool admit path mirror
 * it: enforce the declared {@code maxTxExUnits} cap (reusing the same {@code
 * LedgerValidator.requireExUnits}) <em>before</em> phase-2 evaluation, so a tx whose declared
 * exec-units exceed the cap is rejected ({@code ExUnitsTooBigUTxO}) with no CEK run.
 *
 * <p>RED before the fix: {@link #hugeDeclaredExUnitsRejectedByCapBeforeCekEvaluation} times out
 * because the CEK spins under the {@code Long.MAX_VALUE} declared budget.
 */
final class Regression_led1_mempool_exunits_before_phase2 {

  /** The vkey-locked collateral every redeemers-bearing transaction must pledge (BEAN-AR2-02). */
  private static final Transaction.Input COLLATERAL =
      new Transaction.Input(new byte[32], 0xCC);

  /** A V3 Plutus script from a UPLC program, flat-encoded as the witness carries it. */
  private static WitnessSet.PlutusScript v3Script(String program) {
    UplcAst.Program p = UplcParser.toDeBruijn(UplcParser.parse(program));
    return new WitnessSet.PlutusScript(
        WitnessSet.PlutusScript.Language.V3,
        new CborWriter().writeBytes(UplcFlatEncoder.encode(p)).toByteArray());
  }

  private static byte[] id(int n) {
    return Blake2b.hash256(new byte[] {(byte) n});
  }

  /**
   * A Shelley enterprise (key) output. This used to be a bootstrap-header 0x80 address, which has
   * no payment credential: a Byron TxOut in a transaction that runs a Plutus script fails the
   * ScriptContext translation outright (ByronTxOutInContext), which is not what this test is
   * about. The address is fixture detail here — LED-1 is about the ExUnits cap ordering.
   */
  private static Transaction.Output out(long coin) {
    byte[] addr = new byte[29];
    java.util.Arrays.fill(addr, (byte) 0x60);
    return new Transaction.Output(addr, Transaction.Value.ada(coin));
  }

  /**
   * A full-validation mempool whose single input {@code in} is script-locked by {@code script},
   * with an explicit {@code maxTxExUnits} cap so {@link LedgerValidator#requireExUnits} is active.
   */
  private static Mempool plutusMempoolWithCap(
      Transaction.Input in,
      WitnessSet.PlutusScript script,
      long coin,
      long maxExUnitsMem,
      long maxExUnitsSteps) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        in,
        new UtxoEntry(
            coin + PLUTUS_FEE, Credential.scriptHash(script.scriptHash()), MultiAsset.EMPTY));
    // AR2-02: upstream's feesOK runs the collateral family for any redeemers-bearing tx, so a
    // Plutus fixture without collateral is one no stock node would admit. Pledged here so this test
    // keeps measuring ExUnits-before-phase-2 ordering rather than tripping over an invalid tx.
    utxo.put(COLLATERAL, UtxoEntry.ofCoin(5_000_000L));
    // 12-arg ProtocolParams: (minFeeA, minFeeB, keyDeposit, poolDeposit, maxTxSize,
    // coinsPerUtxoByte, minFeeRefScriptCostPerByte, collateralPercentage, maxValSize,
    // maxCollateralInputs, maxTxExUnitsMem, maxTxExUnitsSteps). Only the exec-units cap matters here.
    ProtocolParams pparams =
        new ProtocolParams(
            44, 155_381, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, maxExUnitsMem, maxExUnitsSteps);
    return new Mempool(utxo, pparams, -1, 1 << 20);
  }

  /**
   * The fee every Plutus fixture pays: above the {@code minFeeA = 44, minFeeB = 155_381} minimum of
   * a transaction this size (HC29: feesOK runs on admission), funded by the script input.
   */
  private static final long PLUTUS_FEE = 1_000_000L;

  /** A tx spending {@code in} (script-locked), carrying {@code script} + a SPEND redeemer. */
  private static Mempool.Tx plutusTx(
      byte[] txId,
      Transaction.Input in,
      WitnessSet.PlutusScript script,
      long coin,
      long exUnitsMem,
      long exUnitsSteps) {
    Transaction t =
        new Transaction(
            txId,
            List.of(in),
            List.of(out(coin)),
            PLUTUS_FEE,
            0,
            0,
            com.zw3rk.bean.ledger.conway.Certificates.NONE,
            new Transaction.Collateral(List.of(COLLATERAL), null, 0));
    WitnessSet ws =
        new WitnessSet(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(script), // plutusV3
            List.of(),
            List.of(
                new WitnessSet.Redeemer(
                    WitnessSet.Redeemer.Tag.SPEND,
                    0,
                    new byte[0],
                    new byte[] {0x00}, // redeemer Data = I 0
                    exUnitsMem,
                    exUnitsSteps)));
    return MempoolTxs.of(t, ws);
  }

  @Test
  void hugeDeclaredExUnitsRejectedByCapBeforeCekEvaluation() {
    // A Plutus tx declaring exUnits = Long.MAX_VALUE with a non-terminating script. Before the fix,
    // Mempool.validate runs validatePhase2 (the CEK) first, so the CEK spins under the declared
    // (attacker) budget — an unauthenticated DoS holding the mempool monitor. After the fix, the
    // exec-units cap rejects it (declared > maxTxExUnits) BEFORE any CEK evaluation, in bounded time.
    Transaction.Input in = new Transaction.Input(id(0x1D), 0);
    // Omega combinator: (\x. x x)(\x. x x) — reduces to itself forever in the CEK, bounded only by
    // the (here Long.MAX_VALUE) declared budget.
    WitnessSet.PlutusScript loop =
        v3Script("(program 1.0.0 (lam ctx [(lam x [x x]) (lam x [x x])]))");
    Mempool mempool = plutusMempoolWithCap(in, loop, 1000, 14_000_000L, 10_000_000_000L);
    Mempool.Tx spinning = plutusTx(id(0x1E), in, loop, 1000, Long.MAX_VALUE, Long.MAX_VALUE);

    // Run admission on a DAEMON thread so that a still-spinning (unfixed) CEK cannot block JVM/test
    // exit: the daemon is abandoned when the JVM winds down.
    ExecutorService exec =
        Executors.newSingleThreadExecutor(
            r -> {
              Thread t = new Thread(r, "led1-phase2-probe");
              t.setDaemon(true);
              return t;
            });
    try {
      Future<Boolean> admitted = exec.submit(() -> mempool.add(spinning));
      boolean rejectedInBoundedTime;
      try {
        // Fixed: the cap rejects in well under a second (no CEK). Unfixed: the CEK spins past this.
        rejectedInBoundedTime = !admitted.get(15, TimeUnit.SECONDS);
      } catch (TimeoutException phase2Spun) {
        admitted.cancel(true);
        rejectedInBoundedTime = false; // the CEK was entered under the attacker budget → DoS
      } catch (Exception unexpected) {
        throw new AssertionError("admission threw unexpectedly", unexpected);
      }
      assertTrue(
          rejectedInBoundedTime,
          "a tx declaring exUnits above maxTxExUnits must be rejected by the exec-units cap before"
              + " any phase-2 CEK evaluation, in bounded time (LED-1: phase-2 must never run under"
              + " the attacker-declared budget)");
    } finally {
      exec.shutdownNow();
    }
  }

  @Test
  void withinBudgetPlutusTxStillAdmitsWithCapEnforced() {
    // The reorder must not over-reject: a valid Plutus tx whose declared exUnits are UNDER
    // maxTxExUnits still passes the cap and admits exactly as before the fix.
    Transaction.Input in = new Transaction.Input(id(0x2A), 0);
    WitnessSet.PlutusScript pass = v3Script("(program 1.0.0 (lam ctx (con unit ())))");
    Mempool mempool = plutusMempoolWithCap(in, pass, 1000, 14_000_000L, 10_000_000_000L);
    assertTrue(
        mempool.add(plutusTx(id(0x2B), in, pass, 1000, 10_000_000L, 10_000_000L)),
        "a within-budget valid Plutus tx still admits when the ExUnits cap is checked first");
    assertEquals(1, mempool.size());
  }
}
