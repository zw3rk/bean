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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Phase2Validator;
import com.zw3rk.bean.ledger.conway.ScriptContextBuilder;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * Regression P-CTXERR: the PlutusV1 {@code ScriptContext} translation never failed — it
 * <b>fabricated</b>. {@code maybeDatumHashV1} returned {@code Nothing} for an inline datum, an
 * unresolved input became a zero-address / zero-value {@code TxOut}, a Byron payment credential
 * became {@code Credential.keyHash(new byte[28])}, {@code txInfoV1} never consulted {@code
 * referenceInputs()} and V1 outputs never consulted {@code referenceScriptHash()}.
 *
 * <p>Upstream builds the V1 {@code TxInfo} as {@code Either ContextError TxInfo}; a {@code Left}
 * becomes {@code CollectErrors [BadTranslation …]} — a UTXOS <em>transaction</em> rejection. bean
 * instead built a well-formed context and evaluated the script against it, so a transaction every
 * stock mempool refuses would evaluate (and likely pass) here, and bean would forge it into a block
 * the network rejects.
 *
 * <p><b>Version gating is the substance of this fix</b> (conformance catalogue SCR-18/19/20/30,
 * {@code conformance/catalogue/05-plutus-ledger-integration.md}):
 *
 * <ul>
 *   <li><b>Alonzo (PV 5-6), V1</b>: a Byron input/output is <em>silently dropped</em> from the
 *       context list — {@code catMaybes}/{@code mapMaybe} — not an error (SCR-18). Erroring here
 *       would false-reject Alonzo history.
 *   <li><b>Babbage (PV 7-8), V1</b>: non-empty {@code referenceInputs}, an inline datum, a
 *       reference script, or a Byron address are each a translation <em>failure</em> (SCR-19).
 *   <li><b>Conway (PV 9+), V1</b>: the reference-script restriction is <b>dropped</b> and reference
 *       inputs are <b>allowed</b> (translated for their side effects only, never exposed in {@code
 *       PV1.TxInfo}); the inline-datum and Byron restrictions remain (SCR-20). Carrying Babbage's
 *       two extra restrictions into Conway would false-reject Conway history.
 *   <li><b>V2/V3</b>: inline datums, reference scripts and reference inputs are all fine; a Byron
 *       address still fails at every version (SCR-30).
 * </ul>
 *
 * <p>The {@code e == null} (input absent from the UTxO map) branch is worse in kind than the rest:
 * bean evaluated a real script against a fabricated input and returned a verdict. Upstream fails
 * loudly with {@code TranslationLogicMissingInput} at every version.
 */
final class Regression_p_ctxerr_v1_context_fails_closed {

  private static final int ALONZO_PV = 5; // upstream alonzoPV
  private static final int BABBAGE_PV = 7; // upstream vasilPV
  private static final int CONWAY_PV = 9; // upstream changPV

  // ---- fixtures -----------------------------------------------------------

  private static byte[] filled(int n, int b) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) b);
    return out;
  }

  /** A 29-byte Shelley enterprise (key) address — header 0x61, then a 28-byte payment hash. */
  private static byte[] shelleyAddr(int fill) {
    byte[] a = filled(29, fill);
    a[0] = 0x61;
    return a;
  }

  /**
   * A Byron/bootstrap address: any header with bit 7 set makes {@code
   * Addresses.paymentCredentialOf} return {@code null}, exactly as upstream's {@code
   * transTxOutAddr} returns {@code Nothing} for {@code AddrBootstrap}. Real Byron addresses are
   * CBOR arrays starting 0x82.
   */
  private static byte[] byronAddr() {
    byte[] a = filled(40, 0x11);
    a[0] = (byte) 0x82;
    return a;
  }

  private static Credential keyCred(int fill) {
    return Credential.keyHash(filled(28, fill));
  }

  /**
   * The spending credential the V1 validator locks — {@code findScript} resolves a SPEND redeemer's
   * validator by the spent output's script-hash credential, so the fixture must carry it.
   */
  private static Credential v1ScriptCred() {
    return Credential.scriptHash(v1Pass().scriptHash());
  }

  private static Transaction.Input input(int fill, long ix) {
    return new Transaction.Input(filled(32, fill), ix);
  }

  /** A plain Shelley output with no datum and no reference script. */
  private static Transaction.Output plainOut(int addrFill, long coin) {
    return new Transaction.Output(shelleyAddr(addrFill), Transaction.Value.ada(coin));
  }

  /** An output carrying the given datum / reference-script hash (Babbage post-alonzo TxOut). */
  private static Transaction.Output richOut(
      byte[] address, long coin, Transaction.Output.OutputDatum datum, byte[] refScriptHash) {
    return new Transaction.Output(
        address, Transaction.Value.ada(coin), 0, 0, null, null, refScriptHash, datum, 0);
  }

  private static Transaction.Output.OutputDatum inlineDatum() {
    return new Transaction.Output.OutputDatum(null, new byte[] {0x00});
  }

  private static Transaction.Output.OutputDatum hashDatum() {
    return new Transaction.Output.OutputDatum(filled(32, 0x5A), null);
  }

  /** A resolved Shelley UTxO entry with optional datum / reference-script hash. */
  private static UtxoEntry entry(
      long coin, Credential pay, Transaction.Output.OutputDatum datum, byte[] refScriptHash) {
    return new UtxoEntry(coin, pay, null, MultiAsset.EMPTY, null, null, refScriptHash, datum, 0);
  }

  /** A resolved Byron UTxO entry — a bootstrap output has no payment credential. */
  private static UtxoEntry byronEntry(long coin) {
    return new UtxoEntry(coin, null, null, MultiAsset.EMPTY, null, null, null, null, 0);
  }

  private static Transaction tx(
      List<Transaction.Input> inputs,
      List<Transaction.Output> outputs,
      List<Transaction.Input> referenceInputs) {
    return new Transaction(
        filled(32, 0x01),
        inputs,
        outputs,
        1_000,
        0,
        0,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        new Transaction.ValidityInterval(OptionalLong.empty(), OptionalLong.empty()),
        MultiAsset.EMPTY,
        referenceInputs,
        0,
        -1,
        List.of(),
        List.of());
  }

  private static WitnessSet.Redeemer spend(int index) {
    return new WitnessSet.Redeemer(
        WitnessSet.Redeemer.Tag.SPEND, index, null, new byte[] {0x00}, 100_000_000, 100_000_000);
  }

  /** A V1 spending validator {@code (lam d (lam r (lam ctx (con integer 0))))} — always succeeds. */
  private static WitnessSet.PlutusScript v1Pass() {
    UplcAst.Program p =
        new UplcAst.Program(
            new UplcAst.Version(1, 0, 0),
            new UplcAst.Term.Lambda(
                UplcAst.Name.deBruijn(0),
                new UplcAst.Term.Lambda(
                    UplcAst.Name.deBruijn(0),
                    new UplcAst.Term.Lambda(
                        UplcAst.Name.deBruijn(0),
                        new UplcAst.Term.Constant(
                            new UplcAst.Const.IntegerValue(BigInteger.ZERO))))));
    return new WitnessSet.PlutusScript(
        WitnessSet.PlutusScript.Language.V1,
        new CborWriter().writeBytes(UplcFlatEncoder.encode(p)).toByteArray());
  }

  private static WitnessSet wsV1(WitnessSet.Redeemer... redeemers) {
    return new WitnessSet(
        List.of(),
        List.of(),
        List.of(v1Pass()),
        List.of(),
        List.of(),
        List.of(),
        List.of(redeemers));
  }

  private static WitnessSet wsV2() {
    UplcAst.Program p =
        new UplcAst.Program(
            new UplcAst.Version(1, 0, 0),
            new UplcAst.Term.Lambda(
                UplcAst.Name.deBruijn(0),
                new UplcAst.Term.Lambda(
                    UplcAst.Name.deBruijn(0),
                    new UplcAst.Term.Lambda(
                        UplcAst.Name.deBruijn(0),
                        new UplcAst.Term.Constant(
                            new UplcAst.Const.IntegerValue(BigInteger.ZERO))))));
    WitnessSet.PlutusScript v2 =
        new WitnessSet.PlutusScript(
            WitnessSet.PlutusScript.Language.V2,
            new CborWriter().writeBytes(UplcFlatEncoder.encode(p)).toByteArray());
    return new WitnessSet(
        List.of(), List.of(), List.of(), List.of(v2), List.of(), List.of(), List.of(spend(0)));
  }

  private static byte[] ctx(
      WitnessSet.PlutusScript.Language lang,
      Transaction transaction,
      WitnessSet ws,
      Map<Transaction.Input, UtxoEntry> utxo,
      int protocolMajor) {
    return ScriptContextBuilder.buildContext(
        lang, ws.redeemers().getFirst(), transaction, ws, utxo, null, protocolMajor);
  }

  // ---- (−) the four fabrications, and the unresolved-input branch ---------

  @Test
  void v1OutputWithAnInlineDatumFailsTheTranslationFromBabbage() {
    Transaction.Input in = input(0xAA, 0);
    Transaction t =
        tx(
            List.of(in),
            List.of(richOut(shelleyAddr(0x22), 500, inlineDatum(), null)),
            List.of());
    Map<Transaction.Input, UtxoEntry> utxo =
        Map.of(in, entry(1_000, v1ScriptCred(), null, null));

    ScriptContextBuilder.ContextError babbage =
        assertThrows(
            ScriptContextBuilder.ContextError.class,
            () -> ctx(WitnessSet.PlutusScript.Language.V1, t, wsV1(spend(0)), utxo, BABBAGE_PV),
            "Babbage V1: an inline datum on a created output is InlineDatumsNotSupported, not a"
                + " fabricated Nothing");
    assertEquals(
        ScriptContextBuilder.ContextError.Reason.INLINE_DATUMS_NOT_SUPPORTED,
        babbage.reason(),
        "must carry the typed upstream ContextError arm, got: " + babbage.getMessage());
    assertTrue(
        babbage.getMessage().contains("InlineDatumsNotSupported"),
        "must name the upstream ContextError arm, got: " + babbage.getMessage());

    // SCR-20: Conway keeps the inline-datum restriction for V1.
    ScriptContextBuilder.ContextError conway =
        assertThrows(
            ScriptContextBuilder.ContextError.class,
            () -> ctx(WitnessSet.PlutusScript.Language.V1, t, wsV1(spend(0)), utxo, CONWAY_PV),
            "Conway V1 keeps InlineDatumsNotSupported");
    assertTrue(conway.getMessage().contains("InlineDatumsNotSupported"), conway.getMessage());
  }

  @Test
  void v1SpentInputWithAnInlineDatumFailsTheTranslation() {
    // The :1144-1147 fabrication: maybeDatumHashV1 returned nothing() for an inline datum, so a V1
    // script spending an inline-datum output saw `Nothing` where upstream refuses the whole tx.
    Transaction.Input in = input(0xAA, 0);
    Transaction t = tx(List.of(in), List.of(plainOut(0x22, 500)), List.of());
    Map<Transaction.Input, UtxoEntry> utxo =
        Map.of(in, entry(1_000, v1ScriptCred(), inlineDatum(), null));

    ScriptContextBuilder.ContextError e =
        assertThrows(
            ScriptContextBuilder.ContextError.class,
            () -> ctx(WitnessSet.PlutusScript.Language.V1, t, wsV1(spend(0)), utxo, BABBAGE_PV),
            "Babbage V1: an inline datum on a SPENT output fails the translation too");
    assertTrue(e.getMessage().contains("InlineDatumsNotSupported"), e.getMessage());
  }

  @Test
  void v1OutputWithAReferenceScriptFailsOnlyInBabbage() {
    Transaction.Input in = input(0xAA, 0);
    Transaction t =
        tx(
            List.of(in),
            List.of(richOut(shelleyAddr(0x22), 500, null, filled(28, 0x77))),
            List.of());
    Map<Transaction.Input, UtxoEntry> utxo =
        Map.of(in, entry(1_000, v1ScriptCred(), null, null));

    ScriptContextBuilder.ContextError e =
        assertThrows(
            ScriptContextBuilder.ContextError.class,
            () -> ctx(WitnessSet.PlutusScript.Language.V1, t, wsV1(spend(0)), utxo, BABBAGE_PV),
            "Babbage V1: a reference script is ReferenceScriptsNotSupported");
    assertTrue(e.getMessage().contains("ReferenceScriptsNotSupported"), e.getMessage());
  }

  @Test
  void v1NonEmptyReferenceInputsFailOnlyInBabbage() {
    Transaction.Input in = input(0xAA, 0);
    Transaction.Input ref = input(0xBB, 1);
    Transaction t = tx(List.of(in), List.of(plainOut(0x22, 500)), List.of(ref));
    Map<Transaction.Input, UtxoEntry> utxo =
        Map.of(
            in, entry(1_000, v1ScriptCred(), null, null),
            ref, entry(2_000, keyCred(0xDD), null, null));

    ScriptContextBuilder.ContextError e =
        assertThrows(
            ScriptContextBuilder.ContextError.class,
            () -> ctx(WitnessSet.PlutusScript.Language.V1, t, wsV1(spend(0)), utxo, BABBAGE_PV),
            "Babbage V1: any reference input is ReferenceInputsNotSupported");
    assertTrue(e.getMessage().contains("ReferenceInputsNotSupported"), e.getMessage());
  }

  @Test
  void byronOutputFailsTheTranslationFromBabbageAtEveryLanguage() {
    Transaction.Input in = input(0xAA, 0);
    Transaction t =
        tx(List.of(in), List.of(richOut(byronAddr(), 500, null, null)), List.of());
    Map<Transaction.Input, UtxoEntry> utxo =
        Map.of(in, entry(1_000, v1ScriptCred(), null, null));

    ScriptContextBuilder.ContextError v1 =
        assertThrows(
            ScriptContextBuilder.ContextError.class,
            () -> ctx(WitnessSet.PlutusScript.Language.V1, t, wsV1(spend(0)), utxo, BABBAGE_PV),
            "Babbage V1: a Byron output is ByronTxOutInContext, not a zero-hash key credential");
    assertTrue(v1.getMessage().contains("ByronTxOutInContext"), v1.getMessage());

    ScriptContextBuilder.ContextError v2 =
        assertThrows(
            ScriptContextBuilder.ContextError.class,
            () -> ctx(WitnessSet.PlutusScript.Language.V2, t, wsV2(), utxo, BABBAGE_PV),
            "transTxOutAddr returns Nothing for AddrBootstrap at EVERY version");
    assertTrue(v2.getMessage().contains("ByronTxOutInContext"), v2.getMessage());
  }

  @Test
  void byronSpentInputFailsTheTranslationFromBabbage() {
    Transaction.Input in = input(0xAA, 0);
    Transaction t = tx(List.of(in), List.of(plainOut(0x22, 500)), List.of());
    Map<Transaction.Input, UtxoEntry> utxo = Map.of(in, byronEntry(1_000));

    ScriptContextBuilder.ContextError e =
        assertThrows(
            ScriptContextBuilder.ContextError.class,
            () -> ctx(WitnessSet.PlutusScript.Language.V1, t, wsV1(spend(0)), utxo, BABBAGE_PV),
            "Babbage V1: a Byron SPENT output is ByronTxOutInContext");
    assertTrue(e.getMessage().contains("ByronTxOutInContext"), e.getMessage());
  }

  @Test
  void unresolvedInputFailsLoudlyInsteadOfFabricatingATxOut() {
    // The e == null branch: bean evaluated a real script against a zero-address / zero-value TxOut
    // and returned a verdict. Upstream: TranslationLogicMissingInput, at every version.
    Transaction.Input in = input(0xAA, 0);
    Transaction t = tx(List.of(in), List.of(plainOut(0x22, 500)), List.of());
    Map<Transaction.Input, UtxoEntry> empty = Map.of();

    for (int pv : new int[] {ALONZO_PV, BABBAGE_PV, CONWAY_PV}) {
      ScriptContextBuilder.ContextError e =
          assertThrows(
              ScriptContextBuilder.ContextError.class,
              () -> ctx(WitnessSet.PlutusScript.Language.V1, t, wsV1(spend(0)), empty, pv),
              "an input absent from the UTxO map must fail loudly at PV " + pv);
      assertTrue(
          e.getMessage().contains("TranslationLogicMissingInput"),
          "PV " + pv + ": " + e.getMessage());
    }

    ScriptContextBuilder.ContextError v2 =
        assertThrows(
            ScriptContextBuilder.ContextError.class,
            () -> ctx(WitnessSet.PlutusScript.Language.V2, t, wsV2(), empty, BABBAGE_PV),
            "V2 must fail loudly on an unresolved input too");
    assertTrue(v2.getMessage().contains("TranslationLogicMissingInput"), v2.getMessage());
  }

  @Test
  void aFabricatedContextNoLongerLetsTheTransactionEvaluateAsValid() {
    // The concrete forge hazard: a V1 script spending an ordinary output, in a tx that also carries
    // one inline-datum output. Every stock mempool refuses it; bean used to evaluate the script
    // against a fabricated context, pass it, and forge a block the network rejects.
    Transaction.Input in = input(0xAA, 0);
    Transaction t =
        tx(
            List.of(in),
            List.of(richOut(shelleyAddr(0x22), 500, inlineDatum(), null)),
            List.of());
    Map<Transaction.Input, UtxoEntry> utxo =
        Map.of(in, entry(1_000, v1ScriptCred(), null, null));

    Phase2Validator.Result r =
        Phase2Validator.evaluateScripts(t, wsV1(spend(0)), null, utxo, null, BABBAGE_PV);

    assertFalse(
        r.valid(),
        "the transaction must NOT come out phase-2 valid — the V1 context cannot be built");
    assertTrue(
        r.errors().stream().anyMatch(e -> e.contains("InlineDatumsNotSupported")),
        "the failure must name the translation error, got: " + r.errors());
  }

  // ---- (+) version gating: these must NOT be rejected --------------------

  @Test
  void conwayV1AcceptsAReferenceScriptThatBabbageRejects() {
    // SCR-20: Conway's transTxOutV1 drops the reference-script check. Carrying Babbage's
    // restriction into Conway would false-reject Conway history and wedge the replay.
    Transaction.Input in = input(0xAA, 0);
    Transaction t =
        tx(
            List.of(in),
            List.of(richOut(shelleyAddr(0x22), 500, null, filled(28, 0x77))),
            List.of());
    Map<Transaction.Input, UtxoEntry> utxo =
        Map.of(in, entry(1_000, v1ScriptCred(), null, filled(28, 0x66)));

    assertDoesNotThrow(
        () -> ctx(WitnessSet.PlutusScript.Language.V1, t, wsV1(spend(0)), utxo, CONWAY_PV),
        "Conway V1 must tolerate a reference script on a spent AND a created output");
  }

  @Test
  void conwayV1AcceptsReferenceInputsButStillValidatesThem() {
    // SCR-20 test vector, both halves: a reference input whose output carries a reference script
    // but no inline datum translates fine in Conway (it would have failed in Babbage); the same
    // reference input carrying an inline datum still fails.
    Transaction.Input in = input(0xAA, 0);
    Transaction.Input ref = input(0xBB, 1);
    Transaction t = tx(List.of(in), List.of(plainOut(0x22, 500)), List.of(ref));

    Map<Transaction.Input, UtxoEntry> ok =
        Map.of(
            in, entry(1_000, v1ScriptCred(), null, null),
            ref, entry(2_000, keyCred(0xDD), null, filled(28, 0x99)));
    assertDoesNotThrow(
        () -> ctx(WitnessSet.PlutusScript.Language.V1, t, wsV1(spend(0)), ok, CONWAY_PV),
        "Conway V1 must accept a reference input whose output has a reference script");

    Map<Transaction.Input, UtxoEntry> inlined =
        Map.of(
            in, entry(1_000, v1ScriptCred(), null, null),
            ref, entry(2_000, keyCred(0xDD), inlineDatum(), null));
    ScriptContextBuilder.ContextError e =
        assertThrows(
            ScriptContextBuilder.ContextError.class,
            () -> ctx(WitnessSet.PlutusScript.Language.V1, t, wsV1(spend(0)), inlined, CONWAY_PV),
            "Conway V1 translates reference inputs for their SIDE EFFECTS — an inline datum on one"
                + " still fails the context");
    assertTrue(e.getMessage().contains("InlineDatumsNotSupported"), e.getMessage());

    Map<Transaction.Input, UtxoEntry> byronRef =
        Map.of(in, entry(1_000, v1ScriptCred(), null, null), ref, byronEntry(2_000));
    ScriptContextBuilder.ContextError byron =
        assertThrows(
            ScriptContextBuilder.ContextError.class,
            () -> ctx(WitnessSet.PlutusScript.Language.V1, t, wsV1(spend(0)), byronRef, CONWAY_PV),
            "a Byron reference input still fails the Conway V1 context");
    assertTrue(byron.getMessage().contains("ByronTxOutInContext"), byron.getMessage());
  }

  @Test
  void alonzoV1DropsAByronOutputInsteadOfErroringOrFabricating() {
    // SCR-18: "A mistake was made in Alonzo of filtering out Byron addresses, so we need to
    // preserve this behavior by only retaining the Just case." Erroring here would false-reject
    // Alonzo history; fabricating a zero-hash credential shifts nothing but corrupts the context.
    Transaction.Input in = input(0xAA, 0);
    Transaction withByron =
        tx(
            List.of(in),
            List.of(plainOut(0x22, 500), richOut(byronAddr(), 700, null, null)),
            List.of());
    Transaction withoutByron =
        tx(List.of(in), List.of(plainOut(0x22, 500)), List.of());
    Map<Transaction.Input, UtxoEntry> utxo =
        Map.of(in, entry(1_000, v1ScriptCred(), null, null));

    byte[] dropped =
        assertDoesNotThrow(
            () ->
                ctx(
                    WitnessSet.PlutusScript.Language.V1,
                    withByron,
                    wsV1(spend(0)),
                    utxo,
                    ALONZO_PV),
            "Alonzo V1 must NOT error on a Byron output");
    byte[] absent =
        ctx(WitnessSet.PlutusScript.Language.V1, withoutByron, wsV1(spend(0)), utxo, ALONZO_PV);

    assertArrayEqualsHex(
        absent,
        dropped,
        "the Byron output must be DROPPED from txInfoOutputs, giving the same context as a tx"
            + " that never carried it");
  }

  @Test
  void alonzoV1DropsAByronSpentInputInsteadOfErroringOrFabricating() {
    Transaction.Input shelley = input(0xAA, 0);
    Transaction.Input byron = input(0x01, 1); // sorts first — proves we drop, not zero-fill
    Transaction withByron =
        tx(List.of(shelley, byron), List.of(plainOut(0x22, 500)), List.of());
    Transaction withoutByron = tx(List.of(shelley), List.of(plainOut(0x22, 500)), List.of());

    Map<Transaction.Input, UtxoEntry> utxo =
        Map.of(
            shelley, entry(1_000, v1ScriptCred(), null, null),
            byron, byronEntry(2_000));
    Map<Transaction.Input, UtxoEntry> only =
        Map.of(shelley, entry(1_000, v1ScriptCred(), null, null));

    // The spend redeemer indexes the SORTED input list; with the Byron input sorting first the
    // spent input is index 1 in the two-input tx and index 0 in the one-input tx.
    byte[] dropped =
        assertDoesNotThrow(
            () ->
                ScriptContextBuilder.buildContext(
                    WitnessSet.PlutusScript.Language.V1,
                    spend(1),
                    withByron,
                    wsV1(spend(1)),
                    utxo,
                    null,
                    ALONZO_PV),
            "Alonzo V1 must NOT error on a Byron input");
    byte[] absent =
        ScriptContextBuilder.buildContext(
            WitnessSet.PlutusScript.Language.V1,
            spend(0),
            withoutByron,
            wsV1(spend(0)),
            only,
            null,
            ALONZO_PV);

    assertArrayEqualsHex(
        absent,
        dropped,
        "the Byron input must be DROPPED from txInfoInputs (the list is SHORTER), not fabricated"
            + " as a zero-address TxOut");
  }

  @Test
  void v2ToleratesInlineDatumsReferenceScriptsAndReferenceInputs() {
    Transaction.Input in = input(0xAA, 0);
    Transaction.Input ref = input(0xBB, 1);
    Transaction t =
        tx(
            List.of(in),
            List.of(richOut(shelleyAddr(0x22), 500, inlineDatum(), filled(28, 0x77))),
            List.of(ref));
    Map<Transaction.Input, UtxoEntry> utxo =
        Map.of(
            in, entry(1_000, v1ScriptCred(), inlineDatum(), filled(28, 0x55)),
            ref, entry(2_000, keyCred(0xDD), inlineDatum(), filled(28, 0x44)));

    assertDoesNotThrow(
        () -> ctx(WitnessSet.PlutusScript.Language.V2, t, wsV2(), utxo, BABBAGE_PV),
        "PlutusV2 in Babbage tolerates all three (SCR-19)");
  }

  // ---- (+) the well-formed V1 context is byte-identical -------------------

  /**
   * The exact V1 {@code ScriptContext} bytes for a well-formed transaction, captured from the
   * <em>unfixed</em> builder. The fix must not perturb a single byte of the happy path.
   */
  private static final String WELL_FORMED_V1_CONTEXT_HEX =
      "d87982d8798a9fd87982d87982d879815820aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
          + "aaaaaaaaaaaaaaaaaaaaaaaaaaaa00d87983d87982d87a81581c5a0977c1117b447137e3"
          + "50ac3846554091a113fb800a197f769524ebd87a80a140a1401903e8d8798158205a5a5a"
          + "5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5aff9fd87983d879"
          + "82d87981581c22222222222222222222222222222222222222222222222222222222d87a"
          + "80a140a1401901f4d87a80d87983d87982d87981581c3333333333333333333333333333"
          + "3333333333333333333333333333d87a80a140a140190190d8798158205a5a5a5a5a5a5a"
          + "5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5affa140a1401903e8a140a1"
          + "40009fff9fffd87982d87982d87980d87a80d87982d87b80d87a809fff9fffd879815820"
          + "0101010101010101010101010101010101010101010101010101010101010101d87a81d8"
          + "7982d879815820aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
          + "aaaaaa00";

  @Test
  void aWellFormedV1ContextIsUnchangedByteForByte() {
    Transaction.Input in = input(0xAA, 0);
    Transaction t =
        tx(
            List.of(in),
            List.of(
                plainOut(0x22, 500), richOut(shelleyAddr(0x33), 400, hashDatum(), null)),
            List.of());
    Map<Transaction.Input, UtxoEntry> utxo =
        Map.of(in, entry(1_000, v1ScriptCred(), hashDatum(), null));

    byte[] built = ctx(WitnessSet.PlutusScript.Language.V1, t, wsV1(spend(0)), utxo, CONWAY_PV);

    assertEquals(
        WELL_FORMED_V1_CONTEXT_HEX,
        HexFormat.of().formatHex(built),
        "a well-formed V1 context must translate to exactly the same bytes as before the fix");
  }

  @Test
  void aWellFormedV1TransactionStillEvaluatesValid() {
    Transaction.Input in = input(0xAA, 0);
    Transaction t = tx(List.of(in), List.of(plainOut(0x22, 500)), List.of());
    Map<Transaction.Input, UtxoEntry> utxo =
        Map.of(in, entry(1_000, v1ScriptCred(), hashDatum(), null));

    for (int pv : new int[] {ALONZO_PV, BABBAGE_PV, CONWAY_PV}) {
      Phase2Validator.Result r =
          Phase2Validator.evaluateScripts(t, wsV1(spend(0)), null, utxo, null, pv);
      assertTrue(r.valid(), "a well-formed V1 tx must still evaluate valid at PV " + pv + ": " + r.errors());
    }
  }

  private static void assertArrayEqualsHex(byte[] expected, byte[] actual, String message) {
    HexFormat hex = HexFormat.of();
    assertEquals(hex.formatHex(expected), hex.formatHex(actual), message);
  }
}
