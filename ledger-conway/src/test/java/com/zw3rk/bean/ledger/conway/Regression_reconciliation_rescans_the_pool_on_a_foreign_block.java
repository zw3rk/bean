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
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Reconciliation: every adopted block revalidates the pool through the full pass. A foreign block
 * drops nothing held but still advances the validity-interval clock and keeps the working view
 * (whose base IS the live view) visibly consistent; every reason a held verdict can flip —
 * double-spend, confirmation, expiry, TTL, slot regression, account-relevant state — forces the
 * pass and settles exactly where the full revalidation decides.
 */
final class Regression_reconciliation_rescans_the_pool_on_a_foreign_block {

  private static final long COIN = 2_000_000L;

  @Test
  @DisplayName("(+) a foreign block keeps the held set while the clock advances")
  void aForeignBlockKeepsTheHeldSet() {
    Map<Transaction.Input, UtxoEntry> base = seededBase(32);
    Mempool mempool = new Mempool(base, null, -1, 1 << 20);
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

    assertEquals(passesBefore + 1, mempool.revalidationPasses(), "reconciliation runs the full pass");
    assertEquals(5, mempool.size(), "nothing held was touched, nothing drops");
    // Judged at the successor of the new tip (tip+1, OWNER 2026-11-02).
    assertEquals(12, mempool.currentSlot(), "the validity-interval clock still advances");

    // The base is the LIVE view, so the rebuilt overlay sees the block's spends and produces.
    assertFalse(
        mempool.resolvesInWorking(foreignSpent), "the block's spend is visible after the rebuild");
    assertTrue(
        mempool.resolvesInWorking(new Transaction.Input(foreignId, 0)),
        "the block's produced output is visible after the rebuild");

    // And admission still chains correctly afterwards.
    assertInstanceOf(
        Mempool.Accepted.class,
        mempool.admit(standaloneTx(txidOf(standaloneTx(input(0))))),
        "a child of a held tx still admits afterwards");
  }

  @Test
  @DisplayName("(-) without the block's spent inputs the full pass still runs")
  void missingSpendsStillRunTheFullPass() {
    Map<Transaction.Input, UtxoEntry> base = seededBase(8);
    Mempool mempool = new Mempool(base, null, -1, 1 << 20);
    mempool.setCurrentSlot(10);
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(standaloneTx(input(0))));

    long before = mempool.revalidationPasses();
    mempool.pruneConfirmed(List.of(input(99)), List.of(), 11);
    assertEquals(before + 1, mempool.revalidationPasses(), "the full pass runs");

    mempool.pruneConfirmed(List.of(input(98)), null, 12);
    assertEquals(
        before + 2, mempool.revalidationPasses(), "a null spent set still runs the full pass");
  }

  // ---- every reason a held verdict can flip runs the full pass ----------------------------------

  @Test
  @DisplayName("(+) a block double-spending a held tx's input falls back and drops it")
  void aBlockSpendingAHeldInputFallsBackAndDrops() {
    Map<Transaction.Input, UtxoEntry> base = seededBase(8);
    Mempool mempool = new Mempool(base, null, -1, 1 << 20);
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
    mempool.setCurrentSlot(50);
    byte[] expiring = standaloneTx(input(0), -1, 100); // invalid_hereafter 100
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(expiring));

    // Judged at tip+1 (OWNER 2026-11-02): a block at 98 judges at 99, one at 99 judges at 100.
    long before = mempool.revalidationPasses();
    mempool.pruneConfirmed(List.of(input(99)), List.of(), 98);
    assertEquals(before + 1, mempool.revalidationPasses(), "the full pass runs");
    assertTrue(mempool.hasTx(txidOf(expiring)));

    mempool.pruneConfirmed(List.of(input(98)), List.of(), 99);
    assertEquals(before + 2, mempool.revalidationPasses(), "slot >= invalid_hereafter ⇒ full pass");
    assertFalse(mempool.hasTx(txidOf(expiring)), "expired exactly as the full pass decides");
  }

  @Test
  @DisplayName("(+) the TTL backstop falls back and drops — the fast path must not mask it")
  void anAgedOutHeldTxFallsBackAndDrops() {
    Map<Transaction.Input, UtxoEntry> base = seededBase(8);
    Mempool mempool = new Mempool(base, null, -1, 1 << 20);
    mempool.setMaxAgeSlots(10);
    mempool.setCurrentSlot(0);
    byte[] tx = standaloneTx(input(0));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(tx));

    long before = mempool.revalidationPasses();
    mempool.pruneConfirmed(List.of(input(99)), List.of(), 5);
    assertEquals(before + 1, mempool.revalidationPasses(), "the full pass runs");
    assertTrue(mempool.hasTx(txidOf(tx)));

    mempool.pruneConfirmed(List.of(input(98)), List.of(), 100);
    assertEquals(before + 2, mempool.revalidationPasses(), "aged out ⇒ full pass");
    assertFalse(mempool.hasTx(txidOf(tx)), "the TTL drop the deployed backstop relies on");
  }

  @Test
  @DisplayName("(+) a slot regression below a held invalid_before falls back and drops")
  void aSlotRegressionBelowInvalidBeforeFallsBack() {
    Map<Transaction.Input, UtxoEntry> base = seededBase(8);
    Mempool mempool = new Mempool(base, null, -1, 1 << 20);
    mempool.setCurrentSlot(50);
    byte[] notYetValidAt10 = standaloneTx(input(0), 30, -1); // invalid_before 30
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(notYetValidAt10));

    // An equal-height reorg can move the tip to a LOWER slot; the full pass re-judges the lower
    // bound there.
    long before = mempool.revalidationPasses();
    mempool.pruneConfirmed(List.of(input(99)), List.of(), 10);
    assertEquals(before + 1, mempool.revalidationPasses(), "slot < invalid_before ⇒ full pass");
    assertFalse(mempool.hasTx(txidOf(notYetValidAt10)), "not yet valid at slot 10 — dropped");
  }

  @Test
  @DisplayName("(+) a withdrawal-bearing held tx is kept by the full pass")
  void aWithdrawalBearingTxIsKeptByTheFullPass() {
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

    // The #204 drain rule is live account state; the full pass re-checks it.
    long before = mempool.revalidationPasses();
    mempool.pruneConfirmed(List.of(input(99)), List.of(), 11);
    assertEquals(before + 1, mempool.revalidationPasses(), "the full pass runs");
    assertEquals(1, mempool.size(), "and the untouched withdrawal is kept");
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
