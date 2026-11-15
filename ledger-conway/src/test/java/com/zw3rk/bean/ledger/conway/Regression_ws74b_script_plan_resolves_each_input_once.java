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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.AbstractMap;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * <b>WS74-B: a {@link ScriptPurposePlan} resolves each UTxO entry it reads once per build.</b>
 *
 * <p>Why: L-DISJ-ENABLE (WS65) builds the plan for every admitted transaction. Measured with the
 * {@link AdmissionCostProbe} on the I6 at-cap scenario, the whole admission-cost increase was the
 * plan phase: 3 base lookups for a one-input candidate (17 against the budget test's 16; 14 with
 * the plan off). The plan's passes — supplied scripts, reference-script hashes, script needs,
 * spending datums, supplemental datums — each re-read the same read set from the live view.
 *
 * <p>Soundness: the plan reads only the transaction's read set ({@link Transaction#readInputs()}),
 * and it read all of it before as well; resolving that set once from the same view, with no
 * mutation in between, gives every pass exactly the entries it saw before — overlay semantics
 * included (a mempool-chained output is visible, a base entry a held transaction spent is not).
 */
final class Regression_ws74b_script_plan_resolves_each_input_once {

  private static final byte[] INLINE_DATUM = {(byte) 0xd8, 0x79, (byte) 0x80};
  private static final long COIN = 2_000_000L;
  private static final byte[] NO_WITS = new CborWriter().writeMapHeader(0).toByteArray();

  /** Native script {@code [1, []]}: all-of-nothing, always satisfied. */
  private static final byte[] NATIVE_RAW =
      new CborWriter().writeArrayHeader(2).writeUInt(1).writeArrayHeader(0).toByteArray();

  @AfterEach
  void stopAnyMeasurement() {
    AdmissionCostProbe.stop();
  }

  // ---- (-) the cost: one read per distinct read input ----------------------------------------

  @Test
  @DisplayName("(-) a plan build reads each spending and reference input exactly once")
  void aPlanBuildReadsEachReadInputOnce() {
    WitnessSet.PlutusScript script = plutus(5);
    Transaction.Input spent = input(1);
    Transaction.Input ref = input(2);
    Map<Transaction.Input, UtxoEntry> entries = new HashMap<>();
    entries.put(spent, scriptLocked(script));
    entries.put(ref, new UtxoEntry(10, null, MultiAsset.EMPTY, script));
    Map<Transaction.Input, Integer> reads = new HashMap<>();

    ScriptPurposePlan.Plan plan =
        ScriptPurposePlan.build(
            tx(List.of(spent), List.of(ref)), spendRedeemer(), counting(entries, reads), 11);

    assertEquals(1, reads.get(spent), "the spending input is resolved once: " + reads);
    assertEquals(1, reads.get(ref), "the reference input is resolved once: " + reads);
    assertReferenceSpend(plan, script);
  }

  @Test
  @DisplayName("(-) at admission the plan phase resolves a one-input candidate with one lookup")
  void atAdmissionThePlanPhaseCostsOneLookupPerInput() {
    Mempool mempool = new Mempool(baseOf(1), null, -1, 1 << 22);
    AdmissionCostProbe.start();
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(stx(baseInput(0), NO_CRED), false));
    Map<AdmissionCostProbe.Phase, Long> split = AdmissionCostProbe.stop();

    assertEquals(
        1L,
        split.getOrDefault(AdmissionCostProbe.Phase.SCRIPT_PLAN, 0L),
        "the plan resolves the one input once: " + split);
  }

  // ---- (+) the same entries: overlay semantics and the version-gated overlap rule ------------

  @Test
  @DisplayName("(+) the plan sees a mempool-chained output that exists only in the overlay")
  void thePlanSeesAChainedOutput() {
    WitnessSet.PlutusScript script = plutus(6);
    Transaction.Input chained = input(3);
    Transaction.Input ref = input(4);
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    base.put(ref, new UtxoEntry(10, null, MultiAsset.EMPTY, script));
    OverlayUtxoMap working = new OverlayUtxoMap(base);
    working.put(chained, scriptLocked(script)); // produced by a held transaction

    ScriptPurposePlan.Plan plan =
        ScriptPurposePlan.build(tx(List.of(chained), List.of(ref)), spendRedeemer(), working, 11);

    assertReferenceSpend(plan, script);
  }

  @Test
  @DisplayName("(-) the plan does not see a base entry that a held transaction already spent")
  void thePlanDoesNotSeeASpentBaseEntry() {
    WitnessSet.PlutusScript script = plutus(7);
    Transaction.Input spentByHeld = input(5);
    Transaction.Input ref = input(6);
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    base.put(spentByHeld, scriptLocked(script));
    base.put(ref, new UtxoEntry(10, null, MultiAsset.EMPTY, script));
    OverlayUtxoMap working = new OverlayUtxoMap(base);
    working.remove(spentByHeld); // tombstoned by a held transaction's spend

    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () ->
                ScriptPurposePlan.build(
                    tx(List.of(spentByHeld), List.of(ref)), spendRedeemer(), working, 11));
    assertTrue(
        rejected.getMessage().contains("extraneous redeemer pointer"),
        "no spending need without a visible entry, so the redeemer is extraneous: "
            + rejected.getMessage());
  }

  @Test
  @DisplayName("(-) spend/reference overlap at PV10 still rejects BabbageNonDisjointRefInputs")
  void overlapRejectsAtVersion10() {
    WitnessSet.PlutusScript script = plutus(8);
    Transaction.Input both = input(7);
    Map<Transaction.Input, UtxoEntry> utxo = Map.of(both, scriptLockedCarrying(script));

    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () ->
                ScriptPurposePlan.build(
                    tx(List.of(both), List.of(both)), spendRedeemer(), utxo, 10));
    assertTrue(rejected.getMessage().contains("input sets overlap"), rejected.getMessage());
    assertInstanceOf(
        ConwayApplyTxErr.BabbageNonDisjointRefInputs.class,
        rejected.structuredError().orElseThrow());
  }

  @Test
  @DisplayName("(+) spend/reference overlap at PV11 builds, resolving the shared input once")
  void overlapBuildsAtVersion11ResolvingTheSharedInputOnce() {
    WitnessSet.PlutusScript script = plutus(9);
    Transaction.Input both = input(8);
    Map<Transaction.Input, Integer> reads = new HashMap<>();
    Map<Transaction.Input, UtxoEntry> utxo =
        counting(Map.of(both, scriptLockedCarrying(script)), reads);

    ScriptPurposePlan.Plan plan =
        ScriptPurposePlan.build(tx(List.of(both), List.of(both)), spendRedeemer(), utxo, 11);

    assertReferenceSpend(plan, script);
    assertEquals(1, reads.get(both), "the shared input is resolved once: " + reads);
  }

  // ---- (+)/(-) end to end at admission: a chained native-script output ------------------------

  @Test
  @DisplayName("(+) admission: a child spending a chained native-script output is accepted")
  void admissionAcceptsAChildOfAChainedScriptOutput() {
    Mempool mempool = new Mempool(baseOf(1), null, -1, 1 << 22);
    byte[] parent = stx(baseInput(0), nativeScriptAddress());
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(parent, false));

    byte[] child = stx(new Transaction.Input(txidOf(parent), 0), NO_CRED, nativeWitnesses());
    assertInstanceOf(
        Mempool.Accepted.class,
        mempool.admit(child, false),
        "the plan resolves the parent's script-locked output through the working overlay");
  }

  @Test
  @DisplayName("(-) admission: a child of a chained key-free output with a native witness rejects")
  void admissionRejectsAnUnneededWitnessOnAChainedOutput() {
    Mempool mempool = new Mempool(baseOf(1), null, -1, 1 << 22);
    byte[] parent = stx(baseInput(0), NO_CRED);
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(parent, false));

    byte[] child = stx(new Transaction.Input(txidOf(parent), 0), NO_CRED, nativeWitnesses());
    Mempool.Rejected rejected =
        assertInstanceOf(Mempool.Rejected.class, mempool.admit(child, false));
    assertTrue(rejected.reason().contains("extraneous script witness"), rejected.reason());
    ConwayApplyTxErr.ExtraneousScripts structured =
        assertInstanceOf(
            ConwayApplyTxErr.ExtraneousScripts.class, rejected.structured().orElseThrow());
    assertArrayEquals(NativeScript.hashOf(NATIVE_RAW), structured.scriptHashes().get(0));
    assertFalse(mempool.hasTx(txidOf(child)));
  }

  // ---- helpers ----------------------------------------------------------------------------------

  private static void assertReferenceSpend(
      ScriptPurposePlan.Plan plan, WitnessSet.PlutusScript script) {
    assertEquals(1, plan.purposes().size(), "one spending purpose: " + plan);
    ScriptPurposePlan.Purpose purpose = plan.purposes().get(0);
    assertEquals(WitnessSet.Redeemer.Tag.SPEND, purpose.tag());
    assertEquals(0, purpose.index());
    assertArrayEquals(script.scriptHash(), purpose.scriptHash());
    assertEquals(ScriptPurposePlan.ProviderSource.REFERENCE, purpose.provider().source());
    assertArrayEquals(INLINE_DATUM, purpose.spendingDatum(), "the inline datum is bound");
  }

  /** A view over {@code entries} that counts each key's reads in {@code reads}. */
  private static Map<Transaction.Input, UtxoEntry> counting(
      Map<Transaction.Input, UtxoEntry> entries, Map<Transaction.Input, Integer> reads) {
    return new AbstractMap<>() {
      @Override
      public UtxoEntry get(Object key) {
        reads.merge((Transaction.Input) key, 1, Integer::sum);
        return entries.get(key);
      }

      @Override
      public boolean containsKey(Object key) {
        return get(key) != null;
      }

      @Override
      public Set<Entry<Transaction.Input, UtxoEntry>> entrySet() {
        throw new UnsupportedOperationException("the plan must not enumerate the UTxO");
      }
    };
  }

  private static UtxoEntry scriptLocked(WitnessSet.PlutusScript script) {
    return new UtxoEntry(
        10,
        Credential.scriptHash(script.scriptHash()),
        null,
        MultiAsset.EMPTY,
        null,
        null,
        new Transaction.Output.OutputDatum(null, INLINE_DATUM),
        0);
  }

  /** Locked by {@code script}, with an inline datum, and carrying {@code script} as a reference. */
  private static UtxoEntry scriptLockedCarrying(WitnessSet.PlutusScript script) {
    return new UtxoEntry(
        10,
        Credential.scriptHash(script.scriptHash()),
        null,
        MultiAsset.EMPTY,
        script,
        script.scriptHash(),
        new Transaction.Output.OutputDatum(null, INLINE_DATUM),
        0);
  }

  private static WitnessSet.PlutusScript plutus(int value) {
    return new WitnessSet.PlutusScript(WitnessSet.PlutusScript.Language.V3, filled(3, value));
  }

  private static WitnessSet spendRedeemer() {
    return new WitnessSet(
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(
            new WitnessSet.Redeemer(WitnessSet.Redeemer.Tag.SPEND, 0, null, INLINE_DATUM, 1, 1)));
  }

  private static Transaction tx(List<Transaction.Input> inputs, List<Transaction.Input> refs) {
    return new Transaction(
        filled(32, 99),
        inputs,
        List.of(),
        0,
        0,
        0,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        refs,
        -1,
        -1,
        List.of(),
        List.of(),
        List.of(),
        false,
        Governance.TxGovernance.EMPTY);
  }

  private static Transaction.Input input(int value) {
    return new Transaction.Input(filled(32, value), 0);
  }

  private static Transaction.Input baseInput(int i) {
    byte[] id = new byte[32];
    id[0] = (byte) i;
    id[1] = (byte) (i >> 8);
    return new Transaction.Input(id, 0);
  }

  private static Map<Transaction.Input, UtxoEntry> baseOf(int n) {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    for (int i = 0; i < n; i++) {
      base.put(baseInput(i), UtxoEntry.ofCoin(COIN));
    }
    return base;
  }

  /** A no-credential output address — spendable with no witness. */
  private static final byte[] NO_CRED = com.zw3rk.bean.testkit.TestAddresses.noCredential();

  /** An enterprise testnet address locked by the always-satisfied {@link #NATIVE_RAW} script. */
  private static byte[] nativeScriptAddress() {
    byte[] address = new byte[29];
    address[0] = 0x70; // enterprise, script payment credential, testnet
    System.arraycopy(NativeScript.hashOf(NATIVE_RAW), 0, address, 1, 28);
    return address;
  }

  /** A witness set carrying only {@link #NATIVE_RAW}. */
  private static byte[] nativeWitnesses() {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeEncoded(NATIVE_RAW)
        .toByteArray();
  }

  private static byte[] stx(Transaction.Input input, byte[] address) {
    return stx(input, address, NO_WITS);
  }

  /** A standalone Conway tx spending {@code input} into one output at {@code address}, fee 0. */
  private static byte[] stx(Transaction.Input input, byte[] address, byte[] witnesses) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(input.txId())
            .writeUInt(input.index())
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(address)
            .writeUInt(1)
            .writeUInt(COIN)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(witnesses)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] txidOf(byte[] cbor) {
    return Mempool.Tx.decode(cbor).transaction().txId();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
