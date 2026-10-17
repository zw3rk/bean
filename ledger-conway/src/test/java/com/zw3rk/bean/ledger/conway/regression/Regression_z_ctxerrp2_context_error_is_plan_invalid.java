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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Phase2Validator;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.ScriptContextBuilder;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.plutus.uplc.Builtins;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * Regression test for {@code Z-CTXERRP2} (+ {@code Z-CTXCLAMP}):
 *
 * <ol>
 *   <li>{@link Phase2Validator#evaluateScripts} must catch {@link
 *       ScriptContextBuilder.ContextError} BEFORE {@code catch (Throwable e)} and mark the result
 *       {@code planValid = false} ({@link Phase2Validator.Result#planInvalid}), so an {@code
 *       is_valid = false} transaction whose script context translation fails (e.g. a V1 script with
 *       an inline datum or Byron output, or an out-of-range redeemer pointer) is rejected as a
 *       Phase-1 {@code CollectErrors [BadTranslation]} failure rather than accepted as an expected
 *       Phase-2 script failure.
 *   <li>Out-of-range redeemer pointers in {@link ScriptContextBuilder} must throw {@link
 *       ScriptContextBuilder.ContextError#redeemerPointerPointsToNothing} instead of clamping via
 *       {@code Math.min(index, size - 1)}, and {@link Phase2Validator#resolveScriptForRedeemer}
 *       must return {@code null} when {@code index < 0 || index >= size}.
 * </ol>
 */
final class Regression_z_ctxerrp2_context_error_is_plan_invalid {

  private static final int BABBAGE_PV = 8;
  private static final int CONWAY_PV = 10;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] shelleyAddr(int fill) {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    Arrays.fill(addr, 1, 29, (byte) fill);
    return addr;
  }

  private static byte[] byronAddr() {
    byte[] addr = filled(40, 0x11);
    addr[0] = (byte) 0x82;
    return addr;
  }

  private static WitnessSet.PlutusScript v1AlwaysSucceeds() {
    UplcAst.Term body = new UplcAst.Term.Constant(new UplcAst.Const.UnitValue());
    for (int i = 0; i < 3; i++) {
      body = new UplcAst.Term.Lambda(UplcAst.Name.deBruijn(0), body);
    }
    byte[] flat = UplcFlatEncoder.encode(new UplcAst.Program(new UplcAst.Version(1, 0, 0), body));
    return new WitnessSet.PlutusScript(
        WitnessSet.PlutusScript.Language.V1, new CborWriter().writeBytes(flat).toByteArray());
  }

  private static WitnessSet.PlutusScript v3AlwaysSucceeds() {
    UplcAst.Term body =
        new UplcAst.Term.Lambda(
            UplcAst.Name.deBruijn(0), new UplcAst.Term.Constant(new UplcAst.Const.UnitValue()));
    byte[] flat = UplcFlatEncoder.encode(new UplcAst.Program(new UplcAst.Version(1, 1, 0), body));
    return new WitnessSet.PlutusScript(
        WitnessSet.PlutusScript.Language.V3, new CborWriter().writeBytes(flat).toByteArray());
  }

  private static final WitnessSet.PlutusScript V1_SCRIPT = v1AlwaysSucceeds();
  private static final WitnessSet.PlutusScript V3_SCRIPT = v3AlwaysSucceeds();
  private static final byte[] DATUM_CBOR = Builtins.encodeCborInteger(BigInteger.valueOf(42));
  private static final byte[] REDEEMER_CBOR = Builtins.encodeCborInteger(BigInteger.valueOf(7));

  private static Transaction.Output.OutputDatum inlineDatum() {
    return new Transaction.Output.OutputDatum(null, DATUM_CBOR);
  }

  private static Transaction.Output richOut(
      byte[] address, long coin, Transaction.Output.OutputDatum datum, byte[] refScriptHash) {
    return new Transaction.Output(
        address, Transaction.Value.ada(coin), 0, 0, null, null, refScriptHash, datum, 0);
  }

  @Test
  void v1InlineDatumAndByronOutputContextErrorsArePlanInvalidForIsValidFalseTx() {
    Transaction.Input in = new Transaction.Input(filled(32, 0xAA), 0);
    Map<Transaction.Input, UtxoEntry> utxo =
        Map.of(
            in,
            new UtxoEntry(
                1_000,
                Credential.scriptHash(V1_SCRIPT.scriptHash()),
                null,
                MultiAsset.EMPTY,
                null,
                null,
                null,
                null,
                0));

    // 1. V1 script with an inline-datum output (is_valid = false on wire)
    Transaction txInline =
        new Transaction(
            filled(32, 0x01),
            List.of(in),
            List.of(richOut(shelleyAddr(0x22), 500, inlineDatum(), null)),
            100,
            0,
            0,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            new Transaction.ValidityInterval(OptionalLong.empty(), OptionalLong.empty()),
            MultiAsset.EMPTY,
            List.of(),
            -1,
            -1,
            List.of(),
            List.of(),
            List.of(),
            /* valid (is_valid=false) */ false,
            new Governance.TxGovernance(List.of(), Map.of()));
    WitnessSet ws =
        new WitnessSet(
            List.of(),
            List.of(),
            List.of(V1_SCRIPT),
            List.of(),
            List.of(),
            List.of(DATUM_CBOR),
            List.of(
                new WitnessSet.Redeemer(
                    WitnessSet.Redeemer.Tag.SPEND,
                    0,
                    new byte[0],
                    REDEEMER_CBOR,
                    10_000_000,
                    10_000_000)));

    Phase2Validator.Result rInline =
        Phase2Validator.evaluateScripts(txInline, ws, null, utxo, null, BABBAGE_PV);
    assertFalse(rInline.valid(), "ContextError must mark valid=false");
    assertFalse(
        rInline.planValid(),
        "ContextError (InlineDatumsNotSupported) must mark planValid=false so is_valid=false tx is"
            + " rejected in Phase 1");
    assertTrue(
        rInline.errors().stream().anyMatch(e -> e.contains("InlineDatumsNotSupported")),
        "errors must include InlineDatumsNotSupported: " + rInline.errors());

    // 2. V1 script with a Byron output (is_valid = false on wire)
    Transaction txByron =
        new Transaction(
            filled(32, 0x02),
            List.of(in),
            List.of(richOut(byronAddr(), 500, null, null)),
            100,
            0,
            0,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            new Transaction.ValidityInterval(OptionalLong.empty(), OptionalLong.empty()),
            MultiAsset.EMPTY,
            List.of(),
            -1,
            -1,
            List.of(),
            List.of(),
            List.of(),
            /* valid (is_valid=false) */ false,
            new Governance.TxGovernance(List.of(), Map.of()));

    Phase2Validator.Result rByron =
        Phase2Validator.evaluateScripts(txByron, ws, null, utxo, null, BABBAGE_PV);
    assertFalse(rByron.valid(), "ContextError must mark valid=false");
    assertFalse(
        rByron.planValid(),
        "ContextError (ByronTxOutInContext) must mark planValid=false so is_valid=false tx is"
            + " rejected in Phase 1");
    assertTrue(
        rByron.errors().stream().anyMatch(e -> e.contains("ByronTxOutInContext")),
        "errors must include ByronTxOutInContext: " + rByron.errors());
  }

  @Test
  void outOfRangeRedeemerPointersThrowRedeemerPointerPointsToNothingAndArePlanInvalid() {
    Transaction.Input in = new Transaction.Input(filled(32, 0xAA), 0);
    byte[] policy = V3_SCRIPT.scriptHash();
    MultiAsset mint =
        new MultiAsset(Map.of(new AssetId(policy, new byte[] {0x01}), BigInteger.ONE));
    byte[] rewardAcct = new byte[29];
    rewardAcct[0] = (byte) 0xF0;
    System.arraycopy(V3_SCRIPT.scriptHash(), 0, rewardAcct, 1, 28);
    Cert cert =
        new Cert.RegStaking(
            Credential.scriptHash(V3_SCRIPT.scriptHash()), OptionalLong.of(2_000_000));
    Governance.Voter voter =
        new Governance.Voter(Governance.Role.DREP_SCRIPT, V3_SCRIPT.scriptHash());
    Governance.ProposalProcedure proposal =
        new Governance.ProposalProcedure(
            500,
            rewardAcct,
            new Governance.GovAction.TreasuryWithdrawals(
                List.of(rewardAcct), List.of(100L), 100, Optional.of(V3_SCRIPT.scriptHash())));

    Transaction tx =
        new Transaction(
            filled(32, 0x03),
            List.of(in),
            List.of(new Transaction.Output(shelleyAddr(0x22), Transaction.Value.ada(500))),
            100,
            100,
            0,
            new Certificates(1, 0, false, 0, 0, List.of(cert)),
            Transaction.Collateral.NONE,
            List.of(),
            new Transaction.ValidityInterval(OptionalLong.empty(), OptionalLong.empty()),
            mint,
            List.of(),
            -1,
            -1,
            List.of(),
            List.of(new Transaction.Withdrawal(rewardAcct, 100)),
            List.of(),
            /* valid (is_valid=false) */ false,
            new Governance.TxGovernance(
                List.of(proposal),
                Map.of(
                    voter,
                    Map.of(new Governance.GovActionId(filled(32, 0xCC), 0), Governance.Vote.YES))));

    Map<Transaction.Input, UtxoEntry> utxo =
        Map.of(
            in,
            new UtxoEntry(1_000, Credential.scriptHash(V3_SCRIPT.scriptHash()), MultiAsset.EMPTY));

    for (WitnessSet.Redeemer.Tag tag :
        List.of(
            WitnessSet.Redeemer.Tag.SPEND,
            WitnessSet.Redeemer.Tag.MINT,
            WitnessSet.Redeemer.Tag.REWARD,
            WitnessSet.Redeemer.Tag.CERT,
            WitnessSet.Redeemer.Tag.VOTE,
            WitnessSet.Redeemer.Tag.PROPOSE)) {
      for (int badIndex : new int[] {1, 5, -1}) {
        WitnessSet.Redeemer outOfRange =
            new WitnessSet.Redeemer(
                tag, badIndex, new byte[0], REDEEMER_CBOR, 10_000_000, 10_000_000);
        WitnessSet ws =
            new WitnessSet(
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(V3_SCRIPT),
                List.of(),
                List.of(outOfRange));

        // 1. ScriptContextBuilder.buildContext must throw RedeemerPointerPointsToNothing
        ScriptContextBuilder.ContextError err =
            assertThrows(
                ScriptContextBuilder.ContextError.class,
                () ->
                    ScriptContextBuilder.buildContext(
                        WitnessSet.PlutusScript.Language.V3,
                        outOfRange,
                        tx,
                        ws,
                        utxo,
                        null,
                        CONWAY_PV),
                "out-of-range " + tag + " index " + badIndex + " must throw ContextError");
        assertEquals(
            ScriptContextBuilder.ContextError.Reason.REDEEMER_POINTER_POINTS_TO_NOTHING,
            err.reason());

        // 2. Phase2Validator.resolveScriptForRedeemer (findScript) must return null, not clamp
        assertNull(
            Phase2Validator.resolveScriptForRedeemer(outOfRange, tx, ws, utxo),
            "findScript must return null for out-of-range " + tag + " index " + badIndex);

        // 3. Phase2Validator.evaluateScripts must return planValid = false
        Phase2Validator.Result r =
            Phase2Validator.evaluateScripts(tx, ws, null, utxo, null, CONWAY_PV);
        assertFalse(r.valid());
        assertFalse(
            r.planValid(),
            "out-of-range " + tag + " index " + badIndex + " must mark planValid=false");
      }
    }

    // 4. IF-CTX-3: 6-argument ScriptContextBuilder.apply must also throw
    // RedeemerPointerPointsToNothing when MINT index 0 is evaluated against an empty-mint tx.
    Transaction emptyMintTx =
        new Transaction(
            filled(32, 0x04),
            List.of(in),
            List.of(new Transaction.Output(shelleyAddr(0x22), Transaction.Value.ada(500))),
            100,
            0,
            0,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            new Transaction.ValidityInterval(OptionalLong.empty(), OptionalLong.empty()),
            MultiAsset.EMPTY);
    WitnessSet.Redeemer mintZero =
        new WitnessSet.Redeemer(
            WitnessSet.Redeemer.Tag.MINT, 0, new byte[0], REDEEMER_CBOR, 10_000_000, 10_000_000);
    WitnessSet emptyMintWs =
        new WitnessSet(
            List.of(), List.of(), List.of(), List.of(), List.of(V3_SCRIPT), List.of(), List.of());
    UplcAst.Program dummyProg =
        new UplcAst.Program(
            new UplcAst.Version(1, 0, 0), new UplcAst.Term.Constant(new UplcAst.Const.UnitValue()));
    for (WitnessSet.PlutusScript.Language lang :
        List.of(
            WitnessSet.PlutusScript.Language.V1,
            WitnessSet.PlutusScript.Language.V2,
            WitnessSet.PlutusScript.Language.V3)) {
      ScriptContextBuilder.ContextError emptyMintErr =
          assertThrows(
              ScriptContextBuilder.ContextError.class,
              () ->
                  ScriptContextBuilder.apply(
                      dummyProg, lang, mintZero, emptyMintTx, emptyMintWs, utxo));
      assertEquals(
          ScriptContextBuilder.ContextError.Reason.REDEEMER_POINTER_POINTS_TO_NOTHING,
          emptyMintErr.reason());
    }
  }

  /**
   * X68-SIB: pool-registration margin {@code unit_interval} below decoder version 12 uses {@code
   * decodeRational :: Decoder s Rational} ({@code decodeFraction decodeInteger}) followed by {@code
   * boundRational}, so {@code 30([-1, -2])} reduces via {@code (-1) % (-2) == 1 % 2} to {@code 0.5}
   * and is accepted across {@link ConwayTx#decodeConwayTransaction(byte[])}, {@link
   * ConwayTx#decodeBody(byte[], boolean, ConwayTx.BodyLevel, int)}, and {@link
   * StakeDelegationCerts#fromTxBody(byte[])}; at PV 12 {@code decodeRationalWithWord64} rejects
   * negative terms; and {@code 30([1, -2])} (a negative reduced ratio {@code -1 % 2}) is rejected
   * at every version.
   */
  @Test
  void poolMarginUnitIntervalAcceptsBothNegativeTermsBelowPv12AndRejectsAtPv12() {
    // 30([-1, -2]) = d8 1e 82 20 21
    byte[] negNegMargin = HexFormat.of().parseHex("d81e822021");
    byte[] negNegBody = poolRegistrationTxBodyCbor(negNegMargin);
    byte[] negNegTx = poolRegistrationTxCbor(negNegBody);

    ConwayTx.DecodedTransaction decodedConway = ConwayTx.decodeConwayTransaction(negNegTx);
    assertTrue(
        decodedConway.body().certificates().poolRegistration(),
        "Conway (< PV 12) must accept pool margin 30([-1, -2])");
    Transaction bodyPv11 = ConwayTx.decodeBody(negNegBody, false, ConwayTx.BodyLevel.TOP_LEVEL, 11);
    assertTrue(bodyPv11.certificates().poolRegistration());

    StakeDelegationCerts.TxStakeCerts certsPv11 = StakeDelegationCerts.fromTxBody(negNegBody);
    assertEquals(1, certsPv11.poolRegistrations().size());
    assertEquals(
        new Ratio(BigInteger.ONE, BigInteger.TWO),
        certsPv11.poolRegistrations().get(0).params().margin());

    // 30([-2, -4]) with negative bignums (tag 3): d8 1e 82 c3 41 01 c3 41 03
    byte[] negBignumMargin = HexFormat.of().parseHex("d81e82c34101c34103");
    byte[] negBignumBody = poolRegistrationTxBodyCbor(negBignumMargin);
    byte[] negBignumTx = poolRegistrationTxCbor(negBignumBody);
    assertTrue(
        ConwayTx.decodeConwayTransaction(negBignumTx).body().certificates().poolRegistration(),
        "Conway (< PV 12) must accept negative bignum terms 30([-2, -4]) reducing to 1/2");
    assertTrue(
        ConwayTx.decodeBody(negBignumBody, false, ConwayTx.BodyLevel.TOP_LEVEL, 11)
            .certificates()
            .poolRegistration());
    StakeDelegationCerts.TxStakeCerts bignumCerts = StakeDelegationCerts.fromTxBody(negBignumBody);
    assertEquals(
        new Ratio(BigInteger.ONE, BigInteger.TWO),
        bignumCerts.poolRegistrations().get(0).params().margin());

    // At PV 12 (word64Terms = true / ConwayTx.decodeTransaction), 30([-1, -2]) and 30([-2, -4]) are
    // rejected.
    assertThrows(RuntimeException.class, () -> ConwayTx.decodeTransaction(negNegTx));
    assertThrows(RuntimeException.class, () -> ConwayTx.decodeTransaction(negBignumTx));
    assertThrows(
        RuntimeException.class,
        () -> ConwayTx.decodeBody(negNegBody, false, ConwayTx.BodyLevel.TOP_LEVEL, 12));
    assertThrows(
        RuntimeException.class,
        () -> ConwayTx.decodeBody(negBignumBody, false, ConwayTx.BodyLevel.TOP_LEVEL, 12));

    // 30([1, -2]) = d8 1e 82 01 21 reduces to -1/2 < 0 -> rejected at every version.
    byte[] posNegMargin = HexFormat.of().parseHex("d81e820121");
    byte[] posNegBody = poolRegistrationTxBodyCbor(posNegMargin);
    byte[] posNegTx = poolRegistrationTxCbor(posNegBody);
    assertThrows(RuntimeException.class, () -> ConwayTx.decodeConwayTransaction(posNegTx));
    assertThrows(RuntimeException.class, () -> ConwayTx.decodeTransaction(posNegTx));
    assertThrows(
        RuntimeException.class,
        () -> ConwayTx.decodeBody(posNegBody, false, ConwayTx.BodyLevel.TOP_LEVEL, 11));
    assertThrows(
        RuntimeException.class,
        () -> ConwayTx.decodeBody(posNegBody, false, ConwayTx.BodyLevel.TOP_LEVEL, 12));
    assertThrows(RuntimeException.class, () -> StakeDelegationCerts.fromTxBody(posNegBody));
  }

  private static WitnessSet.PlutusScript v2AlwaysFails() {
    UplcAst.Term body = new UplcAst.Term.Error();
    for (int i = 0; i < 3; i++) {
      body = new UplcAst.Term.Lambda(UplcAst.Name.deBruijn(0), body);
    }
    byte[] flat = UplcFlatEncoder.encode(new UplcAst.Program(new UplcAst.Version(1, 0, 0), body));
    return new WitnessSet.PlutusScript(
        WitnessSet.PlutusScript.Language.V2, new CborWriter().writeBytes(flat).toByteArray());
  }

  /**
   * IF-CTX-4: {@link LedgerValidator} with {@code setScriptPlanEnforce(true)} rejects a {@code
   * ByronTxOutInContext} transaction at {@code protocolMajor >= 7} with {@code "CollectErrors
   * [BadTranslation (ByronTxOutInContext"} on both {@code is_valid = true} and {@code is_valid =
   * false} (including a Plutus V2 always-fails spending script at PV 10, taking no collateral), and
   * at {@code protocolMajor == 6} (Alonzo) drops the Byron output ({@code catMaybes}) rather than
   * raising {@code ContextError}.
   */
  @Test
  void ledgerValidatorEnforcesByronTxOutInContextOnBothIsValidArmsAndDropsInAlonzo() {
    Transaction.Input spendIn = new Transaction.Input(filled(32, 0x31), 0);
    Transaction.Input collIn = new Transaction.Input(filled(32, 0x32), 0);
    byte[] vkey = filled(32, 0x41);
    byte[] sig = filled(64, 0x42);
    Credential keyCred = Credential.keyHash(Blake2b.hash224(vkey));
    byte[] unitData = new byte[] {(byte) 0xD8, 0x79, (byte) 0x80};

    // 1. At PV 10, an is_valid = false transaction with a Plutus V2 always-fails spending script
    // and a Byron output throws ValidationException starting with
    // "CollectErrors [BadTranslation (ByronTxOutInContext".
    WitnessSet.PlutusScript v2Fails = v2AlwaysFails();
    WitnessSet v2Ws =
        new WitnessSet(
            List.of(new WitnessSet.VkeyWitness(vkey, sig)),
            List.of(),
            List.of(),
            List.of(v2Fails),
            List.of(),
            List.of(unitData),
            List.of(
                new WitnessSet.Redeemer(
                    WitnessSet.Redeemer.Tag.SPEND,
                    0,
                    new byte[0],
                    REDEEMER_CBOR,
                    10_000_000,
                    10_000_000)));
    Map<Transaction.Input, UtxoEntry> v2Utxo = new HashMap<>();
    v2Utxo.put(
        spendIn,
        new UtxoEntry(
            2_000_000L,
            Credential.scriptHash(v2Fails.scriptHash()),
            null,
            MultiAsset.EMPTY,
            null,
            null,
            null,
            new Transaction.Output.OutputDatum(Blake2b.hash256(unitData), null),
            0));
    v2Utxo.put(collIn, new UtxoEntry(1_000_000L, keyCred, MultiAsset.EMPTY));
    Transaction v2Tx =
        new Transaction(
            filled(32, 0x50),
            List.of(spendIn),
            List.of(richOut(byronAddr(), 2_000_000L, null, null)),
            0L,
            0L,
            0L,
            Certificates.NONE,
            new Transaction.Collateral(List.of(collIn), null, 0L),
            List.of(),
            new Transaction.ValidityInterval(OptionalLong.empty(), OptionalLong.empty()),
            MultiAsset.EMPTY,
            List.of(),
            -1,
            -1,
            List.of(),
            List.of(),
            List.of(),
            false,
            new Governance.TxGovernance(List.of(), Map.of()));
    LedgerValidator v2Validator =
        new LedgerValidator(v2Utxo, null, -1, SlotTime.forNetwork("mainnet"));
    v2Validator.setScriptPlanEnforce(true);
    v2Validator.setVkeyWitnessesPreVerified(true);
    v2Validator.setProtocolMajor(10);
    ValidationException v2Ex =
        assertThrows(
            ValidationException.class,
            () ->
                v2Validator.applyBlockTransaction(
                    new ConwayBlockBody.BlockTransaction(
                        v2Tx, new byte[0], v2Ws, new byte[0], null, false),
                    100L));
    assertTrue(
        v2Ex.getMessage().startsWith("CollectErrors [BadTranslation (ByronTxOutInContext"),
        "unexpected V2 PV 10 message: " + v2Ex.getMessage());
    assertTrue(v2Utxo.containsKey(spendIn), "spend input must remain unspent");
    assertTrue(v2Utxo.containsKey(collIn), "collateral input must remain unspent");

    WitnessSet ws =
        new WitnessSet(
            List.of(new WitnessSet.VkeyWitness(vkey, sig)),
            List.of(),
            List.of(V1_SCRIPT),
            List.of(),
            List.of(),
            List.of(unitData),
            List.of(
                new WitnessSet.Redeemer(
                    WitnessSet.Redeemer.Tag.SPEND,
                    0,
                    new byte[0],
                    REDEEMER_CBOR,
                    10_000_000,
                    10_000_000)));

    for (int pv : new int[] {7, 8, 11}) {
      for (boolean isValid : new boolean[] {true, false}) {
        Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
        utxo.put(
            spendIn,
            new UtxoEntry(
                2_000_000L,
                Credential.scriptHash(V1_SCRIPT.scriptHash()),
                null,
                MultiAsset.EMPTY,
                null,
                null,
                null,
                new Transaction.Output.OutputDatum(Blake2b.hash256(unitData), null),
                0));
        utxo.put(collIn, new UtxoEntry(1_000_000L, keyCred, MultiAsset.EMPTY));

        Transaction tx =
            new Transaction(
                filled(32, isValid ? 0x51 : 0x52),
                List.of(spendIn),
                List.of(richOut(byronAddr(), 2_000_000L, null, null)),
                0L,
                0L,
                0L,
                Certificates.NONE,
                new Transaction.Collateral(List.of(collIn), null, 0L),
                List.of(),
                new Transaction.ValidityInterval(OptionalLong.empty(), OptionalLong.empty()),
                MultiAsset.EMPTY,
                List.of(),
                -1,
                -1,
                List.of(),
                List.of(),
                List.of(),
                isValid,
                new Governance.TxGovernance(List.of(), Map.of()));

        LedgerValidator validator =
            new LedgerValidator(utxo, null, -1, SlotTime.forNetwork("mainnet"));
        validator.setScriptPlanEnforce(true);
        validator.setVkeyWitnessesPreVerified(true);
        validator.setProtocolMajor(pv);

        ConwayBlockBody.BlockTransaction blockTx =
            new ConwayBlockBody.BlockTransaction(tx, new byte[0], ws, new byte[0], null, isValid);
        ValidationException ex =
            assertThrows(
                ValidationException.class,
                () -> validator.applyBlockTransaction(blockTx, 100L),
                "PV " + pv + " is_valid=" + isValid + " must reject ByronTxOutInContext");
        assertTrue(
            ex.getMessage().contains("CollectErrors [BadTranslation (ByronTxOutInContext"),
            "unexpected message at PV " + pv + ": " + ex.getMessage());
        assertTrue(utxo.containsKey(spendIn), "spend input must remain unspent");
        assertTrue(utxo.containsKey(collIn), "collateral input must remain unspent");
      }
    }

    // At protocolMajor == 6 (Alonzo), the Byron output is filtered (catMaybes) rather than raising
    // ContextError, so the V1 script succeeds and the transaction applies.
    Map<Transaction.Input, UtxoEntry> alonzoUtxo = new HashMap<>();
    alonzoUtxo.put(
        spendIn,
        new UtxoEntry(
            2_000_000L,
            Credential.scriptHash(V1_SCRIPT.scriptHash()),
            null,
            MultiAsset.EMPTY,
            null,
            null,
            null,
            new Transaction.Output.OutputDatum(Blake2b.hash256(unitData), null),
            0));
    alonzoUtxo.put(collIn, new UtxoEntry(1_000_000L, keyCred, MultiAsset.EMPTY));

    Transaction alonzoTx =
        new Transaction(
            filled(32, 0x56),
            List.of(spendIn),
            List.of(richOut(byronAddr(), 2_000_000L, null, null)),
            0L,
            0L,
            0L,
            Certificates.NONE,
            new Transaction.Collateral(List.of(collIn), null, 0L),
            List.of(),
            new Transaction.ValidityInterval(OptionalLong.empty(), OptionalLong.empty()),
            MultiAsset.EMPTY,
            List.of(),
            -1,
            -1,
            List.of(),
            List.of(),
            List.of(),
            true,
            new Governance.TxGovernance(List.of(), Map.of()));

    LedgerValidator alonzoValidator =
        new LedgerValidator(alonzoUtxo, null, -1, SlotTime.forNetwork("mainnet"));
    alonzoValidator.setScriptPlanEnforce(true);
    alonzoValidator.setVkeyWitnessesPreVerified(true);
    alonzoValidator.setProtocolMajor(6);

    alonzoValidator.applyBlockTransaction(
        new ConwayBlockBody.BlockTransaction(alonzoTx, new byte[0], ws, new byte[0], null, true),
        100L);
    assertFalse(alonzoUtxo.containsKey(spendIn), "Alonzo (PV 6) must accept and spend the input");
    assertTrue(alonzoUtxo.containsKey(collIn), "collateral input must remain untouched");
  }

  /**
   * IF-CTX-4: {@link LedgerValidator} with {@code setScriptPlanEnforce(true)} rejects a {@code
   * ReferenceInputsNotSupported} transaction at {@code protocolMajor = 7} and {@code 8} (Babbage)
   * with {@code "CollectErrors [BadTranslation (ReferenceInputsNotSupported"} on both {@code
   * is_valid = true} and {@code is_valid = false}.
   */
  @Test
  void ledgerValidatorEnforcesReferenceInputsNotSupportedOnBothIsValidArmsInBabbage() {
    Transaction.Input spendIn = new Transaction.Input(filled(32, 0x61), 0);
    Transaction.Input refIn = new Transaction.Input(filled(32, 0x62), 0);
    Transaction.Input collIn = new Transaction.Input(filled(32, 0x63), 0);
    byte[] vkey = filled(32, 0x71);
    byte[] sig = filled(64, 0x72);
    Credential keyCred = Credential.keyHash(Blake2b.hash224(vkey));
    byte[] unitData = new byte[] {(byte) 0xD8, 0x79, (byte) 0x80};

    WitnessSet ws =
        new WitnessSet(
            List.of(new WitnessSet.VkeyWitness(vkey, sig)),
            List.of(),
            List.of(V1_SCRIPT),
            List.of(),
            List.of(),
            List.of(unitData),
            List.of(
                new WitnessSet.Redeemer(
                    WitnessSet.Redeemer.Tag.SPEND,
                    0,
                    new byte[0],
                    REDEEMER_CBOR,
                    10_000_000,
                    10_000_000)));

    for (int pv : new int[] {7, 8}) {
      for (boolean isValid : new boolean[] {true, false}) {
        Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
        utxo.put(
            spendIn,
            new UtxoEntry(
                2_000_000L,
                Credential.scriptHash(V1_SCRIPT.scriptHash()),
                null,
                MultiAsset.EMPTY,
                null,
                null,
                null,
                new Transaction.Output.OutputDatum(Blake2b.hash256(unitData), null),
                0));
        utxo.put(refIn, new UtxoEntry(1_000_000L, keyCred, MultiAsset.EMPTY));
        utxo.put(collIn, new UtxoEntry(1_000_000L, keyCred, MultiAsset.EMPTY));

        Transaction tx =
            new Transaction(
                filled(32, isValid ? 0x81 : 0x82),
                List.of(spendIn),
                List.of(
                    new Transaction.Output(shelleyAddr(0x22), Transaction.Value.ada(2_000_000L))),
                0L,
                0L,
                0L,
                Certificates.NONE,
                new Transaction.Collateral(List.of(collIn), null, 0L),
                List.of(),
                new Transaction.ValidityInterval(OptionalLong.empty(), OptionalLong.empty()),
                MultiAsset.EMPTY,
                List.of(refIn),
                -1,
                -1,
                List.of(),
                List.of(),
                List.of(),
                isValid,
                new Governance.TxGovernance(List.of(), Map.of()));

        LedgerValidator validator =
            new LedgerValidator(utxo, null, -1, SlotTime.forNetwork("mainnet"));
        validator.setScriptPlanEnforce(true);
        validator.setVkeyWitnessesPreVerified(true);
        validator.setProtocolMajor(pv);

        ConwayBlockBody.BlockTransaction blockTx =
            new ConwayBlockBody.BlockTransaction(tx, new byte[0], ws, new byte[0], null, isValid);
        ValidationException ex =
            assertThrows(
                ValidationException.class,
                () -> validator.applyBlockTransaction(blockTx, 100L),
                "PV " + pv + " is_valid=" + isValid + " must reject ReferenceInputsNotSupported");
        assertTrue(
            ex.getMessage().contains("CollectErrors [BadTranslation (ReferenceInputsNotSupported"),
            "unexpected message at PV " + pv + ": " + ex.getMessage());
        assertTrue(utxo.containsKey(spendIn), "spend input must remain unspent");
        assertTrue(utxo.containsKey(collIn), "collateral input must remain unspent");
      }
    }
  }

  private static byte[] poolRegistrationTxBodyCbor(byte[] marginCbor) {
    byte[] poolKeyHash = filled(28, 0x11);
    byte[] vrfKeyHash = filled(32, 0x22);
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE1;
    Arrays.fill(rewardAccount, 1, 29, (byte) 0x33);

    return new CborWriter()
        .writeMapHeader(4)
        // 0: inputs
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(filled(32, 0x01))
        .writeUInt(0)
        // 1: outputs
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(shelleyAddr(0x44))
        .writeUInt(1_000_000L)
        // 2: fee
        .writeUInt(2)
        .writeUInt(200_000L)
        // 4: certificates -> [ [3, operator, vrf, pledge, cost, margin, reward_account, owners,
        // relays, pool_metadata] ]
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(10)
        .writeUInt(3)
        .writeBytes(poolKeyHash)
        .writeBytes(vrfKeyHash)
        .writeUInt(1_000_000_000L)
        .writeUInt(340_000_000L)
        .writeEncoded(marginCbor)
        .writeBytes(rewardAccount)
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeNull()
        .toByteArray();
  }

  private static byte[] poolRegistrationTxCbor(byte[] bodyCbor) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(bodyCbor)
        .writeMapHeader(0)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }
}
