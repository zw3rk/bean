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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * <b>R1 — every adopted block re-scanned the whole mempool for 0.01% useful work.</b> ({@code
 * lode/plan/mempool-flood-ingest-and-diffusion.md} §3 D3/R1.)
 *
 * <p>Measured live (magic-164 producer, 2026-08-29): 377,908 held txs re-validated across 40 {@code
 * revalidateIncremental} passes → 30 drops; p50 3.4 s / max 7.5 s per pass at 10 k depth, each an
 * O(mempool) overlay rebuild plus per-tx re-checks under the global monitor, withdrawing forge
 * readiness ~17% of wall-clock. A block that touches nothing held changes no verdict: the working
 * overlay's base IS the live view (OverlayUtxoMap reads fall through to it), so the block's spends
 * and produces are already visible with no rebuild, and {@code working == replay(held over base')}
 * still holds verbatim.
 *
 * <p>The no-op detector maintains O(1)-consultable indices under the monitor — the inputs held txs
 * read ({@code spend ∪ reference}, refcounted), the validity-interval bounds and first-admission
 * slots (bucketed min/max), and an account-relevant count (withdrawals / pool regs / proposals /
 * votes, what {@code requireParentStateRules} and the #204 drain rule judge). A {@link
 * Mempool#pruneConfirmed(java.util.Collection, java.util.Collection, long)} call whose confirmed
 * ids touch nothing held, whose block spends touch no watched input, and whose slot expires
 * nothing, short-circuits to advancing the slot — no overlay rebuild, no scan. Any hit falls back
 * to the byte-identical full pass. Gated behind {@code -Dcardano.bean.mempool.reval.noop} / {@link
 * Mempool#setRevalNoopDetector} — default OFF, today's behaviour byte-for-byte. The shadow verify
 * ({@code -Dcardano.bean.mempool.reval.shadow=N} / {@link Mempool#setRevalShadowEvery}) runs the
 * full pass every Nth no-op verdict and counts any disagreement.
 */
final class Regression_reconciliation_rescans_the_pool_on_a_foreign_block {

  private static final long COIN = 2_000_000L;

  // ---- the measured shape: a foreign block must cost no rescan ----------------------------------

  @Test
  @DisplayName("(+) detector on: a foreign block advances the slot with NO rescan and NO rebuild")
  void aForeignBlockCostsNoRescanWithTheDetectorOn() {
    Map<Transaction.Input, UtxoEntry> base = seededBase(32);
    Mempool mempool = new Mempool(base, null, -1, 1 << 20);
    mempool.setRevalNoopDetector(true);
    mempool.setCurrentSlot(10);
    for (int i = 0; i < 5; i++) {
      assertInstanceOf(Mempool.Accepted.class, mempool.admit(standaloneTx(input(i))));
    }
    assertEquals(5, mempool.size());

    // A foreign block: confirms a tx bean never held, spending base inputs no held tx reads.
    Transaction.Input foreignSpent = new Transaction.Input(input(20), 0);
    byte[] foreignId = input(99);
    long passesBefore = mempool.revalidationPasses();
    applyBlockToBase(base, foreignId, List.of(foreignSpent));
    mempool.pruneConfirmed(List.of(foreignId), List.of(foreignSpent), 11);

    assertEquals(
        passesBefore,
        mempool.revalidationPasses(),
        "an untouched pool must not be re-scanned — this was 377,908 re-validations for 30 drops");
    assertEquals(5, mempool.size(), "nothing held was touched, nothing drops");
    // Judged at the successor of the new tip (tip+1, OWNER 2026-11-02).
    assertEquals(12, mempool.currentSlot(), "the validity-interval clock still advances");

    // The soundness claim itself: the base is the LIVE view, so the un-rebuilt overlay already
    // sees the block's spends and produces.
    assertFalse(
        mempool.resolvesInWorking(foreignSpent),
        "the block's spend is visible through the un-rebuilt overlay");
    assertTrue(
        mempool.resolvesInWorking(new Transaction.Input(foreignId, 0)),
        "the block's produced output is visible through the un-rebuilt overlay");

    // And admission still chains correctly against the untouched overlay.
    assertInstanceOf(
        Mempool.Accepted.class,
        mempool.admit(standaloneTx(txidOf(standaloneTx(input(0))))),
        "a child of a held tx still admits against the untouched overlay");
  }

  @Test
  @DisplayName("(-) default off (or no spends): the full pass still runs — behaviour unchanged")
  void theDetectorDefaultsOffAndNeedsTheSpends() {
    Map<Transaction.Input, UtxoEntry> base = seededBase(8);
    Mempool mempool = new Mempool(base, null, -1, 1 << 20);
    mempool.setCurrentSlot(10);
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(standaloneTx(input(0))));

    long before = mempool.revalidationPasses();
    mempool.pruneConfirmed(List.of(input(99)), List.of(), 11);
    assertEquals(before + 1, mempool.revalidationPasses(), "default OFF: the full pass runs");

    mempool.setRevalNoopDetector(true);
    mempool.pruneConfirmed(List.of(input(98)), null, 12);
    assertEquals(
        before + 2,
        mempool.revalidationPasses(),
        "without the block's spent inputs the no-op claim is unsound — full pass runs");
  }

  // ---- the counters must form a complete accounting, or the emitted ratio lies ------------------

  /**
   * The {@code REVALIDATE(incremental)} trace line reports {@code noopVerdicts} alongside the full
   * pass it is emitted from, so an operator can read the fast path's hit ratio off a live node.
   * That ratio is only meaningful if the two counters partition the calls: every {@code
   * pruneConfirmed} must advance <b>exactly one</b> of them.
   *
   * <p>Why this is a regression and not a unit nicety: on 2026-09-01 the leios producer ran with
   * {@code -Dcardano.bean.mempool.reval.noop} armed and nothing logged either counter, so an armed
   * mitigation was indistinguishable from a disarmed one and "is reconciliation the forge-blind
   * cost?" could not be answered from production. A counter pair that double-counts (or misses)
   * would reintroduce exactly that blindness while looking like an answer.
   */
  @Test
  @DisplayName("(+) every pruneConfirmed advances exactly one of {passes, noopVerdicts}")
  void theCountersPartitionEveryReconciliation() {
    Map<Transaction.Input, UtxoEntry> base = seededBase(32);
    Mempool mempool = new Mempool(base, null, -1, 1 << 20);
    mempool.setRevalNoopDetector(true);
    mempool.setRevalShadowEvery(0); // no shadow pass: keep the partition unambiguous
    mempool.setCurrentSlot(10);
    for (int i = 0; i < 5; i++) {
      assertInstanceOf(Mempool.Accepted.class, mempool.admit(standaloneTx(input(i))));
    }

    long slot = 11;
    for (int round = 0; round < 6; round++) {
      long passesBefore = mempool.revalidationPasses();
      long noopsBefore = mempool.revalNoopVerdicts();

      if (round % 2 == 0) {
        // A foreign block — nothing held is touched, so the fast path is sound and must be taken.
        Transaction.Input foreignSpent = new Transaction.Input(input(20 + round), 0);
        byte[] foreignId = input(90 + round);
        applyBlockToBase(base, foreignId, List.of(foreignSpent));
        mempool.pruneConfirmed(List.of(foreignId), List.of(foreignSpent), slot++);
      } else {
        // No spent-input set — the no-op claim is unsound, so the full pass must run.
        mempool.pruneConfirmed(List.of(input(90 + round)), null, slot++);
      }

      long passes = mempool.revalidationPasses() - passesBefore;
      long noops = mempool.revalNoopVerdicts() - noopsBefore;
      assertEquals(
          1,
          passes + noops,
          "round "
              + round
              + ": exactly one counter must advance (got passes="
              + passes
              + " noops="
              + noops
              + ") — the reported hit ratio depends on this partition");
    }

    assertEquals(
        0,
        mempool.revalShadowDivergences(),
        "shadowDiv is emitted as a soundness alarm and must stay 0");
  }

  // ---- every reason a held verdict can flip must force the full pass ---------------------------

  @Test
  @DisplayName("(+) a block double-spending a held tx's input falls back and drops it")
  void aBlockSpendingAHeldInputFallsBackAndDrops() {
    Map<Transaction.Input, UtxoEntry> base = seededBase(8);
    Mempool mempool = new Mempool(base, null, -1, 1 << 20);
    mempool.setRevalNoopDetector(true);
    mempool.setCurrentSlot(10);
    byte[] held = standaloneTx(input(0));
    byte[] bystander = standaloneTx(input(1));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(held));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(bystander));

    // A foreign tx spent the same input on-chain (the flood race bean measured): base loses it.
    Transaction.Input contested = new Transaction.Input(input(0), 0);
    long before = mempool.revalidationPasses();
    applyBlockToBase(base, input(99), List.of(contested));
    mempool.pruneConfirmed(List.of(input(99)), List.of(contested), 11);

    assertEquals(before + 1, mempool.revalidationPasses(), "a watched input hit ⇒ full pass");
    assertFalse(mempool.hasTx(txidOf(held)), "the double-spent held tx is dropped");
    assertTrue(mempool.hasTx(txidOf(bystander)), "the untouched tx survives");
  }

  @Test
  @DisplayName("(+) a block confirming a held tx falls back, drains it, and keeps its child")
  void aBlockConfirmingAHeldTxFallsBackAndDrains() {
    Map<Transaction.Input, UtxoEntry> base = seededBase(8);
    Mempool mempool = new Mempool(base, null, -1, 1 << 20);
    mempool.setRevalNoopDetector(true);
    mempool.setCurrentSlot(10);
    byte[] parent = standaloneTx(input(0));
    byte[] parentId = txidOf(parent);
    byte[] child = standaloneTx(parentId); // spends (parent, 0)
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(parent));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(child));

    // The parent lands on-chain: the fold removes its spent input and adds its produced output.
    long before = mempool.revalidationPasses();
    Transaction.Input parentSpent = new Transaction.Input(input(0), 0);
    applyBlockToBase(base, parentId, List.of(parentSpent));
    mempool.pruneConfirmed(List.of(parentId), List.of(parentSpent), 11);

    assertEquals(before + 1, mempool.revalidationPasses(), "a confirmed held id ⇒ full pass");
    assertFalse(mempool.hasTx(parentId), "the confirmed parent drains");
    assertTrue(
        mempool.hasTx(txidOf(child)),
        "the child still resolves — the parent's output moved from the overlay into the base");
  }

  @Test
  @DisplayName("(+) an expiring validity interval falls back and drops exactly at its bound")
  void anExpiringHeldTxFallsBackAndDrops() {
    Map<Transaction.Input, UtxoEntry> base = seededBase(8);
    Mempool mempool = new Mempool(base, null, -1, 1 << 20);
    mempool.setRevalNoopDetector(true);
    mempool.setCurrentSlot(50);
    byte[] expiring = standaloneTx(input(0), -1, 100); // invalid_hereafter 100
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(expiring));

    // Judged at tip+1 (OWNER 2026-11-02): a block at 98 judges at 99, one at 99 judges at 100.
    long before = mempool.revalidationPasses();
    mempool.pruneConfirmed(List.of(input(99)), List.of(), 98);
    assertEquals(before, mempool.revalidationPasses(), "at slot 99 the bound has not hit");
    assertTrue(mempool.hasTx(txidOf(expiring)));

    mempool.pruneConfirmed(List.of(input(98)), List.of(), 99);
    assertEquals(before + 1, mempool.revalidationPasses(), "slot >= invalid_hereafter ⇒ full pass");
    assertFalse(mempool.hasTx(txidOf(expiring)), "expired exactly as the full pass decides");
  }

  @Test
  @DisplayName("(+) the TTL backstop falls back and drops — the fast path must not mask it")
  void anAgedOutHeldTxFallsBackAndDrops() {
    Map<Transaction.Input, UtxoEntry> base = seededBase(8);
    Mempool mempool = new Mempool(base, null, -1, 1 << 20);
    mempool.setRevalNoopDetector(true);
    mempool.setMaxAgeSlots(10);
    mempool.setCurrentSlot(0);
    byte[] tx = standaloneTx(input(0));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(tx));

    long before = mempool.revalidationPasses();
    mempool.pruneConfirmed(List.of(input(99)), List.of(), 5);
    assertEquals(before, mempool.revalidationPasses(), "inside the age window: no rescan");
    assertTrue(mempool.hasTx(txidOf(tx)));

    mempool.pruneConfirmed(List.of(input(98)), List.of(), 100);
    assertEquals(before + 1, mempool.revalidationPasses(), "aged out ⇒ full pass");
    assertFalse(mempool.hasTx(txidOf(tx)), "the TTL drop the deployed backstop relies on");
  }

  @Test
  @DisplayName("(+) a slot regression below a held invalid_before falls back and drops")
  void aSlotRegressionBelowInvalidBeforeFallsBack() {
    Map<Transaction.Input, UtxoEntry> base = seededBase(8);
    Mempool mempool = new Mempool(base, null, -1, 1 << 20);
    mempool.setRevalNoopDetector(true);
    mempool.setCurrentSlot(50);
    byte[] notYetValidAt10 = standaloneTx(input(0), 30, -1); // invalid_before 30
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(notYetValidAt10));

    // An equal-height reorg can move the tip to a LOWER slot; the full pass re-judges the lower
    // bound there, so the fast path must too.
    long before = mempool.revalidationPasses();
    mempool.pruneConfirmed(List.of(input(99)), List.of(), 10);
    assertEquals(before + 1, mempool.revalidationPasses(), "slot < invalid_before ⇒ full pass");
    assertFalse(mempool.hasTx(txidOf(notYetValidAt10)), "not yet valid at slot 10 — dropped");
  }

  @Test
  @DisplayName("(+) a withdrawal-bearing held tx disables the fast path (account-relevant)")
  void aWithdrawalBearingTxDisablesTheFastPath() {
    LedgerState ls = new LedgerState();
    // A test-ring key: the withdrawal it authorises carries its real witness (HC29).
    Credential cred = Credential.keyHash(MempoolTxs.keyHash(0xAA));
    ls.seedDelegations(Map.of(cred, new byte[28]));
    ls.seedRewards(Map.of(cred, 5_000L));
    byte[] account = new byte[29];
    account[0] = (byte) 0xE0;
    System.arraycopy(MempoolTxs.keyHash(0xAA), 0, account, 1, 28);

    Map<Transaction.Input, UtxoEntry> base = seededBase(8);
    Mempool mempool = new Mempool(base, new ProtocolParams(0, 0), 0, 1 << 20);
    mempool.setRewardAccounts(ls);
    mempool.setRevalNoopDetector(true);
    mempool.setCurrentSlot(10);
    Transaction withdrawal =
        new Transaction(
            fill(32, 0x77),
            List.of(new Transaction.Input(input(0), 0)),
            List.of(new Transaction.Output(fill(29, 0x60), Transaction.Value.ada(COIN + 5_000L))),
            0L,
            5_000L,
            0L,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            Transaction.ValidityInterval.ALWAYS,
            MultiAsset.EMPTY,
            List.of(),
            -1,
            -1, // current_treasury_value: none (0 would declare one, G3)
            List.of(),
            List.of(new Transaction.Withdrawal(account, 5_000L)));
    assertTrue(
        mempool.add(MempoolTxs.signedOf(withdrawal)),
        "the withdrawal drains its account exactly — admitted");

    // The #204 drain rule is live account state; the indices cannot see a boundary credit, so an
    // account-relevant pool must always take the full pass.
    long before = mempool.revalidationPasses();
    mempool.pruneConfirmed(List.of(input(99)), List.of(), 11);
    assertEquals(before + 1, mempool.revalidationPasses(), "account-relevant held ⇒ full pass");
    assertEquals(1, mempool.size(), "and the untouched withdrawal is kept");
  }

  // ---- the shadow verify ------------------------------------------------------------------------

  @Test
  @DisplayName("(+) shadow verify: the full pass agrees with every no-op verdict")
  void theShadowVerifyRunsTheFullPassAndAgrees() {
    Map<Transaction.Input, UtxoEntry> base = seededBase(16);
    Mempool mempool = new Mempool(base, null, -1, 1 << 20);
    mempool.setRevalNoopDetector(true);
    mempool.setRevalShadowEvery(1); // shadow every no-op verdict
    mempool.setCurrentSlot(10);
    for (int i = 0; i < 4; i++) {
      assertInstanceOf(Mempool.Accepted.class, mempool.admit(standaloneTx(input(i))));
    }

    long before = mempool.revalidationPasses();
    Transaction.Input foreignSpent = new Transaction.Input(input(10), 0);
    applyBlockToBase(base, input(99), List.of(foreignSpent));
    mempool.pruneConfirmed(List.of(input(99)), List.of(foreignSpent), 11);

    assertEquals(before + 1, mempool.revalidationPasses(), "the shadow RAN the full pass");
    assertEquals(4, mempool.size(), "and it dropped nothing");
    assertEquals(0, mempool.revalShadowDivergences(), "the fast path and the full pass agree");
  }

  @Test
  @DisplayName("(+) shadow verify: a violated caller contract is caught, counted, and corrected")
  void theShadowVerifyCatchesAViolatedContract() {
    Map<Transaction.Input, UtxoEntry> base = seededBase(8);
    Mempool mempool = new Mempool(base, null, -1, 1 << 20);
    mempool.setRevalNoopDetector(true);
    mempool.setRevalShadowEvery(1);
    mempool.setCurrentSlot(10);
    byte[] held = standaloneTx(input(0));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(held));

    // Violate the contract deliberately: the block spent a held tx's input, but the caller passes
    // an EMPTY spend set. The fast path is lied into a no-op verdict; the shadow's full pass
    // drops the tx and the divergence is counted — never a crash.
    base.remove(new Transaction.Input(input(0), 0));
    mempool.pruneConfirmed(List.of(input(99)), List.of(), 11);

    assertEquals(1, mempool.revalShadowDivergences(), "the shadow caught the lie");
    assertFalse(mempool.hasTx(txidOf(held)), "and the state ends CORRECT (full-pass outcome)");
  }

  // ---- randomized lockstep equivalence: detector on == detector off ----------------------------

  @Test
  @DisplayName("(+) randomized blocks: detector-on tracks detector-off exactly")
  void randomizedLockstepEquivalence() {
    for (long seed : new long[] {1L, 7L, 42L}) {
      runLockstep(seed);
    }
  }

  private void runLockstep(long seed) {
    Random rng = new Random(seed);
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    for (int i = 0; i < 400; i++) {
      base.put(new Transaction.Input(input(i), 0), UtxoEntry.ofCoin(COIN));
    }
    // BOTH mempools layer over the SAME live base (neither ever writes it — OverlayUtxoMap).
    Mempool on = new Mempool(base, null, -1, 1 << 24);
    on.setRevalNoopDetector(true);
    Mempool off = new Mempool(base, null, -1, 1 << 24);
    long slot = 10;
    on.setCurrentSlot(slot);
    off.setCurrentSlot(slot);
    on.setMaxAgeSlots(64);
    off.setMaxAgeSlots(64);

    List<byte[]> heldCbor = new ArrayList<>();
    Set<Integer> freeBase = new HashSet<>();
    for (int i = 0; i < 400; i++) {
      freeBase.add(i);
    }
    List<Transaction.Input> probes = new ArrayList<>();
    int nextForeign = 1000;

    for (int step = 0; step < 160; step++) {
      int roll = rng.nextInt(100);
      if (roll < 45 && !freeBase.isEmpty()) {
        // ADMIT into both — sometimes expiring, sometimes chained onto a held tx.
        int idx = freeBase.iterator().next();
        freeBase.remove(idx);
        byte[] cbor;
        if (rng.nextInt(4) == 0 && !heldCbor.isEmpty()) {
          cbor = standaloneTx(txidOf(heldCbor.get(rng.nextInt(heldCbor.size()))));
        } else if (rng.nextInt(3) == 0) {
          cbor = standaloneTx(input(idx), -1, slot + 1 + rng.nextInt(24)); // expiring
        } else {
          cbor = standaloneTx(input(idx));
        }
        boolean a = on.admit(cbor) instanceof Mempool.Accepted;
        boolean b = off.admit(cbor) instanceof Mempool.Accepted;
        assertEquals(b, a, "admit divergence seed=" + seed + " step=" + step);
        if (a && !contains(heldCbor, cbor)) {
          heldCbor.add(cbor);
          probes.add(new Transaction.Input(txidOf(cbor), 0));
        }
      } else {
        // A BLOCK: foreign, confirming a held tx, or double-spending a held input.
        slot += 1 + rng.nextInt(3);
        List<byte[]> ids = new ArrayList<>();
        List<Transaction.Input> spends = new ArrayList<>();
        int kind = rng.nextInt(3);
        if (kind == 1 && !heldCbor.isEmpty()) {
          byte[] victim = heldCbor.get(rng.nextInt(heldCbor.size())); // confirm it
          ids.add(txidOf(victim));
          Transaction.Input spent = Mempool.Tx.decode(victim).transaction().readInputs().get(0);
          spends.add(spent);
          base.remove(spent);
          base.put(new Transaction.Input(txidOf(victim), 0), UtxoEntry.ofCoin(COIN));
        } else if (kind == 2 && !heldCbor.isEmpty()) {
          byte[] victim = heldCbor.get(rng.nextInt(heldCbor.size())); // double-spend its input
          Transaction.Input spent = Mempool.Tx.decode(victim).transaction().readInputs().get(0);
          ids.add(input(nextForeign));
          spends.add(spent);
          base.remove(spent);
          base.put(new Transaction.Input(input(nextForeign), 0), UtxoEntry.ofCoin(COIN));
          nextForeign++;
        } else {
          ids.add(input(nextForeign)); // fully foreign
          Transaction.Input spent = new Transaction.Input(input(300 + rng.nextInt(100)), 0);
          spends.add(spent);
          base.remove(spent);
          base.put(new Transaction.Input(input(nextForeign), 0), UtxoEntry.ofCoin(COIN));
          nextForeign++;
        }
        on.pruneConfirmed(ids, spends, slot);
        off.pruneConfirmed(ids, spends, slot);
      }
      assertLockstep(on, off, probes, seed, step);
    }
  }

  private static boolean contains(List<byte[]> list, byte[] cbor) {
    for (byte[] b : list) {
      if (Arrays.equals(b, cbor)) {
        return true;
      }
    }
    return false;
  }

  private static void assertLockstep(
      Mempool on, Mempool off, List<Transaction.Input> probes, long seed, int step) {
    String where = " (seed=" + seed + " step=" + step + ")";
    assertEquals(off.size(), on.size(), "size" + where);
    assertEquals(off.currentSlot(), on.currentSlot(), "slot" + where);
    List<Mempool.Tx> a = on.snapshot();
    List<Mempool.Tx> b = off.snapshot();
    for (int i = 0; i < a.size(); i++) {
      assertTrue(
          Arrays.equals(a.get(i).transaction().txId(), b.get(i).transaction().txId()),
          "held order" + where);
    }
    for (Transaction.Input probe : probes) {
      assertEquals(
          off.resolvesInWorking(probe), on.resolvesInWorking(probe), "working @" + probe + where);
    }
  }

  // ---- helpers ----------------------------------------------------------------------------------

  private static Map<Transaction.Input, UtxoEntry> seededBase(int n) {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    for (int i = 0; i < n; i++) {
      base.put(new Transaction.Input(input(i), 0), UtxoEntry.ofCoin(COIN));
    }
    // extra inputs for foreign blocks to spend
    for (int i = 10; i < 30; i++) {
      base.put(new Transaction.Input(input(i), 0), UtxoEntry.ofCoin(COIN));
    }
    return base;
  }

  /** Simulate the UTxO fold of one adopted block: remove its spends, add its produced output. */
  private static void applyBlockToBase(
      Map<Transaction.Input, UtxoEntry> base, byte[] blockTxId, List<Transaction.Input> spends) {
    for (Transaction.Input spent : spends) {
      base.remove(spent);
    }
    base.put(new Transaction.Input(blockTxId, 0), UtxoEntry.ofCoin(COIN));
  }

  private static byte[] txidOf(byte[] cbor) {
    return Mempool.Tx.decode(cbor).transaction().txId();
  }

  private static byte[] input(int i) {
    byte[] id = new byte[32];
    id[0] = (byte) i;
    id[1] = (byte) (i >> 8);
    id[2] = (byte) (i >> 16);
    return id;
  }

  private static byte[] standaloneTx(byte[] inputId) {
    return standaloneTx(inputId, -1, -1);
  }

  /**
   * A standalone Conway tx spending (inputId, 0) into a no-credential output (no witness needed),
   * optionally carrying invalid_before (body key 8) and/or invalid_hereafter (body key 3).
   */
  private static byte[] standaloneTx(byte[] inputId, long invalidBefore, long invalidHereafter) {
    int keys = 3 + (invalidHereafter >= 0 ? 1 : 0) + (invalidBefore >= 0 ? 1 : 0);
    CborWriter w =
        new CborWriter()
            .writeMapHeader(keys)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(MempoolTxs.spenderAddress()) // spent later: the spender signs (F4)
            .writeUInt(1)
            .writeUInt(COIN)
            .writeUInt(2)
            .writeUInt(0);
    if (invalidHereafter >= 0) {
      w.writeUInt(3).writeUInt(invalidHereafter);
    }
    if (invalidBefore >= 0) {
      w.writeUInt(8).writeUInt(invalidBefore);
    }
    byte[] body = w.toByteArray();
    byte[] wits = MempoolTxs.spenderWitnessSet(body);
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
