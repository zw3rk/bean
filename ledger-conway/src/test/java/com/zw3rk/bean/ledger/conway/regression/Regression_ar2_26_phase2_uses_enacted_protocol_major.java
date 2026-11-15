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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MempoolTxs;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Phase2Validator;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression for <b>BEAN-AR2-26</b> — the mempool's phase-2 arm was keyed to the compiled-in
 * {@link Phase2Validator#DEFAULT_PROTOCOL_MAJOR} (PV11) while the block path had already been
 * threaded to the <em>enacted</em> major by BEAN-AR-20260818-41 ({@code
 * LedgerValidator.setProtocolMajor}). On any network whose enacted major is not PV11 the two arms
 * decode and cost Plutus scripts under different rules, so bean's mempool admits — and {@code
 * retainForgeable} packs — transactions its own block-apply then rejects, and refuses ones it would
 * have applied.
 *
 * <p>The observable used here is the protocol-major-keyed builtin availability table, which the
 * decoder consults with exactly the major it is handed ({@code UplcFlatDecoder} → {@code
 * BuiltinAvailability.isAvailable(fn, language, protocolMajor)}; the pinned table is {@code
 * plutus-uplc/src/main/resources/builtin-availability/builtins-introduced-in.txt}, where {@code
 * ExpModInteger} carries {@code 11 11 11} — i.e. PlutusV3 gets it at PV11, not before). A script
 * mentioning that builtin therefore evaluates at PV11 and is refused at PV10, which is precisely
 * the divergence class this finding is about: the same transaction, two verdicts, decided by which
 * major the caller supplied.
 *
 * <p>{@code Mempool} had no protocol-major field at all before this ({@code grep protocolMajor} =
 * 0 hits), so the seam had to be created; it defaults to the constant, keeping every unwired path
 * byte-identical — asserted below as the over-rejection control. The single node-app wiring line
 * that feeds it the enacted value lives outside this module.
 */
final class Regression_ar2_26_phase2_uses_enacted_protocol_major {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] id(int b) {
    return Blake2b.hash256(new byte[] {(byte) b});
  }

  private static WitnessSet.PlutusScript v3Script(String program) {
    UplcAst.Program p = UplcParser.toDeBruijn(UplcParser.parse(program));
    return new WitnessSet.PlutusScript(
        WitnessSet.PlutusScript.Language.V3,
        new CborWriter().writeBytes(UplcFlatEncoder.encode(p)).toByteArray());
  }

  /**
   * A validator that succeeds (returns unit) but mentions {@code expModInteger}, whose PlutusV3
   * availability begins at PV11. The builtin is passed to a constant function and discarded, so
   * evaluation never applies it — only the DECODER's availability gate reacts to the major.
   */
  private static WitnessSet.PlutusScript pv11GatedScript() {
    return v3Script(
        "(program 1.1.0 (lam ctx [ (lam gated (con unit ())) (builtin expModInteger) ]))");
  }

  /** An always-valid validator using no protocol-gated builtin. */
  private static WitnessSet.PlutusScript ungatedScript() {
    return v3Script("(program 1.1.0 (lam ctx (con unit ())))");
  }

  private static Transaction.Output out(long coin) {
    return new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(coin));
  }

  /** The vkey-locked collateral every redeemers-bearing transaction must pledge (BEAN-AR2-02). */
  private static final Transaction.Input COLLATERAL = new Transaction.Input(filled(32, 0xCC), 0);

  private static Mempool plutusMempool(Transaction.Input in, WitnessSet.PlutusScript script) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        in,
        new UtxoEntry(
            1000 + PLUTUS_FEE, Credential.scriptHash(script.scriptHash()), MultiAsset.EMPTY));
    utxo.put(COLLATERAL, UtxoEntry.ofCoin(5_000_000L));
    return new Mempool(utxo, new ProtocolParams(44, 155_381), -1, 1 << 20);
  }

  /**
   * The fee every Plutus fixture pays: above the {@code minFeeA = 44, minFeeB = 155_381} minimum of
   * a transaction this size (HC29: feesOK runs on admission), funded by the script input.
   */
  private static final long PLUTUS_FEE = 1_000_000L;

  private static Mempool.Tx plutusTx(
      byte[] txId, Transaction.Input in, WitnessSet.PlutusScript script) {
    Transaction t =
        new Transaction(
            txId,
            List.of(in),
            List.of(out(1000)),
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
            List.of(),
            List.of(script), // plutusV3
            List.of(),
            List.of(
                new WitnessSet.Redeemer(
                    WitnessSet.Redeemer.Tag.SPEND,
                    0,
                    new byte[0],
                    new byte[] {0x00},
                    10_000_000,
                    10_000_000)));
    return MempoolTxs.of(t, ws);
  }

  @Test
  void anUnwiredMempoolKeepsTheCompiledInDefault() {
    // Over-rejection control (1/2): the seam must not change any unwired caller.
    Mempool mempool = plutusMempool(new Transaction.Input(id(0x31), 0), ungatedScript());
    assertEquals(
        Phase2Validator.DEFAULT_PROTOCOL_MAJOR,
        mempool.protocolMajor(),
        "an unwired mempool costs under the compiled-in major, exactly as before");
  }

  @Test
  void anUnwiredMempoolStillAdmitsAnOrdinaryPlutusTransaction() {
    // Over-rejection control (2/2), behavioural.
    Transaction.Input in = new Transaction.Input(id(0x32), 0);
    WitnessSet.PlutusScript script = ungatedScript();
    Mempool mempool = plutusMempool(in, script);
    assertTrue(
        mempool.add(plutusTx(id(0x33), in, script)),
        "an unwired mempool admits an ordinary valid Plutus tx exactly as it did before");
    assertEquals(1, mempool.size());
  }

  @Test
  void theMempoolCostsUnderTheWiredMajorNotTheConstant() {
    Transaction.Input in = new Transaction.Input(id(0x34), 0);
    WitnessSet.PlutusScript script = pv11GatedScript();

    // Precondition: at the enacted major PV11 the script is fine — so any refusal below is the
    // major talking, not a broken fixture.
    Mempool atPv11 = plutusMempool(in, script);
    atPv11.setProtocolMajor(11);
    assertTrue(
        atPv11.add(plutusTx(id(0x35), in, script)),
        "precondition: the script evaluates when the enacted major is PV11");

    // Wired to PV10 the very same transaction is refused: expModInteger is not available to
    // PlutusV3 before PV11, so the decode fails and phase-2 fails closed.
    Mempool atPv10 = plutusMempool(in, script);
    atPv10.setProtocolMajor(10);
    assertFalse(
        atPv10.add(plutusTx(id(0x35), in, script)),
        "the mempool must decide with the ENACTED major; before the fix it always used PV11");
    assertEquals(0, atPv10.size());
  }

  @Test
  void theWiredMajorIsReadBack() {
    Mempool mempool = plutusMempool(new Transaction.Input(id(0x36), 0), ungatedScript());
    mempool.setProtocolMajor(9);
    assertEquals(9, mempool.protocolMajor());
  }
}
