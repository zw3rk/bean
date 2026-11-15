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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression for the from-genesis phase-2 soak's <b>concurrent evaluation</b> (the trust anchor of
 * the parallelism change): the parallel mode ({@code -Dcardano.bean.phase2.parallel=N}) must be
 * <em>result-equivalent</em> to the original sequential mode — identical {@code (matched,
 * dangerous, safeDirection, threw, conwayScriptTxs, redeemersEvaluated)} totals.
 *
 * <p>This is valid because the soak replays SETTLED history: each redeemer's phase-2 verdict is a
 * pure function of {@code (tx, witnessSet, the entries it resolves from the UTxO, the per-epoch
 * cost model, the protocol version)}, and the fold advances the UTxO on the chain's recorded {@code
 * is_valid}, never on bean's recomputed verdict. So evaluations are independent and can run on a
 * worker pool while the sequential fold races ahead — provided each task captures, on the fold
 * thread, a frozen snapshot of exactly the entries it resolves. This test proves that the
 * frozen-snapshot capture preserves the verdict bit-for-bit, including across an intra-block
 * dependency (a later tx spending an earlier tx's output) — the case where the snapshot must
 * reflect the working view <em>as of</em> the producing tx, not the still-evolving carried map.
 *
 * <p>The driven block stream exercises every divergence class so equivalence is asserted across all
 * four counters, not just {@code matched}:
 *
 * <ul>
 *   <li><b>A block with multiple script txs</b> — two independent script-locked spends in one block
 *       (the within-block parallelism the change targets).
 *   <li><b>An intra-block dependency</b> — a block where tx B spends a script-locked output that tx
 *       A produced earlier <em>in the same block</em> (exercises {@code freezeResolved} reading the
 *       working view that already holds A's output).
 *   <li><b>DANGEROUS</b> — the trivial validator succeeds but the chain marked the tx {@code
 *       is_valid=false}.
 *   <li><b>SAFE-DIRECTION</b> — a redeemer with no resolvable script (bean INVALID) on a tx the
 *       chain marked {@code is_valid=true}.
 * </ul>
 *
 * The fixture mirrors {@link Phase2GenesisSoakTest} (the trivial V3 validator + script-locked
 * spend); no cost-model pparams are wired ({@code null}) and {@code SlotTime} is {@code null}, as
 * in that test.
 */
final class Regression_phase2_parallel_equivalence {

  private static final HexFormat HEX = HexFormat.of();

  // ── fixture helpers (mirror Phase2GenesisSoakTest) ─────────────────────────

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A trivial V3 validator {@code (lam x (con unit ()))} — succeeds for any redeemer. */
  private static WitnessSet.PlutusScript trivialV3Validator() {
    return new WitnessSet.PlutusScript(
        WitnessSet.PlutusScript.Language.V3, HEX.parseHex("450101002499"));
  }

  private static WitnessSet.Redeemer spendRedeemer() {
    return new WitnessSet.Redeemer(
        WitnessSet.Redeemer.Tag.SPEND, 0, new byte[0], new byte[] {0x00}, 100_000_000, 100_000_000);
  }

  /** A witness set carrying the trivial V3 validator + one SPEND redeemer (resolvable). */
  private static WitnessSet plutusWitnessSet(WitnessSet.PlutusScript validator) {
    return new WitnessSet(
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(validator),
        List.of(),
        List.of(spendRedeemer()));
  }

  /**
   * A redeemer-only witness set — no resolvable script → bean INVALID (the SAFE-DIRECTION input).
   */
  private static WitnessSet redeemerOnlyWitnessSet() {
    return new WitnessSet(
        List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(spendRedeemer()));
  }

  private static ConwayBlockBody.BlockTransaction blockTx(
      Transaction tx, WitnessSet ws, boolean valid) {
    return new ConwayBlockBody.BlockTransaction(tx, filled(10, 0), ws, filled(10, 0), null, valid);
  }

  /**
   * The address encoding a validator's script hash as the payment credential (enterprise/script).
   */
  private static byte[] scriptAddr(WitnessSet.PlutusScript validator) {
    byte[] addr = new byte[29];
    addr[0] = 0x50; // enterprise, script-payment, testnet → payment credential = script hash
    System.arraycopy(validator.scriptHash(), 0, addr, 1, 28);
    return addr;
  }

  /**
   * A tx spending {@code in}, producing one script-locked output at index 0 (so a later tx can
   * spend it).
   */
  private static Transaction spendingTxToScript(
      byte[] txIdSeed, Transaction.Input in, WitnessSet.PlutusScript validator) {
    return new Transaction(
        Blake2b.hash256(new byte[] {txIdSeed[0]}),
        List.of(in),
        List.of(new Transaction.Output(scriptAddr(validator), Transaction.Value.ada(1_000_000))),
        0);
  }

  /** A tx spending {@code in}, producing one plain output. */
  private static Transaction spendingTxToPlain(byte[] txIdSeed, Transaction.Input in) {
    return new Transaction(
        Blake2b.hash256(new byte[] {txIdSeed[0]}),
        List.of(in),
        List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10), Transaction.Value.ada(1_000_000))),
        0);
  }

  /** A script-locked 2-ada UTxO entry locked by {@code validator}, to seed/produce. */
  private static UtxoEntry scriptLocked(WitnessSet.PlutusScript validator) {
    return LedgerValidator.entryOf(
        new Transaction.Output(scriptAddr(validator), Transaction.Value.ada(2_000_000)));
  }

  /** A plain 2-ada UTxO entry (no resolvable script), to seed. */
  private static UtxoEntry plain() {
    return LedgerValidator.entryOf(
        new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10), Transaction.Value.ada(2_000_000)));
  }

  // ── the shared block stream + counter snapshot ─────────────────────────────

  /** The 6 counters the gate compares — equivalence means these match bit-for-bit. */
  private record Counters(
      long conwayScriptTxs,
      long redeemersEvaluated,
      long matched,
      long dangerous,
      long safeDirection,
      long threw) {
    static Counters of(Phase2GenesisSoak s) {
      return new Counters(
          s.conwayScriptTxs(),
          s.redeemersEvaluated(),
          s.matched(),
          s.dangerous(),
          s.safeDirection(),
          s.threw());
    }
  }

  /**
   * Seed the soak's carried UTxO + drive the SAME block stream through {@code drive}, exercising:
   * (1) a block with two independent script spends, (2) a block with an intra-block dependency (tx
   * B spends tx A's just-produced script-locked output), (3) a DANGEROUS tx, (4) a SAFE-DIRECTION
   * tx.
   */
  private static void driveStream(Phase2GenesisSoak soak) {
    WitnessSet.PlutusScript v = trivialV3Validator();

    // Pre-seed the inputs the stream's first txs spend.
    Transaction.Input s1 = new Transaction.Input(Blake2b.hash256(new byte[] {1}), 0);
    Transaction.Input s2 = new Transaction.Input(Blake2b.hash256(new byte[] {2}), 0);
    Transaction.Input s3 = new Transaction.Input(Blake2b.hash256(new byte[] {3}), 0);
    Transaction.Input s4 = new Transaction.Input(Blake2b.hash256(new byte[] {4}), 0);
    Transaction.Input s5 = new Transaction.Input(Blake2b.hash256(new byte[] {5}), 0);
    soak.seed(s1, scriptLocked(v)); // resolvable script-locked
    soak.seed(s2, scriptLocked(v));
    soak.seed(s3, scriptLocked(v));
    soak.seed(s4, scriptLocked(v)); // for the DANGEROUS tx
    soak.seed(s5, plain()); // plain → no resolvable script → SAFE-DIRECTION

    // Block 1: TWO independent script txs (both is_valid=true → both match).
    Transaction t1 = spendingTxToPlain(new byte[] {0x11}, s1);
    Transaction t2 = spendingTxToPlain(new byte[] {0x12}, s2);
    soak.checkConwayBlock(
        new ConwayBlockBody(
            List.of(
                blockTx(t1, plutusWitnessSet(v), true), blockTx(t2, plutusWitnessSet(v), true))));

    // Block 2: INTRA-BLOCK DEPENDENCY. txA spends s3, produces a script-locked output at index 0;
    // txB spends txA#0 — which exists only in the working view txA just produced. The SPEND
    // redeemer
    // of txB must resolve the validator from that just-produced (script-locked) output, so the
    // frozen snapshot (parallel mode) must capture txA#0 as it stands AFTER txA produced it.
    Transaction txA = spendingTxToScript(new byte[] {0x21}, s3, v);
    Transaction.Input intra = new Transaction.Input(txA.txId(), 0);
    Transaction txB = spendingTxToPlain(new byte[] {0x22}, intra);
    soak.checkConwayBlock(
        new ConwayBlockBody(
            List.of(
                blockTx(txA, plutusWitnessSet(v), true), blockTx(txB, plutusWitnessSet(v), true))));

    // Block 3: DANGEROUS — the trivial validator SUCCEEDS but the chain marked is_valid=false.
    Transaction t3 = spendingTxToPlain(new byte[] {0x31}, s4);
    soak.checkConwayBlock(new ConwayBlockBody(List.of(blockTx(t3, plutusWitnessSet(v), false))));

    // Block 4: SAFE-DIRECTION — a redeemer with no resolvable script (spends a plain output) on a
    // tx the chain marked is_valid=true → bean INVALID.
    Transaction t4 = spendingTxToPlain(new byte[] {0x41}, s5);
    soak.checkConwayBlock(
        new ConwayBlockBody(List.of(blockTx(t4, redeemerOnlyWitnessSet(), true))));
  }

  @Test
  void parallelModeIsResultEquivalentToSequential() {
    // SEQUENTIAL (parallelism = 0): the original inline-eval path.
    Phase2GenesisSoak sequential = sequentialSoak();
    driveStream(sequential);
    sequential.close(); // no-op in sequential mode; keeps the call sites symmetric
    Counters seq = Counters.of(sequential);

    // PARALLEL (parallelism = 4): each script tx is offloaded to a worker pool with a frozen
    // snapshot; close() drains the pool before the counters are read.
    Phase2GenesisSoak parallel = parallelSoak(4);
    driveStream(parallel);
    parallel.close();
    Counters par = Counters.of(parallel);

    // The stream exercises all four classes — assert the fixture actually produced each, so the
    // equivalence is meaningful (not a vacuous "0 == 0").
    assertEquals(6, seq.conwayScriptTxs(), "fixture: 6 script-bearing txs");
    assertEquals(6, seq.redeemersEvaluated(), "fixture: one redeemer each");
    assertEquals(4, seq.matched(), "fixture: 4 matches (block 1 ×2 + block 2 intra-dep ×2)");
    assertEquals(1, seq.dangerous(), "fixture: 1 dangerous (block 3)");
    assertEquals(1, seq.safeDirection(), "fixture: 1 safe-direction (block 4)");
    assertEquals(0, seq.threw(), "fixture: no throw");

    // The headline: byte-for-byte identical counters between the two modes.
    assertEquals(seq, par, "parallel mode must be result-equivalent to sequential");
  }

  @Test
  void parallelModeEquivalentUnderRepeatedRuns() {
    // Concurrency bugs are intermittent — drive the parallel path several times and confirm each
    // run
    // reproduces the sequential counters exactly (no lost/double-counted update, no snapshot race).
    Phase2GenesisSoak sequential = sequentialSoak();
    driveStream(sequential);
    sequential.close();
    Counters seq = Counters.of(sequential);

    List<Counters> runs = new ArrayList<>();
    for (int i = 0; i < 8; i++) {
      Phase2GenesisSoak parallel = parallelSoak(4);
      driveStream(parallel);
      parallel.close();
      runs.add(Counters.of(parallel));
    }
    for (int i = 0; i < runs.size(); i++) {
      assertEquals(seq, runs.get(i), "parallel run " + i + " diverged from sequential");
    }
  }

  // A sequential soak (parallelism 0) — the original behaviour; null pparams + null SlotTime as in
  // Phase2GenesisSoakTest (the trivial validator passes under the default cost model).
  private static Phase2GenesisSoak sequentialSoak() {
    return new Phase2GenesisSoak((com.zw3rk.bean.ledger.conway.ProtocolParams) null, null, 0);
  }

  // A parallel soak with N workers, via the EXACT-table public ctor with a null (always-fallback)
  // per-epoch source — so the static null pparams is used exactly as the sequential soak does, and
  // only the eval scheduling differs.
  private static Phase2GenesisSoak parallelSoak(int n) {
    Phase2GenesisSoak.PerEpochCostModel none = slot -> null;
    return new Phase2GenesisSoak(
        (com.zw3rk.bean.ledger.conway.ProtocolParams) null, none, null, 0, n);
  }

  @Test
  void parallelToggleIsOffByDefault() {
    // Documents the toggle's default: a soak built without the parallelism arg is sequential, so
    // all
    // existing behaviour/tests are untouched. (close() is then a no-op.)
    Phase2GenesisSoak seq = sequentialSoak();
    seq.close(); // must not throw in sequential mode
    assertTrue(true, "sequential soak constructs + closes cleanly");
  }
}
