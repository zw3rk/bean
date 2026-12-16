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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** ADR-05/06: one purpose plan owns script, reference, redeemer, and datum completeness. */
final class ScriptPurposePlanTest {

  private static byte[] filled(int n, int value) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) value);
    return out;
  }

  private static Transaction.Input input(int value) {
    return new Transaction.Input(filled(32, value), 0);
  }

  private static Transaction.Output output(long coin) {
    return new Transaction.Output(filled(29, 0), Transaction.Value.ada(coin));
  }

  private static WitnessSet.PlutusScript script(int value) {
    return new WitnessSet.PlutusScript(WitnessSet.PlutusScript.Language.V3, filled(3, value));
  }

  private static WitnessSet.Redeemer redeemer(WitnessSet.Redeemer.Tag tag, int index) {
    return new WitnessSet.Redeemer(
        tag, index, null, new byte[] {(byte) 0xd8, 0x79, (byte) 0x80}, 1, 1);
  }

  private static byte[] rewardAccount(byte[] hash) {
    byte[] account = new byte[29];
    account[0] = (byte) 0xf1; // script credential, mainnet
    System.arraycopy(hash, 0, account, 1, hash.length);
    return account;
  }

  private static Transaction transaction(
      List<Transaction.Input> inputs,
      List<Transaction.Input> refs,
      Transaction.Collateral collateral,
      MultiAsset mint,
      Certificates certs,
      List<Transaction.Withdrawal> withdrawals,
      Governance.TxGovernance governance,
      List<Transaction.Output> outputs) {
    long withdrawn = withdrawals.stream().mapToLong(Transaction.Withdrawal::coin).sum();
    return new Transaction(
        filled(32, 99),
        inputs,
        outputs,
        0,
        withdrawn,
        0,
        certs,
        collateral,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        mint,
        refs,
        -1,
        -1,
        List.of(),
        withdrawals,
        List.of(),
        !governance.isEmpty(),
        governance);
  }

  @Test
  void unrelatedReferenceCannotSuppressMissingScript() {
    Transaction.Input spent = input(1);
    Transaction.Input ref = input(2);
    byte[] needed = filled(28, 3);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(spent, new UtxoEntry(10, Credential.scriptHash(needed), MultiAsset.EMPTY));
    utxo.put(ref, UtxoEntry.ofCoin(10));
    Transaction tx =
        transaction(
            List.of(spent),
            List.of(ref),
            Transaction.Collateral.NONE,
            MultiAsset.EMPTY,
            Certificates.NONE,
            List.of(),
            Governance.TxGovernance.EMPTY,
            List.of());

    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> ScriptPurposePlan.enforce(tx, new WitnessSet(List.of()), utxo, true));
    assertTrue(rejected.getMessage().contains("missing script"));
    assertDoesNotThrow(
        () -> ScriptPurposePlan.enforce(tx, new WitnessSet(List.of()), utxo, false),
        "the acceptance-changing gate remains default-compatible while disabled");
  }

  @Test
  void spendingReferenceAndCollateralSetsArePairwiseDisjoint() {
    Transaction.Input shared = input(4);
    Map<Transaction.Input, UtxoEntry> utxo = Map.of(shared, UtxoEntry.ofCoin(10));
    Transaction tx =
        transaction(
            List.of(shared),
            List.of(shared),
            new Transaction.Collateral(List.of(shared), null, 0),
            MultiAsset.EMPTY,
            Certificates.NONE,
            List.of(),
            Governance.TxGovernance.EMPTY,
            List.of());

    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> ScriptPurposePlan.enforce(tx, new WitnessSet(List.of()), utxo, true));
    assertTrue(rejected.getMessage().contains("input sets overlap"));
  }

  @Test
  void exactPlutusAndNativeReferenceScriptsRemainLive() {
    WitnessSet.PlutusScript plutus = script(5);
    Transaction.Input plutusSpent = input(5);
    Transaction.Input plutusRef = input(6);
    Map<Transaction.Input, UtxoEntry> plutusUtxo = new HashMap<>();
    plutusUtxo.put(
        plutusSpent,
        new UtxoEntry(
            10,
            Credential.scriptHash(plutus.scriptHash()),
            null,
            MultiAsset.EMPTY,
            null,
            null,
            new Transaction.Output.OutputDatum(null, new byte[] {(byte) 0xd8, 0x79, (byte) 0x80}),
            0));
    plutusUtxo.put(plutusRef, new UtxoEntry(10, null, MultiAsset.EMPTY, plutus));
    Transaction plutusTx =
        transaction(
            List.of(plutusSpent),
            List.of(plutusRef),
            Transaction.Collateral.NONE,
            MultiAsset.EMPTY,
            Certificates.NONE,
            List.of(),
            Governance.TxGovernance.EMPTY,
            List.of());
    WitnessSet plutusWitnesses =
        new WitnessSet(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(redeemer(WitnessSet.Redeemer.Tag.SPEND, 0)));
    assertDoesNotThrow(
        () -> ScriptPurposePlan.enforce(plutusTx, plutusWitnesses, plutusUtxo, true));

    byte[] nativeRaw =
        new CborWriter().writeArrayHeader(2).writeUInt(1).writeArrayHeader(0).toByteArray();
    WitnessSet.NativeScriptWitness nativeRef =
        new WitnessSet.NativeScriptWitness(
            NativeScript.hashOf(nativeRaw), NativeScript.decode(nativeRaw), nativeRaw);
    Transaction.Input nativeSpent = input(7);
    Transaction.Input nativeReference = input(8);
    Map<Transaction.Input, UtxoEntry> nativeUtxo = new HashMap<>();
    nativeUtxo.put(
        nativeSpent,
        new UtxoEntry(10, Credential.scriptHash(nativeRef.scriptHash()), MultiAsset.EMPTY));
    nativeUtxo.put(
        nativeReference,
        new UtxoEntry(
            10,
            null,
            null,
            MultiAsset.EMPTY,
            null,
            nativeRef,
            nativeRef.scriptHash(),
            null,
            nativeRaw.length));
    Transaction nativeTx =
        transaction(
            List.of(nativeSpent),
            List.of(nativeReference),
            Transaction.Collateral.NONE,
            MultiAsset.EMPTY,
            Certificates.NONE,
            List.of(),
            Governance.TxGovernance.EMPTY,
            List.of());
    assertDoesNotThrow(
        () -> ScriptPurposePlan.enforce(nativeTx, new WitnessSet(List.of()), nativeUtxo, true));
  }

  @Test
  void wrongHashReferencesAndFalseNativeReferenceReject() {
    WitnessSet.PlutusScript neededPlutus = script(9);
    WitnessSet.PlutusScript wrongPlutus = script(10);
    Transaction.Input spent = input(9);
    Transaction.Input ref = input(10);
    Map<Transaction.Input, UtxoEntry> plutusUtxo = new HashMap<>();
    plutusUtxo.put(
        spent,
        new UtxoEntry(
            10,
            Credential.scriptHash(neededPlutus.scriptHash()),
            null,
            MultiAsset.EMPTY,
            null,
            null,
            new Transaction.Output.OutputDatum(null, new byte[] {(byte) 0x80}),
            0));
    plutusUtxo.put(ref, new UtxoEntry(10, null, MultiAsset.EMPTY, wrongPlutus));
    Transaction plutusTx =
        transaction(
            List.of(spent),
            List.of(ref),
            Transaction.Collateral.NONE,
            MultiAsset.EMPTY,
            Certificates.NONE,
            List.of(),
            Governance.TxGovernance.EMPTY,
            List.of());
    WitnessSet spendRedeemer =
        new WitnessSet(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(redeemer(WitnessSet.Redeemer.Tag.SPEND, 0)));
    assertThrows(
        ValidationException.class,
        () -> ScriptPurposePlan.enforce(plutusTx, spendRedeemer, plutusUtxo, true));

    byte[] exactRaw = new CborWriter().writeArrayHeader(2).writeUInt(4).writeUInt(0).toByteArray();
    byte[] wrongRaw = new CborWriter().writeArrayHeader(2).writeUInt(5).writeUInt(0).toByteArray();
    WitnessSet.NativeScriptWitness exactNative =
        new WitnessSet.NativeScriptWitness(
            NativeScript.hashOf(exactRaw), NativeScript.decode(exactRaw), exactRaw);
    WitnessSet.NativeScriptWitness wrongNative =
        new WitnessSet.NativeScriptWitness(
            NativeScript.hashOf(wrongRaw), NativeScript.decode(wrongRaw), wrongRaw);
    Map<Transaction.Input, UtxoEntry> nativeUtxo = new HashMap<>();
    nativeUtxo.put(
        spent,
        new UtxoEntry(10, Credential.scriptHash(exactNative.scriptHash()), MultiAsset.EMPTY));
    nativeUtxo.put(
        ref,
        new UtxoEntry(
            10,
            null,
            null,
            MultiAsset.EMPTY,
            null,
            wrongNative,
            wrongNative.scriptHash(),
            null,
            wrongRaw.length));
    Transaction nativeTx =
        transaction(
            List.of(spent),
            List.of(ref),
            Transaction.Collateral.NONE,
            MultiAsset.EMPTY,
            Certificates.NONE,
            List.of(),
            Governance.TxGovernance.EMPTY,
            List.of());
    assertThrows(
        ValidationException.class,
        () -> ScriptPurposePlan.enforce(nativeTx, new WitnessSet(List.of()), nativeUtxo, true));

    nativeUtxo.put(
        ref,
        new UtxoEntry(
            10,
            null,
            null,
            MultiAsset.EMPTY,
            null,
            exactNative,
            exactNative.scriptHash(),
            null,
            exactRaw.length));
    ValidationException falseNative =
        assertThrows(
            ValidationException.class,
            () -> ScriptPurposePlan.enforce(nativeTx, new WitnessSet(List.of()), nativeUtxo, true));
    assertTrue(falseNative.getMessage().contains("native script not satisfied"));
  }

  /**
   * The per-level half of the Dijkstra amplification fix: one native script needed by 320 spending
   * inputs of a single level is evaluated once by a build (deduplicated by script hash), and once
   * by a hierarchy memo shared across builds. The script is the vacuous {@code All([])}; the
   * assertion is on the memo's evaluation count, not the verdict.
   */
  @Test
  void sharedNativeScriptNeeded320TimesIsEvaluatedOncePerBuild() {
    byte[] nativeRaw =
        new CborWriter().writeArrayHeader(2).writeUInt(1).writeArrayHeader(0).toByteArray();
    WitnessSet.NativeScriptWitness nativeWitness =
        new WitnessSet.NativeScriptWitness(
            NativeScript.hashOf(nativeRaw), NativeScript.decode(nativeRaw), nativeRaw);
    List<Transaction.Input> inputs = new ArrayList<>();
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    for (int i = 0; i < 320; i++) {
      Transaction.Input spent = new Transaction.Input(filled(32, 7), i);
      inputs.add(spent);
      utxo.put(
          spent,
          new UtxoEntry(10, Credential.scriptHash(nativeWitness.scriptHash()), MultiAsset.EMPTY));
    }
    Transaction tx =
        transaction(
            inputs,
            List.of(),
            Transaction.Collateral.NONE,
            MultiAsset.EMPTY,
            Certificates.NONE,
            List.of(),
            Governance.TxGovernance.EMPTY,
            List.of());
    WitnessSet witnesses = new WitnessSet(List.of(), List.of(nativeWitness));
    NativeScriptMemo memo = new NativeScriptMemo();
    ScriptPurposePlan.Plan plan =
        ScriptPurposePlan.build(
            tx, witnesses, utxo, 12, Set.of(), Set.of(), null, List.of(), null, 12, memo);
    assertEquals(320, plan.purposes().size(), "one purpose per spending input");
    assertEquals(1, memo.evaluations(), "320 needs of one script, one evaluation");
    // A second build through the no-memo overload still judges every need (and succeeds).
    assertDoesNotThrow(() -> ScriptPurposePlan.build(tx, witnesses, utxo, 12));
  }

  @Test
  void productionMempoolAndFollowedBlockPathsConsumeThePlan() {
    Transaction.Input spent = input(11);
    Transaction.Input ref = input(12);
    byte[] needed = filled(28, 13);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(spent, new UtxoEntry(10, Credential.scriptHash(needed), MultiAsset.EMPTY));
    utxo.put(ref, UtxoEntry.ofCoin(10));
    Transaction tx =
        transaction(
            List.of(spent),
            List.of(ref),
            Transaction.Collateral.NONE,
            MultiAsset.EMPTY,
            Certificates.NONE,
            List.of(),
            Governance.TxGovernance.EMPTY,
            List.of());

    Mempool mempool = new Mempool(utxo, new ProtocolParams(0, 0), -1, 1 << 20);
    mempool.setScriptPlanEnforce(true);
    assertTrue(
        !mempool.add(MempoolTxs.of(tx)),
        "full-validation mempool rejects through LedgerValidator.applyTransaction");

    LedgerValidator followed = new LedgerValidator(new HashMap<>(utxo));
    followed.setScriptPlanEnforce(true);
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(
            tx, new byte[10], new WitnessSet(List.of()), new byte[] {(byte) 0xa0}, null, true);
    assertThrows(
        ValidationException.class,
        () -> followed.applyBlockTransaction(blockTx),
        "followed-block validation rejects through the same plan");
  }

  /**
   * The six Conway script purposes, redeemer tags 0 to 5. The plan judges a Conway transaction,
   * which never carries the Dijkstra guarding tag 6.
   */
  private static final EnumSet<WitnessSet.Redeemer.Tag> CONWAY_PURPOSES =
      EnumSet.range(WitnessSet.Redeemer.Tag.SPEND, WitnessSet.Redeemer.Tag.PROPOSE);

  static Stream<WitnessSet.Redeemer.Tag> everyPurpose() {
    return CONWAY_PURPOSES.stream();
  }

  @ParameterizedTest
  @MethodSource("everyPurpose")
  void everyPlutusPurposeRequiresItsExactRedeemer(WitnessSet.Redeemer.Tag omitted) {
    AllPurposes fixture = allPurposes();
    List<WitnessSet.Redeemer> redeemers =
        fixture.witnesses().redeemers().stream().filter(r -> r.tag() != omitted).toList();
    WitnessSet missing = withRedeemers(fixture.witnesses(), redeemers);
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> ScriptPurposePlan.enforce(fixture.tx(), missing, fixture.utxo(), true));
    assertTrue(rejected.getMessage().contains("missing redeemer"));

    List<WitnessSet.Redeemer> wrong = new ArrayList<>(fixture.witnesses().redeemers());
    int at = omitted.ordinal();
    wrong.set(at, redeemer(omitted, 99));
    ValidationException wrongRejected =
        assertThrows(
            ValidationException.class,
            () ->
                ScriptPurposePlan.enforce(
                    fixture.tx(), withRedeemers(fixture.witnesses(), wrong), fixture.utxo(), true));
    assertTrue(wrongRejected.getMessage().contains("redeemer"));

    // L-DISJ-ENABLE: a repeated pointer collapses, last copy wins, as upstream Map.fromList.
    List<WitnessSet.Redeemer> duplicate = new ArrayList<>(fixture.witnesses().redeemers());
    WitnessSet.Redeemer last =
        new WitnessSet.Redeemer(omitted, 0, null, new byte[] {(byte) 0xd8, 0x7a, (byte) 0x80}, 2, 2);
    duplicate.add(last);
    ScriptPurposePlan.Plan collapsed =
        assertDoesNotThrow(
            () ->
                ScriptPurposePlan.enforce(
                    fixture.tx(),
                    withRedeemers(fixture.witnesses(), duplicate),
                    fixture.utxo(),
                    true));
    assertTrue(
        collapsed.purposes().stream().anyMatch(p -> p.redeemer() == last),
        "the last copy of a repeated pointer is the one the plan binds");
  }

  @Test
  void exactPlanAcrossAllSixPurposesRemainsLive() {
    AllPurposes fixture = allPurposes();
    assertDoesNotThrow(
        () -> ScriptPurposePlan.enforce(fixture.tx(), fixture.witnesses(), fixture.utxo(), true));
  }

  @Test
  void transitionalRegistrationWithoutDepositNeedsNoCredentialScript() {
    WitnessSet.PlutusScript script = script(19);
    Cert.RegStaking noDeposit =
        new Cert.RegStaking(Credential.scriptHash(script.scriptHash()), OptionalLong.empty());
    Cert.RegStaking explicitDeposit =
        new Cert.RegStaking(Credential.scriptHash(script.scriptHash()), OptionalLong.of(2_000_000));

    Transaction compatible =
        transaction(
            List.of(),
            List.of(),
            Transaction.Collateral.NONE,
            MultiAsset.EMPTY,
            new Certificates(0, 0, false, 0, 0, List.of(noDeposit)),
            List.of(),
            Governance.TxGovernance.EMPTY,
            List.of());
    assertDoesNotThrow(
        () -> ScriptPurposePlan.enforce(compatible, new WitnessSet(List.of()), Map.of(), true));

    Transaction witnessedForm =
        transaction(
            List.of(),
            List.of(),
            Transaction.Collateral.NONE,
            MultiAsset.EMPTY,
            new Certificates(0, 0, false, 0, 0, List.of(explicitDeposit)),
            List.of(),
            Governance.TxGovernance.EMPTY,
            List.of());
    assertThrows(
        ValidationException.class,
        () -> ScriptPurposePlan.enforce(witnessedForm, new WitnessSet(List.of()), Map.of(), true));
  }

  @Test
  void hashDatumMustMatchAndSupplementalDatumsMustBeAllowed() {
    WitnessSet.PlutusScript plutus = script(20);
    Transaction.Input spent = input(20);
    byte[] datum = new byte[] {(byte) 0xd8, 0x79, (byte) 0x80};
    UtxoEntry locked =
        new UtxoEntry(
            10,
            Credential.scriptHash(plutus.scriptHash()),
            null,
            MultiAsset.EMPTY,
            null,
            null,
            new Transaction.Output.OutputDatum(Blake2b.hash256(datum), null),
            0);
    Transaction tx =
        transaction(
            List.of(spent),
            List.of(),
            Transaction.Collateral.NONE,
            MultiAsset.EMPTY,
            Certificates.NONE,
            List.of(),
            Governance.TxGovernance.EMPTY,
            List.of());
    WitnessSet base =
        new WitnessSet(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(plutus),
            List.of(),
            List.of(redeemer(WitnessSet.Redeemer.Tag.SPEND, 0)));
    assertThrows(
        ValidationException.class,
        () -> ScriptPurposePlan.enforce(tx, base, Map.of(spent, locked), true));
    assertThrows(
        ValidationException.class,
        () ->
            ScriptPurposePlan.enforce(
                tx, withDatums(base, List.of(new byte[] {1})), Map.of(spent, locked), true));
    assertDoesNotThrow(
        () ->
            ScriptPurposePlan.enforce(
                tx, withDatums(base, List.of(datum)), Map.of(spent, locked), true));

    byte[] supplemental = new byte[] {(byte) 0x80};
    Transaction.Output announced =
        new Transaction.Output(
            filled(29, 0),
            Transaction.Value.ada(10),
            0,
            0,
            null,
            null,
            new Transaction.Output.OutputDatum(Blake2b.hash256(supplemental), null),
            0);
    Transaction plain =
        transaction(
            List.of(input(21)),
            List.of(),
            Transaction.Collateral.NONE,
            MultiAsset.EMPTY,
            Certificates.NONE,
            List.of(),
            Governance.TxGovernance.EMPTY,
            List.of(announced));
    assertDoesNotThrow(
        () ->
            ScriptPurposePlan.enforce(
                plain,
                withDatums(new WitnessSet(List.of()), List.of(supplemental)),
                Map.of(input(21), UtxoEntry.ofCoin(10)),
                true));
    assertThrows(
        ValidationException.class,
        () ->
            ScriptPurposePlan.enforce(
                plain,
                withDatums(new WitnessSet(List.of()), List.of(new byte[] {1})),
                Map.of(input(21), UtxoEntry.ofCoin(10)),
                true));
  }

  /**
   * CN89/CN103: a missing redeemer of any purpose is the structured {@code MissingRedeemers} (UTXOW
   * Sum 10) naming its purpose and item, not a text reason; it survives the wire round trip.
   */
  @ParameterizedTest
  @MethodSource("everyPurpose")
  void cn89MissingRedeemerIsStructuredForEveryPurpose(WitnessSet.Redeemer.Tag omitted) {
    AllPurposes fixture = allPurposes();
    WitnessSet missing =
        withRedeemers(
            fixture.witnesses(),
            fixture.witnesses().redeemers().stream().filter(r -> r.tag() != omitted).toList());
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> ScriptPurposePlan.enforce(fixture.tx(), missing, fixture.utxo(), true));
    ConwayApplyTxErr.MissingRedeemers failure =
        (ConwayApplyTxErr.MissingRedeemers) rejected.structuredError().orElseThrow();
    assertTrue(rejected.getMessage().contains("missing redeemer"), "the text reason is kept");
    assertTrue(rejected.additionalStructuredErrors().isEmpty());
    assertEquals(1, failure.redeemers().size());
    ConwayApplyTxErr.SpendRedeemer entry = failure.redeemers().get(0);
    assertEquals(omitted.ordinal(), entry.purposeTag());
    if (omitted == WitnessSet.Redeemer.Tag.SPEND) {
      assertEquals(input(30), entry.input());
    } else {
      assertTrue(entry.rawItem() != null && entry.rawItem().length > 0, "the AsItem value");
    }
    byte[] wire = HardForkApplyTxErrCodec.encode(failure);
    ConwayApplyTxErr.MissingRedeemers back =
        (ConwayApplyTxErr.MissingRedeemers) HardForkApplyTxErrCodec.decodeFirst(wire).orElseThrow();
    assertEquals(omitted.ordinal(), back.redeemers().get(0).purposeTag());
    assertArrayEquals(wire, HardForkApplyTxErrCodec.encode(back), "byte-identical after decode");
  }

  /** CN103 (+): the whole missing set is reported, not the first need. */
  @Test
  void cn103EveryMissingRedeemerIsReported() {
    AllPurposes fixture = allPurposes();
    WitnessSet none = withRedeemers(fixture.witnesses(), List.of());
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> ScriptPurposePlan.enforce(fixture.tx(), none, fixture.utxo(), true));
    ConwayApplyTxErr.MissingRedeemers failure =
        (ConwayApplyTxErr.MissingRedeemers) rejected.structuredError().orElseThrow();
    assertEquals(CONWAY_PURPOSES.size(), failure.redeemers().size());
    assertEquals(
        List.of(0, 1, 2, 3, 4, 5).stream().sorted().toList(),
        failure.redeemers().stream().map(ConwayApplyTxErr.SpendRedeemer::purposeTag).sorted().toList());
  }

  /**
   * CN105: a transaction both missing a redeemer and carrying an extra one reports ExtraRedeemers
   * (Sum 15) first and MissingRedeemers (Sum 10) beside it; each single defect is unchanged.
   */
  @Test
  void cn105ExtraRedeemersAreReportedBeforeMissingOnes() {
    AllPurposes fixture = allPurposes();
    List<WitnessSet.Redeemer> withoutMint =
        fixture.witnesses().redeemers().stream()
            .filter(r -> r.tag() != WitnessSet.Redeemer.Tag.MINT)
            .toList();
    List<WitnessSet.Redeemer> both = new ArrayList<>(withoutMint);
    both.add(redeemer(WitnessSet.Redeemer.Tag.MINT, 7)); // no mint policy at index 7
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () ->
                ScriptPurposePlan.enforce(
                    fixture.tx(), withRedeemers(fixture.witnesses(), both), fixture.utxo(), true));
    assertTrue(
        rejected.structuredError().orElseThrow() instanceof ConwayApplyTxErr.ExtraneousRedeemers,
        "the primary failure leads with ExtraRedeemers: " + rejected.structuredError());
    assertEquals(1, rejected.additionalStructuredErrors().size());
    assertTrue(
        rejected.additionalStructuredErrors().get(0) instanceof ConwayApplyTxErr.MissingRedeemers);

    // single defects unchanged
    ValidationException onlyExtra =
        assertThrows(
            ValidationException.class,
            () -> {
              List<WitnessSet.Redeemer> all = new ArrayList<>(fixture.witnesses().redeemers());
              all.add(redeemer(WitnessSet.Redeemer.Tag.MINT, 7));
              ScriptPurposePlan.enforce(
                  fixture.tx(), withRedeemers(fixture.witnesses(), all), fixture.utxo(), true);
            });
    assertTrue(onlyExtra.structuredError().orElseThrow() instanceof ConwayApplyTxErr.ExtraneousRedeemers);
    assertTrue(onlyExtra.additionalStructuredErrors().isEmpty());
    ValidationException onlyMissing =
        assertThrows(
            ValidationException.class,
            () ->
                ScriptPurposePlan.enforce(
                    fixture.tx(),
                    withRedeemers(fixture.witnesses(), withoutMint),
                    fixture.utxo(),
                    true));
    assertTrue(onlyMissing.structuredError().orElseThrow() instanceof ConwayApplyTxErr.MissingRedeemers);
    assertTrue(onlyMissing.additionalStructuredErrors().isEmpty());
  }

  private static WitnessSet withRedeemers(WitnessSet source, List<WitnessSet.Redeemer> redeemers) {
    return new WitnessSet(
        source.vkeyWitnesses(),
        source.nativeScripts(),
        source.plutusV1Scripts(),
        source.plutusV2Scripts(),
        source.plutusV3Scripts(),
        source.plutusDatums(),
        redeemers);
  }

  private static WitnessSet withDatums(WitnessSet source, List<byte[]> datums) {
    return new WitnessSet(
        source.vkeyWitnesses(),
        source.nativeScripts(),
        source.plutusV1Scripts(),
        source.plutusV2Scripts(),
        source.plutusV3Scripts(),
        datums,
        source.redeemers());
  }

  private record AllPurposes(
      Transaction tx, WitnessSet witnesses, Map<Transaction.Input, UtxoEntry> utxo) {}

  private static AllPurposes allPurposes() {
    EnumMap<WitnessSet.Redeemer.Tag, WitnessSet.PlutusScript> scripts =
        new EnumMap<>(WitnessSet.Redeemer.Tag.class);
    for (WitnessSet.Redeemer.Tag tag : CONWAY_PURPOSES) {
      scripts.put(tag, script(30 + tag.ordinal()));
    }
    Transaction.Input spent = input(30);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        spent,
        new UtxoEntry(
            10,
            Credential.scriptHash(scripts.get(WitnessSet.Redeemer.Tag.SPEND).scriptHash()),
            null,
            MultiAsset.EMPTY,
            null,
            null,
            new Transaction.Output.OutputDatum(null, new byte[] {(byte) 0x80}),
            0));

    Map<AssetId, java.math.BigInteger> mint =
        Map.of(
            new AssetId(scripts.get(WitnessSet.Redeemer.Tag.MINT).scriptHash(), new byte[] {1}),
            java.math.BigInteger.ONE);
    Certificates certs =
        new Certificates(
            0,
            0,
            false,
            0,
            0,
            List.of(
                new Cert.RegStaking(
                    Credential.scriptHash(scripts.get(WitnessSet.Redeemer.Tag.CERT).scriptHash()),
                    OptionalLong.of(2_000_000L))));
    List<Transaction.Withdrawal> withdrawals =
        List.of(
            new Transaction.Withdrawal(
                rewardAccount(scripts.get(WitnessSet.Redeemer.Tag.REWARD).scriptHash()), 0));
    Governance.Voter voter =
        new Governance.Voter(
            Governance.Role.DREP_SCRIPT, scripts.get(WitnessSet.Redeemer.Tag.VOTE).scriptHash());
    Map<Governance.Voter, Map<Governance.GovActionId, Governance.Vote>> votes =
        new LinkedHashMap<>();
    votes.put(voter, Map.of(new Governance.GovActionId(filled(32, 42), 0), Governance.Vote.YES));
    Governance.ProposalProcedure proposal =
        new Governance.ProposalProcedure(
            0,
            rewardAccount(filled(28, 44)),
            new Governance.GovAction.ParameterChange(
                Optional.empty(),
                new CborWriter().writeMapHeader(0).toByteArray(),
                Optional.of(scripts.get(WitnessSet.Redeemer.Tag.PROPOSE).scriptHash())));
    Governance.TxGovernance governance = new Governance.TxGovernance(List.of(proposal), votes);
    Transaction tx =
        transaction(
            List.of(spent),
            List.of(),
            Transaction.Collateral.NONE,
            new MultiAsset(mint),
            certs,
            withdrawals,
            governance,
            List.of(output(10)));
    List<WitnessSet.PlutusScript> plutus = List.copyOf(scripts.values());
    List<WitnessSet.Redeemer> redeemers =
        CONWAY_PURPOSES.stream().map(tag -> redeemer(tag, 0)).toList();
    WitnessSet ws =
        new WitnessSet(List.of(), List.of(), List.of(), List.of(), plutus, List.of(), redeemers);
    return new AllPurposes(tx, ws, utxo);
  }
}
