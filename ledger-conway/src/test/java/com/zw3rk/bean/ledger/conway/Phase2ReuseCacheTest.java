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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.plutus.uplc.CostModel;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The fail-closed mempool Phase-2 reuse cache ({@link Phase2ReuseCache}) and its block-side
 * adoption ({@link LedgerValidator#adoptMempoolPhase2}): a verified verdict is reused only when
 * the transaction body, witness set, resolved inputs, parameters, major, horizon, plan
 * enforcement, text measure, guards and generation all match; anything else misses and falls back
 * to full evaluation with the identical verdict.
 */
final class Phase2ReuseCacheTest {

  private static final int MAJOR = 11;
  private static final long SLOT = 100L;

  private static final Transaction.Input SPENT = new Transaction.Input(filled(32, 0xAA), 0);
  private static final Transaction.Input REFERENCE = new Transaction.Input(filled(32, 0xCC), 1);
  private static final Transaction.Input COLLATERAL = new Transaction.Input(filled(32, 0xBB), 0);

  private static final byte[] WITNESS_BYTES = {(byte) 0xa0};
  private static final byte[] BODY_BYTES = new byte[10];

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static WitnessSet.PlutusScript alwaysSucceeds() {
    byte[] flat =
        UplcFlatEncoder.encode(
            UplcParser.toDeBruijn(
                UplcParser.parse("(program 1.1.0 (lam ctx (con unit ())))")));
    return new WitnessSet.PlutusScript(
        WitnessSet.PlutusScript.Language.V3,
        new CborWriter().writeBytes(flat).toByteArray());
  }

  private static ProtocolParams pparams() {
    Map<Integer, long[]> models = new HashMap<>();
    models.put(
        CostModels.PLUTUS_V1,
        CostModelFromFlat.flatten(
            PlutusLanguage.PLUTUS_V1, CostModelFromFlat.CostModelTemplate.VARIANT_D));
    models.put(
        CostModels.PLUTUS_V2,
        CostModelFromFlat.flatten(
            PlutusLanguage.PLUTUS_V2, CostModelFromFlat.CostModelTemplate.VARIANT_D));
    models.put(
        CostModels.PLUTUS_V3,
        CostModelFromFlat.flatten(
            PlutusLanguage.PLUTUS_V3, CostModelFromFlat.CostModelTemplate.VARIANT_E));
    return new ProtocolParams(
        0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0, 0, new CostModels(models));
  }

  /** A passing V3 spend with reference and collateral inputs, mirroring production shape. */
  private record Fixture(
      Transaction tx,
      WitnessSet witnesses,
      Map<Transaction.Input, UtxoEntry> inputs,
      ProtocolParams pparams) {}

  private static Fixture fixture(WitnessSet.PlutusScript script) {
    byte[] changeAddress = filled(29, (byte) 0xCC);
    changeAddress[0] = 0x61;
    Transaction tx =
        new Transaction(
            filled(32, 0x04),
            List.of(SPENT),
            List.of(new Transaction.Output(changeAddress, Transaction.Value.ada(1_900_000))),
            100_000,
            0,
            0,
            Certificates.NONE,
            new Transaction.Collateral(List.of(COLLATERAL), null, 0),
            List.of(),
            Transaction.ValidityInterval.ALWAYS,
            MultiAsset.EMPTY,
            List.of(REFERENCE),
            -1,
            -1,
            List.of(),
            List.of(),
            List.of(),
            false);
    WitnessSet witnesses =
        new WitnessSet(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(script),
            List.of(),
            List.of(
                new WitnessSet.Redeemer(
                    WitnessSet.Redeemer.Tag.SPEND,
                    0,
                    null,
                    new byte[] {(byte) 0xd8, 0x79, (byte) 0x80},
                    10_000_000,
                    10_000_000)));
    Map<Transaction.Input, UtxoEntry> inputs = new HashMap<>();
    inputs.put(
        SPENT,
        new UtxoEntry(
            2_000_000,
            Credential.scriptHash(script.scriptHash()),
            null,
            MultiAsset.EMPTY,
            null,
            null,
            new Transaction.Output.OutputDatum(null, new byte[] {(byte) 0x80}),
            0));
    inputs.put(
        REFERENCE,
        new UtxoEntry(1, Credential.keyHash(new byte[28]), MultiAsset.EMPTY));
    inputs.put(COLLATERAL, UtxoEntry.ofCoin(10));
    return new Fixture(tx, witnesses, inputs, pparams());
  }

  private static LedgerValidator validator(
      Map<Transaction.Input, UtxoEntry> inputs, ProtocolParams pparams, boolean planEnforce) {
    LedgerValidator v = new LedgerValidator(new HashMap<>(inputs), pparams, -1, null, null);
    v.setProtocolMajor(MAJOR);
    v.setScriptPlanEnforce(planEnforce);
    return v;
  }

  private static Phase2Validator.Result evaluate(Fixture f, boolean planEnforce) {
    LedgerValidator v = validator(f.inputs, f.pparams, planEnforce);
    LedgerValidator.PrevalidatedPhase2 token =
        v.prevalidatePhase2(f.tx, f.witnesses, OptionalLong.of(SLOT));
    assertNotNull(token, "fixture must evaluate cleanly");
    assertTrue(token.result().valid(), "fixture verdict must pass");
    return token.result();
  }

  private static Phase2ReuseCache.Snapshot snapshot(
      Fixture f, SlotTime clock, int major, boolean planEnforce,
      CostModel.TextMeasureMode mode, Set<Credential> guards) {
    return Phase2ReuseCache.snapshotFor(
        f.tx,
        f.witnesses,
        WITNESS_BYTES,
        true,
        f.inputs,
        f.pparams,
        major,
        clock,
        planEnforce,
        mode,
        guards,
        LeiosPrototype.active(),
        false,
        false);
  }

  @Test
  void hitOnIdenticalEnvironment() {
    Fixture f = fixture(alwaysSucceeds());
    Phase2Validator.Result result = evaluate(f, true);
    Phase2ReuseCache cache = new Phase2ReuseCache();
    Phase2ReuseCache.Snapshot published =
        snapshot(f, null, MAJOR, true, CostModel.TextMeasureMode.ENFORCE, Set.of());
    assertNotNull(published);
    cache.publish(published, result);
    assertEquals(1, cache.size());
    assertEquals(1, cache.publishCount());
    // The block path runs the COUNT measure; at major 11 the modes are identical, so it hits.
    Phase2ReuseCache.Snapshot query =
        snapshot(f, null, MAJOR, true, CostModel.TextMeasureMode.COUNT, Set.of());
    Phase2Validator.Result hit = cache.lookup(query);
    assertNotNull(hit, "identical environment must hit");
    assertEquals(result.valid(), hit.valid());
    assertEquals(result.planValid(), hit.planValid());
    assertEquals(result.errors(), hit.errors());
    assertEquals(result.budgetUsed(), hit.budgetUsed());
    assertEquals(1, cache.hitCount());
    assertEquals(0, cache.missCount());
  }

  @Test
  void missWhenWitnessBytesDiffer() {
    Fixture f = fixture(alwaysSucceeds());
    Phase2ReuseCache cache = new Phase2ReuseCache();
    cache.publish(
        snapshot(f, null, MAJOR, true, CostModel.TextMeasureMode.ENFORCE, Set.of()),
        evaluate(f, true));
    Phase2ReuseCache.Snapshot query =
        Phase2ReuseCache.snapshotFor(
            f.tx,
            f.witnesses,
            new byte[] {(byte) 0xa1},
            true,
            f.inputs,
            f.pparams,
            MAJOR,
            null,
            true,
            CostModel.TextMeasureMode.ENFORCE,
            Set.of(),
            LeiosPrototype.active(),
            false,
            false);
    assertNull(cache.lookup(query), "different witness bytes must miss");
  }

  @Test
  void missWhenSpendingInputCoinDiffers() {
    Fixture f = fixture(alwaysSucceeds());
    Phase2Validator.Result result = evaluate(f, true);
    Phase2ReuseCache cache = new Phase2ReuseCache();
    cache.publish(
        snapshot(f, null, MAJOR, true, CostModel.TextMeasureMode.ENFORCE, Set.of()), result);
    Map<Transaction.Input, UtxoEntry> tampered = new HashMap<>(f.inputs);
    UtxoEntry before = tampered.get(SPENT);
    tampered.put(
        SPENT,
        new UtxoEntry(
            before.coin() + 1,
            before.paymentCredential(),
            null,
            MultiAsset.EMPTY,
            null,
            null,
            new Transaction.Output.OutputDatum(null, new byte[] {(byte) 0x80}),
            0));
    Phase2ReuseCache.Snapshot query =
        Phase2ReuseCache.snapshotFor(
            f.tx,
            f.witnesses,
            WITNESS_BYTES,
            true,
            tampered,
            f.pparams,
            MAJOR,
            null,
            true,
            CostModel.TextMeasureMode.ENFORCE,
            Set.of(),
            LeiosPrototype.active(),
            false,
            false);
    assertNull(cache.lookup(query), "changed input coin must miss");
  }

  @Test
  void missWhenReferenceInputDiffers() {
    Fixture f = fixture(alwaysSucceeds());
    Phase2Validator.Result result = evaluate(f, true);
    Phase2ReuseCache cache = new Phase2ReuseCache();
    cache.publish(
        snapshot(f, null, MAJOR, true, CostModel.TextMeasureMode.ENFORCE, Set.of()), result);
    Map<Transaction.Input, UtxoEntry> tampered = new HashMap<>(f.inputs);
    tampered.put(REFERENCE, UtxoEntry.ofCoin(999));
    Phase2ReuseCache.Snapshot query =
        Phase2ReuseCache.snapshotFor(
            f.tx,
            f.witnesses,
            WITNESS_BYTES,
            true,
            tampered,
            f.pparams,
            MAJOR,
            null,
            true,
            CostModel.TextMeasureMode.ENFORCE,
            Set.of(),
            LeiosPrototype.active(),
            false,
            false);
    assertNull(cache.lookup(query), "changed reference input must miss");
  }

  @Test
  void missWhenInputMissing() {
    Fixture f = fixture(alwaysSucceeds());
    Map<Transaction.Input, UtxoEntry> partial = new HashMap<>(f.inputs);
    partial.remove(SPENT);
    assertNull(
        Phase2ReuseCache.snapshotFor(
            f.tx,
            f.witnesses,
            WITNESS_BYTES,
            true,
            partial,
            f.pparams,
            MAJOR,
            null,
            true,
            CostModel.TextMeasureMode.ENFORCE,
            Set.of(),
            LeiosPrototype.active(),
            false,
            false),
        "unresolvable input builds no snapshot");
  }

  @Test
  void missWhenBodyDiffers() {
    Fixture f = fixture(alwaysSucceeds());
    Phase2Validator.Result result = evaluate(f, true);
    Phase2ReuseCache cache = new Phase2ReuseCache();
    cache.publish(
        snapshot(f, null, MAJOR, true, CostModel.TextMeasureMode.ENFORCE, Set.of()), result);
    Transaction other =
        new Transaction(
            filled(32, 0x05),
            f.tx.inputs(),
            f.tx.outputs(),
            f.tx.fee(),
            0,
            0,
            Certificates.NONE);
    Phase2ReuseCache.Snapshot query =
        Phase2ReuseCache.snapshotFor(
            other,
            f.witnesses,
            WITNESS_BYTES,
            true,
            f.inputs,
            f.pparams,
            MAJOR,
            null,
            true,
            CostModel.TextMeasureMode.ENFORCE,
            Set.of(),
            LeiosPrototype.active(),
            false,
            false);
    // The body (txId) changed while the inputs still resolve: the snapshot builds, but the
    // verdict is different, so the lookup must miss.
    assertNotNull(query);
    assertNull(cache.lookup(query), "different body must miss");
  }

  @Test
  void missWhenPparamsOrMajorDiffers() {
    Fixture f = fixture(alwaysSucceeds());
    Phase2Validator.Result result = evaluate(f, true);
    Phase2ReuseCache cache = new Phase2ReuseCache();
    cache.publish(
        snapshot(f, null, MAJOR, true, CostModel.TextMeasureMode.ENFORCE, Set.of()), result);
    ProtocolParams other =
        new ProtocolParams(
            1, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0, 0, f.pparams.costModels());
    Phase2ReuseCache.Snapshot paramsQuery =
        Phase2ReuseCache.snapshotFor(
            f.tx,
            f.witnesses,
            WITNESS_BYTES,
            true,
            f.inputs,
            other,
            MAJOR,
            null,
            true,
            CostModel.TextMeasureMode.ENFORCE,
            Set.of(),
            LeiosPrototype.active(),
            false,
            false);
    assertNotNull(paramsQuery);
    assertNull(cache.lookup(paramsQuery), "changed parameters must miss");
    assertNull(
        cache.lookup(snapshot(f, null, MAJOR - 1, true, CostModel.TextMeasureMode.ENFORCE, Set.of())),
        "changed major must miss");
  }

  @Test
  void textModeMustMatchBelowVanRossem() {
    Fixture f = fixture(alwaysSucceeds());
    Phase2ReuseCache cache = new Phase2ReuseCache();
    Phase2Validator.Result result = evaluateAtMajor(f, 10, true);
    cache.publish(
        snapshot(f, null, 10, true, CostModel.TextMeasureMode.ENFORCE, Set.of()), result);
    assertNotNull(
        cache.lookup(snapshot(f, null, 10, true, CostModel.TextMeasureMode.ENFORCE, Set.of())),
        "same mode hits below 11");
    assertNull(
        cache.lookup(snapshot(f, null, 10, true, CostModel.TextMeasureMode.COUNT, Set.of())),
        "mode drift below 11 must miss");
  }

  private static Phase2Validator.Result evaluateAtMajor(Fixture f, int major, boolean planEnforce) {
    LedgerValidator v = new LedgerValidator(new HashMap<>(f.inputs), f.pparams, -1, null, null);
    v.setProtocolMajor(major);
    v.setScriptPlanEnforce(planEnforce);
    LedgerValidator.PrevalidatedPhase2 token =
        v.prevalidatePhase2(f.tx, f.witnesses, OptionalLong.of(SLOT));
    assertNotNull(token);
    return token.result();
  }

  @Test
  void horizonCompatibility() {
    Fixture f = fixture(alwaysSucceeds());
    Phase2Validator.Result result = evaluate(f, true);
    Phase2ReuseCache cache = new Phase2ReuseCache();
    SlotTime entry =
        SlotTime.of(1_000_000L, 0L)
            .withHorizon(
                new ForecastHorizon(
                    1_000L, OptionalLong.empty(), ForecastHorizon.Kind.UNSCHEDULED));
    cache.publish(
        snapshot(f, entry, MAJOR, true, CostModel.TextMeasureMode.ENFORCE, Set.of()),
        result);
    // Same horizon, looser horizon, and no horizon all reuse the passing verdict.
    assertNotNull(cache.lookup(
        snapshot(f, entry, MAJOR, true, CostModel.TextMeasureMode.ENFORCE, Set.of())));
    assertNotNull(cache.lookup(snapshot(
        f,
        SlotTime.of(1_000_000L, 0L).withHorizon(
            new ForecastHorizon(1_001L, OptionalLong.empty(), ForecastHorizon.Kind.UNSCHEDULED)),
        MAJOR, true, CostModel.TextMeasureMode.ENFORCE, Set.of())));
    assertNotNull(cache.lookup(
        snapshot(f, SlotTime.of(1_000_000L, 0L), MAJOR, true,
            CostModel.TextMeasureMode.ENFORCE, Set.of())));
    // A tighter query horizon misses: a bound the entry satisfied could fail the query.
    assertNull(cache.lookup(snapshot(
        f,
        SlotTime.of(1_000_000L, 0L).withHorizon(
            new ForecastHorizon(999L, OptionalLong.empty(), ForecastHorizon.Kind.UNSCHEDULED)),
        MAJOR, true, CostModel.TextMeasureMode.ENFORCE, Set.of())));
    // The horizon kind is not part of the check (only the end slot bounds the translation).
    assertNotNull(cache.lookup(snapshot(
        f,
        SlotTime.of(1_000_000L, 0L).withHorizon(
            new ForecastHorizon(
                1_000L, OptionalLong.empty(), ForecastHorizon.Kind.SCHEDULED_NEXT_ERA)),
        MAJOR, true, CostModel.TextMeasureMode.ENFORCE, Set.of())));
  }

  @Test
  void nullEntryClockMissesAgainstHorizonQuery() {
    Fixture f = fixture(alwaysSucceeds());
    Phase2Validator.Result result = evaluate(f, true);
    Phase2ReuseCache cache = new Phase2ReuseCache();
    cache.publish(
        snapshot(f, null, MAJOR, true, CostModel.TextMeasureMode.ENFORCE, Set.of()), result);
    // The entry ran with no horizon (nothing checked); the query would check bounds the entry
    // never satisfied, so it must evaluate from scratch.
    assertNull(
        cache.lookup(
            snapshot(
                f,
                SlotTime.of(1_000_000L, 0L).withHorizon(new ForecastHorizon(
                    500L, OptionalLong.empty(), ForecastHorizon.Kind.UNSCHEDULED)),
                MAJOR, true, CostModel.TextMeasureMode.ENFORCE, Set.of())));
    // No horizon on either side still hits.
    assertNotNull(
        cache.lookup(snapshot(f, null, MAJOR, true, CostModel.TextMeasureMode.ENFORCE, Set.of())));
  }

  @Test
  void clockBaseMismatchMisses() {
    Fixture f = fixture(alwaysSucceeds());
    Phase2Validator.Result result = evaluate(f, true);
    Phase2ReuseCache cache = new Phase2ReuseCache();
    SlotTime entry = SlotTime.of(1_000_000L, 0L);
    cache.publish(
        snapshot(f, entry, MAJOR, true, CostModel.TextMeasureMode.ENFORCE, Set.of()),
        result);
    assertNull(
        cache.lookup(
            snapshot(
                f, SlotTime.of(2_000_000L, 0L), MAJOR, true,
                CostModel.TextMeasureMode.ENFORCE, Set.of())),
        "different slot mapping must miss");
  }

  @Test
  void planEnforceGuardsAndValidityGate() {
    Fixture f = fixture(alwaysSucceeds());
    Phase2Validator.Result result = evaluate(f, true);
    Phase2ReuseCache cache = new Phase2ReuseCache();
    cache.publish(
        snapshot(f, null, MAJOR, true, CostModel.TextMeasureMode.ENFORCE, Set.of()),
        result);
    assertNull(
        cache.lookup(
            snapshot(f, null, MAJOR, false, CostModel.TextMeasureMode.ENFORCE, Set.of())),
        "plan-enforcement drift must miss");
    assertNull(
        cache.lookup(
            snapshot(
                f, null, MAJOR, true, CostModel.TextMeasureMode.ENFORCE,
                Set.of(Credential.keyHash(new byte[28])))),
        "guard drift must miss");
    assertNull(
        Phase2ReuseCache.snapshotFor(
            f.tx,
            f.witnesses,
            WITNESS_BYTES,
            false,
            f.inputs,
            f.pparams,
            MAJOR,
            null,
            true,
            CostModel.TextMeasureMode.ENFORCE,
            Set.of(),
            LeiosPrototype.active(),
            false,
            false),
        "is_valid == false never snapshots");
    assertNull(
        Phase2ReuseCache.snapshotFor(
            f.tx,
            f.witnesses,
            WITNESS_BYTES,
            true,
            f.inputs,
            f.pparams,
            MAJOR,
            null,
            true,
            CostModel.TextMeasureMode.ENFORCE,
            Set.of(),
            LeiosPrototype.active(),
            true,
            false),
        "seam-claimed never snapshots");
    assertNull(
        Phase2ReuseCache.snapshotFor(
            f.tx,
            f.witnesses,
            WITNESS_BYTES,
            true,
            f.inputs,
            f.pparams,
            MAJOR,
            null,
            true,
            CostModel.TextMeasureMode.ENFORCE,
            Set.of(),
            LeiosPrototype.active(),
            false,
            true),
        "hierarchies never snapshot");
  }

  @Test
  void failingVerdictsAreNeverPublished() {
    Fixture f = fixture(alwaysSucceeds());
    Phase2ReuseCache cache = new Phase2ReuseCache();
    Phase2ReuseCache.Snapshot snap =
        snapshot(f, null, MAJOR, true, CostModel.TextMeasureMode.ENFORCE, Set.of());
    Phase2Validator.Result failing =
        new Phase2Validator.Result(false, true, List.of("boom"),
            evaluate(f, true).budgetUsed(), new java.util.BitSet(), 0);
    cache.publish(snap, failing);
    assertEquals(0, cache.size());
    assertEquals(0, cache.publishCount());
    assertNull(cache.lookup(snap));
  }

  @Test
  void entriesAreBoundedAndClearable() {
    Fixture f = fixture(alwaysSucceeds());
    Phase2Validator.Result result = evaluate(f, true);
    Phase2ReuseCache cache = new Phase2ReuseCache();
    for (int i = 0; i < Phase2ReuseCache.MAX_ENTRIES + 64; i++) {
      byte[] txId = filled(32, i & 0xFF);
      txId[0] = (byte) i;
      txId[1] = (byte) (i >> 8);
      Transaction varied =
          new Transaction(txId, f.tx.inputs(), f.tx.outputs(), f.tx.fee(), 0, 0, Certificates.NONE);
      Phase2ReuseCache.Snapshot snap =
          Phase2ReuseCache.snapshotFor(
              varied,
              f.witnesses,
              WITNESS_BYTES,
              true,
              f.inputs,
              f.pparams,
              MAJOR,
              null,
              true,
              CostModel.TextMeasureMode.ENFORCE,
              Set.of(),
              LeiosPrototype.active(),
              false,
              false);
      // All variants spend the same inputs, so only the first MAX_ENTRIES survive; every
      // snapshot still builds (the entries resolve — the txId is not an input here).
      if (snap != null) {
        cache.publish(snap, result);
      }
    }
    assertTrue(cache.size() <= Phase2ReuseCache.MAX_ENTRIES, "LRU bound holds");
    cache.clear();
    assertEquals(0, cache.size());
  }

  @Test
  void separatelyDecodedButIdenticalEntriesHit() {
    Fixture f = fixture(alwaysSucceeds());
    Phase2Validator.Result result = evaluate(f, true);
    Phase2ReuseCache cache = new Phase2ReuseCache();
    cache.publish(
        snapshot(f, null, MAJOR, true, CostModel.TextMeasureMode.ENFORCE, Set.of()), result);
    // Rebuild every entry as a distinct object with identical bytes: the cache compares by
    // content, never by object identity.
    Map<Transaction.Input, UtxoEntry> rebuilt = new HashMap<>();
    for (Map.Entry<Transaction.Input, UtxoEntry> e : f.inputs.entrySet()) {
      UtxoEntry before = e.getValue();
      rebuilt.put(
          new Transaction.Input(e.getKey().txId().clone(), e.getKey().index()),
          new UtxoEntry(
              before.coin(),
              before.paymentCredential() == null
                  ? null
                  : new Credential(
                      before.paymentCredential().isScript(),
                      before.paymentCredential().hash().clone()),
              before.stakingCredential() == null
                  ? null
                  : new Credential(
                      before.stakingCredential().isScript(),
                      before.stakingCredential().hash().clone()),
              before.assets(),
              before.referenceScript() == null
                  ? null
                  : new WitnessSet.PlutusScript(
                      before.referenceScript().language(),
                      before.referenceScript().cbor().clone()),
              before.referenceNativeScript(),
              before.referenceScriptHash() == null ? null : before.referenceScriptHash().clone(),
              before.datum() == null
                  ? null
                  : new Transaction.Output.OutputDatum(
                      before.datum().hash() == null ? null : before.datum().hash().clone(),
                      before.datum().inline() == null ? null : before.datum().inline().clone()),
              before.refScriptSize(),
              before.paymentAddress()));
    }
    Phase2ReuseCache.Snapshot query =
        Phase2ReuseCache.snapshotFor(
            f.tx,
            f.witnesses,
            WITNESS_BYTES,
            true,
            rebuilt,
            f.pparams,
            MAJOR,
            null,
            true,
            CostModel.TextMeasureMode.ENFORCE,
            Set.of(),
            LeiosPrototype.active(),
            false,
            false);
    assertNotNull(query);
    assertNotNull(cache.lookup(query), "byte-identical entries must hit across instances");
  }

  @Test
  void adoptReusesWithoutReevaluation() {
    Fixture f = fixture(alwaysSucceeds());
    Phase2Validator.Result result = evaluate(f, true);
    Phase2ReuseCache cache = new Phase2ReuseCache();
    Phase2ReuseCache.Snapshot published =
        snapshot(f, null, MAJOR, true, CostModel.TextMeasureMode.COUNT, Set.of());
    cache.publish(published, result);
    ConwayBlockBody.BlockTransaction bt =
        new ConwayBlockBody.BlockTransaction(f.tx, BODY_BYTES, f.witnesses, WITNESS_BYTES, null, true);
    LedgerValidator v = validator(f.inputs, f.pparams, true);
    long evalsBefore = v.phase2EvaluationCount();
    long reusesBefore = v.phase2ReuseCount();
    LedgerValidator.PrevalidatedPhase2 token =
        v.adoptMempoolPhase2(cache, bt, OptionalLong.of(SLOT));
    assertNotNull(token, "adopt must succeed on identical environment");
    assertEquals(result.valid(), token.result().valid());
    v.applyBlockTransaction(bt, SLOT, token);
    assertEquals(evalsBefore, v.phase2EvaluationCount(), "adopted token must not re-evaluate");
    assertEquals(reusesBefore + 1, v.phase2ReuseCount());
  }

  @Test
  void adoptMatchesFreshEvaluationVerdict() {
    Fixture f = fixture(alwaysSucceeds());
    ConwayBlockBody.BlockTransaction bt =
        new ConwayBlockBody.BlockTransaction(f.tx, BODY_BYTES, f.witnesses, WITNESS_BYTES, null, true);
    // Fresh path, no cache.
    LedgerValidator fresh = validator(f.inputs, f.pparams, true);
    LedgerValidator.PrevalidatedPhase2 freshToken =
        fresh.prevalidatePhase2(f.tx, f.witnesses, OptionalLong.of(SLOT));
    assertNotNull(freshToken);
    fresh.applyBlockTransaction(bt, SLOT, freshToken);
    assertEquals(1, fresh.phase2EvaluationCount());
    // Adopted path: identical verdict, zero evaluations.
    Phase2ReuseCache cache = new Phase2ReuseCache();
    cache.publish(
        snapshot(f, null, MAJOR, true, CostModel.TextMeasureMode.COUNT, Set.of()),
        freshToken.result());
    LedgerValidator reused = validator(f.inputs, f.pparams, true);
    LedgerValidator.PrevalidatedPhase2 adopted =
        reused.adoptMempoolPhase2(cache, bt, OptionalLong.of(SLOT));
    assertNotNull(adopted);
    reused.applyBlockTransaction(bt, SLOT, adopted);
    assertEquals(0, reused.phase2EvaluationCount());
    assertEquals(freshToken.result().valid(), adopted.result().valid());
    assertEquals(freshToken.result().errors(), adopted.result().errors());
  }

  @Test
  void adoptMissesFailClosed() {
    Fixture f = fixture(alwaysSucceeds());
    Phase2Validator.Result result = evaluate(f, true);
    Phase2ReuseCache cache = new Phase2ReuseCache();
    cache.publish(
        snapshot(f, null, MAJOR, true, CostModel.TextMeasureMode.ENFORCE, Set.of()), result);
    LedgerValidator v = validator(f.inputs, f.pparams, true);
    ConwayBlockBody.BlockTransaction bt =
        new ConwayBlockBody.BlockTransaction(f.tx, BODY_BYTES, f.witnesses, WITNESS_BYTES, null, true);
    Map<Transaction.Input, UtxoEntry> tampered = new HashMap<>(f.inputs);
    tampered.put(REFERENCE, new UtxoEntry(2, Credential.keyHash(new byte[28]), MultiAsset.EMPTY));
    LedgerValidator tamperedV = validator(tampered, f.pparams, true);
    assertNull(
        tamperedV.adoptMempoolPhase2(cache, bt, OptionalLong.of(SLOT)),
        "changed reference input must not adopt");
    // The fallback still validates cleanly from scratch with the same verdict.
    tamperedV.applyBlockTransaction(bt, SLOT, null);
    assertEquals(1, tamperedV.phase2EvaluationCount());
    ConwayBlockBody.BlockTransaction invalidBt =
        new ConwayBlockBody.BlockTransaction(
            f.tx, BODY_BYTES, f.witnesses, WITNESS_BYTES, null, false);
    assertNull(
        v.adoptMempoolPhase2(cache, invalidBt, OptionalLong.of(SLOT)),
        "is_valid == false must never adopt");
  }

  @Test
  void mempoolAdmissionPublishesAndBlockAdoptionReuses() {
    WitnessSet.PlutusScript script = alwaysSucceeds();
    byte[] seed = filled(32, 0x42);
    byte[] vkey = Ed25519.derivePublicKey(seed);
    byte[] txCbor = signedPlutusSpend(script, seed, vkey, MAJOR, pparams());
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        new Transaction.Input(filled(32, 0xAA), 0),
        new UtxoEntry(2_000_000, Credential.scriptHash(script.scriptHash()), MultiAsset.EMPTY));
    utxo.put(
        new Transaction.Input(filled(32, 0xBB), 0),
        new UtxoEntry(5_000_000, Credential.keyHash(Blake2b.hash224(vkey)), MultiAsset.EMPTY));
    Mempool mempool = new Mempool(utxo, pparams(), 1, 1 << 20);
    assertTrue(mempool.isFullValidationEnabled());
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(txCbor), "plutus spend must admit");
    assertEquals(1, mempool.phase2ReuseCache().size(), "admission must publish one verdict");
    assertTrue(mempool.phase2ReuseCache().publishCount() >= 1);

    // The same transaction arriving in a peer block reuses the verdict without re-evaluation.
    Mempool.Tx decoded = Mempool.Tx.decode(txCbor, MAJOR);
    ConwayBlockBody.BlockTransaction bt =
        new ConwayBlockBody.BlockTransaction(
            decoded.transaction(),
            decoded.rawBody(),
            decoded.witnessSet(),
            decoded.rawWitnessSet(),
            null,
            true);
    LedgerValidator blockValidator =
        new LedgerValidator(new HashMap<>(utxo), pparams(), -1, null, null);
    blockValidator.setProtocolMajor(MAJOR);
    blockValidator.setScriptPlanEnforce(true);
    LedgerValidator.PrevalidatedPhase2 adopted =
        blockValidator.adoptMempoolPhase2(
            mempool.phase2ReuseCache(), bt, OptionalLong.of(SLOT));
    assertNotNull(adopted, "peer block adoption must reuse the mempool verdict");
    blockValidator.applyBlockTransaction(bt, SLOT, adopted);
    assertEquals(0, blockValidator.phase2EvaluationCount(), "UPLC must not re-run on a hit");
    assertEquals(1, blockValidator.phase2ReuseCount());
    assertEquals(1, mempool.phase2ReuseCache().hitCount());
  }

  private static final long EX_UNITS = 10_000_000L;
  private static final byte[] UNIT_DATA = {(byte) 0xd8, 0x79, (byte) 0x80};

  private static byte[] signedPlutusSpend(
      WitnessSet.PlutusScript script,
      byte[] seed,
      byte[] vkey,
      int major,
      ProtocolParams params) {
    Transaction.Input spent = new Transaction.Input(filled(32, 0xAA), 0);
    Transaction.Input collateral = new Transaction.Input(filled(32, 0xBB), 0);
    byte[] rawWitnessForHash =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(5)
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeEncoded(UNIT_DATA)
            .writeArrayHeader(2)
            .writeUInt(EX_UNITS)
            .writeUInt(EX_UNITS)
            .writeUInt(7)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeBytes(script.cbor())
            .toByteArray();
    byte[] sdh =
        ScriptIntegrity.scriptDataHash(
                rawWitnessForHash,
                Set.of(WitnessSet.PlutusScript.Language.V3),
                params.costModels(),
                major)
            .orElseThrow();
    byte[] outAddr = new byte[57];
    outAddr[0] = 0x01;
    Arrays.fill(outAddr, 1, 57, (byte) 0xCC);
    byte[] bodyBytes =
        new CborWriter()
            .writeMapHeader(5)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(spent.txId())
            .writeUInt(spent.index())
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(outAddr)
            .writeUInt(1)
            .writeUInt(1_900_000L)
            .writeUInt(2)
            .writeUInt(100_000L)
            .writeUInt(11)
            .writeBytes(sdh)
            .writeUInt(13)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(collateral.txId())
            .writeUInt(collateral.index())
            .toByteArray();
    byte[] txId = Blake2b.hash256(bodyBytes);
    byte[] sig = Ed25519.sign(seed, txId);
    byte[] witnessBytes =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(vkey)
            .writeBytes(sig)
            .writeUInt(5)
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeEncoded(UNIT_DATA)
            .writeArrayHeader(2)
            .writeUInt(EX_UNITS)
            .writeUInt(EX_UNITS)
            .writeUInt(7)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeBytes(script.cbor())
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(bodyBytes)
        .writeEncoded(witnessBytes)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }
}
