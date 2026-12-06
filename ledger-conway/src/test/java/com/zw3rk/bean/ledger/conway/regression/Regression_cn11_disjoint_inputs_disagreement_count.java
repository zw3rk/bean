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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.HardForkApplyTxErrCodec;
import com.zw3rk.bean.ledger.conway.ScriptPurposePlan;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.api.LedgerDryRun;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * CN11 (count-first gate, OWNER 2026-12-06): {@code BabbageNonDisjointRefInputs} stays enforced
 * only behind the default-OFF {@code cardano.bean.script-plan.enforceUnraised}. Every transaction
 * where the check would fail (spending and reference inputs overlap at pv 9-10) is COUNTED on every
 * path regardless of the flag — the un-raised plan, the dry-run PHASE_ONE verdict and a refusing
 * plan build — so the gate flips only after zero disagreements on real data.
 */
final class Regression_cn11_disjoint_inputs_disagreement_count {

  private static final byte[] SEED = filled(32, 0x61);
  private static final byte[] VKEY = Ed25519.derivePublicKey(SEED);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] keyAddress() {
    byte[] address = new byte[29];
    address[0] = 0x60;
    System.arraycopy(Blake2b.hash224(VKEY), 0, address, 1, 28);
    return address;
  }

  private static byte[] txOut(long coin) {
    return new CborWriter().writeArrayHeader(2).writeBytes(keyAddress()).writeUInt(coin).toByteArray();
  }

  /** Body { 0: [shared], 1: [out], 2: 0, 18: [shared or other] }. */
  private static byte[] body(LedgerDryRun.InputRef spent, LedgerDryRun.InputRef reference) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(spent.transactionId())
        .writeUInt(spent.index())
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(keyAddress())
        .writeUInt(1)
        .writeUInt(1_000_000)
        .writeUInt(2)
        .writeUInt(0)
        .writeUInt(18)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(reference.transactionId())
        .writeUInt(reference.index())
        .toByteArray();
  }

  private static byte[] signedTx(byte[] body) {
    byte[] witnesses =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(VKEY)
            .writeBytes(Ed25519.sign(SEED, Blake2b.hash256(body)))
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(witnesses)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] pparamsAtMajor(int major) {
    CborWriter w = new CborWriter().writeArrayHeader(20);
    for (int i = 0; i < 20; i++) {
      if (i == 12) {
        w.writeArrayHeader(2).writeUInt(major).writeUInt(0);
      } else {
        w.writeUInt(0);
      }
    }
    return w.toByteArray();
  }

  private static LedgerDryRun.InputRef input(int marker) {
    return new LedgerDryRun.InputRef(filled(32, marker), 0);
  }

  private static LedgerDryRun.Outcome dryRun(
      int major, boolean overlap, LedgerDryRun.ValidationMode mode) {
    LedgerDryRun.InputRef shared = input(0x71);
    LedgerDryRun.InputRef other = input(0x72);
    byte[] cbor = signedTx(body(shared, overlap ? shared : other));
    LedgerDryRun.InputResolver resolver =
        ref ->
            ref.equals(shared) || ref.equals(other)
                ? Optional.of(txOut(1_000_000))
                : Optional.empty();
    return LedgerDryRun.validate(
        new LedgerDryRun.Request(
            cbor, resolver, pparamsAtMajor(major), -1, null, OptionalLong.empty(), mode));
  }

  private static <T> T withGate(boolean on, java.util.function.Supplier<T> body) {
    String key = ScriptPurposePlan.ENFORCE_UNRAISED_PROPERTY;
    String previous = System.getProperty(key);
    try {
      if (on) {
        System.setProperty(key, "true");
      } else {
        System.clearProperty(key);
      }
      return body.get();
    } finally {
      if (previous == null) {
        System.clearProperty(key);
      } else {
        System.setProperty(key, previous);
      }
    }
  }

  /** CN11 regression: default-off keeps the verdict, but the disagreement is counted. */
  @Test
  void dryRunPhaseOneAtPv10IsAcceptedByDefaultAndCounted() {
    long before = ScriptPurposePlan.disjointInputsDisagreementCount();
    LedgerDryRun.Outcome outcome =
        withGate(false, () -> dryRun(10, true, LedgerDryRun.ValidationMode.PHASE_ONE));
    assertEquals(LedgerDryRun.Rejection.NONE, outcome.rejection(), outcome.reason());
    assertEquals(before + 1, ScriptPurposePlan.disjointInputsDisagreementCount());
  }

  /** CN11 (+): a disjoint tx, or the overlap outside pv 9-10, is neither refused nor counted. */
  @Test
  void disjointAndOutOfWindowTransactionsAreNotCounted() {
    long before = ScriptPurposePlan.disjointInputsDisagreementCount();
    for (boolean gate : new boolean[] {false, true}) {
      assertEquals(
          LedgerDryRun.Rejection.NONE,
          withGate(gate, () -> dryRun(10, false, LedgerDryRun.ValidationMode.PHASE_ONE))
              .rejection());
      assertEquals(
          LedgerDryRun.Rejection.NONE,
          withGate(gate, () -> dryRun(11, true, LedgerDryRun.ValidationMode.PHASE_ONE)).rejection());
      assertEquals(
          LedgerDryRun.Rejection.NONE,
          withGate(gate, () -> dryRun(8, true, LedgerDryRun.ValidationMode.PHASE_ONE)).rejection());
    }
    assertEquals(before, ScriptPurposePlan.disjointInputsDisagreementCount());
  }

  /** CN11 (-): gate ON, the dry-run PHASE_ONE verdict rejects with the upstream failure. */
  @Test
  void dryRunPhaseOneAtPv9And10IsRefusedWhenTheGateIsOnAndCountedOnce() {
    for (int major : new int[] {9, 10}) {
      long before = ScriptPurposePlan.disjointInputsDisagreementCount();
      LedgerDryRun.Outcome outcome =
          withGate(true, () -> dryRun(major, true, LedgerDryRun.ValidationMode.PHASE_ONE));
      assertEquals(LedgerDryRun.Rejection.PHASE_ONE, outcome.rejection(), "pv " + major);
      byte[] wire = outcome.structuredFailure().orElseThrow().hardForkApplyTxErrCbor().orElseThrow();
      assertInstanceOf(
          ConwayApplyTxErr.BabbageNonDisjointRefInputs.class,
          HardForkApplyTxErrCodec.decodeFirst(wire).orElseThrow());
      assertEquals(before + 1, ScriptPurposePlan.disjointInputsDisagreementCount(), "pv " + major);
    }
  }

  /** CN11: the script-mode dry run reaches the same count exactly once, flag off or on. */
  @Test
  void dryRunWithScriptsCountsOncePerTransactionInBothFlagStates() {
    long before = ScriptPurposePlan.disjointInputsDisagreementCount();
    LedgerDryRun.Outcome off =
        withGate(false, () -> dryRun(10, true, LedgerDryRun.ValidationMode.PHASE_ONE_AND_SCRIPTS));
    assertEquals(LedgerDryRun.Rejection.NONE, off.rejection(), off.reason());
    assertEquals(before + 1, ScriptPurposePlan.disjointInputsDisagreementCount());

    LedgerDryRun.Outcome on =
        withGate(true, () -> dryRun(10, true, LedgerDryRun.ValidationMode.PHASE_ONE_AND_SCRIPTS));
    assertEquals(LedgerDryRun.Rejection.PHASE_ONE, on.rejection(), on.reason());
    assertEquals(before + 2, ScriptPurposePlan.disjointInputsDisagreementCount());
  }

  private static Transaction planTx(Transaction.Input spent, Transaction.Input ref) {
    return new Transaction(
        filled(32, 99),
        List.of(spent),
        List.of(),
        0,
        0,
        0,
        Certificates.NONE,
        Transaction.Collateral.NONE,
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

  /** CN11 (plan path): un-raised returns no plan and still counts; enforced refuses and counts. */
  @Test
  void thePlanPathCountsWhetherOrNotItEnforces() {
    Transaction.Input shared = new Transaction.Input(filled(32, 0x73), 0);
    Transaction tx = planTx(shared, shared);
    Map<Transaction.Input, UtxoEntry> utxo = Map.of(shared, UtxoEntry.ofCoin(10));
    WitnessSet none = new WitnessSet(List.of());

    long before = ScriptPurposePlan.disjointInputsDisagreementCount();
    assertNull(ScriptPurposePlan.enforce(tx, none, utxo, false, 10), "un-raised builds no plan");
    assertEquals(before + 1, ScriptPurposePlan.disjointInputsDisagreementCount());

    assertThrows(ValidationException.class, () -> ScriptPurposePlan.enforce(tx, none, utxo, true, 10));
    assertEquals(before + 2, ScriptPurposePlan.disjointInputsDisagreementCount());

    assertNull(ScriptPurposePlan.enforce(tx, none, utxo, false, 11), "outside the window: no count");
    assertEquals(before + 2, ScriptPurposePlan.disjointInputsDisagreementCount());
  }
}
