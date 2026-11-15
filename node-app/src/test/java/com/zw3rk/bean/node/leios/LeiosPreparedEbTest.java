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
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import com.zw3rk.bean.node.forge.ForgePhaseTimers;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Plan item 2 (forge precompute): the Endorser Block built ahead of the slot, unreserved, and
 * reserved at the slot only when it is provably the EB a fresh build would produce. Every
 * difference between prepare and slot must be a miss that builds fresh, never a second reservation
 * of the same transaction.
 */
final class LeiosPreparedEbTest {

  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 12_000_000, 1, 1, 3, 4);

  private static final long SLOT = 500;

  @AfterEach
  void resetTimers() {
    ForgePhaseTimers.resetForTest();
  }

  // ── fixtures ────────────────────────────────────────────────────────────────────────────────

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] standaloneTx(byte[] inputId) {
    byte[] body =
        new com.zw3rk.bean.cbor.CborWriter()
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
            .writeUInt(5000)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    byte[] wits = new com.zw3rk.bean.cbor.CborWriter().writeMapHeader(0).toByteArray();
    return new com.zw3rk.bean.cbor.CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  /** An armed mempool holding one spendable tx per input id 0x01..0x0n. */
  private static Mempool mempool(int n) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (int i = 1; i <= n; i++) {
      tip.put(new Transaction.Input(filled(32, i), 0), UtxoEntry.ofCoin(5000));
    }
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
    for (int i = 1; i <= n; i++) {
      mempool.add(Mempool.Tx.decode(standaloneTx(filled(32, i))));
    }
    return mempool;
  }

  /** A service over its own mempool, store and demo wire; twins built the same are comparable. */
  private record Rig(
      LeiosProducerService svc,
      Mempool mempool,
      LeiosProducerStore store,
      LeiosRelayStore demo,
      List<Mempool.Tx> txs) {}

  private static Rig rig(int n) {
    byte[] p0 = new byte[28];
    for (int i = 0; i < 28; i++) {
      p0[i] = (byte) (1 + i);
    }
    Mempool mempool = mempool(n);
    LeiosProducerStore store = new LeiosProducerStore();
    LeiosProducerService svc =
        LeiosProducerService.build(
                0,
                LeiosTestStake.DEVNET_EPOCHS,
                LeiosTestStake.keyed(List.of(new PoolStake(p0, 100))),
                LeiosTestStake.operators(List.of(p0)),
                List.of(p0),
                PARAMS,
                mempool,
                store)
            .orElseThrow();
    LeiosRelayStore demo = svc.enableDemoWire();
    return new Rig(svc, mempool, store, demo, mempool.snapshot());
  }

  private static ForgeLoop.LeiosAnnouncement reserve(
      Rig r, long slot, List<Mempool.Tx> overflow, LeiosProducerService.PreparedEb prepared) {
    return r.svc.reserveOverflowAnnouncement(slot, overflow, prepared).orElseThrow();
  }

  private static void call(Object target, String method) {
    try {
      var m = target.getClass().getDeclaredMethod(method);
      m.setAccessible(true);
      m.invoke(target);
    } catch (ReflectiveOperationException e) {
      throw new AssertionError(e);
    }
  }

  /**
   * Runs {@code body} with the EB phase timers on and returns the forge-eb-phases line it emits.
   */
  private static String ebPhaseLine(Runnable body) throws Exception {
    LinkedBlockingQueue<String> lines = new LinkedBlockingQueue<>();
    int[] reads = {0};
    ForgePhaseTimers.configureForTest(true, () -> ++reads[0] * 1_000_000L, () -> 0L);
    ForgePhaseTimers.tapLinesForTest(lines::add);
    body.run();
    String line = lines.poll(10, TimeUnit.SECONDS);
    ForgePhaseTimers.resetForTest();
    assertTrue(line != null && line.contains("forge-eb-phases"), String.valueOf(line));
    return line;
  }

  private static List<String> ids(Rig r, List<Mempool.Tx> txs, long slot) {
    List<String> reserved = new ArrayList<>();
    for (Mempool.Tx tx : txs) {
      reserved.add(r.svc.isTransactionReserved(tx.transaction().txId(), slot) ? "R" : "-");
    }
    return reserved;
  }

  // ── a hit is byte-identical to a fresh build ────────────────────────────────────────────────

  @Test
  void aHitIsByteIdenticalToAFreshBuildInEbHashSizeAndReservations() throws Exception {
    Rig a = rig(5);
    Rig b = rig(5); // the twin builds fresh
    LeiosProducerService.PreparedEb prepared = a.svc.prepareEbAhead(SLOT, a.txs).orElseThrow();
    assertEquals(
        List.of("-", "-", "-", "-", "-"),
        ids(a, a.txs, SLOT),
        "preparing reserves nothing and publishes nothing");
    assertTrue(a.store.poll(10).isEmpty());

    ForgeLoop.LeiosAnnouncement[] hit = new ForgeLoop.LeiosAnnouncement[1];
    String line = ebPhaseLine(() -> hit[0] = reserve(a, SLOT, a.txs, prepared));
    assertTrue(line.contains(" ebPrepared=hit"), line);
    ForgeLoop.LeiosAnnouncement fresh = reserve(b, SLOT, b.txs, null);

    assertArrayEquals(fresh.encoded(), hit[0].encoded(), "announcement: hash and announced size");
    assertArrayEquals(fresh.encoded(), prepared.announcement());
    assertEquals(ids(b, b.txs, SLOT), ids(a, a.txs, SLOT), "the same transactions are reserved");
    assertEquals(
        List.of("R", "R", "R", "R", "R"),
        ids(a, a.txs, SLOT),
        "the whole overflow is reserved by the hit");

    call(hit[0], "commit");
    call(fresh, "commit");
    byte[] hash = prepared.announcedHash();
    DemoLeiosFetch.Block served = a.demo.block(new DemoPoint(SLOT, hash)).orElseThrow();
    DemoLeiosFetch.Block reference = b.demo.block(new DemoPoint(SLOT, hash)).orElseThrow();
    assertArrayEquals(reference.computeEbHash(), served.computeEbHash());
    assertEquals(reference.references().size(), served.references().size());
    assertEquals(
        DemoLeiosFetch.announcedEbSize(reference.references()),
        prepared.announcedSize(),
        "announced size equals the structured formula of a fresh EB");
    assertEquals(
        b.demo.txsFor(SLOT, hash).orElseThrow().size(),
        a.demo.txsFor(SLOT, hash).orElseThrow().size(),
        "the same closure is served");
  }

  @Test
  void aPreparedEbReservesExactlyOnceEvenIfUsedTwice() {
    Rig a = rig(3);
    LeiosProducerService.PreparedEb prepared = a.svc.prepareEbAhead(SLOT, a.txs).orElseThrow();
    ForgeLoop.LeiosAnnouncement first = reserve(a, SLOT, a.txs, prepared);
    // The re-forge consults the holder again with the same prepared EB: its reservation id is
    // taken, so the prepared path refuses and the fresh path finds every tx reserved (no EB).
    Optional<ForgeLoop.LeiosAnnouncement> second =
        a.svc.reserveOverflowAnnouncement(SLOT, a.txs, prepared);
    assertTrue(second.isEmpty(), "no second reservation of the same transactions");
    call(first, "abort");
    assertEquals(List.of("-", "-", "-"), ids(a, a.txs, SLOT));
  }

  // ── any change between prepare and slot is a miss that builds fresh ─────────────────────────

  @Test
  void aReservationMadeAfterPrepareIsAMissAndTheTxIsNeverReservedTwice() throws Exception {
    Rig a = rig(4);
    Rig b = rig(4);
    LeiosProducerService.PreparedEb prepared = a.svc.prepareEbAhead(SLOT, a.txs).orElseThrow();
    // Another path reserves tx 0 (an EB over a different candidate list) after the prepare.
    reserve(a, SLOT, List.of(a.txs.get(0)), null);
    reserve(b, SLOT, List.of(b.txs.get(0)), null);

    ForgeLoop.LeiosAnnouncement[] got = new ForgeLoop.LeiosAnnouncement[1];
    String line = ebPhaseLine(() -> got[0] = reserve(a, SLOT, a.txs, prepared));
    assertTrue(line.contains(" ebPrepared=miss(reservations)"), line);
    ForgeLoop.LeiosAnnouncement fresh = reserve(b, SLOT, b.txs, null);

    assertArrayEquals(fresh.encoded(), got[0].encoded(), "the miss builds exactly the fresh EB");
    assertEquals(3, countRefs(a, got[0]), "tx 0 is held by the other reservation: not repacked");
    assertEquals(ids(b, b.txs, SLOT), ids(a, a.txs, SLOT));
    assertEquals(4, a.svc.reservedTransactionCount(), "each tx reserved exactly once");
  }

  @Test
  void aReservationReleasedAfterPrepareIsAMissAndTheTxIsPackedFresh() throws Exception {
    Rig a = rig(4);
    Rig b = rig(4); // the twin never reserved anything: its fresh EB is the expected one
    ForgeLoop.LeiosAnnouncement held = reserve(a, SLOT, List.of(a.txs.get(0)), null);
    LeiosProducerService.PreparedEb prepared = a.svc.prepareEbAhead(SLOT, a.txs).orElseThrow();
    call(held, "abort"); // released after the prepare: a fresh EB now includes tx 0

    ForgeLoop.LeiosAnnouncement[] got = new ForgeLoop.LeiosAnnouncement[1];
    String line = ebPhaseLine(() -> got[0] = reserve(a, SLOT, a.txs, prepared));
    assertTrue(line.contains(" ebPrepared=miss(reservations)"), line);
    ForgeLoop.LeiosAnnouncement fresh = reserve(b, SLOT, b.txs, null);
    assertArrayEquals(fresh.encoded(), got[0].encoded());
    assertEquals(4, countRefs(a, got[0]), "the released tx is part of the fresh EB");
  }

  @Test
  void aChangedOverflowListIsAMiss() throws Exception {
    Rig a = rig(3);
    LeiosProducerService.PreparedEb prepared = a.svc.prepareEbAhead(SLOT, a.txs).orElseThrow();
    List<Mempool.Tx> sameContentOtherList = new ArrayList<>(a.txs);
    ForgeLoop.LeiosAnnouncement[] got = new ForgeLoop.LeiosAnnouncement[1];
    String line = ebPhaseLine(() -> got[0] = reserve(a, SLOT, sameContentOtherList, prepared));
    assertTrue(line.contains(" ebPrepared=miss(overflow)"), line);
    assertArrayEquals(prepared.announcement(), got[0].encoded(), "fresh result is the same EB");
  }

  @Test
  void aDifferentSlotIsAMissThatBuildsFresh() throws Exception {
    Rig a = rig(3);
    LeiosProducerService.PreparedEb prepared = a.svc.prepareEbAhead(SLOT, a.txs).orElseThrow();
    ForgeLoop.LeiosAnnouncement[] got = new ForgeLoop.LeiosAnnouncement[1];
    String line = ebPhaseLine(() -> got[0] = reserve(a, SLOT + 1, a.txs, prepared));
    assertTrue(line.contains(" ebPrepared=miss("), line);
    assertEquals(3, a.svc.reservedTransactionCount(), "reserved once, by the fresh build");
  }

  @Test
  void aFreshBuildSaysMissNoneOnlyWhenTheFlagIsOn() throws Exception {
    Rig a = rig(2);
    String off = ebPhaseLine(() -> reserve(a, SLOT, a.txs, null));
    assertFalse(off.contains("ebPrepared"), "flag off: the line is exactly today's: " + off);

    Rig b = rig(2);
    System.setProperty(com.zw3rk.bean.node.forge.ForgeBodyPrebuild.EB_PROPERTY, "true");
    try {
      String on = ebPhaseLine(() -> reserve(b, SLOT, b.txs, null));
      assertTrue(on.contains(" ebPrepared=miss(none)"), on);
    } finally {
      System.clearProperty(com.zw3rk.bean.node.forge.ForgeBodyPrebuild.EB_PROPERTY);
    }
  }

  // ── notifier level: the check-and-reserve itself ────────────────────────────────────────────

  private static LeiosProducerNotifier notifier(Mempool mempool) {
    return new LeiosProducerNotifier(mempool, new LeiosProducerStore(), 1 << 20);
  }

  private static LeiosProducerNotifier.PreparedCore prepare(
      LeiosProducerNotifier n, long slot, List<Mempool.Tx> c, long deadline) {
    return n.prepareUnreserved(
            slot, c, deadline, 1 << 20, WireGeneration.W42, 1 << 20, Long.MAX_VALUE, Long.MAX_VALUE)
        .orElseThrow();
  }

  private static LeiosProducerNotifier.Reserved reservePrepared(
      LeiosProducerNotifier n,
      long slot,
      LeiosProducerNotifier.PreparedCore p,
      long deadline,
      long ebTxBytes) {
    return n.reservePrepared(
        slot, p, deadline, ebTxBytes, WireGeneration.W42, 1 << 20, Long.MAX_VALUE, Long.MAX_VALUE);
  }

  private static Optional<LeiosProducerNotifier.UnpublishedEb> fresh(
      LeiosProducerNotifier n, long slot, List<Mempool.Tx> c, long deadline) {
    return n.forgeUnpublished(
        slot, c, deadline, 1 << 20, WireGeneration.W42, 1 << 20, Long.MAX_VALUE, Long.MAX_VALUE);
  }

  @Test
  void aReservationThatExpiredBeforeTheSlotCountsAsReleasedAtPrepare() {
    Mempool m = mempool(3);
    LeiosProducerNotifier n = notifier(m);
    List<Mempool.Tx> txs = m.snapshot();
    // tx 0 is held by a reservation whose deadline (10) has passed at the slot.
    assertTrue(fresh(n, 5, List.of(txs.get(0)), 10).isPresent());
    LeiosProducerNotifier.PreparedCore p = prepare(n, 20, txs, 1_000);
    assertEquals(3, p.eb().referenceCount(), "an expired reservation does not exclude its tx");
    LeiosProducerNotifier.Reserved r = reservePrepared(n, 20, p, 1_000, 1 << 20);
    assertTrue(r.eb().isPresent(), "releaseExpired at the slot yields the same view: " + r);

    Mempool m2 = mempool(3);
    LeiosProducerNotifier n2 = notifier(m2);
    fresh(n2, 5, List.of(m2.snapshot().get(0)), 10);
    assertArrayEquals(
        fresh(n2, 20, m2.snapshot(), 1_000).orElseThrow().eb().id(),
        r.eb().get().eb().id(),
        "the same EB a fresh build produces");
  }

  @Test
  void aReservationWhoseDeadlineIsTheSlotIsStillLiveForBothPrepareAndRelease() {
    // releaseExpired drops deadline < slot; liveUnion must agree at the boundary deadline == slot.
    Mempool m = mempool(3);
    LeiosProducerNotifier n = notifier(m);
    List<Mempool.Tx> txs = m.snapshot();
    assertTrue(fresh(n, 5, List.of(txs.get(0)), 20).isPresent());
    LeiosProducerNotifier.PreparedCore p = prepare(n, 20, txs, 1_000);
    assertEquals(2, p.eb().referenceCount(), "deadline == slot: tx 0 is still reserved");
    assertTrue(reservePrepared(n, 20, p, 1_000, 1 << 20).eb().isPresent());
    assertEquals(3, n.reservedTransactionCount());

    // One slot later the same reservation is expired on both sides.
    Mempool m2 = mempool(3);
    LeiosProducerNotifier n2 = notifier(m2);
    List<Mempool.Tx> txs2 = m2.snapshot();
    fresh(n2, 5, List.of(txs2.get(0)), 20);
    LeiosProducerNotifier.PreparedCore p2 = prepare(n2, 21, txs2, 1_000);
    assertEquals(3, p2.eb().referenceCount());
    assertTrue(reservePrepared(n2, 21, p2, 1_000, 1 << 20).eb().isPresent());
  }

  @Test
  void aFailureWhileAnnouncingAPreparedHitReleasesTheReservation() throws Exception {
    Rig a = rig(3);
    LeiosProducerService.PreparedEb prepared = a.svc.prepareEbAhead(SLOT, a.txs).orElseThrow();
    // Make announce() throw (its log line formats the hash) after the reservation succeeded.
    var f = LeiosProducerService.PreparedEb.class.getDeclaredField("announcedHash");
    f.setAccessible(true);
    f.set(prepared, null);
    assertThrows(RuntimeException.class, () -> reserve(a, SLOT, a.txs, prepared));
    assertEquals(0, a.svc.reservedTransactionCount(), "nothing stays reserved");
    assertEquals(List.of("-", "-", "-"), ids(a, a.txs, SLOT));
  }

  @Test
  void aChangedLimitIsRefusedAndReservesNothing() {
    Mempool m = mempool(3);
    LeiosProducerNotifier n = notifier(m);
    LeiosProducerNotifier.PreparedCore p = prepare(n, SLOT, m.snapshot(), 1_000);
    LeiosProducerNotifier.Reserved r = reservePrepared(n, SLOT, p, 1_000, 1 << 19);
    assertTrue(r.eb().isEmpty());
    assertEquals("limits", r.missReason());
    assertEquals(0, n.reservationCount());
    LeiosProducerNotifier.Reserved late = reservePrepared(n, SLOT, p, 2_000, 1 << 20);
    assertEquals("limits", late.missReason(), "a different expiry slot is a different EB claim");
    assertEquals(0, n.reservationCount());
  }

  @Test
  void aSecondUseOfTheSamePreparedEbCannotReserveAgain() {
    Mempool m = mempool(3);
    LeiosProducerNotifier n = notifier(m);
    LeiosProducerNotifier.PreparedCore p = prepare(n, SLOT, m.snapshot(), 1_000);
    assertTrue(reservePrepared(n, SLOT, p, 1_000, 1 << 20).eb().isPresent());
    LeiosProducerNotifier.Reserved again = reservePrepared(n, SLOT, p, 1_000, 1 << 20);
    assertTrue(again.eb().isEmpty());
    assertEquals(1, n.reservationCount());
    assertEquals(3, n.reservedTransactionCount());
  }

  @Test
  void aConcurrentReservationNeverDoubleReservesATransaction() throws Exception {
    for (int round = 0; round < 200; round++) {
      Mempool m = mempool(6);
      LeiosProducerNotifier n = notifier(m);
      List<Mempool.Tx> all = m.snapshot();
      LeiosProducerNotifier.PreparedCore p = prepare(n, SLOT, all.subList(0, 4), 1_000);
      CountDownLatch go = new CountDownLatch(1);
      int[] refs = new int[2];
      Thread t1 =
          new Thread(
              () -> {
                await(go);
                LeiosProducerNotifier.Reserved r = reservePrepared(n, SLOT, p, 1_000, 1 << 20);
                refs[0] = r.eb().map(e -> e.eb().referenceCount()).orElse(0);
              });
      Thread t2 =
          new Thread(
              () -> {
                await(go);
                // overlaps the prepared EB on txs 2 and 3
                refs[1] =
                    fresh(n, SLOT, all.subList(2, 6), 1_000)
                        .map(e -> e.eb().referenceCount())
                        .orElse(0);
              });
      t1.start();
      t2.start();
      go.countDown();
      t1.join();
      t2.join();
      assertEquals(
          refs[0] + refs[1],
          n.reservedTransactionCount(),
          "round " + round + ": no transaction sits in two reservations");
    }
  }

  private static void await(CountDownLatch l) {
    try {
      l.await();
    } catch (InterruptedException e) {
      throw new AssertionError(e);
    }
  }

  // ── publication ordering (I1) ───────────────────────────────────────────────────────────────

  @Test
  void aPreparedEbIsPublishedOnlyAfterTheAppendAndAnAbortLeavesNothing() {
    Rig a = rig(3);
    LeiosProducerService.PreparedEb prepared = a.svc.prepareEbAhead(SLOT, a.txs).orElseThrow();
    ForgeLoop.LeiosAnnouncement reservation = reserve(a, SLOT, a.txs, prepared);
    DemoPoint point = new DemoPoint(SLOT, prepared.announcedHash());
    assertTrue(a.store.poll(10).isEmpty(), "reserved, not appended: no BlockOffer");
    assertTrue(a.demo.block(point).isEmpty(), "reserved, not appended: no demo EB");

    call(reservation, "abort");
    assertEquals(List.of("-", "-", "-"), ids(a, a.txs, SLOT), "abort releases exactly the set");
    assertTrue(a.store.poll(10).isEmpty());
    assertTrue(a.demo.block(point).isEmpty());
    assertFalse(a.demo.hasTxs(point));
  }

  @Test
  void aPeerFetchingRightAfterTheHeaderFindsTheEbAndItsClosure() {
    Rig a = rig(3);
    LeiosProducerService.PreparedEb prepared = a.svc.prepareEbAhead(SLOT, a.txs).orElseThrow();
    ForgeLoop.LeiosAnnouncement reservation = reserve(a, SLOT, a.txs, prepared);
    call(reservation, "commit"); // the RB appended: the publish happens before the header leaves
    DemoPoint point = new DemoPoint(SLOT, prepared.announcedHash());
    assertTrue(a.demo.block(point).isPresent(), "the EB is fetchable");
    assertTrue(a.demo.hasTxs(point), "its closure is fetchable");
    assertEquals(3, a.demo.txsFor(SLOT, point.ebHash()).orElseThrow().size());
    assertEquals(1, a.store.poll(10).size(), "offered exactly once");
  }

  @Test
  void aPublicationFailureAfterAppendBehavesAsToday() {
    Rig a = rig(2);
    a.svc.setEbTxObserver(
        (slot, ebHash, txs) -> {
          throw new IllegalStateException("synthetic durable-closure failure");
        });
    LeiosProducerService.PreparedEb prepared = a.svc.prepareEbAhead(SLOT, a.txs).orElseThrow();
    ForgeLoop.LeiosAnnouncement reservation = reserve(a, SLOT, a.txs, prepared);
    assertDoesNotThrow(() -> call(reservation, "commit"));
    assertEquals(
        List.of("R", "R"),
        ids(a, a.txs, SLOT),
        "the reservation is committed and kept although publication failed");
    assertEquals(2, a.mempool.snapshot().size(), "non-destructive");
  }

  @Test
  void prepareFailureIsOnlyAMissAndNothingIsLeftReserved() {
    Rig a = rig(2);
    assertTrue(a.svc.prepareEbAhead(SLOT, List.of()).isEmpty(), "nothing to announce");
    assertEquals(0, a.svc.reservedTransactionCount());
  }

  private static int countRefs(Rig r, ForgeLoop.LeiosAnnouncement announcement) {
    call(announcement, "commit");
    com.zw3rk.bean.cbor.CborReader reader =
        new com.zw3rk.bean.cbor.CborReader(
            java.lang.foreign.MemorySegment.ofArray(announcement.encoded()));
    reader.readArrayHeader();
    byte[] hash = reader.readByteString().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
    return r.demo.block(new DemoPoint(SLOT, hash)).orElseThrow().references().size();
  }
}
