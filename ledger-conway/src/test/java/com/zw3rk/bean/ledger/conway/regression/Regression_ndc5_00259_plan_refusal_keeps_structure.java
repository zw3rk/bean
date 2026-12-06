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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * NDC-5 (e), vectors 00259 and 00260: at admission the structured failure of the script-purpose
 * plan reaches the submitter. A Plutus script supplied as a witness while a resolved input also
 * provides it as a reference script is {@code ExtraneousScriptWitnessesUTXOW} (UTXOW tag 9; {@code
 * babbageMissingScripts}, Babbage {@code Rules/Utxow.hs} :215-223 at {@code a8202cd7f3}, :219-227
 * at {@code cardano-ledger-conway-1.22.1.0}). The plan already carried {@code ExtraneousScripts},
 * but {@code Mempool.evaluatePhase2} caught it with the evaluator's {@code RuntimeException} arm
 * and answered an unstructured {@code "phase-2 evaluation error: ..."} text. The verdict (reject)
 * is unchanged.
 */
final class Regression_ndc5_00259_plan_refusal_keeps_structure {

  private static final ProtocolParams FREE = new ProtocolParams(0, 0);

  private static final Transaction.Input LOCKED = new Transaction.Input(filled(32, 0x01), 0);
  private static final Transaction.Input COLLATERAL = new Transaction.Input(filled(32, 0x02), 0);
  private static final Transaction.Input REF = new Transaction.Input(filled(32, 0x03), 0);
  private static final long COIN = 5_000_000L;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static WitnessSet.PlutusScript script() {
    var program =
        UplcParser.toDeBruijn(UplcParser.parse("(program 1.0.0 (lam ctx (con unit ())))"));
    return new WitnessSet.PlutusScript(
        WitnessSet.PlutusScript.Language.V3,
        new CborWriter().writeBytes(UplcFlatEncoder.encode(program)).toByteArray());
  }

  /**
   * A full-validation, phase-2-enforcing mempool: the script-locked input, vkey-locked collateral,
   * and (when {@code scriptOnReference}) a reference input that also provides the script.
   */
  private static Mempool mempool(WitnessSet.PlutusScript script, boolean scriptOnReference) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        LOCKED, new UtxoEntry(COIN, Credential.scriptHash(script.scriptHash()), MultiAsset.EMPTY));
    utxo.put(COLLATERAL, UtxoEntry.ofCoin(COIN));
    utxo.put(
        REF,
        scriptOnReference
            ? new UtxoEntry(2_000_000L, null, MultiAsset.EMPTY, script)
            : new UtxoEntry(2_000_000L, Credential.keyHash(filled(28, 0x77)), MultiAsset.EMPTY));
    Mempool mempool = new Mempool(utxo, FREE, -1, 1L << 26);
    mempool.setPhase2Enforce(true);
    return mempool;
  }

  private static byte[] inputs(Transaction.Input... in) {
    CborWriter w = new CborWriter().writeArrayHeader(in.length);
    for (Transaction.Input i : in) {
      w.writeArrayHeader(2).writeBytes(i.txId()).writeUInt(i.index());
    }
    return w.toByteArray();
  }

  /**
   * {@code [body, wits, true, null]} spending {@link #LOCKED} with the script as a witness; a SPEND
   * redeemer unless {@code withRedeemer}; {@link #REF} as a reference input.
   */
  private static byte[] tx(WitnessSet.PlutusScript script, boolean withRedeemer) {
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x11);
    address[0] = (byte) 0x60;
    byte[] output =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(address)
            .writeUInt(1)
            .writeUInt(COIN)
            .toByteArray();
    byte[] body =
        new CborWriter()
            .writeMapHeader(5)
            .writeUInt(0)
            .writeEncoded(inputs(LOCKED))
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(output)
            .writeUInt(2)
            .writeUInt(0)
            .writeUInt(13)
            .writeEncoded(inputs(COLLATERAL))
            .writeUInt(18)
            .writeEncoded(inputs(REF))
            .toByteArray();
    CborWriter wits = new CborWriter().writeMapHeader(withRedeemer ? 2 : 1);
    if (withRedeemer) {
      wits.writeUInt(5)
          .writeMapHeader(1)
          .writeArrayHeader(2)
          .writeUInt(0) // spend
          .writeUInt(0)
          .writeArrayHeader(2)
          .writeUInt(0) // redeemer data: I 0
          .writeArrayHeader(2)
          .writeUInt(1_000_000)
          .writeUInt(1_000_000_000);
    }
    wits.writeUInt(7).writeArrayHeader(1).writeBytes(script.cbor());
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(wits.toByteArray())
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  @Test
  @DisplayName("(+) a witness script also on a reference input: ExtraneousScripts, structured")
  void extraneousWitnessKeepsItsStructuredFailure() {
    WitnessSet.PlutusScript script = script();
    Mempool mempool = mempool(script, true);
    Mempool.Rejected rejected =
        assertInstanceOf(Mempool.Rejected.class, mempool.admit(tx(script, true)));
    ConwayApplyTxErr.ExtraneousScripts err =
        assertInstanceOf(
            ConwayApplyTxErr.ExtraneousScripts.class, rejected.structured().orElse(null));
    assertEquals(1, err.scriptHashes().size());
    assertArrayEquals(script.scriptHash(), err.scriptHashes().get(0));
    assertTrue(rejected.reason().startsWith("extraneous script witness "), rejected.reason());
    assertEquals(0, mempool.size());
  }

  @Test
  @DisplayName("(-) a missing redeemer is structured (UTXOW Sum 10) and keeps its own message")
  void anUnstructuredPlanRefusalKeepsTheTextForm() {
    WitnessSet.PlutusScript script = script();
    // No reference script and no redeemer for the needed Plutus script: "missing redeemer ...".
    // IL1 (CN89/CN103): MissingRedeemers (UTXOW Sum 10) is modelled for every purpose now, so the
    // refusal carries its structured form beside the unchanged evaluation-error text.
    Mempool mempool = mempool(script, false);
    Mempool.Rejected rejected =
        assertInstanceOf(Mempool.Rejected.class, mempool.admit(tx(script, false)));
    assertInstanceOf(ConwayApplyTxErr.MissingRedeemers.class, rejected.structured().orElse(null));
    // a structured refusal carries the rule's own message, not the evaluation-error wrapper
    assertTrue(rejected.reason().startsWith("missing redeemer "), rejected.reason());
    assertEquals(0, mempool.size());
  }

  @Test
  @DisplayName("(-) the same script supplied only as a witness is admitted")
  void aWitnessOnlyScriptIsAdmitted() {
    WitnessSet.PlutusScript script = script();
    Mempool mempool = mempool(script, false);
    Mempool.Result result = mempool.admit(tx(script, true));
    assertInstanceOf(Mempool.Accepted.class, result, result.toString());
    assertEquals(1, mempool.size());
  }
}
