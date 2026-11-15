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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.BlockPacker;
import com.zw3rk.bean.consensus.ForgeTelemetrySink;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.era.Era;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongFunction;
import org.junit.jupiter.api.Test;

/**
 * Regression (BEAN-AR-20260818-04) — the forge must re-check every candidate's <b>validity
 * interval</b> against the slot it is forging.
 *
 * <p><b>The rule.</b> Upstream {@code inInterval} (cardano-ledger 9edd1c66, {@code
 * eras/allegra/impl/src/Cardano/Ledger/Allegra/Scripts.hs:504-509}) is {@code bottom <= slot && slot
 * < top}, an absent bound unconstrained; {@code validateOutsideValidityIntervalUTxO} ({@code
 * eras/allegra/impl/src/Cardano/Ledger/Allegra/Rules/Utxo.hs:175,235-237}) applies it at the
 * containing <b>block's</b> slot, and Conway inherits it. So a body carrying a transaction whose
 * interval does not contain the block's slot is a block every stock node rejects.
 *
 * <p><b>The defect.</b> bean checked the interval at mempool admission ({@code
 * Mempool.requireValidityInterval} against {@code effectiveSlot()}) and in {@code revalidate}, whose
 * only production callers are block-adoption events. Across a quiet window — no block adopted between
 * admission and expiry — nothing pruned, {@code setCurrentSlot} advanced the clock without pruning,
 * and the forge path ({@code productionForgeBodySupplier} → {@code packForForgeRechecked} → {@code
 * retainForgeable}) never consulted the interval at all. A transaction admitted with a short
 * remaining TTL was therefore signed into a block past its {@code invalid_hereafter}; bean folds its
 * own block byte-exact, so the divergence landed silently.
 *
 * <p>Both directions are pinned deliberately: this is a live block producer, and a drop rule that is
 * one slot too eager silently stops forging. A transaction valid AT the forging slot must still be
 * packed.
 */
final class Regression_ar04_forge_validity_interval_at_slot {

  /** invalid_hereafter of the expiring fixture transaction. */
  private static final long TTL = 100L;

  @Test
  void aTransactionValidAtTheForgingSlotIsStillPacked() {
    byte[] input = filled(32, 0x01);
    Mempool mempool = mempoolWith(txWithInterval(input, -1, TTL));
    LongFunction<List<RawTx>> forge = supplier(mempool);

    // slot < invalid_hereafter ⇒ inside the interval ⇒ forgeable. The last valid slot is TTL-1.
    assertEquals(1, forge.apply(0L).size(), "a tx with slots to spare is packed");
    assertEquals(
        1,
        forge.apply(TTL - 1).size(),
        "the last slot the interval contains is still a forgeable slot — the drop rule must not be"
            + " one slot early, or the producer silently stops forging");
  }

  @Test
  void aTransactionExpiredAtTheForgingSlotIsDropped() {
    byte[] input = filled(32, 0x02);
    Mempool mempool = mempoolWith(txWithInterval(input, -1, TTL));
    LongFunction<List<RawTx>> forge = supplier(mempool);

    assertTrue(
        forge.apply(TTL).isEmpty(),
        "slot == invalid_hereafter is OUTSIDE the interval (upstream: slot < top) — forging it"
            + " builds a block every stock node rejects");
    assertTrue(forge.apply(TTL + 500).isEmpty(), "and it stays dropped for every later slot");
    assertEquals(
        1, mempool.size(), "the drop is a forge-time decision; the mempool itself is untouched");
  }

  @Test
  void aNotYetValidTransactionIsDroppedUntilItsStartSlot() {
    byte[] input = filled(32, 0x03);
    Mempool mempool = mempoolWith(txWithInterval(input, 50L, -1));
    LongFunction<List<RawTx>> forge = supplier(mempool);

    assertTrue(forge.apply(49L).isEmpty(), "slot < invalid_before is outside the interval");
    assertEquals(
        1, forge.apply(50L).size(), "slot == invalid_before is INSIDE it (upstream: bottom <= slot)");
  }

  /**
   * The filter runs on the snapshot <em>before</em> packing, so the body is filled with the
   * transactions that are actually forgeable rather than leaving the expired one's place empty.
   */
  @Test
  void anExpiredTransactionDoesNotDisplaceAForgeableOne() {
    byte[] expiringInput = filled(32, 0x04);
    byte[] liveInput = filled(32, 0x05);
    byte[] expiring = txWithInterval(expiringInput, -1, TTL);
    byte[] live = txWithInterval(liveInput, -1, -1);
    Mempool mempool = mempoolWith(expiring, live);
    assertEquals(2, mempool.size(), "precondition: both are held");

    List<RawTx> body = supplier(mempool).apply(TTL);

    assertEquals(1, body.size(), "only the transaction whose interval contains the slot is packed");
    assertArrayEquals(
        mempool.forgeSnapshot().get(1).rawBody(),
        body.get(0).body(),
        "the survivor is the always-valid transaction, not the expired one");
  }

  // ── harness ───────────────────────────────────────────────────────────────────────────────────

  private static LongFunction<List<RawTx>> supplier(Mempool mempool) {
    return ProducerWiring.productionForgeBodySupplier(
        mempool,
        new AtomicBoolean(),
        () -> new BlockPacker.Limits(1 << 20, 0, 0),
        () -> Era.CONWAY.protocolMajorLow(),
        null,
        null,
        new AtomicReference<>(List.of()),
        new AtomicReference<>(ForgeTelemetrySink.DIRECT));
  }

  private static Mempool mempoolWith(byte[]... txs) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    List<Mempool.Tx> decoded = new ArrayList<>();
    for (byte[] raw : txs) {
      Mempool.Tx tx = Mempool.Tx.decode(raw);
      decoded.add(tx);
      for (Transaction.Input in : tx.transaction().readInputs()) {
        tip.put(in, UtxoEntry.ofCoin(5_000));
      }
    }
    // A tip at 49 (judged at 50, tip+1) admits every candidate here (invalid_before 50, TTL 100):
    // the point of this regression is what happens AFTER admission, when the forge judges at its
    // own slot. (It used to rely on slot -1 skipping the check; Origin now judges at slot 0.)
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
    mempool.setCurrentSlot(49);
    for (Mempool.Tx tx : decoded) {
      assertTrue(mempool.add(tx), "fixture: the mempool admits the candidate");
    }
    return mempool;
  }

  /**
   * A one-input, one-output transaction with the requested validity interval; a negative bound is
   * omitted from the body entirely (tx_body key 8 = invalid_before, key 3 = invalid_hereafter).
   */
  private static byte[] txWithInterval(byte[] inputId, long invalidBefore, long invalidHereafter) {
    int keys = 3 + (invalidHereafter >= 0 ? 1 : 0) + (invalidBefore >= 0 ? 1 : 0);
    CborWriter body =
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
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10))
            .writeUInt(1)
            .writeUInt(5_000)
            .writeUInt(2)
            .writeUInt(0);
    if (invalidHereafter >= 0) {
      body.writeUInt(3).writeUInt(invalidHereafter);
    }
    if (invalidBefore >= 0) {
      body.writeUInt(8).writeUInt(invalidBefore);
    }
    byte[] wits = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body.toByteArray())
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }
}
