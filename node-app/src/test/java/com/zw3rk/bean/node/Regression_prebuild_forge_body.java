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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.BlockPacker;
import com.zw3rk.bean.consensus.ForgeTelemetrySink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.forge.ForgeBodyPrebuild;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * The forge body for a known leader slot is packed shortly BEFORE the boundary and reused at the
 * slot when nothing it depends on moved. Measured on darwin-2 (2026-10-28, 10,000-tx mempool) the
 * slot-time pack was p50 243 ms of a ~250 ms forge, which is what pushed our block past the next
 * slot's leader. These tests pin: (a) a hit is the same body, overflow and announcement input a
 * fresh build gives, with no slot-time packing; (b) every dependency that moved is a miss and a
 * fresh build; (c) validity is judged for the TARGET slot; (d) the cache is single-use, so a
 * TIP_MOVED re-forge never reuses it; (e) {@code prebuildMs=0} is today's behaviour.
 */
final class Regression_prebuild_forge_body {

  private static final long TTL = 100L;

  /** One fixture: a mempool, a controllable tip, and the body supplier under test. */
  private static final class Rig {
    final Mempool mempool;
    final AtomicReference<String> tip = new AtomicReference<>("tipA");
    final AtomicReference<List<Mempool.Tx>> overflow = new AtomicReference<>(List.of());
    final AtomicInteger packingTxChecks = new AtomicInteger();
    final ProducerWiring.ForgeBody body;
    final ForgeBodyPrebuild.Stats stats = new ForgeBodyPrebuild.Stats();
    // Knobs a test turns between the pre-build and the slot.
    final java.util.concurrent.atomic.AtomicLong limitBytes =
        new java.util.concurrent.atomic.AtomicLong();
    final java.util.concurrent.atomic.AtomicLong ebCap =
        new java.util.concurrent.atomic.AtomicLong(Long.MAX_VALUE);
    /** The live UTxO the mempool reads (a test removes an input to make a held tx unforgeable). */
    final Map<Transaction.Input, UtxoEntry> utxo;

    final java.util.Set<String> reserved = java.util.concurrent.ConcurrentHashMap.newKeySet();
    final AtomicReference<Object> reservationToken = new AtomicReference<>(new Object());

    Rig(long prebuildMs, long bodyLimit, byte[]... txs) {
      this(prebuildMs, bodyLimit, null, Era.CONWAY.protocolMajorLow(), txs.length, null, txs);
    }

    /** As above with a poison bench in the forge filter. */
    Rig(long prebuildMs, long bodyLimit, ForgePoisonBench bench, byte[]... txs) {
      this(prebuildMs, bodyLimit, null, Era.CONWAY.protocolMajorLow(), txs.length, bench, txs);
    }

    /** Admits only the first {@code admit} transactions; the rest have UTxO but are held back. */
    Rig(long prebuildMs, long bodyLimit, int admit, byte[]... txs) {
      this(prebuildMs, bodyLimit, null, Era.CONWAY.protocolMajorLow(), admit, null, txs);
    }

    Rig(
        long prebuildMs,
        long bodyLimit,
        java.util.function.LongFunction<java.util.Optional<byte[]>> certSource,
        int major,
        int admit,
        ForgePoisonBench bench,
        byte[]... txs) {
      this(prebuildMs, bodyLimit, certSource, major, admit, bench, null, txs);
    }

    Rig(
        long prebuildMs,
        long bodyLimit,
        java.util.function.LongFunction<java.util.Optional<byte[]>> certSource,
        int major,
        int admit,
        ForgePoisonBench bench,
        ForgeBodyPrebuild.EbPrebuilder ebPrebuilder,
        byte[]... txs) {
      mempool = mempoolWith(admit, txs);
      utxo = LAST_UTXO;
      limitBytes.set(bodyLimit);
      body =
          ProducerWiring.productionForgeBody(
              mempool,
              new AtomicBoolean(),
              () -> new BlockPacker.Limits(limitBytes.get(), 0, 0),
              () -> major,
              certSource,
              (txId, slot) -> {
                packingTxChecks.incrementAndGet(); // only the packing computation asks this
                return reserved.contains(hex(txId));
              },
              overflow,
              new AtomicReference<>(ForgeTelemetrySink.DIRECT),
              bench,
              slot -> ebCap.get(),
              null,
              tip::get,
              reservationToken::get,
              prebuildMs,
              stats,
              ebPrebuilder);
    }

    List<RawTx> fresh(long slot) {
      overflow.set(List.of());
      return ProducerWiring.productionForgeBodySupplier(
              mempool,
              new AtomicBoolean(),
              () -> new BlockPacker.Limits(limit, 0, 0),
              () -> Era.CONWAY.protocolMajorLow(),
              null,
              null,
              overflow,
              new AtomicReference<>(ForgeTelemetrySink.DIRECT))
          .apply(slot);
    }

    long limit = Long.MAX_VALUE;
  }

  private static byte[][] manyTxs(int n, long invalidHereafter) {
    byte[][] txs = new byte[n][];
    for (int i = 0; i < n; i++) {
      txs[i] = txWithInterval(filled(32, i + 1), -1, invalidHereafter);
    }
    return txs;
  }

  private static List<byte[]> bytes(List<RawTx> txs) {
    List<byte[]> out = new ArrayList<>();
    for (RawTx t : txs) {
      out.add(t.body());
    }
    return out;
  }

  private static void assertSameBodies(List<RawTx> expected, List<RawTx> actual, String why) {
    assertEquals(expected.size(), actual.size(), why + " (tx count)");
    for (int i = 0; i < expected.size(); i++) {
      assertArrayEquals(expected.get(i).body(), actual.get(i).body(), why + " (tx " + i + ")");
    }
  }

  // ── plan item 2: the EB is prepared with the body and handed over on a hit only ─────────────

  /** Counts prepare calls and records what the slot delivered. */
  private static final class RecordingEb implements ForgeBodyPrebuild.EbPrebuilder {
    final AtomicInteger prepares = new AtomicInteger();
    final List<Object> delivered = new ArrayList<>();
    final Object token = new Object();
    volatile List<Mempool.Tx> preparedFrom;

    @Override
    public Object prepare(long slot, List<Mempool.Tx> overflow) {
      prepares.incrementAndGet();
      preparedFrom = overflow;
      return token;
    }

    @Override
    public synchronized void deliver(Object prepared) {
      delivered.add(prepared);
    }
  }

  @Test
  void aPrebuildHitDeliversThePreparedEbAndPreparesNothingAtTheSlot() {
    byte[][] txs = manyTxs(6, -1);
    long limit = txs[0].length * 3L + 8;
    RecordingEb eb = new RecordingEb();
    Rig rig = new Rig(400L, limit, null, Era.CONWAY.protocolMajorLow(), 6, null, eb, txs);

    rig.body.prebuild().prebuildNow(10L);
    assertEquals(1, eb.prepares.get(), "the EB is prepared with the body, off the slot");
    assertSame(eb.preparedFrom, rig.body.prebuild().take(10L).built().ebOverflow());

    rig.body.prebuild().prebuildNow(10L);
    int preparesBefore = eb.prepares.get();
    rig.body.supplier().apply(10L);
    assertEquals("hit", rig.body.prebuild().lastStatus());
    assertEquals(preparesBefore, eb.prepares.get(), "the slot-time hit prepares no EB");
    assertEquals(
        List.of(eb.token), eb.delivered, "a hit hands the prepared EB to the announce path");
  }

  @Test
  void aMissDeliversNullSoAStalePreparedEbIsNeverUsed() {
    byte[][] txs = manyTxs(6, -1);
    long limit = txs[0].length * 3L + 8;
    RecordingEb eb = new RecordingEb();
    Rig rig = new Rig(400L, limit, null, Era.CONWAY.protocolMajorLow(), 6, null, eb, txs);

    rig.body.prebuild().prebuildNow(10L);
    rig.tip.set("tipB"); // the world moved: miss(tip)
    rig.body.supplier().apply(10L);
    assertTrue(rig.body.prebuild().lastStatus().startsWith("miss("));
    assertEquals(java.util.Collections.singletonList(null), eb.delivered);
  }

  @Test
  void withoutAnEbPrebuilderNothingIsPreparedAndNothingDelivered() {
    byte[][] txs = manyTxs(6, -1);
    long limit = txs[0].length * 3L + 8;
    Rig rig = new Rig(400L, limit, txs); // flag off: the wiring passes no builder
    rig.body.prebuild().prebuildNow(10L);
    rig.body.supplier().apply(10L);
    assertEquals("hit", rig.body.prebuild().lastStatus());
    assertNull(rig.body.ebPrebuild());
    assertNull(rig.body.prebuild().take(10L).built());
  }

  @Test
  void aTipMovedReforgeInTheSameSlotNeverReusesOrDoubleReservesThePreparedEb() {
    byte[][] txs = manyTxs(6, -1);
    long limit = txs[0].length * 3L + 8;
    RecordingEb eb = new RecordingEb();
    Rig rig = new Rig(400L, limit, null, Era.CONWAY.protocolMajorLow(), 6, null, eb, txs);
    // The announce path, as the wiring installs it: consume the holder once per attempt.
    AtomicReference<Object> holder = new AtomicReference<>();
    AtomicInteger liveReservations = new AtomicInteger();
    int[] peak = {0};

    rig.body.prebuild().prebuildNow(10L);
    // Attempt 1: a hit; the prepared EB is delivered and reserved; the append is refused (tip
    // moved) and the loop's finally aborts the reservation.
    rig.body.supplier().apply(10L);
    holder.set(eb.delivered.get(eb.delivered.size() - 1));
    assertEquals(eb.token, holder.getAndSet(null), "attempt 1 reserves the prepared EB");
    peak[0] = Math.max(peak[0], liveReservations.incrementAndGet());
    liveReservations.decrementAndGet(); // abort

    // Attempt 2 (re-forge, same slot): the entry was single-use, so take is null; the supplier
    // delivers null and the fresh path is the only one left.
    rig.tip.set("tipB");
    rig.body.supplier().apply(10L);
    assertTrue(rig.body.prebuild().lastStatus().startsWith("miss("));
    assertNull(eb.delivered.get(eb.delivered.size() - 1), "the re-forge gets no prepared EB");
    holder.set(eb.delivered.get(eb.delivered.size() - 1));
    assertNull(holder.getAndSet(null), "nothing prepared to reserve: a fresh EB is built");
    peak[0] = Math.max(peak[0], liveReservations.incrementAndGet());
    assertEquals(1, peak[0], "never two live reservations of the overflow");
  }

  @Test
  void noOverflowMeansNoEbIsPrepared() {
    byte[][] txs = manyTxs(2, -1);
    RecordingEb eb = new RecordingEb();
    Rig rig = new Rig(400L, 1 << 20, null, Era.CONWAY.protocolMajorLow(), 2, null, eb, txs);
    rig.body.prebuild().prebuildNow(10L);
    assertEquals(0, eb.prepares.get(), "the body took everything: no EB, nothing to prepare");
  }

  // ── (a) a hit is the body a fresh build gives, with no slot-time packing ──────────────────────

  @Test
  void aHitForgesTheIdenticalBodyAndOverflowWithNoSlotTimePacking() {
    byte[][] txs = manyTxs(6, -1);
    int txSize = txs[0].length;
    long limit = txSize * 3L + 8; // three fit, three overflow to the EB
    Rig rig = new Rig(400L, limit, txs);
    rig.limit = limit;

    List<RawTx> reference = rig.fresh(10L);
    List<Mempool.Tx> referenceOverflow = rig.overflow.get();
    assertTrue(reference.size() > 0 && reference.size() < 6, "fixture: a body and an overflow");
    assertFalse(referenceOverflow.isEmpty(), "fixture: the EB overflow is not empty");

    rig.body.prebuild().prebuildNow(10L);
    rig.overflow.set(List.of());
    int checksBefore = rig.packingTxChecks.get();
    List<RawTx> got = rig.body.supplier().apply(10L);

    assertEquals("hit", rig.body.prebuild().lastStatus());
    assertEquals(
        checksBefore,
        rig.packingTxChecks.get(),
        "a hit packs nothing at the slot: the packer never looked at a transaction");
    assertSameBodies(reference, got, "the pre-built body is the fresh body");
    assertEquals(
        referenceOverflow.stream().map(t -> hex(t.transaction().txId())).toList(),
        rig.overflow.get().stream().map(t -> hex(t.transaction().txId())).toList(),
        "the EB overflow handed to the announce source is the fresh one");
    assertEquals(1L, rig.stats.hits());
  }

  @Test
  void theTickLineSaysPrebuiltHitOnAHitAndMissWithReasonOtherwise() {
    byte[][] txs = manyTxs(3, -1);
    Rig rig = new Rig(400L, 1 << 20, txs);
    rig.body.prebuild().prebuildNow(10L);
    List<String> lines =
        tickLines(
            () -> {
              rig.body.supplier().apply(10L);
              rig.tip.set("tipB");
              rig.body.supplier().apply(11L);
            });

    assertEquals(2, lines.size(), lines.toString());
    assertTrue(
        lines.get(0).contains("slot=10") && lines.get(0).contains(" prebuilt=hit"), lines.get(0));
    assertTrue(
        lines.get(1).contains("slot=11") && lines.get(1).contains(" prebuilt=miss(none)"),
        lines.get(1));
  }

  // ── (b) anything that moved is a miss and a fresh build ───────────────────────────────────────

  @Test
  void aTipChangeIsAMissAndBuildsFresh() {
    Rig rig = new Rig(400L, 1 << 20, manyTxs(3, -1));
    rig.body.prebuild().prebuildNow(10L);
    rig.tip.set("tipB");
    int before = rig.packingTxChecks.get();

    List<RawTx> got = rig.body.supplier().apply(10L);

    assertEquals("miss(tip)", rig.body.prebuild().lastStatus());
    assertTrue(rig.packingTxChecks.get() > before, "a miss packs at the slot");
    assertEquals(3, got.size());
    assertEquals(1L, rig.stats.misses("tip"));
  }

  @Test
  void aMempoolReconcileChangeIsAMiss() {
    Rig rig = new Rig(400L, 1 << 20, manyTxs(3, -1));
    rig.mempool.publishRevalidatedAt(new LedgerPoint(5L, filled(32, 1)));
    rig.body.prebuild().prebuildNow(10L);
    rig.mempool.publishRevalidatedAt(new LedgerPoint(6L, filled(32, 2)));

    rig.body.supplier().apply(10L);

    assertEquals("miss(reconciled)", rig.body.prebuild().lastStatus());
  }

  @Test
  void aRemovalFromTheMempoolIsAMissButAnAppendIsNot() {
    byte[][] txs = manyTxs(4, -1);
    Rig rig = new Rig(400L, 1 << 20, 3, txs);
    rig.body.prebuild().prebuildNow(10L);

    // A transaction admitted after the pre-build rides a later block: not a reason to repack.
    assertTrue(rig.mempool.add(Mempool.Tx.decode(txs[3])), "fixture: the late arrival is admitted");
    List<RawTx> got = rig.body.supplier().apply(10L);
    assertEquals("hit", rig.body.prebuild().lastStatus());
    assertEquals(3, got.size(), "the pre-built body, without the late arrival");

    // A removal (a drain by an adopted block) changes what is valid: repack.
    rig.body.prebuild().prebuildNow(11L);
    rig.mempool.remove(List.of(rig.mempool.forgeSnapshot().get(0).transaction().txId()), 10L);
    List<RawTx> after = rig.body.supplier().apply(11L);
    assertEquals("miss(mempool)", rig.body.prebuild().lastStatus());
    assertEquals(3, after.size(), "fresh: the three that remain");
  }

  @Test
  void aSlotMismatchIsAMissAndReportsThatThisSlotCachedNothing() {
    Rig rig = new Rig(400L, 1 << 20, manyTxs(3, -1));
    rig.body.prebuild().prebuildNow(10L);

    rig.body.supplier().apply(11L);

    assertEquals("miss(none)", rig.body.prebuild().lastStatus());
  }

  @Test
  void aReservationMadeAfterThePrebuildIsAMissAndNeverDoublyIncluded() {
    byte[][] txs = manyTxs(3, -1);
    Rig rig = new Rig(400L, 1 << 20, txs);
    rig.body.prebuild().prebuildNow(10L);
    // An EB announcement reserves a transaction after the pre-build packed it into the RB body.
    rig.reserved.add(hex(Mempool.Tx.decode(txs[0]).transaction().txId()));
    rig.reservationToken.set(new Object());

    List<RawTx> got = rig.body.supplier().apply(10L);

    assertEquals("miss(reservation)", rig.body.prebuild().lastStatus());
    assertEquals(2, got.size(), "the reserved transaction rides the EB only, not this RB too");
  }

  @Test
  void aLimitsChangeIsAMiss() {
    Rig rig = new Rig(400L, 1 << 20, manyTxs(3, -1));
    rig.body.prebuild().prebuildNow(10L);
    rig.limitBytes.set(1 << 10);

    rig.body.supplier().apply(10L);

    assertEquals("miss(limits)", rig.body.prebuild().lastStatus());
  }

  @Test
  void anEbReferenceScriptCapChangeIsAMiss() {
    Rig rig = new Rig(400L, 1 << 20, manyTxs(3, -1));
    rig.body.prebuild().prebuildNow(10L);
    rig.ebCap.set(5L);

    rig.body.supplier().apply(10L);

    assertEquals("miss(eb-cap)", rig.body.prebuild().lastStatus());
  }

  @Test
  void aLedgerEpochChangeIsAMiss() {
    Rig rig = new Rig(400L, 1 << 20, manyTxs(3, -1));
    AtomicInteger epoch = new AtomicInteger(5);
    rig.mempool.setLedgerEpochSource(epoch::get);
    rig.body.prebuild().prebuildNow(10L);
    epoch.set(6);

    rig.body.supplier().apply(10L);

    assertEquals("miss(epoch)", rig.body.prebuild().lastStatus());
  }

  @Test
  void aSourcesRepublicationIsAMiss() {
    Rig rig = new Rig(400L, 1 << 20, manyTxs(3, -1));
    rig.body.prebuild().prebuildNow(10L);
    rig.mempool.setProtocolMajor(Era.CONWAY.protocolMajorLow()); // re-judges and republishes

    rig.body.supplier().apply(10L);

    assertTrue(
        rig.body.prebuild().lastStatus().startsWith("miss("), rig.body.prebuild().lastStatus());
    assertFalse(rig.body.prebuild().lastStatus().equals("miss(none)"));
  }

  // ── E15 (b): an empty held set caches nothing ────────────────────────────────────────────────

  @Test
  void anEmptyHeldSetCachesNoBody() {
    Rig rig = new Rig(400L, 1 << 20, 0, manyTxs(3, -1)); // nothing admitted: the held set is empty
    assertTrue(rig.mempool.forgeSnapshot().isEmpty(), "fixture: nothing held");

    rig.body.prebuild().prebuildNow(10L);
    rig.body.supplier().apply(10L);

    assertEquals("miss(none)", rig.body.prebuild().lastStatus(), "no empty body was cached");
    assertEquals(0L, rig.stats.hits());
  }

  @Test
  void aNonEmptyHeldSetIsStillCachedAndHit() {
    Rig rig = new Rig(400L, 1 << 20, manyTxs(3, -1));
    rig.body.prebuild().prebuildNow(10L);
    rig.body.supplier().apply(10L);
    assertEquals("hit", rig.body.prebuild().lastStatus());
  }

  // ── E15 (a): the re-judge's lines belong to the slot, not to the pre-build ────────────────────

  private static final String DROPPED = "dropping packed tx";

  @Test
  void aPrebuildEmitsNoReJudgeLineAndTheForgeThatUsesItEmitsItOnce() {
    byte[][] txs = manyTxs(3, -1);
    Rig rig = new Rig(400L, 1 << 20, txs);
    // An input the held tx spends has left the UTxO since admission: the re-judge drops that tx.
    Transaction.Input lost = Mempool.Tx.decode(txs[0]).transaction().inputs().get(0);
    rig.utxo.remove(lost);

    List<String> early = outputLines(() -> rig.body.prebuild().prebuildNow(10L));
    assertEquals(0L, count(early, DROPPED), "the pre-build emits no forge-time line: " + early);

    List<RawTx>[] body = new List[1];
    List<String> atSlot = outputLines(() -> body[0] = rig.body.supplier().apply(10L));
    assertEquals("hit", rig.body.prebuild().lastStatus());
    assertEquals(2, body[0].size(), "the unforgeable tx stays out of the body");
    assertEquals(1L, count(atSlot, DROPPED), "the forge emits it once: " + atSlot);
  }

  @Test
  void aMissEmitsTheReJudgeLineOnceNotTwice() {
    byte[][] txs = manyTxs(3, -1);
    Rig rig = new Rig(400L, 1 << 20, txs);
    Transaction.Input lost = Mempool.Tx.decode(txs[0]).transaction().inputs().get(0);
    rig.utxo.remove(lost);

    List<String> lines =
        outputLines(
            () -> {
              rig.body.prebuild().prebuildNow(10L);
              rig.tip.set("tipB"); // the pre-built body is stale: a miss, built fresh at the slot
              rig.body.supplier().apply(10L);
            });
    assertTrue(rig.body.prebuild().lastStatus().startsWith("miss("));
    assertEquals(1L, count(lines, DROPPED), lines.toString());
  }

  /** E15 (c): the republication miss names its reason, not just "some miss". */
  @Test
  void aSourcesRepublicationNamesItsReason() {
    Rig rig = new Rig(400L, 1 << 20, manyTxs(3, -1));
    rig.body.prebuild().prebuildNow(10L);
    rig.mempool.setProtocolMajor(Era.CONWAY.protocolMajorLow()); // re-judges and republishes

    rig.body.supplier().apply(10L);

    assertEquals("miss(mempool)", rig.body.prebuild().lastStatus());
    assertEquals(1L, rig.stats.misses("mempool"));
  }

  // ── the pre-build records the slot-time effects; only a hit has them, once ───────────────────

  private static final String INERT = "empty-body rule is inert";

  private static long count(List<String> lines, String needle) {
    return lines.stream().filter(l -> l.contains(needle)).count();
  }

  @Test
  void aPrebuildFollowedByAMissLeavesTheOneShotWarningToTheFreshBuild() {
    Rig rig = new Rig(400L, 1 << 20, manyTxs(3, -1));
    List<String> lines =
        outputLines(
            () -> {
              rig.body.prebuild().prebuildNow(10L); // would have consumed the once-flag
              rig.tip.set("tipB"); // ... and then missed
              rig.body.supplier().apply(10L);
              rig.body.supplier().apply(11L);
            });
    assertEquals(1L, count(lines, INERT), "exactly what a single fresh build logs: " + lines);
  }

  @Test
  void aHitReplaysTheOneShotWarningExactlyOnce() {
    Rig rig = new Rig(400L, 1 << 20, manyTxs(3, -1));
    List<String> lines =
        outputLines(
            () -> {
              rig.body.prebuild().prebuildNow(10L);
              rig.body.supplier().apply(10L); // hit: the warning is emitted now
              rig.body.supplier().apply(11L); // fresh: the flag is already taken
            });
    assertEquals(1L, count(lines, INERT), lines.toString());
  }

  @Test
  void aCertificateThatBecameReadyIsAMissNotAReusedBody() {
    // The certifying RB carries no transactions and ForgeLoop never asks the supplier for one; a
    // parent whose cert segment changed size between the pre-build and the slot must not reuse a
    // body packed against the old budget either.
    AtomicReference<java.util.Optional<byte[]>> cert =
        new AtomicReference<>(java.util.Optional.empty());
    Rig rig =
        new Rig(
            400L,
            1 << 20,
            slot -> cert.get(),
            Era.DIJKSTRA.protocolMajorLow(),
            3,
            null,
            manyTxs(3, -1));
    rig.body.prebuild().prebuildNow(10L);
    cert.set(java.util.Optional.of(new byte[512]));

    rig.body.supplier().apply(10L);

    assertEquals("miss(cert-bytes)", rig.body.prebuild().lastStatus());
  }

  @Test
  void aPrebuildStillRunningAtTheBoundaryIsAMissNotAWait() throws Exception {
    Rig rig = new Rig(400L, 1 << 20, manyTxs(3, -1));
    java.util.concurrent.CountDownLatch inCompute = new java.util.concurrent.CountDownLatch(1);
    java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
    ForgeBodyPrebuild slow =
        new ForgeBodyPrebuild(
            400L,
            slot -> keyFor(slot),
            slot -> {
              inCompute.countDown();
              try {
                release.await();
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              return new ForgeBodyPrebuild.Built(
                  List.of(), List.of(), List.of(), new Mempool.RegistrationRefusals());
            },
            null);
    slow.prebuild(10L);
    assertTrue(inCompute.await(5, java.util.concurrent.TimeUnit.SECONDS));

    long t0 = System.nanoTime();
    ForgeBodyPrebuild.Take take = slow.take(10L);

    assertEquals("miss(inflight)", take.status());
    assertTrue((System.nanoTime() - t0) < 1_000_000_000L, "the slot never waits for a pre-build");
    release.countDown();
    slow.close();
  }

  // ── (c) validity is judged for the target slot ────────────────────────────────────────────────

  @Test
  void aTransactionValidAtSMinusOneButNotAtSIsExcludedFromTheBodyBuiltForS() {
    byte[] expiring = txWithInterval(filled(32, 0x41), -1, TTL);
    byte[] live = txWithInterval(filled(32, 0x42), -1, -1);
    Rig rig = new Rig(400L, 1 << 20, expiring, live);

    // Built "now" (before TTL) but FOR slot TTL: the expiring tx is already outside its interval.
    rig.body.prebuild().prebuildNow(TTL);
    List<RawTx> got = rig.body.supplier().apply(TTL);

    assertEquals("hit", rig.body.prebuild().lastStatus());
    assertEquals(1, got.size(), "only the tx whose interval contains slot S");
    assertArrayEquals(
        Mempool.Tx.decode(live).rawBody(),
        got.get(0).body(),
        "the survivor is the always-valid tx");

    // The same transaction is still packed in a body built for the slot before it.
    rig.body.prebuild().prebuildNow(TTL - 1);
    assertEquals(2, rig.body.supplier().apply(TTL - 1).size());
  }

  // ── (f) the poison bench no longer disables the pre-build; its generation keys it ────────────

  private static ForgePoisonBench newBench() {
    return new ForgePoisonBench(n -> java.util.OptionalLong.of(100_000L), line -> {});
  }

  /** Two refusal-shaped orphans of a block carrying {@code txId}: the second benches it. */
  private static void strikeTwice(ForgePoisonBench bench, byte[] txId, int seed) {
    for (int i = 0; i < 2; i++) {
      byte[] hash = filled(32, seed * 4 + i);
      long slot = 1000L + 40L * i;
      bench.onForged(100L + i, slot, hash, List.of(txId));
      bench.onVerdict(
          new ForgeAdoptionTracker.AdoptionVerdict(
              100L + i, slot, hex(hash), ForgeAdoptionTracker.Verdict.ORPHANED, 0, 3));
    }
  }

  private static byte[] txIdOf(byte[] tx) {
    return Mempool.Tx.decode(tx).transaction().txId();
  }

  @Test
  void aPoisonBenchKeepsThePrebuildOnAndAHitExcludesTheBenchedTx() {
    byte[][] txs = manyTxs(3, -1);
    ForgePoisonBench bench = newBench();
    strikeTwice(bench, txIdOf(txs[1]), 1);
    assertTrue(bench.isBenched(txIdOf(txs[1]), 10L), "fixture: txs[1] is benched at slot 10");

    List<RawTx> reference = new Rig(0L, 1 << 20, bench, txs).body.supplier().apply(10L);
    assertEquals(2, reference.size(), "fixture: the fresh body excludes the benched tx");

    Rig rig = new Rig(400L, 1 << 20, bench, txs);
    assertTrue(rig.body.prebuild().enabled(), "a poison bench does not disable the pre-build");
    rig.body.prebuild().prebuildNow(10L);
    List<RawTx> got = rig.body.supplier().apply(10L);

    assertEquals("hit", rig.body.prebuild().lastStatus());
    assertSameBodies(reference, got, "the pre-built body is the fresh body");
    assertEquals(2, got.size());
    for (RawTx t : got) {
      assertFalse(
          java.util.Arrays.equals(Mempool.Tx.decode(txs[1]).rawBody(), t.body()),
          "the benched tx is not in the pre-built body");
    }
  }

  @Test
  void aVerdictThatBenchesATxAfterThePrebuildIsAMissAndTheFreshBodyExcludesIt() {
    byte[][] txs = manyTxs(3, -1);
    ForgePoisonBench bench = newBench();
    Rig rig = new Rig(400L, 1 << 20, bench, txs);

    rig.body.prebuild().prebuildNow(10L); // all three ride: nothing is benched yet
    strikeTwice(bench, txIdOf(txs[1]), 2); // the network's verdicts land before the slot
    assertTrue(bench.isBenched(txIdOf(txs[1]), 10L));

    List<RawTx> got = rig.body.supplier().apply(10L);

    assertEquals("miss(bench)", rig.body.prebuild().lastStatus());
    assertEquals(1L, rig.stats.misses("bench"));
    assertEquals(2, got.size(), "the fresh body excludes the newly benched tx");
    for (RawTx t : got) {
      assertFalse(
          java.util.Arrays.equals(Mempool.Tx.decode(txs[1]).rawBody(), t.body()),
          "the stale pre-built body (which carried it) is not reused");
    }
  }

  // ── (d) the TIP_MOVED re-forge never uses the cache ───────────────────────────────────────────

  @Test
  void aSecondConsultationForTheSameSlotBuildsFresh() {
    Rig rig = new Rig(400L, 1 << 20, manyTxs(3, -1));
    rig.body.prebuild().prebuildNow(10L);

    rig.body.supplier().apply(10L); // the first attempt: hit, consumes the entry
    assertEquals("hit", rig.body.prebuild().lastStatus());
    int before = rig.packingTxChecks.get();
    rig.tip.set("tipB"); // the tip moved under the first attempt; ForgeLoop re-forges
    List<RawTx> reforged = rig.body.supplier().apply(10L);

    assertEquals("miss(none)", rig.body.prebuild().lastStatus());
    assertTrue(rig.packingTxChecks.get() > before, "the re-forge packs afresh");
    assertEquals(3, reforged.size());
  }

  @Test
  void aStaleEntryForAnOldTipIsNeverHandedToAReforgeOnTheNewTip() {
    Rig rig = new Rig(400L, 1 << 20, manyTxs(3, -1));
    rig.body.prebuild().prebuildNow(10L);
    rig.tip.set("tipB");

    rig.body.supplier().apply(10L);
    assertEquals("miss(tip)", rig.body.prebuild().lastStatus());
    rig.body.supplier().apply(10L);
    assertEquals("miss(none)", rig.body.prebuild().lastStatus());
  }

  // ── (e) prebuildMs=0 is today's behaviour ─────────────────────────────────────────────────────

  @Test
  void zeroDisablesThePrebuildAndLeavesTheForgeTickLineUnchanged() {
    byte[][] txs = manyTxs(5, -1);
    long limit = txs[0].length * 3L + 8;
    Rig rig = new Rig(0L, limit, txs);
    rig.limit = limit;
    assertFalse(rig.body.prebuild().enabled());
    rig.body.prebuild().prebuild(10L); // a no-op
    rig.body.prebuild().prebuildNow(10L); // even called directly, nothing is served from it
    List<RawTx>[] gotRef = new List[1];
    List<String> lines = tickLines(() -> gotRef[0] = rig.body.supplier().apply(10L));
    List<RawTx> got = gotRef[0];
    List<Mempool.Tx> gotOverflow = rig.overflow.get();
    List<RawTx> reference = rig.fresh(10L);

    assertSameBodies(reference, got, "identical to the plain supplier");
    assertEquals(
        rig.overflow.get().stream().map(t -> hex(t.transaction().txId())).toList(),
        gotOverflow.stream().map(t -> hex(t.transaction().txId())).toList());
    assertEquals("off", rig.body.prebuild().lastStatus());
    assertEquals(0L, rig.stats.hits());
    assertEquals(0L, rig.stats.misses("none"));
    assertFalse(lines.isEmpty());
    for (String line : lines) {
      assertFalse(line.contains("prebuilt"), "the tick line is unchanged: " + line);
    }
  }

  // ── ZD180: the pre-build is shared by every pool of a producer ───────────────────────────────

  /** Another pool's body over the rig's mempool and tip, reading {@code shared} (null: private). */
  private static ProducerWiring.ForgeBody otherPool(
      Rig rig, long limit, ForgeBodyPrebuild shared, AtomicReference<List<Mempool.Tx>> overflow) {
    return otherPool(rig, limit, shared, overflow, null);
  }

  private static ProducerWiring.ForgeBody otherPool(
      Rig rig,
      long limit,
      ForgeBodyPrebuild shared,
      AtomicReference<List<Mempool.Tx>> overflow,
      ForgeBodyPrebuild.EbPrebuilder ebPrebuilder) {
    return ProducerWiring.productionForgeBody(
        rig.mempool,
        new AtomicBoolean(),
        () -> new BlockPacker.Limits(limit, 0, 0),
        () -> Era.CONWAY.protocolMajorLow(),
        null,
        (txId, slot) -> rig.reserved.contains(hex(txId)),
        overflow,
        new AtomicReference<>(ForgeTelemetrySink.DIRECT),
        null,
        slot -> rig.ebCap.get(),
        null,
        rig.tip::get,
        rig.reservationToken::get,
        400L,
        rig.stats,
        ebPrebuilder,
        null,
        shared);
  }

  @Test
  void theSharedPreparedEbGoesToTheTakingPoolsHolderNotTheFirstPools() {
    byte[][] txs = manyTxs(6, -1);
    long limit = txs[0].length * 3L + 8;
    RecordingEb firstEb = new RecordingEb();
    RecordingEb secondEb = new RecordingEb();
    Rig first = new Rig(400L, limit, null, Era.CONWAY.protocolMajorLow(), 6, null, firstEb, txs);
    ProducerWiring.ForgeBody second =
        otherPool(first, limit, first.body.prebuild(), new AtomicReference<>(List.of()), secondEb);
    assertNotNull(second.ebPrebuild(), "the second pool has its own EB holder");

    first.body.prebuild().prebuildNow(10L); // prepared by the first pool's builder
    assertEquals(1, firstEb.prepares.get());
    second.supplier().apply(10L); // the second pool takes the hit

    assertEquals("hit", second.prebuild().lastStatus());
    assertEquals(List.of(firstEb.token), secondEb.delivered, "the taking pool's holder gets it");
    assertEquals(List.of(), firstEb.delivered, "the first pool's holder is left alone");
    assertEquals(1, firstEb.prepares.get(), "nothing is prepared again at the slot");
  }

  @Test
  void whenTheFirstPoolFailsBeforeTakingTheSecondPoolHitsTheSamePrebuiltBody() {
    byte[][] txs = manyTxs(6, -1);
    long limit = txs[0].length * 3L + 8;
    Rig first = new Rig(400L, limit, txs);
    first.limit = limit;
    List<RawTx> reference = first.fresh(10L);
    List<Mempool.Tx> referenceOverflow = first.overflow.get();
    AtomicReference<List<Mempool.Tx>> secondOverflow = new AtomicReference<>(List.of());
    ProducerWiring.ForgeBody second =
        otherPool(first, limit, first.body.prebuild(), secondOverflow);
    assertSame(first.body.prebuild(), second.prebuild(), "one cache for the producer");

    // The trigger arms the first elected pool's pre-build only; that pool then fails (it never
    // consults its body supplier), and the second pool forges.
    first.body.prebuild().prebuildNow(10L);
    int checksBefore = first.packingTxChecks.get();
    List<RawTx> got = second.supplier().apply(10L);

    assertEquals("hit", second.prebuild().lastStatus(), "the second pool hits, not misses");
    assertEquals(checksBefore, first.packingTxChecks.get(), "nothing is packed at the slot");
    assertSameBodies(reference, got, "the second pool forges the byte-identical body");
    assertEquals(
        ids(referenceOverflow),
        ids(secondOverflow.get()),
        "the second pool's own EB holder gets the overflow");
    assertEquals(1L, first.stats.hits());
  }

  @Test
  void aSharedBodyIsSingleUseSoNoSecondPoolReplaysItsEffects() {
    byte[][] txs = manyTxs(6, -1);
    long limit = txs[0].length * 3L + 8;
    Rig first = new Rig(400L, limit, txs);
    ProducerWiring.ForgeBody second =
        otherPool(first, limit, first.body.prebuild(), new AtomicReference<>(List.of()));

    first.body.prebuild().prebuildNow(10L);
    first.body.supplier().apply(10L); // the first pool takes it
    assertEquals("hit", first.body.prebuild().lastStatus());
    second.supplier().apply(10L); // a later attempt in the same slot packs fresh
    assertTrue(second.prebuild().lastStatus().startsWith("miss("), second.prebuild().lastStatus());
  }

  @Test
  void aBodyPrebuiltForAnotherParentIsNeverReusedByAnyPool() {
    byte[][] txs = manyTxs(6, -1);
    long limit = txs[0].length * 3L + 8;
    Rig first = new Rig(400L, limit, txs);
    first.limit = limit;
    ProducerWiring.ForgeBody second =
        otherPool(first, limit, first.body.prebuild(), new AtomicReference<>(List.of()));

    first.body.prebuild().prebuildNow(10L); // built on tipA
    first.tip.set("tipB"); // the chain moved: the parent is now another block
    List<RawTx> got = second.supplier().apply(10L);

    assertTrue(second.prebuild().lastStatus().startsWith("miss("), second.prebuild().lastStatus());
    assertSameBodies(first.fresh(10L), got, "the miss packs fresh for the new parent");
  }

  @Test
  void aPoolWithItsOwnPrebuildDoesNotSeeAnotherPoolsBodyAsBefore() {
    byte[][] txs = manyTxs(6, -1);
    long limit = txs[0].length * 3L + 8;
    Rig first = new Rig(400L, limit, txs);
    ProducerWiring.ForgeBody privatePool =
        otherPool(first, limit, null, new AtomicReference<>(List.of()));

    first.body.prebuild().prebuildNow(10L);
    privatePool.supplier().apply(10L);
    assertTrue(
        privatePool.prebuild().lastStatus().startsWith("miss("),
        "without sharing the failover pool forfeits the body (the ZD180 behaviour)");
  }

  // ── harness ───────────────────────────────────────────────────────────────────────────────────

  private static com.zw3rk.bean.node.forge.ForgeBodyKey keyFor(long slot) {
    return new com.zw3rk.bean.node.forge.ForgeBodyKey(
        slot,
        "t",
        "none",
        0,
        0,
        0,
        0,
        0,
        10,
        null,
        null,
        0,
        0,
        new com.zw3rk.bean.node.forge.ForgeBodyKey.Ident(null),
        0);
  }

  private static List<String> outputLines(Runnable body) {
    java.io.PrintStream oldOut = System.out;
    java.io.PrintStream oldErr = System.err;
    java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
    java.io.PrintStream capture =
        new java.io.PrintStream(buf, true, java.nio.charset.StandardCharsets.UTF_8);
    System.setOut(capture);
    System.setErr(capture);
    try {
      body.run();
    } finally {
      System.setOut(oldOut);
      System.setErr(oldErr);
    }
    return java.util.Arrays.asList(
        buf.toString(java.nio.charset.StandardCharsets.UTF_8).split("\n"));
  }

  // ── default-off per-phase timers ──────────────────────────────────────────────────────────────

  @Test
  void phaseTimersEmitOneLineWithEveryFieldWhenEnabled() {
    AtomicInteger reads = new AtomicInteger();
    List<String> out = new ArrayList<>();
    com.zw3rk.bean.node.forge.ForgePhaseTimers.configureForTest(
        true, () -> reads.incrementAndGet() * 1_000_000L, () -> 0L);
    com.zw3rk.bean.node.forge.ForgePhaseTimers.tapLinesForTest(out::add);
    try {
      Rig rig = new Rig(0L, 1 << 20, manyTxs(4, -1));
      rig.body.supplier().apply(10L);
    } finally {
      com.zw3rk.bean.node.forge.ForgePhaseTimers.resetForTest();
    }
    assertEquals(1, out.size(), out.toString());
    String line = out.get(0);
    assertTrue(line.contains("forge-phases slot=10 "), line);
    for (String f : com.zw3rk.bean.node.forge.ForgePhaseTimers.BODY_FIELDS) {
      assertTrue(line.contains(" " + f + "="), f + " missing in " + line);
    }
    for (String f : com.zw3rk.bean.node.forge.ForgePhaseTimers.BODY_COUNTERS) {
      assertTrue(line.contains(" " + f + "="), f + " missing in " + line);
    }
    // The counters sit after the timed fields and before gc/total.
    assertTrue(
        line.indexOf(" ebRefScriptCap=") < line.indexOf(" rbWalkTxs=")
            && line.indexOf(" ebLookupMs=") < line.indexOf(" gc="),
        line);
    // The rig's txs spend base UTxO entries: the RB walk looked them up and found them.
    java.util.regex.Matcher m =
        java.util.regex.Pattern.compile(" rbWalkTxs=(\\d+) rbLookups=(\\d+) rbLookupHits=(\\d+) ")
            .matcher(line);
    assertTrue(m.find(), line);
    assertEquals(4, Integer.parseInt(m.group(1)), line);
    assertTrue(Integer.parseInt(m.group(2)) > 0, line);
    assertEquals(m.group(2), m.group(3), line);
    System.out.println("EXAMPLE-LINE " + line);
    assertTrue(line.contains(" gc=") && line.contains(" total="), line);
    assertTrue(line.contains(" pack=") && !line.contains(" pack=0.0 "), line);
  }

  @Test
  void phaseTimersReadNoClockAndEmitNothingWhenDisabled() {
    AtomicInteger reads = new AtomicInteger();
    List<String> out = new ArrayList<>();
    com.zw3rk.bean.node.forge.ForgePhaseTimers.configureForTest(
        false, () -> reads.incrementAndGet() * 1L, () -> reads.incrementAndGet() * 1L);
    com.zw3rk.bean.node.forge.ForgePhaseTimers.tapLinesForTest(out::add);
    try {
      Rig rig = new Rig(0L, 1 << 20, manyTxs(4, -1));
      assertFalse(rig.body.supplier().apply(10L).isEmpty());
    } finally {
      com.zw3rk.bean.node.forge.ForgePhaseTimers.resetForTest();
    }
    assertEquals(0, reads.get(), "disabled: no clock and no GC read");
    assertTrue(out.isEmpty(), out.toString());
  }

  /** BeanLoggerFinder routes System.Logger to stdout/stderr: run {@code body}, return its lines. */
  private static List<String> tickLines(Runnable body) {
    java.io.PrintStream oldOut = System.out;
    java.io.PrintStream oldErr = System.err;
    java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
    java.io.PrintStream capture =
        new java.io.PrintStream(buf, true, java.nio.charset.StandardCharsets.UTF_8);
    System.setOut(capture);
    System.setErr(capture);
    try {
      body.run();
    } finally {
      System.setOut(oldOut);
      System.setErr(oldErr);
    }
    return java.util.Arrays.stream(
            buf.toString(java.nio.charset.StandardCharsets.UTF_8).split("\n"))
        .filter(l -> l.contains("forge tick"))
        .toList();
  }

  private static String hex(byte[] b) {
    return java.util.HexFormat.of().formatHex(b);
  }

  /** The UTxO map of the mempool {@link #mempoolWith} just built (tests are single-threaded here). */
  private static Map<Transaction.Input, UtxoEntry> LAST_UTXO;

  private static Mempool mempoolWith(int admit, byte[]... txs) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    List<Mempool.Tx> decoded = new ArrayList<>();
    java.util.Set<java.nio.ByteBuffer> producers = new java.util.HashSet<>();
    java.util.Set<Integer> chained = new java.util.HashSet<>();
    for (int i = 0; i < txs.length; i++) {
      Mempool.Tx tx = Mempool.Tx.decode(txs[i]);
      if (i < admit) {
        decoded.add(tx);
      }
      for (Transaction.Input in : tx.transaction().readInputs()) {
        // An output of an earlier fixture tx is a chained input: not on the tip.
        if (producers.contains(java.nio.ByteBuffer.wrap(in.txId()))) {
          chained.add(i);
        } else {
          tip.put(in, UtxoEntry.ofCoin(5_000));
        }
      }
      producers.add(java.nio.ByteBuffer.wrap(tx.transaction().txId()));
    }
    // slot -1 ("unknown") so admission's own interval check is a no-op: the forge-time interval
    // check is what is under test.
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
    LAST_UTXO = tip;
    for (int i = 0; i < decoded.size(); i++) {
      if (chained.contains(i)) {
        assertTrue(
            mempool.admit(txs[i]) instanceof Mempool.Accepted, "fixture: the chained child");
      } else {
        assertTrue(mempool.add(decoded.get(i)), "fixture: the mempool admits the candidate");
      }
    }
    return mempool;
  }

  /** A one-input, one-output transaction; a negative bound is omitted from the body. */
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

  // ── ebMaxTxs / ebMaxClosureBytes: the optional A/B cap on the EB ─────────────────────────────

  private static final String CAP_TXS = "cardano.bean.forge.ebMaxTxs";
  private static final String CAP_BYTES = "cardano.bean.forge.ebMaxClosureBytes";

  private static void withCap(String property, String value, Runnable body) {
    String before = System.getProperty(property);
    if (value == null) {
      System.clearProperty(property);
    } else {
      System.setProperty(property, value);
    }
    try {
      body.run();
    } finally {
      if (before == null) {
        System.clearProperty(property);
      } else {
        System.setProperty(property, before);
      }
    }
  }

  private static List<String> ids(List<Mempool.Tx> txs) {
    List<String> ids = new ArrayList<>();
    for (Mempool.Tx tx : txs) {
      ids.add(hex(tx.transaction().txId()));
    }
    return ids;
  }

  /** a, b, P, C (spends P's output 0), d: the body takes a, the overflow is b, P, C, d. */
  private static byte[][] chainedTxs() {
    byte[] parent = keyedTx(filled(32, 3), false);
    byte[] parentId = Mempool.Tx.decode(parent).transaction().txId();
    return new byte[][] {
      txWithInterval(filled(32, 1), -1, -1),
      txWithInterval(filled(32, 2), -1, -1),
      parent,
      keyedTx(parentId, true),
      txWithInterval(filled(32, 4), -1, -1)
    };
  }

  private static final byte[] KEY_SECRET = filled(32, 0x07);

  /**
   * A one-in, one-out transaction whose output sits at a key address, so a child can spend it;
   * {@code signed} adds the key witness the CHILD needs (the root input has no credential).
   */
  private static byte[] keyedTx(byte[] inputId, boolean signed) {
    byte[] vkey = com.zw3rk.bean.crypto.Ed25519.derivePublicKey(KEY_SECRET);
    byte[] address = new byte[29];
    address[0] = 0x60;
    System.arraycopy(com.zw3rk.bean.crypto.Blake2b.hash224(vkey), 0, address, 1, 28);
    byte[] rawBody =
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
            .writeBytes(address)
            .writeUInt(1)
            .writeUInt(5_000)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    byte[] id = com.zw3rk.bean.crypto.Blake2b.hash256(rawBody);
    byte[] wits =
        signed
            ? new CborWriter()
                .writeMapHeader(1)
                .writeUInt(0)
                .writeArrayHeader(1)
                .writeArrayHeader(2)
                .writeBytes(vkey)
                .writeBytes(com.zw3rk.bean.crypto.Ed25519.sign(KEY_SECRET, id))
                .toByteArray()
            : new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(rawBody)
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  @Test
  void capOffAndAGenerousCapGiveTheSameEbAsToday() {
    byte[][] txs = manyTxs(6, -1);
    long limit = txs[0].length * 2L + 8;
    Rig rig = new Rig(0L, limit, txs);
    rig.limit = limit;
    rig.fresh(10L);
    List<String> off = ids(rig.overflow.get());
    assertEquals(4, off.size(), "fixture: 2 in the body, 4 overflow");
    withCap(
        CAP_TXS,
        "100",
        () -> {
          rig.fresh(10L);
          assertEquals(off, ids(rig.overflow.get()));
        });
    withCap(
        CAP_BYTES,
        "100000000",
        () -> {
          rig.fresh(10L);
          assertEquals(off, ids(rig.overflow.get()));
        });
    withCap(
        CAP_TXS,
        "0",
        () -> {
          rig.fresh(10L);
          assertEquals(off, ids(rig.overflow.get()));
        });
  }

  /** A controller whose learned cap is {@code would}, in {@code mode}, installed for {@code body}. */
  private static void withAdaptive(
      com.zw3rk.bean.node.forge.ForgeEbAdaptive.Mode mode, long would, Runnable body) {
    var props = new java.util.HashMap<String, String>();
    props.put(com.zw3rk.bean.node.forge.ForgeEbAdaptive.MODE_PROPERTY, mode.name());
    props.put(com.zw3rk.bean.node.forge.ForgeEbAdaptive.MODE_PROPERTY + ".floorTxs", "1");
    props.put(com.zw3rk.bean.node.forge.ForgeEbAdaptive.MODE_PROPERTY + ".startTxs",
        Long.toString(would));
    var config =
        com.zw3rk.bean.node.forge.ForgeEbAdaptive.Config.fromProperties(props::get, 0, 0);
    var controller =
        new com.zw3rk.bean.node.forge.ForgeEbAdaptive(
            config, null, com.zw3rk.bean.node.forge.ForgeEbCap::configuredMaxTxs);
    com.zw3rk.bean.node.forge.ForgeEbAdaptive.install(controller);
    try {
      body.run();
    } finally {
      com.zw3rk.bean.node.forge.ForgeEbAdaptive.install(null);
    }
  }

  @Test
  void shadowAdaptiveLeavesTheForgedEbByteIdenticalToTheFixedCap() {
    byte[][] txs = manyTxs(6, -1);
    long limit = txs[0].length * 2L + 8;
    Rig rig = new Rig(0L, limit, txs);
    rig.limit = limit;
    // Fixed cap 3 without a controller, then with a shadow controller that would use 1.
    withCap(
        CAP_TXS,
        "3",
        () -> {
          rig.fresh(10L);
          List<String> fixed = ids(rig.overflow.get());
          assertEquals(3, fixed.size());
          withAdaptive(
              com.zw3rk.bean.node.forge.ForgeEbAdaptive.Mode.SHADOW,
              1,
              () -> {
                rig.fresh(10L);
                assertEquals(fixed, ids(rig.overflow.get()), "shadow applies nothing");
              });
        });
    // No fixed cap and a shadow controller: still the uncapped EB.
    rig.fresh(10L);
    List<String> full = ids(rig.overflow.get());
    withAdaptive(
        com.zw3rk.bean.node.forge.ForgeEbAdaptive.Mode.SHADOW,
        1,
        () -> {
          rig.fresh(10L);
          assertEquals(full, ids(rig.overflow.get()));
        });
  }

  @Test
  void shadowNetworkSteeringLeavesTheForgedEbByteIdenticalToTheFixedCap() {
    byte[][] txs = manyTxs(6, -1);
    long limit = txs[0].length * 2L + 8;
    Rig rig = new Rig(0L, limit, txs);
    rig.limit = limit;
    withCap(
        CAP_TXS,
        "3",
        () -> {
          rig.fresh(10L);
          List<String> fixed = ids(rig.overflow.get());
          assertEquals(3, fixed.size());
          withAdaptive(
              com.zw3rk.bean.node.forge.ForgeEbAdaptive.Mode.SHADOW,
              3,
              () -> {
                // The network estimator says 1 tx and the would-cap follows it: still shadow.
                var c = com.zw3rk.bean.node.forge.ForgeEbAdaptive.installed();
                c.setNetSteer(
                    new com.zw3rk.bean.node.forge.ForgeEbAdaptive.NetSteer(
                        com.zw3rk.bean.node.forge.ForgeEbAdaptive.Steer.SHADOW,
                        500,
                        512 * 1024,
                        0));
                c.onNetworkReview(
                    new com.zw3rk.bean.node.forge.ForgeEbAdaptive.NetTarget(
                        0, 1, 0, Long.MAX_VALUE),
                    System.currentTimeMillis());
                assertEquals(1, c.wouldTxs());
                rig.fresh(10L);
                assertEquals(fixed, ids(rig.overflow.get()), "shadow applies nothing");
              });
        });
  }

  @Test
  void applyAdaptiveChangesTheCapTheForgeUses() {
    byte[][] txs = manyTxs(6, -1);
    long limit = txs[0].length * 2L + 8;
    Rig rig = new Rig(0L, limit, txs);
    rig.limit = limit;
    rig.fresh(10L);
    List<String> full = ids(rig.overflow.get());
    withCap(
        CAP_TXS,
        "3",
        () ->
            withAdaptive(
                com.zw3rk.bean.node.forge.ForgeEbAdaptive.Mode.APPLY,
                2,
                () -> {
                  rig.fresh(10L);
                  assertEquals(
                      full.subList(0, 2), ids(rig.overflow.get()), "the learned cap 2 wins over 3");
                }));
  }

  @Test
  void aCapTruncatesTheEbToAPrefixAndTheCutTxsStayInTheMempoolForLater() {
    byte[][] txs = manyTxs(6, -1);
    long limit = txs[0].length * 2L + 8;
    Rig rig = new Rig(0L, limit, txs);
    rig.limit = limit;
    rig.fresh(10L);
    List<String> full = ids(rig.overflow.get());
    int before = rig.mempool.size();
    withCap(
        CAP_TXS,
        "3",
        () -> {
          rig.fresh(10L);
          assertEquals(full.subList(0, 3), ids(rig.overflow.get()), "a prefix of the overflow");
        });
    assertEquals(before, rig.mempool.size(), "nothing leaves the mempool");
    // The cap off again (the next EB): the cut tx is eligible and rides.
    rig.fresh(10L);
    assertEquals(full, ids(rig.overflow.get()));
    assertTrue(ids(rig.overflow.get()).contains(full.get(3)), "the cut tx is packed later");
  }

  @Test
  void theClosureByteCapIsAPrefixToo() {
    byte[][] txs = manyTxs(6, -1);
    long limit = txs[0].length * 2L + 8;
    Rig rig = new Rig(0L, limit, txs);
    rig.limit = limit;
    rig.fresh(10L);
    List<String> full = ids(rig.overflow.get());
    int size = rig.mempool.forgeSnapshot().get(0).size();
    withCap(
        CAP_BYTES,
        Long.toString(size * 2L + size / 2),
        () -> {
          rig.fresh(10L);
          assertEquals(full.subList(0, 2), ids(rig.overflow.get()));
        });
  }

  @Test
  void aChildIsNeverKeptWithoutItsParentAtAnyBoundary() {
    byte[][] txs = chainedTxs();
    long limit = txs[0].length + 8; // the body takes `a` only
    Rig rig = new Rig(0L, limit, txs);
    rig.limit = limit;
    rig.fresh(10L);
    List<String> full = ids(rig.overflow.get());
    assertEquals(4, full.size(), "fixture: b, P, C, d");
    String parent = full.get(1);
    String child = full.get(2);
    for (int cap = 1; cap <= 4; cap++) {
      final int n = cap;
      withCap(
          CAP_TXS,
          Integer.toString(n),
          () -> {
            rig.fresh(10L);
            List<String> kept = ids(rig.overflow.get());
            assertEquals(full.subList(0, n), kept);
            assertTrue(!kept.contains(child) || kept.contains(parent), "cap " + n);
          });
    }
  }

  @Test
  void theDescendantGuardDropsAChildWhoseParentWasCut() {
    // A list that is NOT parents-first cannot come from the mempool, but the guard must hold.
    byte[][] txs = chainedTxs();
    Rig rig = new Rig(0L, Long.MAX_VALUE, txs);
    List<Mempool.Tx> snap = rig.mempool.forgeSnapshot();
    List<Mempool.Tx> childBeforeParent = List.of(snap.get(3), snap.get(2));
    withCap(
        CAP_TXS,
        "1",
        () ->
            assertTrue(
                ProducerWiring.capEbOverflow(childBeforeParent, 10L, ForgeTelemetrySink.DIRECT)
                    .isEmpty(),
                "the child of a cut parent is not kept"));
  }

  @Test
  void thePreparedEbIsBuiltFromTheCappedOverflow() {
    byte[][] txs = manyTxs(6, -1);
    long limit = txs[0].length * 2L + 8;
    RecordingEb eb = new RecordingEb();
    Rig rig = new Rig(400L, limit, null, Era.CONWAY.protocolMajorLow(), 6, null, eb, txs);
    withCap(
        CAP_TXS,
        "3",
        () -> {
          rig.body.prebuild().prebuildNow(10L);
          assertEquals(3, eb.preparedFrom.size(), "the prepared EB is the capped one");
          rig.body.supplier().apply(10L);
          assertEquals("hit", rig.body.prebuild().lastStatus());
          assertEquals(3, rig.overflow.get().size(), "the announced overflow is the capped one");
        });
  }

  // ── ebClosureBytesRange: the per-EB drawn closure byte limit ─────────────────────────────────

  private static final String RANGE = "cardano.bean.forge.ebClosureBytesRange";
  private static final String SEED = "cardano.bean.forge.ebClosureBytesSeed";

  /** Size of one overflow tx, the same for all of {@code manyTxs}. */
  private static long txSize(byte[][] txs) {
    return Mempool.Tx.decode(txs[0]).size();
  }

  /** A range [b,b] is a deterministic draw. */
  private static String exact(long bytes) {
    return bytes + "-" + bytes;
  }

  @Test
  void rangeUnsetIsByteIdenticalToToday() {
    byte[][] txs = manyTxs(6, -1);
    long limit = txs[0].length * 2L + 8;
    Rig rig = new Rig(0L, limit, txs);
    rig.limit = limit;
    withCap(
        RANGE,
        null,
        () -> {
          rig.fresh(10L);
          assertEquals(4, ids(rig.overflow.get()).size());
        });
    // a malformed range is off, not an error
    withCap(
        RANGE,
        "2000000-1000000",
        () -> {
          rig.fresh(10L);
          assertEquals(4, ids(rig.overflow.get()).size());
        });
  }

  @Test
  void aDrawnByteLimitCapsTheEbAndBindsWithTheTxCap() {
    byte[][] txs = manyTxs(6, -1);
    long limit = txs[0].length * 2L + 8;
    Rig rig = new Rig(0L, limit, txs);
    rig.limit = limit;
    rig.fresh(10L);
    List<String> full = ids(rig.overflow.get());
    long s = txSize(txs);
    withCap(
        RANGE,
        exact(2 * s + 1),
        () -> {
          rig.fresh(11L);
          assertEquals(full.subList(0, 2), ids(rig.overflow.get()), "bytes bind: 2 txs fit");
          withCap(
              CAP_TXS,
              "1",
              () -> {
                rig.fresh(12L);
                assertEquals(full.subList(0, 1), ids(rig.overflow.get()), "tx cap binds first");
              });
          withCap(
              CAP_BYTES,
              Long.toString(s + 1),
              () -> {
                rig.fresh(13L);
                assertEquals(full.subList(0, 1), ids(rig.overflow.get()), "fixed byte cap lower");
              });
          withCap(
              CAP_BYTES,
              Long.toString(10 * s),
              () -> {
                rig.fresh(14L);
                assertEquals(full.subList(0, 2), ids(rig.overflow.get()), "drawn limit lower");
              });
        });
  }

  @Test
  void theDrawIsOncePerSlotAndReforgesReuseIt() {
    byte[][] txs = manyTxs(6, -1);
    long limit = txs[0].length * 2L + 8;
    Rig rig = new Rig(0L, limit, txs);
    rig.limit = limit;
    long s = txSize(txs);
    withCap(
        SEED,
        "7",
        () ->
            withCap(
                RANGE,
                s + "-" + (4 * s),
                () -> {
                  var range = com.zw3rk.bean.node.forge.ForgeEbSizeRange.shared();
                  rig.fresh(20L);
                  long first = range.appliedAt(20L);
                  rig.fresh(20L);
                  rig.fresh(20L);
                  assertEquals(1L, range.draws(), "one draw for three forges of the slot");
                  assertEquals(first, range.appliedAt(20L));
                  assertTrue(first >= s && first <= 4 * s);
                  rig.fresh(21L);
                  assertEquals(2L, range.draws(), "a new slot draws again");
                }));
  }

  @Test
  void theSizeLineIsLoggedForEveryBodyThatAppliedALimit() {
    byte[][] txs = manyTxs(6, -1);
    long limit = txs[0].length * 2L + 8;
    Rig rig = new Rig(0L, limit, txs);
    rig.limit = limit;
    rig.fresh(10L);
    List<Mempool.Tx> overflow = new ArrayList<>(rig.overflow.get());
    long s = txSize(txs);
    List<Runnable> submitted = new ArrayList<>();
    ForgeTelemetrySink sink = submitted::add;
    withCap(
        RANGE,
        null,
        () -> {
          ProducerWiring.capEbOverflow(overflow, 29L, sink);
          assertEquals(0, submitted.size(), "range unset: no size line, no truncation line");
        });
    withCap(
        RANGE,
        exact(2 * s + 1),
        () -> {
          // A miss and a re-forge of the same slot: each is a body that may be forged, so each
          // logs its size line (plus the truncation line); the draw itself is reused.
          var range = com.zw3rk.bean.node.forge.ForgeEbSizeRange.shared();
          ProducerWiring.capEbOverflow(overflow, 30L, sink);
          assertEquals(2, submitted.size(), "size line + truncation line");
          ProducerWiring.capEbOverflow(overflow, 30L, sink);
          assertEquals(4, submitted.size(), "the re-forge logs again, not only a fresh draw");
          assertEquals(1L, range.draws());
          assertEquals(2 * s + 1, range.appliedAt(30L));
        });
  }

  @Test
  void thePreparedEbIsBuiltUnderTheDrawnLimit() {
    byte[][] txs = manyTxs(6, -1);
    long limit = txs[0].length * 2L + 8;
    RecordingEb eb = new RecordingEb();
    Rig rig = new Rig(400L, limit, null, Era.CONWAY.protocolMajorLow(), 6, null, eb, txs);
    long s = txSize(txs);
    withCap(
        RANGE,
        exact(3 * s + 1),
        () -> {
          rig.body.prebuild().prebuildNow(10L);
          assertEquals(3, eb.preparedFrom.size(), "the prepared EB respects the drawn limit");
          rig.body.supplier().apply(10L);
          assertEquals("hit", rig.body.prebuild().lastStatus());
          assertEquals(3, rig.overflow.get().size(), "the announced overflow is the same EB");
        });
  }

  // ── ebTxCountRange / ebSelection: the per-EB composition ─────────────────────────────────────

  private static final String COUNT = "cardano.bean.forge.ebTxCountRange";
  private static final String SELECTION = "cardano.bean.forge.ebSelection";
  private static final String COMP_SEED = "cardano.bean.forge.ebCompositionSeed";

  private static com.zw3rk.bean.node.forge.ForgeEbComposition comp() {
    return com.zw3rk.bean.node.forge.ForgeEbComposition.shared();
  }

  @Test
  void compositionUnsetOrMalformedIsByteIdenticalToToday() {
    byte[][] txs = manyTxs(6, -1);
    long limit = txs[0].length * 2L + 8;
    Rig rig = new Rig(0L, limit, txs);
    rig.limit = limit;
    rig.fresh(10L);
    List<String> full = ids(rig.overflow.get());
    for (String bad : new String[] {null, "5-1", "x-y", "0-4", "3"}) {
      withCap(
          COUNT,
          bad,
          () ->
              withCap(
                  SELECTION,
                  "fifo",
                  () -> {
                    rig.fresh(11L);
                    assertEquals(full, ids(rig.overflow.get()), "range=" + bad);
                  }));
    }
    withCap(
        CAP_TXS,
        "2",
        () ->
            withCap(
                COUNT,
                null,
                () -> {
                  rig.fresh(12L);
                  assertEquals(full.subList(0, 2), ids(rig.overflow.get()));
                }));
  }

  @Test
  void theDrawnTargetReplacesTheFixedTxCapAndTheMempoolBoundsIt() {
    byte[][] txs = manyTxs(6, -1);
    long limit = txs[0].length * 2L + 8;
    Rig rig = new Rig(0L, limit, txs);
    rig.limit = limit;
    rig.fresh(10L);
    List<String> full = ids(rig.overflow.get());
    assertEquals(4, full.size());
    withCap(
        CAP_TXS,
        "1",
        () ->
            withCap(
                COUNT,
                "3-3",
                () -> {
                  rig.fresh(11L);
                  assertEquals(full.subList(0, 3), ids(rig.overflow.get()), "3 replaces 1");
                  var applied = comp().appliedAt(11L);
                  assertEquals(
                      com.zw3rk.bean.node.forge.ForgeEbComposition.Bound.TXS,
                      applied.bound());
                  assertEquals(3L, comp().appliedTxsAt(11L));
                  withCap(
                      COUNT,
                      "100-100",
                      () -> {
                        rig.fresh(12L);
                        assertEquals(full, ids(rig.overflow.get()), "target above the overflow");
                        assertEquals(
                            com.zw3rk.bean.node.forge.ForgeEbComposition.Bound.MEMPOOL,
                            comp().appliedAt(12L).bound());
                      });
                }));
  }

  @Test
  void theCompositionDrawIsOncePerSlotAndSharedByReforges() {
    byte[][] txs = manyTxs(6, -1);
    long limit = txs[0].length * 2L + 8;
    Rig rig = new Rig(0L, limit, txs);
    rig.limit = limit;
    withCap(
        COMP_SEED,
        "5",
        () ->
            withCap(
                COUNT,
                "1-4",
                () ->
                    withCap(
                        SELECTION,
                        "mixed",
                        () -> {
                          rig.fresh(20L);
                          var first = comp().appliedAt(20L);
                          var policy = comp().policyAt(20L);
                          rig.fresh(20L);
                          rig.fresh(20L);
                          assertEquals(1L, comp().countDraws(), "one draw for three forges");
                          assertEquals(first, comp().appliedAt(20L));
                          assertEquals(policy, comp().policyAt(20L));
                          rig.fresh(21L);
                          assertEquals(2L, comp().countDraws());
                        })));
  }

  @Test
  void aSelectionPolicyNeverPlacesAChildWithoutItsParentFirst() {
    byte[][] txs = chainedTxs();
    long limit = txs[0].length + 8; // the body takes `a`; the overflow is b, P, C, d
    Rig rig = new Rig(0L, limit, txs);
    rig.limit = limit;
    rig.fresh(10L);
    List<String> full = ids(rig.overflow.get());
    String parent = full.get(1);
    String child = full.get(2);
    java.util.Set<com.zw3rk.bean.node.forge.ForgeEbComposition.Policy> seen =
        java.util.EnumSet.noneOf(com.zw3rk.bean.node.forge.ForgeEbComposition.Policy.class);
    withCap(
        COMP_SEED,
        "11",
        () ->
            withCap(
                SELECTION,
                "mixed",
                () ->
                    withCap(
                        COUNT,
                        "1-4",
                        () -> {
                          for (long slot = 100; slot < 160; slot++) {
                            rig.fresh(slot);
                            List<String> kept = ids(rig.overflow.get());
                            seen.add(comp().policyAt(slot));
                            assertTrue(
                                !kept.contains(child)
                                    || (kept.contains(parent)
                                        && kept.indexOf(parent) < kept.indexOf(child)),
                                "slot " + slot + ": " + kept);
                            assertEquals(
                                kept.size(), new java.util.HashSet<>(kept).size(), "no duplicates");
                            assertTrue(full.containsAll(kept));
                          }
                        })));
    assertEquals(3, seen.size(), "all three policies were exercised");
  }

  @Test
  void theReferencesCapacityBindsAndIsReported() {
    byte[][] txs = manyTxs(6, -1);
    long limit = txs[0].length * 2L + 8;
    Rig rig = new Rig(0L, limit, txs);
    rig.limit = limit;
    rig.fresh(10L);
    List<String> full = ids(rig.overflow.get());
    long perRef = com.zw3rk.bean.consensus.leios.EbForge.referenceBytes(txSize(txs));
    com.zw3rk.bean.node.forge.ForgeEbComposition.setReferencesCapacitySource(
        slot -> perRef * 4 - 1); // the draw ceiling (cap / 35) stays at 4, three refs fit
    try {
      withCap(
          COUNT,
          "4-4",
          () -> {
            rig.fresh(11L);
            assertEquals(full.subList(0, 3), ids(rig.overflow.get()), "refs capacity: 3 fit");
            assertEquals(
                com.zw3rk.bean.node.forge.ForgeEbComposition.Bound.REFS,
                comp().appliedAt(11L).bound());
          });
    } finally {
      com.zw3rk.bean.node.forge.ForgeEbComposition.setReferencesCapacitySource(null);
    }
  }

  @Test
  void theDrawnByteLimitAndTargetCombine() {
    byte[][] txs = manyTxs(6, -1);
    long limit = txs[0].length * 2L + 8;
    Rig rig = new Rig(0L, limit, txs);
    rig.limit = limit;
    rig.fresh(10L);
    List<String> full = ids(rig.overflow.get());
    long s = txSize(txs);
    withCap(
        RANGE,
        exact(2 * s + 1),
        () ->
            withCap(
                COUNT,
                "3-3",
                () -> {
                  rig.fresh(11L);
                  assertEquals(full.subList(0, 2), ids(rig.overflow.get()), "bytes bind first");
                  assertEquals(
                      com.zw3rk.bean.node.forge.ForgeEbComposition.Bound.BYTES,
                      comp().appliedAt(11L).bound());
                }));
  }

  @Test
  void thePreparedEbIsBuiltUnderTheDrawnTarget() {
    byte[][] txs = manyTxs(6, -1);
    long limit = txs[0].length * 2L + 8;
    RecordingEb eb = new RecordingEb();
    Rig rig = new Rig(400L, limit, null, Era.CONWAY.protocolMajorLow(), 6, null, eb, txs);
    withCap(
        COUNT,
        "3-3",
        () -> {
          rig.body.prebuild().prebuildNow(10L);
          assertEquals(3, eb.preparedFrom.size(), "the prepared EB respects the drawn target");
          assertEquals(1L, comp().countDraws());
          rig.body.supplier().apply(10L);
          assertEquals("hit", rig.body.prebuild().lastStatus());
          assertEquals(3, rig.overflow.get().size(), "the announced overflow is the same EB");
          assertEquals(1L, comp().countDraws(), "the slot reused the prebuild's draw");
        });
  }
}
