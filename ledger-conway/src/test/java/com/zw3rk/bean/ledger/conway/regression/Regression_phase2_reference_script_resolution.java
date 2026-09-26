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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Phase2Validator;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression: the live phase-2 differential's remaining divergence after M1+M3 was "no Plutus
 * script found" — a Conway validator supplied via a <b>reference script</b> on a reference input's
 * output (not copied into the witness set), which {@code Phase2Validator.findScript} did not
 * resolve. M2 decodes the reference script (Conway TxOut key 3) into the resolved {@code UtxoEntry}
 * and resolves a spend/mint validator from the reference scripts of the transaction's inputs +
 * reference inputs. See lode/research/plutus/phase2-live-differential.md.
 */
final class Regression_phase2_reference_script_resolution {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * A 29-byte Shelley enterprise (key) address. The outputs here used to carry a 1-byte {@code
   * {0x10}} placeholder, which has no payment credential and therefore fails the ScriptContext
   * translation (ByronTxOutInContext) — incidental to what this test pins.
   */
  private static byte[] shelleyOut() {
    return filled(29, 0x60);
  }

  /** An always-succeeds V3 validator (takes the single ScriptContext arg, returns unit). */
  private static WitnessSet.PlutusScript alwaysSucceedsV3() {
    var prog = UplcParser.toDeBruijn(UplcParser.parse("(program 1.1.0 (lam ctx (con unit ())))"));
    return new WitnessSet.PlutusScript(
        WitnessSet.PlutusScript.Language.V3,
        new CborWriter().writeBytes(UplcFlatEncoder.encode(prog)).toByteArray());
  }

  /** A Conway post-alonzo TxOut {0:addr, 1:coin, 3:#6.24([type, scriptbytes])}. */
  private static byte[] txOutWithReferenceScript(
      byte[] addr, long coin, int type, byte[] scriptBytes) {
    byte[] inner =
        new CborWriter().writeArrayHeader(2).writeUInt(type).writeBytes(scriptBytes).toByteArray();
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeBytes(addr)
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(3)
        .writeCborInCbor(inner) // script_ref = #6.24(bytes .cbor [type, scriptbytes])
        .toByteArray();
  }

  @Test
  void decodesReferenceScriptFromConwayTxOut() {
    WitnessSet.PlutusScript script = alwaysSucceedsV3();
    byte[] enterpriseAddr = new byte[29];
    enterpriseAddr[0] = 0x71; // enterprise, script payment, testnet
    System.arraycopy(filled(28, 0x33), 0, enterpriseAddr, 1, 28);

    UtxoEntry e =
        ConwayTx.decodeTxOutEntry(
            txOutWithReferenceScript(enterpriseAddr, 2_000_000, 3, script.cbor()));

    assertNotNull(e.referenceScript(), "key 3 reference script must be decoded");
    assertEquals(WitnessSet.PlutusScript.Language.V3, e.referenceScript().language());
    assertArrayEquals(script.cbor(), e.referenceScript().cbor());
    assertArrayEquals(
        script.scriptHash(),
        e.referenceScript().scriptHash(),
        "the reference script hashes to the same credential as the witness form");
  }

  @Test
  void resolvesSpendValidatorFromAReferenceInput() {
    WitnessSet.PlutusScript script = alwaysSucceedsV3();
    Transaction.Input spent = new Transaction.Input(filled(32, 0xAA), 0);
    Transaction.Input refIn = new Transaction.Input(filled(32, 0xBB), 1);

    // The spent output is locked by the validator's hash; the validator itself lives on the
    // reference input's output (NOT in the witness set).
    Map<Transaction.Input, UtxoEntry> utxo =
        Map.of(
            spent,
                new UtxoEntry(
                    5_000_000, Credential.scriptHash(script.scriptHash()), MultiAsset.EMPTY),
            refIn,
                new UtxoEntry(
                    2_000_000, Credential.keyHash(filled(28, 0x44)), MultiAsset.EMPTY, script));

    Transaction tx =
        new Transaction(
            filled(32, 0x01),
            List.of(spent),
            List.of(new Transaction.Output(shelleyOut(), Transaction.Value.ada(4_000_000))),
            1_000_000,
            0,
            0,
            com.zw3rk.bean.ledger.conway.Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            Transaction.ValidityInterval.ALWAYS,
            MultiAsset.EMPTY,
            List.of(refIn), // reference inputs
            -1,
            -1,
            List.of(),
            List.of());

    WitnessSet ws =
        new WitnessSet(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(), // NO witness Plutus scripts — only the reference script
            List.of(),
            List.of(
                new WitnessSet.Redeemer(
                    WitnessSet.Redeemer.Tag.SPEND,
                    0,
                    new byte[0],
                    new byte[] {0x00},
                    10_000_000,
                    10_000_000)));

    Phase2Validator.Result r =
        Phase2Validator.evaluateScripts(tx, ws, new ProtocolParams(0, 0), utxo);
    assertTrue(
        r.valid(),
        "the reference-script validator must be resolved + evaluated (valid), not 'no script"
            + " found': "
            + r.errors());
  }

  @Test
  void reportsNoScriptWhenReferenceScriptAbsent() {
    WitnessSet.PlutusScript script = alwaysSucceedsV3();
    Transaction.Input spent = new Transaction.Input(filled(32, 0xAA), 0);
    // Same spent output, but no reference input carries the script → unresolved.
    Map<Transaction.Input, UtxoEntry> utxo =
        Map.of(
            spent,
            new UtxoEntry(5_000_000, Credential.scriptHash(script.scriptHash()), MultiAsset.EMPTY));

    Transaction tx =
        new Transaction(
            filled(32, 0x01),
            List.of(spent),
            List.of(new Transaction.Output(shelleyOut(), Transaction.Value.ada(4_000_000))),
            1_000_000);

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
                    WitnessSet.Redeemer.Tag.SPEND, 0, new byte[0], new byte[] {0x00}, 1000, 1000)));

    Phase2Validator.Result r =
        Phase2Validator.evaluateScripts(tx, ws, new ProtocolParams(0, 0), utxo);
    assertTrue(!r.valid(), "an unresolvable validator must be INVALID, never auto-pass");
    assertTrue(
        r.errors().stream().anyMatch(s -> s.contains("no Plutus script found")),
        "expected a 'no Plutus script found' error: " + r.errors());
  }

  @Test
  void nullRedeemerDataDoesNotCrashEvaluation() {
    // The live differential surfaced an NPE ("[B.clone() because cbor is null") when a redeemer's
    // Data reached the ScriptContext as null — evaluation must not throw; an absent Data is treated
    // as Plutus unit. Here the always-succeeds reference-script validator ignores the redeemer.
    WitnessSet.PlutusScript script = alwaysSucceedsV3();
    Transaction.Input spent = new Transaction.Input(filled(32, 0xAA), 0);
    Transaction.Input refIn = new Transaction.Input(filled(32, 0xBB), 1);
    Map<Transaction.Input, UtxoEntry> utxo =
        Map.of(
            spent,
                new UtxoEntry(
                    5_000_000, Credential.scriptHash(script.scriptHash()), MultiAsset.EMPTY),
            refIn,
                new UtxoEntry(
                    2_000_000, Credential.keyHash(filled(28, 0x44)), MultiAsset.EMPTY, script));
    Transaction tx =
        new Transaction(
            filled(32, 0x01),
            List.of(spent),
            List.of(new Transaction.Output(shelleyOut(), Transaction.Value.ada(4_000_000))),
            1_000_000,
            0,
            0,
            com.zw3rk.bean.ledger.conway.Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            Transaction.ValidityInterval.ALWAYS,
            MultiAsset.EMPTY,
            List.of(refIn),
            -1,
            -1,
            List.of(),
            List.of());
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
                    WitnessSet.Redeemer.Tag.SPEND,
                    0,
                    new byte[0],
                    null, // redeemer Data absent — must not NPE
                    10_000_000,
                    10_000_000)));

    // Must return a Result (no NullPointerException), and the always-succeeds validator passes.
    Phase2Validator.Result r =
        Phase2Validator.evaluateScripts(tx, ws, new ProtocolParams(0, 0), utxo);
    assertTrue(r.valid(), "null redeemer Data must be treated as unit, not crash: " + r.errors());
  }
}
