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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * NDC-5 / O1 (vector 00071): at admission the UTXO phase-1 fee rule runs <em>before</em> phase-2
 * script evaluation, as in cardano-ledger ({@code Babbage/Rules/Utxo.hs}: {@code feesOK} :386
 * precedes the UTXOS sub-rule :460 where the scripts run; {@code a8202cd7f3}, :393/:466 at {@code
 * cardano-ledger-conway-1.22.1.0}). A Plutus transaction whose fee is one lovelace short is {@code
 * FeeTooSmallUTxO} whether or not its script would also fail.
 *
 * <p>A pure reorder: {@code Mempool.validate} used to evaluate the scripts first and report {@code
 * ValidationTagMismatch} for a tx that was also fee-short. Both outcomes are rejections; only the
 * first reported predicate moves. The execution-unit cap instead follows the fee (NDC-12): UTXO
 * checks the shortfall (:375) before the cap (:416), so a fee-short over-cap transaction is {@code
 * FeeTooSmallUTxO}, which the last test pins (fixture 00285).
 */
final class Regression_ndc5_00071_fee_before_phase2 {

  /** The whole minimum fee: {@code minFeeA = 0}, {@code minFeeB = 1000}, no prices. */
  private static final long MIN_FEE = 1_000L;

  private static final long MAX_MEM = 14_000_000L;
  private static final long MAX_STEPS = 10_000_000_000L;
  private static final long COIN = 3_000_000L;

  /** Fails whenever it runs: the CEK reaches {@code error}. */
  private static final String FAILING = "(program 1.0.0 (lam ctx (error)))";

  private static final ProtocolParams PP =
      new ProtocolParams(0, MIN_FEE, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, MAX_MEM, MAX_STEPS);

  /** A full-validation, phase-2-enforcing mempool over a script-locked input and its collateral. */
  private static Mempool mempool(WitnessSet.PlutusScript script, Transaction.Input in) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(in, Phase2AdmitFixture.scriptLocked(script, COIN));
    utxo.put(collateral(), UtxoEntry.ofCoin(5_000_000L));
    Mempool mempool = new Mempool(utxo, PP, -1, 1L << 26);
    mempool.setPhase2Enforce(true);
    return mempool;
  }

  private static Transaction.Input collateral() {
    return Phase2AdmitFixture.input(0xCC, 7);
  }

  /** {@code [body, wits, true, null]} spending {@code in} with {@code script} and one redeemer. */
  private static byte[] plutusTx(
      Transaction.Input in, WitnessSet.PlutusScript script, long fee, long mem, long steps) {
    byte[] address = new byte[29];
    Arrays.fill(address, (byte) 0x11);
    address[0] = (byte) 0x60;
    byte[] output =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(address)
            .writeUInt(1)
            .writeUInt(COIN - fee)
            .toByteArray();
    byte[] body =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(in.txId())
            .writeUInt(in.index())
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(output)
            .writeUInt(2)
            .writeUInt(fee)
            .writeUInt(13)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(collateral().txId())
            .writeUInt(collateral().index())
            .toByteArray();
    byte[] redeemers =
        new CborWriter()
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0) // tag: spend
            .writeUInt(0) // index
            .writeArrayHeader(2)
            .writeUInt(0) // redeemer data: I 0
            .writeArrayHeader(2)
            .writeUInt(mem)
            .writeUInt(steps)
            .toByteArray();
    byte[] wits =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(5)
            .writeEncoded(redeemers)
            .writeUInt(7)
            .writeArrayHeader(1)
            .writeBytes(script.cbor())
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  @Test
  @DisplayName("(+) a failing script and a fee one lovelace short: FeeTooSmall, no script verdict")
  void feeShortfallIsReportedBeforeTheScriptVerdict() {
    WitnessSet.PlutusScript script = Phase2AdmitFixture.v3(FAILING);
    Transaction.Input in = Phase2AdmitFixture.input(0x71, 0);
    Mempool mempool = mempool(script, in);
    Mempool.Rejected rejected =
        assertInstanceOf(
            Mempool.Rejected.class,
            mempool.admit(plutusTx(in, script, MIN_FEE - 1, 1_000_000L, 1_000_000L)));
    ConwayApplyTxErr.FeeTooSmall fee =
        assertInstanceOf(ConwayApplyTxErr.FeeTooSmall.class, rejected.structured().orElseThrow());
    assertEquals(MIN_FEE, fee.minFee());
    assertEquals(MIN_FEE - 1, fee.suppliedFee());
    assertEquals(0, mempool.size());
  }

  @Test
  @DisplayName("(-) the same failing script with the exact fee is still ValidationTagMismatch")
  void exactFeeStillReachesTheScriptVerdict() {
    WitnessSet.PlutusScript script = Phase2AdmitFixture.v3(FAILING);
    Transaction.Input in = Phase2AdmitFixture.input(0x72, 0);
    Mempool mempool = mempool(script, in);
    Mempool.Rejected rejected =
        assertInstanceOf(
            Mempool.Rejected.class,
            mempool.admit(plutusTx(in, script, MIN_FEE, 1_000_000L, 1_000_000L)));
    assertInstanceOf(
        ConwayApplyTxErr.ValidationTagMismatch.class, rejected.structured().orElseThrow());
    assertTrue(rejected.reason().startsWith("phase-2 script validation failed"), rejected.reason());
  }

  @Test
  @DisplayName("(-) a passing script with the exact fee is still admitted")
  void passingScriptWithTheExactFeeIsAdmitted() {
    WitnessSet.PlutusScript script = Phase2AdmitFixture.v3(Phase2AdmitFixture.PASS);
    Transaction.Input in = Phase2AdmitFixture.input(0x73, 0);
    Mempool mempool = mempool(script, in);
    assertInstanceOf(
        Mempool.Accepted.class,
        mempool.admit(plutusTx(in, script, MIN_FEE, 1_000_000L, 1_000_000L)));
    assertEquals(1, mempool.size());
  }

  @Test
  @DisplayName("(+) declared units over maxTxExUnits and a short fee: the fee is first")
  void feeShortfallPrecedesTheExUnitsCap() {
    WitnessSet.PlutusScript script = Phase2AdmitFixture.v3(FAILING);
    Transaction.Input in = Phase2AdmitFixture.input(0x74, 0);
    Mempool mempool = mempool(script, in);
    Mempool.Rejected rejected =
        assertInstanceOf(
            Mempool.Rejected.class,
            mempool.admit(plutusTx(in, script, MIN_FEE - 1, MAX_MEM + 1, 1_000_000L)));
    assertInstanceOf(
        ConwayApplyTxErr.FeeTooSmall.class, rejected.structured().orElseThrow());
  }
}
