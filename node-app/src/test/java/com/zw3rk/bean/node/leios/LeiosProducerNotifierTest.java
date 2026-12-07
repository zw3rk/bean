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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TransactionRef;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosBlockNotify;
import com.zw3rk.bean.network.protocols.leios.LeiosFetch;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * T2.1 (producer side) / T2.3 — {@link LeiosProducerNotifier}: on a forge tick it maps the
 * mempool's neutral transaction references into an EB under the byte budget and publishes it to the
 * {@link LeiosProducerStore} (so it is announced + served). An empty mempool yields no EB.
 */
final class LeiosProducerNotifierTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] standaloneTx(byte[] inputId, long coin) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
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
            .writeUInt(coin)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    byte[] wits = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static Mempool mempoolWith(byte[]... inputIds) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (byte[] in : inputIds) {
      tip.put(new Transaction.Input(in, 0), UtxoEntry.ofCoin(5000));
    }
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
    for (byte[] in : inputIds) {
      mempool.add(Mempool.Tx.decode(standaloneTx(in, 5000)));
    }
    return mempool;
  }

  @Test
  void forgesAndPublishesAnEbFromTheMempool() {
    byte[] in0 = filled(32, 0x0A);
    byte[] in1 = filled(32, 0x0B);
    Mempool mempool = mempoolWith(in0, in1);
    LeiosProducerStore store = new LeiosProducerStore();
    LeiosProducerNotifier notifier =
        new LeiosProducerNotifier(mempool, store, /* maxEbTxBytes */ 1 << 20);

    Optional<EndorserBlock> eb = notifier.onForgeTick(100L);
    assertTrue(eb.isPresent(), "a non-empty mempool yields an EB");
    assertEquals(2, eb.get().referenceCount(), "both txs referenced under the budget");

    // The store now announces the EB and serves its body byte-identically.
    List<LeiosBlockNotify> offers = store.poll(10);
    assertEquals(1, offers.size());
    LeiosBlockNotify.BlockOffer offer = (LeiosBlockNotify.BlockOffer) offers.get(0);
    assertArrayEquals(eb.get().id(), offer.ebHash());
    assertEquals(100L, offer.slot());

    Optional<LeiosFetch.Block> served = store.block(eb.get().id());
    assertTrue(served.isPresent());
    assertArrayEquals(eb.get().encode(), served.get().eb().encode());
    assertEquals(2, served.get().txs().size(), "the referenced tx bodies are served too");
  }

  @Test
  void emptyMempoolYieldsNoEb() {
    Mempool mempool = new Mempool(new HashMap<>(), new ProtocolParams(0, 0), -1, 1 << 20);
    LeiosProducerStore store = new LeiosProducerStore();
    LeiosProducerNotifier notifier = new LeiosProducerNotifier(mempool, store, 1 << 20);
    assertTrue(notifier.onForgeTick(1L).isEmpty(), "no txs ⇒ no EB");
    assertTrue(store.poll(10).isEmpty(), "nothing announced");
  }

  @Test
  void relaxedMempoolYieldsNoEbEvenWhenItHoldsTransactions() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    assertTrue(mempool.admit(standaloneTx(filled(32, 0x0C), 5000)) instanceof Mempool.Accepted);
    assertEquals(1, mempool.size(), "the relaxed path can hold witness-valid transactions");
    LeiosProducerStore store = new LeiosProducerStore();
    LeiosProducerNotifier notifier = new LeiosProducerNotifier(mempool, store, 1 << 20);

    assertTrue(
        notifier.onForgeTick(1L).isEmpty(),
        "a relaxed snapshot-less mempool must not feed EB forging");
    assertTrue(store.poll(10).isEmpty(), "no EB is announced from relaxed mempool contents");
    assertEquals(1, mempool.size(), "the fail-closed gate leaves the mempool untouched");
  }

  @Test
  void respectsTheByteBudget() {
    byte[] in0 = filled(32, 0x0A);
    byte[] in1 = filled(32, 0x0B);
    Mempool mempool = mempoolWith(in0, in1);
    LeiosProducerStore store = new LeiosProducerStore();
    // A tiny budget admits only the first tx (mempool order is preserved, not reordered to fit).
    int oneTx = mempool.snapshot().get(0).size();
    LeiosProducerNotifier notifier = new LeiosProducerNotifier(mempool, store, oneTx);
    EndorserBlock eb = notifier.onForgeTick(7L).orElseThrow();
    assertEquals(1, eb.referenceCount(), "only the first tx fits the budget");
  }

  // ---- H-10: reserve before append; drain only when certification commits ----------------------

  @Test
  void packedTxsStayInMempoolButCannotBePackedTwice() {
    // The former fixture required immediate removal here. That encoded H-10 itself: this method
    // runs before body-size validation, signing and ChainDb append. Reservation supplies the same
    // no-duplicate guarantee without making a failed forge destructive.
    byte[] in0 = filled(32, 0x0A);
    byte[] in1 = filled(32, 0x0B);
    Mempool mempool = mempoolWith(in0, in1);
    LeiosProducerStore store = new LeiosProducerStore();
    LeiosProducerNotifier notifier = new LeiosProducerNotifier(mempool, store, 1 << 20);
    byte[] id0 = mempool.snapshot().get(0).transaction().txId();
    byte[] id1 = mempool.snapshot().get(1).transaction().txId();
    assertEquals(2, mempool.size());

    EndorserBlock eb = notifier.onForgeTick(100L).orElseThrow();
    assertEquals(2, eb.referenceCount(), "both txs packed into the EB");
    assertEquals(2, mempool.size(), "pre-commit EB construction is non-destructive");
    assertTrue(mempool.hasTx(id0) && mempool.hasTx(id1), "both packed txs remain live");
    assertEquals(2, notifier.reservedTransactionCount(), "both packed txs are reserved");
    assertTrue(
        notifier.onForgeTick(101L).isEmpty(), "a live reservation prevents duplicate EB packing");
    assertTrue(store.block(eb.id()).isPresent(), "the reserved EB is still served");
  }

  @Test
  void abortReleasesOnlyThePackedReservationAndKeepsEveryTxLive() {
    byte[] in0 = filled(32, 0x0A);
    byte[] in1 = filled(32, 0x0B);
    Mempool mempool = mempoolWith(in0, in1);
    LeiosProducerStore store = new LeiosProducerStore();
    int oneTx = mempool.snapshot().get(0).size();
    byte[] firstId = mempool.snapshot().get(0).transaction().txId();
    byte[] secondId = mempool.snapshot().get(1).transaction().txId();
    LeiosProducerNotifier notifier = new LeiosProducerNotifier(mempool, store, oneTx);

    EndorserBlock eb = notifier.onForgeTick(7L).orElseThrow();
    assertEquals(1, eb.referenceCount(), "only the first tx fits the budget");
    assertEquals(2, mempool.size(), "reservation removes nothing before certification");
    assertTrue(mempool.hasTx(firstId), "the packed (first) tx stays live");
    assertTrue(mempool.hasTx(secondId), "the unpacked (second) tx stays in the mempool");
    notifier.abort(eb.id());
    assertEquals(0, notifier.reservedTransactionCount(), "abort requeues by releasing reservation");
    assertTrue(
        notifier.onForgeTick(8L).isPresent(), "the aborted tx is immediately forgeable again");
  }

  @Test
  void expiredCommittedReservationBecomesForgeableAgain() {
    Mempool mempool = mempoolWith(filled(32, 0x0A));
    LeiosProducerNotifier notifier =
        new LeiosProducerNotifier(mempool, new LeiosProducerStore(), 1 << 20);
    EndorserBlock eb = notifier.forgeFrom(10, mempool.snapshot(), 12).orElseThrow();
    notifier.commit(eb.id());
    assertTrue(notifier.forgeFrom(12, mempool.snapshot(), 20).isEmpty(), "deadline is inclusive");
    assertTrue(
        notifier.forgeFrom(13, mempool.snapshot(), 20).isPresent(),
        "uncertified tx is requeued after the bounded deadline");
  }

  @Test
  void reservationCapacityNeverEvictsALiveAnnouncement() {
    byte[][] inputs = new byte[65][];
    for (int i = 0; i < inputs.length; i++) {
      inputs[i] = filled(32, i + 1);
    }
    Mempool mempool = mempoolWith(inputs);
    int oneTx = mempool.snapshot().get(0).size();
    LeiosProducerNotifier notifier =
        new LeiosProducerNotifier(mempool, new LeiosProducerStore(), oneTx);
    EndorserBlock first = null;
    for (int i = 0; i < 64; i++) {
      EndorserBlock eb = notifier.forgeFrom(100 + i, mempool.snapshot(), 10_000).orElseThrow();
      if (i == 0) {
        first = eb;
      }
    }
    assertEquals(64, notifier.reservationCount());
    assertTrue(
        notifier.forgeFrom(200, mempool.snapshot(), 10_000).isEmpty(),
        "capacity refuses new work instead of evicting a live duplicate guard");
    assertEquals(64, notifier.reservationCount(), "all existing reservations remain authoritative");

    notifier.abort(first.id());
    assertTrue(
        notifier.forgeFrom(201, mempool.snapshot(), 10_000).isPresent(),
        "releasing one reservation restores bounded forward progress");
    assertEquals(64, notifier.reservationCount());
  }

  @Test
  void emptyMempoolForgeDoesNotTouchTheMempool() {
    // The early-return path (no forgeable txs) calls no remove — a pure no-op on the mempool.
    Mempool mempool = new Mempool(new HashMap<>(), new ProtocolParams(0, 0), -1, 1 << 20);
    LeiosProducerStore store = new LeiosProducerStore();
    LeiosProducerNotifier notifier = new LeiosProducerNotifier(mempool, store, 1 << 20);
    assertTrue(notifier.onForgeTick(1L).isEmpty(), "no txs ⇒ no EB");
    assertEquals(0, mempool.size(), "an empty-mempool forge tick leaves the mempool untouched");
  }

  @Test
  void mapsNeutralReferenceToTheByteExactLeiosWireValue() {
    TransactionRef neutral = new TransactionRef(filled(32, 0x2A), 42);

    EndorserBlock.TxRef wire = LeiosProducerNotifier.toWireReference(neutral);

    assertArrayEquals(neutral.txId(), wire.txHash());
    assertEquals(neutral.size(), wire.txSize());
    assertEquals(
        "a15820" + "2a2a2a2a2a2a2a2a2a2a2a2a2a2a2a2a" + "2a2a2a2a2a2a2a2a2a2a2a2a2a2a2a2a" + "182a",
        HexFormat.of().formatHex(new EndorserBlock(List.of(wire)).encode()),
        "neutral adapter does not change the existing EB CBOR");
  }

  // ---- LEI30-1: the EB stays within the governed execution-unit budgets -------------------------

  /** A standalone tx like {@link #standaloneTx} but declaring {@code (mem, steps)} ex-units. */
  private static byte[] standaloneTxWithExUnits(byte[] inputId, long coin, long mem, long steps) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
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
            .writeUInt(coin)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    byte[] wits =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(5)
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(mem)
            .writeUInt(steps)
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static Mempool.Tx decoded(byte[] standalone) {
    return Mempool.Tx.decode(standalone);
  }

  private static LeiosProducerNotifier notifier() {
    Mempool mempool = new Mempool(new HashMap<>(), new ProtocolParams(0, 0), -1, 1 << 20);
    return new LeiosProducerNotifier(mempool, new LeiosProducerStore(), 1 << 20);
  }

  @Test
  void overBudgetCandidatesAreSkippedButSmallerLaterOnesArePacked() {
    // [big(1000 mem), small(10), small(10)] under mem = 25: the big one is skipped, both small
    // ones pack — in mempool order, exactly like BlockPacker.
    List<Mempool.Tx> candidates =
        List.of(
            decoded(standaloneTxWithExUnits(filled(32, 0xA0), 5000, 1000, 1)),
            decoded(standaloneTxWithExUnits(filled(32, 0xA1), 5000, 10, 1)),
            decoded(standaloneTxWithExUnits(filled(32, 0xA2), 5000, 10, 1)));
    LeiosProducerNotifier notifier = notifier();
    EndorserBlock eb =
        notifier
            .forgeFrom(
                100L, candidates, 10_000L, 1 << 20, WireGeneration.W36, 0L, 25L, Long.MAX_VALUE)
            .orElseThrow();
    assertEquals(2, eb.referenceCount(), "the big tx is skipped, both small ones pack");
  }

  @Test
  void theMemBudgetIsCumulativeAndTheBoundaryIsInclusive() {
    // [10, 10, 5] under mem = 15: the first fits (used 10), the second would reach 20 (skipped),
    // the third reaches exactly 15 (packed).
    List<Mempool.Tx> candidates =
        List.of(
            decoded(standaloneTxWithExUnits(filled(32, 0xB0), 5000, 10, 1)),
            decoded(standaloneTxWithExUnits(filled(32, 0xB1), 5000, 10, 1)),
            decoded(standaloneTxWithExUnits(filled(32, 0xB2), 5000, 5, 1)));
    LeiosProducerNotifier notifier = notifier();
    EndorserBlock eb =
        notifier
            .forgeFrom(
                100L, candidates, 10_000L, 1 << 20, WireGeneration.W36, 0L, 15L, Long.MAX_VALUE)
            .orElseThrow();
    assertEquals(2, eb.referenceCount(), "used 10 + 5: the middle tx is skipped");
  }

  @Test
  void theStepsBudgetBindsIndependentlyOfMem() {
    List<Mempool.Tx> candidates =
        List.of(decoded(standaloneTxWithExUnits(filled(32, 0xC0), 5000, 1, 100)));
    LeiosProducerNotifier notifier = notifier();
    assertTrue(
        notifier
            .forgeFrom(
                100L, candidates, 10_000L, 1 << 20, WireGeneration.W36, 0L, Long.MAX_VALUE, 50L)
            .isEmpty(),
        "100 steps do not fit a 50-step budget even with mem unlimited");
  }

  @Test
  void unlimitedBudgetsPackHugeExUnitsAsBefore() {
    // The MAX_VALUE-delegating overloads must behave exactly as before the budget existed: even
    // absurd declared units pack.
    List<Mempool.Tx> candidates =
        List.of(decoded(standaloneTxWithExUnits(filled(32, 0xD0), 5000, Long.MAX_VALUE, 1)));
    LeiosProducerNotifier notifier = notifier();
    EndorserBlock eb = notifier.forgeFrom(100L, candidates, 10_000L).orElseThrow();
    assertEquals(1, eb.referenceCount(), "unlimited budgets pack everything, as before");
  }

  // AD48 (+): a publish under a live reservation works, and commit then keeps it.
  @Test
  void ad48PublishUnderLiveReservationIsUnaffected() {
    Mempool mempool = mempoolWith(filled(32, 0x0A));
    LeiosProducerStore store = new LeiosProducerStore();
    LeiosProducerNotifier notifier = new LeiosProducerNotifier(mempool, store, 1 << 20);
    LeiosProducerNotifier.UnpublishedEb u =
        notifier.forgeUnpublished(10, mempool.snapshot(), 20, 1 << 20, WireGeneration.W36, 0L, Long.MAX_VALUE, Long.MAX_VALUE).orElseThrow();
    notifier.publish(10, u);
    notifier.commit(u.eb().id());
    assertTrue(store.block(u.eb().id()).isPresent());
  }

  // AD48 (-/regression): a stalled announce past the TTL is refused and nothing is offered; the
  // freed txs are forgeable again.
  @Test
  void ad48StalledPublishPastTheTtlIsRefused() {
    Mempool mempool = mempoolWith(filled(32, 0x0A));
    LeiosProducerStore store = new LeiosProducerStore();
    LeiosProducerNotifier notifier = new LeiosProducerNotifier(mempool, store, 1 << 20);
    LeiosProducerNotifier.UnpublishedEb stalled =
        notifier.forgeUnpublished(
                10, mempool.snapshot(), 12, 1 << 20, WireGeneration.W36, 0L, Long.MAX_VALUE, Long.MAX_VALUE)
            .orElseThrow();
    notifier.releaseExpired(13); // the stall: the reservation TTL passed and the txs were freed
    org.junit.jupiter.api.Assertions.assertThrows(
        IllegalStateException.class, () -> notifier.publish(10, stalled));
    assertTrue(store.block(stalled.eb().id()).isEmpty(), "the stalled EB is never served");
    assertTrue(store.poll(10).isEmpty(), "and never offered");
    assertTrue(
        notifier.forgeFrom(13, mempool.snapshot(), 20).isPresent(),
        "the freed txs are forgeable again");
  }
}
