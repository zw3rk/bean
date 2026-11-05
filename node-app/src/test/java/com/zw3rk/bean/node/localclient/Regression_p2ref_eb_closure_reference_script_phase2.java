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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.dijkstra.DijkstraPhase2;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxAdmission;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxLevels;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.node.leios.LeiosEbValidatingGate;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.testkit.DijkstraSubTxWire;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * R-P2REF: Gate B's closure applier judges Plutus scripts supplied by a REFERENCE input. CON7-1 ran
 * Dijkstra Phase-2 over a UTxO map of the spending inputs alone, so a script whose only source is a
 * reference input's {@code script_ref} was never "provided", {@code hasPlutus} answered false and
 * phase 2 was skipped: an entry whose {@code is_valid} flag disagreed with its reference script's
 * verdict folded into the speculative handle. Upstream resolves every input key and runs {@code
 * applyTx Intervene} (ouroboros-consensus-leios {@code LeiosVoting.hs:470-547}), which refuses a
 * tag mismatch and takes a script failure under {@code is_valid = false} as collateral.
 *
 * <p>(−) cases fail on 2d43f6401 and pass after the fix; (+) cases hold on both.
 *
 * <p>The real-bytes cases use one magic-164 epoch-70 transaction (txid {@code 74364070…}): eight
 * spends locked by one PlutusV3 script that only a reference input carries, 180 reference inputs
 * and three collateral inputs. The fixture holds the closure entry, the 191 resolved outputs
 * (current-tip query; outputs are immutable by identity) and the public V3/V4 cost models. It
 * carries no key material.
 */
final class Regression_p2ref_eb_closure_reference_script_phase2 {

  private static final byte[] SEED = filled(32, 0x11);
  private static final byte[] INPUT = filled(32, 0xA1);
  private static final byte[] REFERENCE = filled(32, 0xB2);
  private static final byte[] COLLATERAL = filled(32, 0xC0);
  private static final byte[] KH = Blake2b.hash224(Ed25519.derivePublicKey(SEED));
  private static final long EB_SLOT = 42;

  private static final HexFormat HEX = HexFormat.of();

  /** {@code alwaysFailsNoDatum SPlutusV4} (as in {@code Regression_con7_1_…}). */
  private static final WitnessSet.PlutusScript FAILS =
      new WitnessSet.PlutusScript(
          WitnessSet.PlutusScript.Language.V4,
          HEX.parseHex(
              "584c0102009800aba1ab9cabd84888a64cc00920043758003223293370e90014800c880094a19900191"
                  + "000a4532601200328009805000a50024928d280375400499319801a49035054350049a931"));

  /** {@code alwaysSucceedsNoDatum SPlutusV4}. */
  private static final WitnessSet.PlutusScript SUCCEEDS =
      new WitnessSet.PlutusScript(
          WitnessSet.PlutusScript.Language.V4,
          HEX.parseHex(
              "58590102003322232993370e90014800c880094a39900191000a4532600c00328009803800a500249285"
                  + "28899319801a49035054350049a930dd54c9bac001914800c8a400645001006802400a6eb8c02400424"
                  + "4440045742ae701"));

  private static final byte[] REDEEMER = {0x00}; // I 0
  private static final long MEM = 14_000_000L;
  private static final long STEPS = 10_000_000_000L;

  // The real transaction's judging context, as the RCA replayed it (tx-rca.md §3).
  private static final String FIXTURE = "/leios/magic164-e70-refscript-tx-74364070.cbor.gz";
  private static final long REAL_SLOT = 1_515_333L;
  private static final SlotTime REAL_SLOT_TIME = SlotTime.of(1_792_281_600_000L, 0L);

  @AfterEach
  void disarm() {
    LeiosPrototype.resetForTesting();
  }

  // ---- synthetic: a guard whose script only a reference input supplies --------------------

  /** (−) The script passes but the entry claims is_valid=false: PassedUnexpectedly, refused. */
  @Test
  void referenceScriptPassingUnderFalseFlagIsRefused(@TempDir Path dir) throws Exception {
    LeiosPrototype.arm(LeiosPrototype.W42);
    try (LsmUtxoStore store = seededBase(dir, SUCCEEDS)) {
      byte[] entry = signed(guardedBody(SUCCEEDS, true), null, false);
      ValidationException refused =
          assertThrows(
              ValidationException.class,
              () -> liveApplier().apply(LedgerHandle.base(store), entry));
      assertTrue(
          refused.getMessage().contains("Phase-2") && refused.getMessage().contains("VALID"),
          "must be the phase-2 tag-mismatch refusal, got: " + refused.getMessage());
    }
  }

  /** (−) The script fails but the entry claims is_valid=true: FailedUnexpectedly, refused. */
  @Test
  void referenceScriptFailingUnderTrueFlagIsRefused(@TempDir Path dir) throws Exception {
    LeiosPrototype.arm(LeiosPrototype.W42);
    try (LsmUtxoStore store = seededBase(dir, FAILS)) {
      byte[] entry = signed(guardedBody(FAILS, true), null, true);
      ValidationException refused =
          assertThrows(
              ValidationException.class,
              () -> liveApplier().apply(LedgerHandle.base(store), entry));
      assertTrue(
          refused.getMessage().contains("Phase-2"),
          "must be the phase-2 refusal, got: " + refused.getMessage());
    }
  }

  /** (+) A passing reference script under is_valid=true folds: the input is spent. */
  @Test
  void referenceScriptPassingUnderTrueFlagFolds(@TempDir Path dir) throws Exception {
    LeiosPrototype.arm(LeiosPrototype.W42);
    try (LsmUtxoStore store = seededBase(dir, SUCCEEDS)) {
      byte[] entry = signed(guardedBody(SUCCEEDS, true), null, true);
      LedgerHandle next = liveApplier().apply(LedgerHandle.base(store), entry);
      assertTrue(next.get(INPUT, 0).isEmpty(), "the folded entry spends its input");
      assertTrue(next.get(COLLATERAL, 0).isPresent(), "a valid entry keeps its collateral");
      assertTrue(next.get(REFERENCE, 0).isPresent(), "a reference input is never spent");
    }
  }

  /**
   * (+) A failing reference script under is_valid=false is upstream's collateral case: accepted,
   * and only the collateral moves.
   */
  @Test
  void referenceScriptFailingUnderFalseFlagFoldsCollateralOnly(@TempDir Path dir) throws Exception {
    LeiosPrototype.arm(LeiosPrototype.W42);
    try (LsmUtxoStore store = seededBase(dir, FAILS)) {
      byte[] entry = signed(guardedBody(FAILS, true), null, false);
      LedgerHandle next = liveApplier().apply(LedgerHandle.base(store), entry);
      assertTrue(next.get(COLLATERAL, 0).isEmpty(), "is_valid=false consumes the collateral");
      assertTrue(next.get(INPUT, 0).isPresent(), "is_valid=false leaves the spending input");
    }
  }

  @Test
  void scriptlessTransactionWithFalseFlagIsRefused(@TempDir Path dir) throws Exception {
    LeiosPrototype.arm(LeiosPrototype.W42);
    Map<Integer, byte[]> fields = new HashMap<>();
    fields.put(0, inputSet(INPUT));
    fields.put(1, outputs());
    fields.put(2, encoded(w -> w.writeUInt(200_000)));
    fields.put(13, inputSet(COLLATERAL));
    byte[] body = map(fields);
    byte[] witnesses = map(Map.of(0, vkeyWitnesses(Blake2b.hash256(body))));
    byte[] entry =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(body)
            .writeEncoded(witnesses)
            .writeNull()
            .writeBool(false)
            .toByteArray();
    long before = LedgerHandleTxApplier.phase2RefusalCount();
    try (LsmUtxoStore store = seededBase(dir, null)) {
      assertThrows(
          ValidationException.class, () -> liveApplier().apply(LedgerHandle.base(store), entry));
    }
    assertTrue(LedgerHandleTxApplier.phase2RefusalCount() > before);
  }

  @Test
  void ledgerBearingGateRefusesReferenceScriptMismatch(@TempDir Path dir) throws Exception {
    LeiosPrototype.arm(LeiosPrototype.W42);
    byte[] entry = signed(guardedBody(SUCCEEDS, true), null, false);
    RewardAccountView accounts =
        new RewardAccountView() {
          public Accounts lookup(java.util.Collection<Credential> credentials) {
            return new Accounts(new java.util.HashSet<>(credentials), Map.of(), 1L);
          }

          public long accountsVersion() {
            return 1L;
          }
        };
    try (LsmUtxoStore store = seededBase(dir, SUCCEEDS)) {
      LedgerHandle base = LedgerHandle.base(store);
      LeiosEbValidatingGate gate =
          new LeiosEbValidatingGate(
              () -> base,
              LeiosEbValidatingGate.Mode.MONITOR,
              Regression_p2ref_eb_closure_reference_script_phase2::pparams,
              0,
              accounts,
              (credentials, pools) -> CertState.EMPTY,
              () -> GovState.EMPTY);
      assertEquals(
          EbFoldingBlockSink.Verdict.Decision.BODY_ONLY,
          gate.validate(EB_SLOT, filled(32, 0xCD), java.util.List.of(entry)).decision());
      assertTrue(base.get(COLLATERAL, 0).isPresent());
    }
  }

  @Test
  void subLevelReferenceScriptFailureIsRefused(@TempDir Path dir) throws Exception {
    LeiosPrototype.arm(LeiosPrototype.W42);
    byte[] subInput = filled(32, 0xA2);
    Map<Integer, byte[]> subFields = new HashMap<>();
    subFields.put(0, inputSet(subInput));
    subFields.put(
        1,
        encoded(
            w ->
                w.writeArrayHeader(1)
                    .writeMapHeader(2)
                    .writeUInt(0)
                    .writeBytes(address())
                    .writeUInt(1)
                    .writeUInt(2_000_000)));
    subFields.put(14, guards(false, KH, true, FAILS.scriptHash()));
    subFields.put(18, inputSet(REFERENCE));
    byte[] subBody = map(subFields);
    byte[] subWitness = map(Map.of(0, vkeyWitnesses(Blake2b.hash256(subBody)), 5, redeemers(6, 1)));
    byte[] sub = DijkstraSubTxWire.tx3(subBody, subWitness);
    Map<Integer, byte[]> topFields = new HashMap<>();
    topFields.put(0, inputSet(INPUT));
    topFields.put(1, outputs());
    topFields.put(2, encoded(w -> w.writeUInt(200_000)));
    topFields.put(13, inputSet(COLLATERAL));
    topFields.put(23, DijkstraSubTxWire.subTransactionSet(java.util.List.of(sub)));
    byte[] top = map(topFields);
    byte[] witnesses = map(Map.of(0, vkeyWitnesses(Blake2b.hash256(top))));
    byte[] entry =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(top)
            .writeEncoded(witnesses)
            .writeNull()
            .writeBool(true)
            .toByteArray();
    try (LsmUtxoStore store = seededBase(dir, FAILS)) {
      store.put(subInput, 0, DijkstraSubTxWire.txOut(address(), 2_000_000), 6);
      LedgerHandle base = LedgerHandle.base(store);
      ValidationException refused =
          assertThrows(ValidationException.class, () -> liveApplier().apply(base, entry));
      assertTrue(refused.getMessage().contains("Phase-2"), refused.getMessage());
      assertTrue(base.get(subInput, 0).isPresent());
    }
  }

  @Test
  void failingScriptCreatesOnlyCollateralReturn(@TempDir Path dir) throws Exception {
    LeiosPrototype.arm(LeiosPrototype.W42);
    Map<Integer, byte[]> fields = new HashMap<>();
    fields.put(0, inputSet(INPUT));
    fields.put(1, outputs());
    fields.put(2, encoded(w -> w.writeUInt(200_000)));
    fields.put(13, inputSet(COLLATERAL));
    fields.put(14, guards(false, KH, true, FAILS.scriptHash()));
    fields.put(16, DijkstraSubTxWire.txOut(address(), 4_000_000));
    fields.put(17, encoded(w -> w.writeUInt(1_000_000)));
    fields.put(18, inputSet(REFERENCE));
    byte[] body = map(fields);
    byte[] entry = signed(body, null, false);
    try (LsmUtxoStore store = seededBase(dir, FAILS)) {
      LedgerHandle next = liveApplier().apply(LedgerHandle.base(store), entry);
      byte[] txid = Blake2b.hash256(body);
      assertTrue(next.get(INPUT, 0).isPresent());
      assertTrue(next.get(COLLATERAL, 0).isEmpty());
      assertTrue(next.get(txid, 0).isEmpty());
      assertTrue(next.get(txid, 1).isPresent());
    }
  }

  @Test
  void missingCollateralIsRefused(@TempDir Path dir) throws Exception {
    LeiosPrototype.arm(LeiosPrototype.W42);
    byte[] entry = signed(guardedBody(FAILS, true), null, false);
    try (LsmUtxoStore store = LsmUtxoStore.create(dir, BloomFilter.DEFAULT_BITS_PER_KEY)) {
      store.put(INPUT, 0, DijkstraSubTxWire.txOut(address(), 2_000_000), 5);
      store.put(REFERENCE, 0, referenceScriptTxOut(FAILS), 5);
      store.flush(5);
      LedgerHandle base = LedgerHandle.base(store);
      assertThrows(ValidationException.class, () -> liveApplier().apply(base, entry));
      assertTrue(base.get(INPUT, 0).isPresent());
    }
  }

  @Test
  void unreadableStoredReferenceScriptCannotBecomeEmptySuccess(@TempDir Path dir) throws Exception {
    LeiosPrototype.arm(LeiosPrototype.W42);
    byte[] rawScript =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(256)
            .writeBytes(new byte[] {1})
            .toByteArray();
    byte[] output =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeBytes(address())
            .writeUInt(1)
            .writeUInt(10_000_000)
            .writeUInt(3)
            .writeTag(24)
            .writeBytes(rawScript)
            .toByteArray();
    byte[] entry = signed(guardedBody(SUCCEEDS, true), null, true);
    try (LsmUtxoStore store = seededBase(dir, null)) {
      store.put(REFERENCE, 0, output, 6);
      LedgerHandle base = LedgerHandle.base(store);
      assertThrows(ValidationException.class, () -> liveApplier().apply(base, entry));
      assertTrue(base.get(INPUT, 0).isPresent());
    }
  }

  @Test
  void unreadableUnneededReferenceDoesNotInvalidateScriptlessTransaction(@TempDir Path dir)
      throws Exception {
    LeiosPrototype.arm(LeiosPrototype.W42);
    byte[] rawScript =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(256)
            .writeBytes(new byte[] {1})
            .toByteArray();
    byte[] output =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeBytes(address())
            .writeUInt(1)
            .writeUInt(10_000_000)
            .writeUInt(3)
            .writeTag(24)
            .writeBytes(rawScript)
            .toByteArray();
    Map<Integer, byte[]> fields = new HashMap<>();
    fields.put(0, inputSet(INPUT));
    fields.put(1, outputs());
    fields.put(2, encoded(w -> w.writeUInt(200_000)));
    fields.put(18, inputSet(REFERENCE));
    byte[] body = map(fields);
    byte[] witnesses = map(Map.of(0, vkeyWitnesses(Blake2b.hash256(body))));
    byte[] entry =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(body)
            .writeEncoded(witnesses)
            .writeNull()
            .writeBool(true)
            .toByteArray();
    try (LsmUtxoStore store = seededBase(dir, null)) {
      store.put(REFERENCE, 0, output, 6);
      LedgerHandle next = liveApplier().apply(LedgerHandle.base(store), entry);
      assertTrue(next.get(INPUT, 0).isEmpty());
      assertTrue(next.get(REFERENCE, 0).isPresent());
    }
  }

  @Test
  void mempoolRejectsUnresolvedRequiredScriptWithoutRedeemer() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    TxLevelProjection.resetForTesting();
    TxLevelProjection.arm(DijkstraTxLevels.of(LeiosPrototype.W42));
    try {
      byte[] rawScript =
          new CborWriter()
              .writeArrayHeader(2)
              .writeUInt(256)
              .writeBytes(new byte[] {1})
              .toByteArray();
      byte[] output =
          new CborWriter()
              .writeMapHeader(3)
              .writeUInt(0)
              .writeBytes(address())
              .writeUInt(1)
              .writeUInt(10_000_000)
              .writeUInt(3)
              .writeTag(24)
              .writeBytes(rawScript)
              .toByteArray();
      Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
      base.put(
          new Transaction.Input(INPUT, 0),
          ConwayTx.decodeTxOutEntry(DijkstraSubTxWire.txOut(address(), 2_000_000)));
      base.put(
          new Transaction.Input(COLLATERAL, 0),
          ConwayTx.decodeTxOutEntry(DijkstraSubTxWire.txOut(address(), 5_000_000)));
      base.put(new Transaction.Input(REFERENCE, 0), ConwayTx.decodeTxOutEntry(output));
      byte[] body = guardedBody(SUCCEEDS, true);
      byte[] ws = map(Map.of(0, vkeyWitnesses(Blake2b.hash256(body))));
      byte[] entry = DijkstraSubTxWire.tx3(body, ws);
      Mempool pool = new Mempool(new HashMap<>(base), pparams(), -1, 1_000_000);
      pool.setDijkstraTip(() -> true);
      pool.setTxAdmissionSeam(DijkstraTxAdmission.of(LeiosPrototype.W42));
      pool.setFullValidation(new HashMap<>(base), pparams(), -1, SlotTime.of(0, 0));
      pool.setPhase2Enforce(true);
      long refusalsBefore = DijkstraTxAdmission.phase2RefusalCount();
      Mempool.Result result = pool.admit(entry);
      assertTrue(
          result instanceof Mempool.Rejected,
          "unresolved required script must be rejected: " + result);
      assertTrue(DijkstraTxAdmission.phase2RefusalCount() > refusalsBefore);
    } finally {
      TxLevelProjection.resetForTesting();
    }
  }

  @Test
  void missingReferenceInputIsRefused(@TempDir Path dir) throws Exception {
    LeiosPrototype.arm(LeiosPrototype.W42);
    byte[] entry = signed(guardedBody(SUCCEEDS, true), null, true);
    try (LsmUtxoStore store = seededBase(dir, null)) {
      LedgerHandle base = LedgerHandle.base(store);
      assertThrows(ValidationException.class, () -> liveApplier().apply(base, entry));
      assertTrue(base.get(INPUT, 0).isPresent());
      assertTrue(base.get(COLLATERAL, 0).isPresent());
    }
  }

  @Test
  void missingRedeemerCannotBecomeEmptySuccessfulCollection(@TempDir Path dir) throws Exception {
    LeiosPrototype.arm(LeiosPrototype.W42);
    byte[] body = guardedBody(SUCCEEDS, true);
    byte[] witnesses = map(Map.of(0, vkeyWitnesses(Blake2b.hash256(body))));
    byte[] entry =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(body)
            .writeEncoded(witnesses)
            .writeNull()
            .writeBool(false)
            .toByteArray();
    try (LsmUtxoStore store = seededBase(dir, SUCCEEDS)) {
      LedgerHandle base = LedgerHandle.base(store);
      assertThrows(ValidationException.class, () -> liveApplier().apply(base, entry));
      assertTrue(base.get(INPUT, 0).isPresent());
      assertTrue(base.get(COLLATERAL, 0).isPresent());
    }
  }

  @Test
  void phase2RefusalDoesNotPublishWithdrawal(@TempDir Path dir) throws Exception {
    LeiosPrototype.arm(LeiosPrototype.W42);
    byte[] reward = address();
    reward[0] = (byte) 0xe0;
    Map<Integer, byte[]> fields = new HashMap<>();
    fields.put(0, inputSet(INPUT));
    fields.put(
        1,
        encoded(
            w ->
                w.writeArrayHeader(1)
                    .writeMapHeader(2)
                    .writeUInt(0)
                    .writeBytes(address())
                    .writeUInt(1)
                    .writeUInt(2_800_000)));
    fields.put(2, encoded(w -> w.writeUInt(200_000)));
    fields.put(5, encoded(w -> w.writeMapHeader(1).writeBytes(reward).writeUInt(1_000_000)));
    fields.put(13, inputSet(COLLATERAL));
    fields.put(14, guards(false, KH, true, FAILS.scriptHash()));
    byte[] body = map(fields);
    byte[] entry = signed(body, FAILS, true);
    LedgerHandleTxApplier applier = liveApplier();
    applier.setRewardAccounts(
        new RewardAccountView() {
          public Accounts lookup(java.util.Collection<Credential> credentials) {
            return new Accounts(
                new java.util.HashSet<>(credentials),
                Map.of(Credential.keyHash(KH), 1_000_000L),
                1L);
          }

          public long accountsVersion() {
            return 1L;
          }
        });
    applier.beginAccountsPass(java.util.List.of(entry));
    try (LsmUtxoStore store = seededBase(dir, null)) {
      LedgerHandle base = LedgerHandle.base(store);
      ValidationException first =
          assertThrows(ValidationException.class, () -> applier.apply(base, entry));
      assertTrue(first.getMessage().contains("Phase-2"), first.getMessage());
      ValidationException second =
          assertThrows(ValidationException.class, () -> applier.apply(base, entry));
      assertTrue(second.getMessage().contains("Phase-2"), second.getMessage());
    } finally {
      applier.endAccountsPass();
    }
  }

  // ---- synthetic: the witness-script arm is unchanged --------------------------------------

  /** (+) A witness script failing under is_valid=false is still the collateral case. */
  @Test
  void witnessScriptFailingUnderFalseFlagFoldsCollateralOnly(@TempDir Path dir) throws Exception {
    LeiosPrototype.arm(LeiosPrototype.W42);
    try (LsmUtxoStore store = seededBase(dir, null)) {
      byte[] entry = signed(guardedBody(FAILS, false), FAILS, false);
      LedgerHandle next = liveApplier().apply(LedgerHandle.base(store), entry);
      assertTrue(next.get(COLLATERAL, 0).isEmpty(), "is_valid=false consumes the collateral");
      assertTrue(next.get(INPUT, 0).isPresent(), "is_valid=false leaves the spending input");
    }
  }

  /** (+) A witness script passing under is_valid=false is still refused. */
  @Test
  void witnessScriptPassingUnderFalseFlagIsRefused(@TempDir Path dir) throws Exception {
    LeiosPrototype.arm(LeiosPrototype.W42);
    try (LsmUtxoStore store = seededBase(dir, null)) {
      byte[] entry = signed(guardedBody(SUCCEEDS, false), SUCCEEDS, false);
      assertThrows(
          ValidationException.class, () -> liveApplier().apply(LedgerHandle.base(store), entry));
    }
  }

  // ---- real bytes: the magic-164 epoch-70 heavy reference-script transaction ---------------

  /** (+) The real transaction, as it was on the network (is_valid=true), folds. */
  @Test
  void realReferenceScriptTransactionFolds(@TempDir Path dir) throws Exception {
    LeiosPrototype.arm(LeiosPrototype.W42);
    Fixture fixture = Fixture.load();
    DijkstraTx.DecodedTransaction tx = DijkstraTx.decodeClosureEntry(fixture.entry());
    assertTrue(tx.valid(), "the network carried it as is_valid=true");
    try (LsmUtxoStore store = fixture.store(dir)) {
      LedgerHandle next = fixture.applier().applyDecoded(LedgerHandle.base(store), tx);
      for (Transaction.Input in : tx.body().conway().inputs()) {
        assertTrue(next.get(in.txId(), in.index()).isEmpty(), "every spend is consumed");
      }
    }
  }

  /**
   * (−) The astra differential: the same body, witnesses and auxiliary data with the unsigned
   * is_valid flag set to false. Complete-input evaluation passes the reference script, so the flag
   * disagrees with phase 2 and the entry must be refused. 2d43f6401 accepted it collateral-only.
   */
  @Test
  void realReferenceScriptTransactionWithFalseFlagIsRefused(@TempDir Path dir) throws Exception {
    LeiosPrototype.arm(LeiosPrototype.W42);
    Fixture fixture = Fixture.load();
    DijkstraTx.DecodedTransaction tx = DijkstraTx.decodeClosureEntry(fixture.entry());
    DijkstraPhase2.Witnesses witnesses =
        DijkstraPhase2.Witnesses.of(tx.rawWitnessSet(), LeiosPrototype.W42);
    assertFalse(witnesses.typed().redeemers().isEmpty(), "the transaction runs a script");
    assertTrue(
        witnesses.plutusScripts().isEmpty(), "the script must come from a reference input only");
    DijkstraTx.DecodedTransaction flipped =
        new DijkstraTx.DecodedTransaction(
            tx.body(),
            tx.witnessSet(),
            tx.rawBody(),
            tx.rawWitnessSet(),
            tx.rawAuxiliaryData(),
            false);
    try (LsmUtxoStore store = fixture.store(dir)) {
      LedgerHandleTxApplier applier = fixture.applier();
      ValidationException refused =
          assertThrows(
              ValidationException.class,
              () -> applier.applyDecoded(LedgerHandle.base(store), flipped));
      assertTrue(
          refused.getMessage().contains("phase-2 VALID but is_valid=false"),
          "must be the tag-mismatch refusal, got: " + refused.getMessage());
    }
  }

  /** The real transaction's closure entry, its resolved outputs and the public cost models. */
  private record Fixture(
      byte[] entry, Map<Transaction.Input, byte[]> outputs, long[] v3, long[] v4) {

    static Fixture load() throws IOException {
      byte[] bytes;
      try (InputStream in =
          Regression_p2ref_eb_closure_reference_script_phase2.class.getResourceAsStream(FIXTURE)) {
        assertNotNull(in, FIXTURE);
        try (GZIPInputStream gz = new GZIPInputStream(in)) {
          bytes = gz.readAllBytes();
        }
      }
      CborReader r = new CborReader(MemorySegment.ofArray(bytes));
      assertEquals(4, r.readArrayHeader());
      byte[] entry = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
      long n = r.readMapHeader();
      Map<Transaction.Input, byte[]> outputs = new HashMap<>();
      for (long i = 0; i < n; i++) {
        assertEquals(2, r.readArrayHeader());
        Transaction.Input key =
            new Transaction.Input(r.readByteString().toArray(ValueLayout.JAVA_BYTE), r.readUInt());
        outputs.put(key, r.readByteString().toArray(ValueLayout.JAVA_BYTE));
      }
      return new Fixture(entry, outputs, costs(r), costs(r));
    }

    private static long[] costs(CborReader r) {
      long[] out = new long[(int) r.readArrayHeader()];
      for (int i = 0; i < out.length; i++) {
        out[i] = r.readInt();
      }
      return out;
    }

    LsmUtxoStore store(Path dir) throws IOException {
      LsmUtxoStore store = LsmUtxoStore.create(dir, BloomFilter.DEFAULT_BITS_PER_KEY);
      for (Map.Entry<Transaction.Input, byte[]> e : outputs.entrySet()) {
        store.put(e.getKey().txId(), e.getKey().index(), e.getValue(), 5);
      }
      store.flush(5);
      return store;
    }

    /** The public magic-164 parameter snapshot the RCA replayed with (tx-rca.md §3). */
    LedgerHandleTxApplier applier() {
      CostModels models =
          new CostModels(Map.of(CostModels.PLUTUS_V3, v3, CostModels.PLUTUS_V4, v4));
      ProtocolParams pp =
          new ProtocolParams(
              44,
              155381,
              2_000_000,
              500_000_000,
              16384,
              4310,
              Ratio.ofLong(15),
              150,
              5000,
              3,
              16_500_000,
              10_000_000_000L,
              100_000_000_000L,
              models,
              Ratio.of(577, 10000),
              Ratio.of(721, 10_000_000));
      LedgerHandleTxApplier applier =
          new LedgerHandleTxApplier(REAL_SLOT, pp, 0, CertState.EMPTY, GovState.EMPTY, true);
      applier.setSlotTime(REAL_SLOT_TIME);
      return applier;
    }
  }

  // ---- synthetic transaction builders -------------------------------------------------------

  private static LedgerHandleTxApplier liveApplier() {
    return new LedgerHandleTxApplier(
        EB_SLOT, pparams(), -1, CertState.EMPTY, GovState.seeded(Map.of(), Map.of()), true);
  }

  private static ProtocolParams pparams() {
    long[] v3 =
        CostModelFromFlat.flatten(
            PlutusLanguage.PLUTUS_V3, CostModelFromFlat.CostModelTemplate.VARIANT_E);
    Map<Integer, long[]> models = new HashMap<>();
    models.put(CostModels.PLUTUS_V3, v3);
    models.put(CostModels.PLUTUS_V4, v3.clone());
    return new ProtocolParams(
        0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0, 0, new CostModels(models));
  }

  /**
   * Key-locked input, balanced output + fee, collateral, a key guard and the script guard; with
   * {@code viaReference} the body also reads {@link #REFERENCE}, whose output carries the script.
   */
  private static byte[] guardedBody(WitnessSet.PlutusScript guard, boolean viaReference) {
    Map<Integer, byte[]> f = new HashMap<>();
    f.put(0, inputSet(INPUT));
    f.put(1, outputs());
    f.put(2, encoded(w -> w.writeUInt(200_000)));
    f.put(13, inputSet(COLLATERAL));
    f.put(14, guards(false, KH, true, guard.scriptHash()));
    if (viaReference) {
      f.put(18, inputSet(REFERENCE));
    }
    return map(f);
  }

  /** A W42 {@code block_transaction}; {@code witnessScript} null ⇒ no witness key 8. */
  private static byte[] signed(
      byte[] rawBody, WitnessSet.PlutusScript witnessScript, boolean isValid) {
    Map<Integer, byte[]> ws = new HashMap<>();
    ws.put(0, vkeyWitnesses(Blake2b.hash256(rawBody)));
    ws.put(5, redeemers(6, 1));
    if (witnessScript != null) {
      ws.put(8, encoded(w -> w.writeTag(258).writeArrayHeader(1).writeBytes(witnessScript.cbor())));
    }
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(rawBody)
        .writeEncoded(map(ws))
        .writeNull()
        .writeBool(isValid)
        .toByteArray();
  }

  private static byte[] inputSet(byte[] txId) {
    return encoded(
        w -> w.writeTag(258).writeArrayHeader(1).writeArrayHeader(2).writeBytes(txId).writeUInt(0));
  }

  private static byte[] outputs() {
    return encoded(
        w ->
            w.writeArrayHeader(1)
                .writeMapHeader(2)
                .writeUInt(0)
                .writeBytes(address())
                .writeUInt(1)
                .writeUInt(1_800_000));
  }

  private static byte[] guards(Object... scriptAndHash) {
    return encoded(
        w -> {
          w.writeTag(258).writeArrayHeader(scriptAndHash.length / 2);
          for (int k = 0; k < scriptAndHash.length; k += 2) {
            w.writeArrayHeader(2)
                .writeUInt((Boolean) scriptAndHash[k] ? 1 : 0)
                .writeBytes((byte[]) scriptAndHash[k + 1]);
          }
        });
  }

  private static byte[] redeemers(int tag, int index) {
    return encoded(
        w ->
            w.writeMapHeader(1)
                .writeArrayHeader(2)
                .writeUInt(tag)
                .writeUInt(index)
                .writeArrayHeader(2)
                .writeEncoded(REDEEMER)
                .writeArrayHeader(2)
                .writeUInt(MEM)
                .writeUInt(STEPS));
  }

  private static byte[] vkeyWitnesses(byte[] bodyId) {
    return new CborWriter()
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(Ed25519.derivePublicKey(SEED))
        .writeBytes(Ed25519.sign(SEED, bodyId))
        .toByteArray();
  }

  /** {@code {0: address, 1: coin, 3: #6.24(bytes .cbor [4, script])}}: a V4 reference script. */
  private static byte[] referenceScriptTxOut(WitnessSet.PlutusScript script) {
    byte[] scriptRef =
        new CborWriter().writeArrayHeader(2).writeUInt(4).writeBytes(script.cbor()).toByteArray();
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeBytes(address())
        .writeUInt(1)
        .writeUInt(10_000_000)
        .writeUInt(3)
        .writeTag(24)
        .writeBytes(scriptRef)
        .toByteArray();
  }

  private static byte[] map(Map<Integer, byte[]> fields) {
    CborWriter w = new CborWriter().writeMapHeader(fields.size());
    for (Map.Entry<Integer, byte[]> e : new TreeMap<>(fields).entrySet()) {
      w.writeUInt(e.getKey()).writeEncoded(e.getValue());
    }
    return w.toByteArray();
  }

  private static byte[] encoded(java.util.function.Consumer<CborWriter> write) {
    CborWriter w = new CborWriter();
    write.accept(w);
    return w.toByteArray();
  }

  /** Spend input, collateral and — with {@code referenceScript} non-null — the reference output. */
  private static LsmUtxoStore seededBase(Path dir, WitnessSet.PlutusScript referenceScript)
      throws IOException {
    LsmUtxoStore store = LsmUtxoStore.create(dir, BloomFilter.DEFAULT_BITS_PER_KEY);
    store.put(INPUT, 0, DijkstraSubTxWire.txOut(address(), 2_000_000), 5);
    store.put(COLLATERAL, 0, DijkstraSubTxWire.txOut(address(), 5_000_000), 5);
    if (referenceScript != null) {
      store.put(REFERENCE, 0, referenceScriptTxOut(referenceScript), 5);
    }
    store.flush(5);
    return store;
  }

  private static byte[] address() {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(KH, 0, addr, 1, 28);
    return addr;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
