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
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.era.Era;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongFunction;
import org.junit.jupiter.api.Test;

/**
 * Regression (M-FORGEDEP, 2026-09-21 review) — a transaction withheld from the forge before packing
 * must take every mempool descendant with it.
 *
 * <p><b>The defect.</b> The forge filters the held snapshot before packing (EB reservation, poison
 * bench, validity interval at the forging slot) and then asks {@code Mempool.retainForgeable} to
 * drop any packed transaction that spends an output of a mempool transaction the body does not
 * carry. But the dependency oracle was handed the <em>filtered</em> list as its view of "the
 * mempool". A withheld parent was no longer in that view, so its child's input was classified as
 * chain-resident and the child was packed alone: the body spends an output that exists nowhere, and
 * every stock node rejects the block with {@code BadInputsUTxO}. The same filtered list fed the EB
 * overflow share, so the child also rode into bean's own announced EB.
 *
 * <p>Chained transactions are the normal output of wallet floods, and a single orphaned leader slot
 * is the most expensive failure a small pool has. Both directions are pinned: an unfiltered chain
 * must still be packed, parent before child, and an unrelated transaction must still ride.
 */
final class Regression_m_forgedep_withheld_parent_withholds_child {

  private static final long SLOT = 1_000L;

  @Test
  void aChildOfAParentExpiredAtTheForgingSlotIsNotPacked() {
    byte[] parent = tx(filled(32, 0x11), -1, SLOT); // invalid_hereafter == forging slot
    byte[] child = spend(parent, -1, -1);
    byte[] grandchild = spend(child, -1, -1);
    Mempool mempool = mempoolWith(List.of(filled(32, 0x11)), parent, child, grandchild);

    List<RawTx> body = supplier(mempool, null, new AtomicReference<>()).apply(SLOT);

    assertTrue(
        body.isEmpty(),
        "the parent is outside its interval at the forging slot; its child and grandchild spend an"
            + " output no packed transaction creates — packing them is BadInputsUTxO. Packed "
            + body.size());
    assertEquals(3, mempool.size(), "the withholding is a forge-time decision only");
  }

  @Test
  void aChildOfAnEbReservedParentRidesNeitherTheRbNorTheEbOverflow() {
    byte[] parent = tx(filled(32, 0x21), -1, -1);
    byte[] child = spend(parent, -1, -1);
    Mempool mempool = mempoolWith(List.of(filled(32, 0x21)), parent, child);
    byte[] reservedId = txId(parent);
    AtomicReference<List<Mempool.Tx>> overflow = new AtomicReference<>();

    List<RawTx> body =
        supplier(mempool, (id, slot) -> Arrays.equals(id, reservedId), overflow).apply(SLOT);

    assertTrue(
        body.isEmpty(),
        "the parent exists only in an uncertified EB; an RB carrying its child alone spends an"
            + " output the ledger does not hold. Packed "
            + body.size());
    assertTrue(
        overflow.get().isEmpty(),
        "the child must not ride into bean's own EB either; overflow held "
            + overflow.get().size());
  }

  @Test
  void anUnfilteredChainIsPackedParentFirst() {
    byte[] parent = tx(filled(32, 0x31), -1, -1);
    byte[] child = spend(parent, -1, -1);
    Mempool mempool = mempoolWith(List.of(filled(32, 0x31)), parent, child);

    List<RawTx> body = supplier(mempool, null, new AtomicReference<>()).apply(SLOT);

    assertEquals(2, body.size(), "nothing is withheld, so both ride");
    assertArrayEquals(Mempool.Tx.decode(parent).rawBody(), body.get(0).body(), "parent first");
    assertArrayEquals(Mempool.Tx.decode(child).rawBody(), body.get(1).body(), "child second");
  }

  @Test
  void anUnrelatedTransactionStillRidesWhenAChainIsWithheld() {
    byte[] parent = tx(filled(32, 0x41), -1, SLOT);
    byte[] child = spend(parent, -1, -1);
    byte[] unrelated = tx(filled(32, 0x42), -1, -1);
    Mempool mempool =
        mempoolWith(List.of(filled(32, 0x41), filled(32, 0x42)), parent, child, unrelated);

    List<RawTx> body = supplier(mempool, null, new AtomicReference<>()).apply(SLOT);

    assertEquals(1, body.size(), "only the independent transaction is forgeable");
    assertArrayEquals(Mempool.Tx.decode(unrelated).rawBody(), body.get(0).body());
  }

  // ── harness ───────────────────────────────────────────────────────────────────────────────────

  private static LongFunction<List<RawTx>> supplier(
      Mempool mempool,
      ProducerWiring.ReservedTxPredicate reserved,
      AtomicReference<List<Mempool.Tx>> overflow) {
    return ProducerWiring.productionForgeBodySupplier(
        mempool,
        new AtomicBoolean(),
        () -> new BlockPacker.Limits(1 << 20, 0, 0),
        () -> Era.CONWAY.protocolMajorLow(),
        null,
        reserved,
        overflow,
        new AtomicReference<>(ForgeTelemetrySink.DIRECT));
  }

  /** A mempool whose tip holds only {@code chainInputs} (index 0); chained txs resolve in-pool. */
  private static Mempool mempoolWith(List<byte[]> chainInputs, byte[]... txs) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (byte[] id : chainInputs) {
      tip.put(new Transaction.Input(id, 0), UtxoEntry.ofCoin(5_000));
    }
    // slot -1 ("unknown"): admission's interval check is a no-op, as in the AR-04 regression.
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
    for (byte[] raw : txs) {
      Mempool.Result admitted = mempool.admit(raw);
      assertTrue(
          admitted instanceof Mempool.Accepted, "fixture: the mempool admits it: " + admitted);
    }
    assertEquals(txs.length, mempool.size(), "fixture: every candidate is held");
    return mempool;
  }

  private static byte[] txId(byte[] raw) {
    return Mempool.Tx.decode(raw).transaction().txId();
  }

  /** {@code script_all []}: an always-true native script, so a chained spend needs no keys. */
  private static final byte[] ALWAYS =
      new CborWriter().writeArrayHeader(2).writeUInt(1).writeArrayHeader(0).toByteArray();

  /** An enterprise script address (header 0x70, network 0) locked by {@link #ALWAYS}. */
  private static byte[] alwaysAddress() {
    byte[] tagged = new byte[ALWAYS.length + 1]; // script hash = blake2b-224(0x00 ‖ script)
    System.arraycopy(ALWAYS, 0, tagged, 1, ALWAYS.length);
    byte[] address = new byte[29];
    address[0] = 0x70;
    System.arraycopy(Blake2b.hash224(tagged), 0, address, 1, 28);
    return address;
  }

  private static byte[] tx(byte[] inputId, long invalidBefore, long invalidHereafter) {
    return tx(inputId, invalidBefore, invalidHereafter, false);
  }

  /** Spends {@code parent#0}, carrying {@link #ALWAYS} to unlock it. */
  private static byte[] spend(byte[] parent, long invalidBefore, long invalidHereafter) {
    return tx(txId(parent), invalidBefore, invalidHereafter, true);
  }

  /**
   * Spends {@code inputId#0} into one 5 000-lovelace {@link #alwaysAddress} output at zero fee; a
   * negative bound is omitted. A spend of an in-pool output ({@code chained}) carries the script.
   */
  private static byte[] tx(
      byte[] inputId, long invalidBefore, long invalidHereafter, boolean chained) {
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
            .writeBytes(alwaysAddress())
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
    byte[] wits =
        chained
            ? new CborWriter()
                .writeMapHeader(1)
                .writeUInt(1)
                .writeArrayHeader(1)
                .writeEncoded(ALWAYS)
                .toByteArray()
            : new CborWriter().writeMapHeader(0).toByteArray();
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
    Arrays.fill(a, (byte) b);
    return a;
  }
}
