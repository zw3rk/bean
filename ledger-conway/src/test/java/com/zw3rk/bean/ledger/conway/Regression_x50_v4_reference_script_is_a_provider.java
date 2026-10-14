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

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.bstr;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cborInCbor;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.txWithBody;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.crypto.Blake2b;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * X50: in Dijkstra data a reference script of type 4 is a PlutusV4 script, and the script-purpose
 * plan finds it as the provider of the purpose it locks. Before, the typed output reader carried a
 * type-4 reference script as a hash only, so the plan reported a V4-locked spend whose script sits
 * on a reference input as "missing script" ({@code MissingScriptWitnessesUTXOW}), which the
 * Dijkstra ledger does not raise.
 *
 * <p>The Haskell rule, cardano-ledger {@code a8202cd7f3} (the pin; the same lines at {@code
 * d93c6546}, the live Leios ledger):
 *
 * <ul>
 *   <li>decoding: {@code eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Scripts.hs:728-759} reads a
 *       {@code [4, bytes]} script as {@code SPlutusV4} from decoder version 12 ({@code :730},
 *       {@code :756}); {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Scripts.hs:471-476}
 *       {@code mkPlutusScript} takes {@code SPlutusV4}; Conway does not ({@code
 *       eras/conway/impl/src/Cardano/Ledger/Conway/Scripts.hs:100-105}, {@code
 *       eraUnsupportedLanguage}), and {@code guardPlutus PlutusV4} is version 12 ({@code
 *       libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Language.hs:643-651});
 *   <li>provided: {@code eras/babbage/impl/src/Cardano/Ledger/Babbage/UTxO.hs:143-147} ({@code
 *       getBabbageScriptsProvided}: the reference scripts of the spending and reference inputs, of
 *       any language, {@code :150-166}); {@code
 *       eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxow.hs:276-277} hands them to {@code
 *       eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxow.hs:215-223} {@code
 *       babbageMissingScripts}, where a needed hash among the reference scripts is not missing;
 *   <li>bound: the script is Plutus, so it needs its redeemer ({@code
 *       eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxow.hs:251-273}) and, being later than
 *       PlutusV3, no spending datum ({@code eras/alonzo/impl/src/Cardano/Ledger/Alonzo/UTxO.hs:
 *       269-273});
 *   <li>run: phase 2 evaluates it ({@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/
 *       TxInfo.hs:296-306}). bean does not evaluate PlutusV4 yet (Plutus V4 steps L2-L4), so a
 *       purpose a V4 script must run is deferred with that reason: not judged, and not taken by an
 *       enforcing caller.
 * </ul>
 *
 * The relays' {@code cardano-ledger-conway-1.22.1.0} has the same provided-script rule ({@code
 * Babbage/UTxO.hs:134-138}, {@code Babbage/Rules/Utxow.hs:219-227, :352-353}) but its script
 * decoder has no type 4 ({@code Alonzo/Scripts.hs:615-628}, {@code n -> Invalid n}), so it never
 * holds such an output.
 */
final class Regression_x50_v4_reference_script_is_a_provider {

  private static final int DIJKSTRA_MAJOR = 12;
  private static final int CONWAY_MAJOR = 11;

  private static byte[] filled(int n, int value) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) value);
    return out;
  }

  private static final byte[] ADDR = cat(hex("61"), filled(28, 0x2a));
  private static final byte[] V4_BYTES = filled(10, 0x33);
  private static final byte[] V3_BYTES = filled(10, 0x34);

  /** {@code [type, bytes]}: a Plutus reference script's content. */
  private static byte[] plutusContent(int type, byte[] script) {
    return cat(new byte[] {(byte) 0x82, (byte) type}, bstr(script));
  }

  /** A stored Conway/Dijkstra TxOut map {@code {0: addr, 1: coin, 3: #6.24(content)}}. */
  private static byte[] outputWith(byte[] content) {
    return cat(
        hex("a300"), bstr(ADDR), hex("01"), hex("1a000f4240"), hex("03"), cborInCbor(content));
  }

  private static byte[] hashOf(int tag, byte[] script) {
    return Blake2b.hash224(cat(new byte[] {(byte) tag}, script));
  }

  private static Transaction.Input input(int value) {
    return new Transaction.Input(filled(32, value), 0);
  }

  private static WitnessSet.Redeemer spendRedeemer() {
    return new WitnessSet.Redeemer(
        WitnessSet.Redeemer.Tag.SPEND, 0, null, new byte[] {(byte) 0xd8, 0x79, (byte) 0x80}, 1, 1);
  }

  private static WitnessSet witnesses(List<WitnessSet.Redeemer> redeemers) {
    return new WitnessSet(
        List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), redeemers);
  }

  private static Transaction spending(Transaction.Input spent, Transaction.Input ref) {
    return spending(spent, ref, Transaction.Collateral.NONE);
  }

  private static Transaction spending(
      Transaction.Input spent, Transaction.Input ref, Transaction.Collateral collateral) {
    return new Transaction(
        filled(32, 99),
        List.of(spent),
        List.of(),
        0,
        0,
        0,
        Certificates.NONE,
        collateral,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(ref),
        -1,
        -1,
        List.of(),
        List.of(),
        List.of(),
        false,
        Governance.TxGovernance.EMPTY);
  }

  /** The UTxO of a spend locked by {@code lock} whose reference input holds {@code stored}. */
  private static Map<Transaction.Input, UtxoEntry> utxo(
      Transaction.Input spent, byte[] lock, Transaction.Input ref, byte[] stored) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(spent, new UtxoEntry(10_000_000, Credential.scriptHash(lock), MultiAsset.EMPTY));
    utxo.put(ref, ConwayTx.decodeTxOutEntry(stored));
    return utxo;
  }

  /** The typed output reader types a type-4 reference script as a PlutusV4 script. */
  @Test
  void aStoredTypeFourReferenceScriptReadsAsAPlutusV4Script() {
    UtxoEntry entry = ConwayTx.decodeTxOutEntry(outputWith(plutusContent(4, V4_BYTES)));
    WitnessSet.PlutusScript script = entry.referenceScript();
    assertNotNull(script, "a type-4 reference script is a Plutus script, not a hash only");
    assertEquals(WitnessSet.PlutusScript.Language.V4, script.language());
    assertArrayEquals(V4_BYTES, script.cbor());
    assertArrayEquals(hashOf(4, V4_BYTES), script.scriptHash());
    assertArrayEquals(hashOf(4, V4_BYTES), entry.referenceScriptHash());
  }

  /**
   * A V4-locked spend whose script is on a reference input is not "missing script": the provider is
   * found and bound, and the purpose, which the V4 script must run, is deferred with its reason.
   */
  @Test
  void aV4LockedSpendWhoseScriptIsAReferenceIsNotReportedMissing() {
    Transaction.Input spent = input(1);
    Transaction.Input ref = input(2);
    byte[] v4 = hashOf(4, V4_BYTES);
    Map<Transaction.Input, UtxoEntry> utxo =
        utxo(spent, v4, ref, outputWith(plutusContent(4, V4_BYTES)));
    Transaction tx = spending(spent, ref);
    WitnessSet ws = witnesses(List.of(spendRedeemer()));

    ValidationException refused =
        assertThrows(
            ValidationException.class, () -> ScriptPurposePlan.build(tx, ws, utxo, DIJKSTRA_MAJOR));
    assertFalse(
        refused.getMessage().contains("missing script"),
        "the V4 reference script provides the spend: " + refused.getMessage());
    assertTrue(
        refused.structuredError().isEmpty(),
        "no ledger failure stands for a script bean has not run: " + refused.structuredError());
    assertTrue(refused.getMessage().contains("PlutusV4"), refused.getMessage());
    assertTrue(refused.getMessage().contains("(deferred)"), refused.getMessage());
    assertTrue(refused.getMessage().contains(HexFormat.of().formatHex(v4)), refused.getMessage());
  }

  /**
   * The block path: an enforcing validator takes the transaction on neither validity arm. Upstream
   * runs the scripts on both arms and compares the result with the tag ({@code
   * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Utxos.hs:229-231}; {@code
   * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxos.hs:201-215} {@code FailedUnexpectedly},
   * {@code :229-238} {@code PassedUnexpectedly}), so a V4 script bean has not run decides neither
   * arm: the plan defers it before phase 2.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void anEnforcingBlockPathTakesTheTransactionOnNeitherValidityArm(boolean isValid) {
    Transaction.Input spent = input(9);
    Transaction.Input ref = input(10);
    Transaction.Input collateral = input(11);
    Map<Transaction.Input, UtxoEntry> utxo =
        utxo(spent, hashOf(4, V4_BYTES), ref, outputWith(plutusContent(4, V4_BYTES)));
    utxo.put(
        collateral, new UtxoEntry(5_000_000, Credential.keyHash(filled(28, 12)), MultiAsset.EMPTY));
    Transaction tx = spending(spent, ref, new Transaction.Collateral(List.of(collateral), null, 0));
    LedgerValidator followed = new LedgerValidator(new HashMap<>(utxo));
    followed.setScriptPlanEnforce(true);
    followed.setProtocolMajor(DIJKSTRA_MAJOR);
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(
            tx,
            new byte[10],
            witnesses(List.of(spendRedeemer())),
            new byte[] {(byte) 0xa0},
            null,
            isValid);
    ValidationException refused =
        assertThrows(ValidationException.class, () -> followed.applyBlockTransaction(blockTx));
    assertTrue(refused.getMessage().contains("(deferred)"), refused.getMessage());
  }

  /**
   * The V4 provider is bound like any Plutus provider: without its redeemer the spend fails as a
   * missing redeemer (Alonzo/Rules/Utxow.hs:251-273), a phase-1 rule failure ahead of phase 2.
   */
  @Test
  void aV4ProviderWithoutItsRedeemerIsAMissingRedeemer() {
    Transaction.Input spent = input(3);
    Transaction.Input ref = input(4);
    Map<Transaction.Input, UtxoEntry> utxo =
        utxo(spent, hashOf(4, V4_BYTES), ref, outputWith(plutusContent(4, V4_BYTES)));
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                ScriptPurposePlan.build(
                    spending(spent, ref), witnesses(List.of()), utxo, DIJKSTRA_MAJOR));
    assertTrue(refused.getMessage().contains("missing redeemer"), refused.getMessage());
  }

  /** Neighbour: a V4 reference script that no purpose needs is only present, and defers nothing. */
  @Test
  void aV4ReferenceScriptNoPurposeNeedsDefersNothing() {
    Transaction.Input spent = input(5);
    Transaction.Input ref = input(6);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(spent, new UtxoEntry(10_000_000, Credential.keyHash(filled(28, 7)), MultiAsset.EMPTY));
    utxo.put(ref, ConwayTx.decodeTxOutEntry(outputWith(plutusContent(4, V4_BYTES))));
    ScriptPurposePlan.Plan plan =
        assertDoesNotThrow(
            () ->
                ScriptPurposePlan.build(
                    spending(spent, ref), witnesses(List.of()), utxo, DIJKSTRA_MAJOR));
    assertTrue(plan.purposes().isEmpty());
  }

  /** Neighbour: a type-3 reference script still provides the spend it locks, as before. */
  @Test
  void aV3ReferenceScriptStillProvidesItsSpend() {
    Transaction.Input spent = input(7);
    Transaction.Input ref = input(8);
    Map<Transaction.Input, UtxoEntry> utxo =
        utxo(spent, hashOf(3, V3_BYTES), ref, outputWith(plutusContent(3, V3_BYTES)));
    ScriptPurposePlan.Plan plan =
        assertDoesNotThrow(
            () ->
                ScriptPurposePlan.build(
                    spending(spent, ref),
                    witnesses(List.of(spendRedeemer())),
                    utxo,
                    DIJKSTRA_MAJOR));
    assertEquals(1, plan.plutusPurposes().size());
    ScriptPurposePlan.Provider provider = plan.plutusPurposes().get(0).provider();
    assertEquals(ScriptPurposePlan.ProviderSource.REFERENCE, provider.source());
    assertEquals(WitnessSet.PlutusScript.Language.V3, provider.plutus().language());
  }

  /** Neighbour: Conway (major 11) keeps refusing a type-4 reference script on the wire. */
  @Test
  void conwayKeepsRefusingTypeFour() {
    byte[] body = cat(hex("a300800181"), outputWith(plutusContent(4, V4_BYTES)), hex("0200"));
    byte[] t = txWithBody(body);
    assertThrows(CborException.class, () -> ConwayTx.decodeTransaction(t, CONWAY_MAJOR));
    assertDoesNotThrow(() -> ConwayTx.decodeTransaction(t, DIJKSTRA_MAJOR));
  }
}
