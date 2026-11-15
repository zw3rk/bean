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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/**
 * WP6 — {@link LeiosProducerService#announceOverflow}: the EB is forged from the mempool
 * <b>overflow</b> the RB body left behind, persisted (producer store + demo relay store) BEFORE the
 * announcing header diffuses, and the returned header field 11 carries {@code [announced_eb =
 * Blake2b256(fixed-width demo EB bytes), announced_eb_size = the structured leiosEbBytesSize]}. No
 * overflow ⇒ empty (no EB, nil announcement — the upstream {@code mkAndStoreEb} rule).
 */
final class LeiosProducerServiceAnnounceTest {

  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 12_000_000, 1, 1, 3, 4);

  private static byte[] pool(int n) {
    byte[] b = new byte[28];
    for (int i = 0; i < 28; i++) {
      b[i] = (byte) (n + i);
    }
    return b;
  }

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

  /** An armed (full-validation) mempool holding one spendable tx per given input id. */
  private static Mempool armedMempool(byte[]... inputs) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (byte[] in : inputs) {
      tip.put(new Transaction.Input(in, 0), UtxoEntry.ofCoin(5000));
    }
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
    for (byte[] in : inputs) {
      mempool.add(Mempool.Tx.decode(standaloneTx(in)));
    }
    return mempool;
  }

  @Test
  void overflowForgesStoresAndAnnouncesTheEb() {
    byte[] p0 = pool(1);
    Mempool mempool = armedMempool(filled(32, 0x0A), filled(32, 0x0B));
    LeiosProducerService svc =
        LeiosProducerService.build(
                0,
                LeiosTestStake.DEVNET_EPOCHS,
                  LeiosTestStake.keyed(List.of(new PoolStake(p0, 100))),
                  LeiosTestStake.operators(List.of(p0)),
                  List.of(p0),
                  PARAMS,
                  mempool,
                  new LeiosProducerStore())
            .orElseThrow();
    LeiosRelayStore demo = svc.enableDemoWire();

    List<Mempool.Tx> overflow = mempool.snapshot();
    assertEquals(2, overflow.size());
    long slot = 500;
    byte[] announcement = svc.announceOverflow(slot, overflow).orElseThrow();

    // [announced_eb(32), announced_eb_size] — the announced hash is the DEMO wire hash and the
    // size is the structured formula, both recomputable from the demo store's own EB.
    CborReader r = new CborReader(MemorySegment.ofArray(announcement));
    assertEquals(2, r.readArrayHeader());
    byte[] announcedHash = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
    long announcedSize = r.readUInt();
    var point = new com.zw3rk.bean.network.protocols.leios.demo.DemoPoint(slot, announcedHash);
    DemoLeiosFetch.Block served = demo.block(point).orElseThrow();
    assertArrayEquals(
        announcedHash, served.computeEbHash(), "announced_eb = Blake2b256(demo EB bytes)");
    assertEquals(
        DemoLeiosFetch.announcedEbSize(served.references()),
        announcedSize,
        "announced_eb_size = the structured leiosEbBytesSize, not the wire-body length");
    assertEquals(2, served.references().size(), "the EB carries the whole overflow");
    // Persisted BEFORE the header diffuses: the closure is pullable from the demo store already.
    assertTrue(demo.hasTxs(point), "the EB tx closure is stored + offerable");
    assertEquals(2, demo.txsFor(slot, point.ebHash()).orElseThrow().size());
    // H-10: construction happens before the announcing RB appends. The closure is already served,
    // but its transactions remain live until the certification sink confirms them.
    assertEquals(
        2,
        mempool.snapshot().size(),
        "building/publishing an announcement does not pre-commit drain its overflow");
  }

  @Test
  void emptyOverflowAnnouncesNothing() {
    byte[] p0 = pool(1);
    Mempool mempool = armedMempool(filled(32, 0x0C));
    LeiosProducerService svc =
        LeiosProducerService.build(
                0,
                LeiosTestStake.DEVNET_EPOCHS,
                  LeiosTestStake.keyed(List.of(new PoolStake(p0, 100))),
                  LeiosTestStake.operators(List.of(p0)),
                  List.of(p0),
                  PARAMS,
                  mempool,
                  new LeiosProducerStore())
            .orElseThrow();
    svc.enableDemoWire();

    // The body took everything — no overflow ⇒ no EB, nil announcement (mkAndStoreEb), and the
    // mempool is left untouched (those txs are the RB body's).
    Optional<byte[]> announcement = svc.announceOverflow(700, List.of());
    assertTrue(announcement.isEmpty(), "no overflow ⇒ no announcement");
    assertEquals(1, mempool.snapshot().size(), "the body-bound tx stays for the RB packer");
  }

  @Test
  void failedPublishAfterAppendDoesNotThrowOutOfCommit() {
    byte[] p0 = pool(1);
    Mempool mempool = armedMempool(filled(32, 0x0D));
    LeiosProducerService svc =
        LeiosProducerService.build(
                0,
                LeiosTestStake.DEVNET_EPOCHS,
                  LeiosTestStake.keyed(List.of(new PoolStake(p0, 100))),
                  LeiosTestStake.operators(List.of(p0)),
                  List.of(p0),
                  PARAMS,
                  mempool,
                  new LeiosProducerStore())
            .orElseThrow();
    svc.enableDemoWire();
    svc.setEbTxObserver(
        (slot, ebHash, txs) -> {
          throw new IllegalStateException("synthetic durable-closure failure");
        });

    var reservation = svc.reserveOverflowAnnouncement(800, mempool.snapshot()).orElseThrow();
    // The EB is published when the announcing RB has appended (commit), not while reserving. The
    // RB is already on the chain by then, so a publish failure must not unwind the forge.
    invoke(reservation, "commit");
    assertEquals(
        1, mempool.snapshot().size(), "publishing an announcement stays non-destructive");
  }

  /**
   * A certifying RB announces too: the service hands the decoded certified closure to the rebased
   * EB share and reserves the EB it returns, exactly as for a plain RB's overflow.
   */
  @Test
  void certifyingRbReservesTheEbOfTheRebasedShare() {
    // Live r24 (2026-11-03): every certifying forge logged "closure entry 0/379 does not decode
    // (... 4 elements; expected 3 ...)". A W42 store holds each closure entry in the served
    // block-inclusion form [body, wits, aux/nil, is_valid], so the closure is built that way here.
    byte[] inClosure = filled(32, 0x13);
    byte[] inFresh = filled(32, 0x14);
    Mempool mempool = armedMempool(inClosure, inFresh);
    LeiosProducerService svc = phaseTimerService(mempool);
    LeiosRelayStore demo = svc.enableDemoWire();
    LeiosPrototype.arm(LeiosPrototype.W42); // the closure decode reads the generation at the forge
    byte[] parentHash = filled(32, 0x55);
    byte[] closureTx = TxEnvelope.blockInclusionOf(standaloneTx(inClosure));
    assertEquals(0x84, closureTx[0] & 0xFF, "fixture: the W42 4-element served form");
    com.zw3rk.bean.network.protocols.leios.EndorserBlock certified =
        new com.zw3rk.bean.network.protocols.leios.EndorserBlock(
            List.of(
                new com.zw3rk.bean.network.protocols.leios.EndorserBlock.TxRef(
                    filled(32, 0x56), closureTx.length)));
    svc.onRbAnnouncement(parentHash, 880, certified.id());
    svc.sink()
        .announced(
            new com.zw3rk.bean.network.protocols.leios.LeiosAnnounce.BlockAnnouncement(
                880, certified.id(), 0));
    svc.sink().ebFetched(certified, List.of(closureTx));

    List<List<Mempool.Tx>> seen = new java.util.ArrayList<>();
    var reservation =
        svc.reserveCertifyingAnnouncement(
                900,
                parentHash,
                closure -> {
                  seen.add(closure);
                  // The rebase recognises the held copy of the closure's transaction.
                  java.util.Set<String> out =
                      com.zw3rk.bean.node.forge.OptimisticSet.rebaseOnto(
                              mempool.snapshot(), closure)
                          .excluded();
                  return mempool.snapshot().stream()
                      .filter(
                          t ->
                              !out.contains(
                                  java.util.HexFormat.of().formatHex(t.transaction().txId())))
                      .toList();
                })
            .orElseThrow();

    assertEquals(1, seen.size());
    assertEquals(1, seen.get(0).size(), "the certified closure, decoded");
    assertArrayEquals(
        Mempool.Tx.decode(standaloneTx(inClosure)).transaction().txId(),
        seen.get(0).get(0).transaction().txId());
    assertTrue(seen.get(0).get(0).valid());
    CborReader r = new CborReader(MemorySegment.ofArray(reservation.encoded()));
    assertEquals(2, r.readArrayHeader());
    byte[] announced = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
    invoke(reservation, "commit");
    var point = new com.zw3rk.bean.network.protocols.leios.demo.DemoPoint(900, announced);
    assertEquals(1, demo.block(point).orElseThrow().references().size(), "the share's EB");
  }

  @org.junit.jupiter.api.AfterEach
  void resetLeiosPrototype() {
    LeiosPrototype.resetForTesting();
  }

  /**
   * The closure entry decoder reads the forms a store holds: the W42 block-inclusion form keeps its
   * {@code is_valid} (a {@code false} entry is collateral-only for the rebase), and a 3-element
   * mempool envelope and a pre-W42 entry decode as mempool envelopes.
   */
  @Test
  void closureEntriesDecodeInEveryStoredFormAndKeepIsValid() {
    LeiosPrototype.arm(LeiosPrototype.W42); // the live admission seam at major 12
    byte[] standalone = standaloneTx(filled(32, 0x16));
    byte[] id = Mempool.Tx.decode(standalone).transaction().txId();
    byte[] parts = TxEnvelope.blockInclusionOf(standalone);
    TxEnvelope.Parts p = TxEnvelope.read(standalone);
    byte[] invalidEntry =
        TxEnvelope.blockInclusion(p.body(), p.witnessSet(), p.auxiliaryData(), false);
    byte[] threeElement = TxEnvelope.dijkstra(p.body(), p.witnessSet(), p.auxiliaryData());

    Mempool.Tx valid = LeiosProducerService.closureEntryTx(parts, 12, LeiosPrototype.W42);
    Mempool.Tx invalid = LeiosProducerService.closureEntryTx(invalidEntry, 12, LeiosPrototype.W42);
    Mempool.Tx mempoolForm =
        LeiosProducerService.closureEntryTx(threeElement, 12, LeiosPrototype.W42);
    Mempool.Tx preW42 = LeiosProducerService.closureEntryTx(standalone, 9, LeiosPrototype.NONE);

    for (Mempool.Tx tx : List.of(valid, invalid, mempoolForm, preW42)) {
      assertArrayEquals(id, tx.transaction().txId(), "the same transaction in every form");
    }
    assertTrue(valid.valid());
    assertFalse(invalid.valid(), "is_valid=false is read from the W42 entry, not defaulted");
    assertTrue(mempoolForm.valid());
    assertTrue(preW42.valid());
  }

  /** No held closure (an unknown parent) or an undecodable entry: no EB, the share is not built. */
  @Test
  void certifyingRbWithoutAUsableClosureAnnouncesNothing() {
    Mempool mempool = armedMempool(filled(32, 0x15));
    LeiosProducerService svc = phaseTimerService(mempool);
    svc.enableDemoWire();
    AtomicBoolean built = new AtomicBoolean();

    assertTrue(
        svc.reserveCertifyingAnnouncement(
                910,
                filled(32, 0x57),
                closure -> {
                  built.set(true);
                  return mempool.snapshot();
                })
            .isEmpty(),
        "unknown parent: nothing to rebase onto");

    byte[] parentHash = filled(32, 0x58);
    com.zw3rk.bean.network.protocols.leios.EndorserBlock certified =
        new com.zw3rk.bean.network.protocols.leios.EndorserBlock(
            List.of(
                new com.zw3rk.bean.network.protocols.leios.EndorserBlock.TxRef(
                    filled(32, 0x59), 3)));
    svc.onRbAnnouncement(parentHash, 905, certified.id());
    svc.sink()
        .announced(
            new com.zw3rk.bean.network.protocols.leios.LeiosAnnounce.BlockAnnouncement(
                905, certified.id(), 0));
    svc.sink().ebFetched(certified, List.of(new byte[] {(byte) 0xFF, 0x00, 0x01}));
    assertTrue(
        svc.reserveCertifyingAnnouncement(
                920,
                parentHash,
                closure -> {
                  built.set(true);
                  return mempool.snapshot();
                })
            .isEmpty(),
        "an undecodable closure entry: no prediction, no EB");
    assertFalse(built.get(), "the share is never built without a decoded closure");
  }

  private LeiosProducerService phaseTimerService(Mempool mempool) {
    byte[] p0 = pool(1);
    return LeiosProducerService.build(
            0,
            LeiosTestStake.DEVNET_EPOCHS,
            LeiosTestStake.keyed(List.of(new PoolStake(p0, 100))),
            LeiosTestStake.operators(List.of(p0)),
            List.of(p0),
            PARAMS,
            mempool,
            new LeiosProducerStore())
        .orElseThrow();
  }

  @Test
  void phaseTimersEmitTheEbLineWithEveryFieldWhenEnabled() throws Exception {
    Mempool mempool = armedMempool(filled(32, 0x0E));
    LeiosProducerService svc = phaseTimerService(mempool);
    svc.enableDemoWire();
    var lines = new java.util.concurrent.LinkedBlockingQueue<String>();
    int[] reads = {0};
    com.zw3rk.bean.node.forge.ForgePhaseTimers.configureForTest(
        true, () -> ++reads[0] * 1_000_000L, () -> 0L);
    com.zw3rk.bean.node.forge.ForgePhaseTimers.tapLinesForTest(lines::add);
    try {
      svc.reserveOverflowAnnouncement(700, mempool.snapshot()).orElseThrow();
      String line = lines.poll(10, java.util.concurrent.TimeUnit.SECONDS);
      assertTrue(line != null && line.contains("forge-eb-phases slot=700 "), String.valueOf(line));
      for (String f : com.zw3rk.bean.node.forge.ForgePhaseTimers.EB_FIELDS) {
        assertTrue(line.contains(" " + f + "="), f + " missing in " + line);
      }
      assertTrue(line.contains(" gc=") && line.contains(" total="), line);
    } finally {
      com.zw3rk.bean.node.forge.ForgePhaseTimers.resetForTest();
    }
  }

  @Test
  void phaseTimersReadNoClockWhenDisabled() throws Exception {
    Mempool mempool = armedMempool(filled(32, 0x0F));
    LeiosProducerService svc = phaseTimerService(mempool);
    svc.enableDemoWire();
    var lines = new java.util.concurrent.LinkedBlockingQueue<String>();
    int[] reads = {0};
    com.zw3rk.bean.node.forge.ForgePhaseTimers.configureForTest(
        false, () -> ++reads[0], () -> ++reads[0]);
    com.zw3rk.bean.node.forge.ForgePhaseTimers.tapLinesForTest(lines::add);
    try {
      svc.reserveOverflowAnnouncement(701, mempool.snapshot()).orElseThrow();
      assertEquals(0, reads[0], "disabled: no clock or GC read");
      assertTrue(lines.poll(300, java.util.concurrent.TimeUnit.MILLISECONDS) == null);
    } finally {
      com.zw3rk.bean.node.forge.ForgePhaseTimers.resetForTest();
    }
  }

  @Test
  void commitTimersEmitOneLineWithEveryFieldWhenEnabled() throws Exception {
    Mempool mempool = armedMempool(filled(32, 0x10));
    LeiosProducerService svc = phaseTimerService(mempool);
    svc.enableDemoWire();
    var lines = new java.util.concurrent.LinkedBlockingQueue<String>();
    int[] reads = {0};
    com.zw3rk.bean.node.forge.ForgePhaseTimers.configureForTest(
        true, () -> ++reads[0] * 1_000_000L, () -> 0L);
    com.zw3rk.bean.node.forge.ForgePhaseTimers.tapLinesForTest(lines::add);
    try {
      var reservation = svc.reserveOverflowAnnouncement(702, mempool.snapshot()).orElseThrow();
      String prep = lines.poll(10, java.util.concurrent.TimeUnit.SECONDS);
      assertTrue(prep != null && prep.contains("forge-eb-phases slot=702 "), String.valueOf(prep));
      invoke(reservation, "commit");
      String line = lines.poll(10, java.util.concurrent.TimeUnit.SECONDS);
      assertTrue(line != null && line.contains("forge-eb-commit slot=702 "), String.valueOf(line));
      for (String f : com.zw3rk.bean.node.forge.ForgePhaseTimers.COMMIT_FIELDS) {
        assertTrue(line.contains(" " + f + "="), f + " missing in " + line);
      }
      assertTrue(line.contains(" thread=") && line.contains(" notifierHolder=-"), line);
      assertTrue(line.contains(" gc=") && line.contains(" total="), line);
      assertTrue(lines.poll(300, java.util.concurrent.TimeUnit.MILLISECONDS) == null);
    } finally {
      com.zw3rk.bean.node.forge.ForgePhaseTimers.resetForTest();
    }
  }

  @Test
  void commitTimersReadNoClockAndEmitNoLineWhenDisabled() throws Exception {
    Mempool mempool = armedMempool(filled(32, 0x11));
    LeiosProducerService svc = phaseTimerService(mempool);
    svc.enableDemoWire();
    var lines = new java.util.concurrent.LinkedBlockingQueue<String>();
    int[] reads = {0};
    com.zw3rk.bean.node.forge.ForgePhaseTimers.configureForTest(
        false, () -> ++reads[0], () -> ++reads[0]);
    com.zw3rk.bean.node.forge.ForgePhaseTimers.tapLinesForTest(lines::add);
    try {
      var reservation = svc.reserveOverflowAnnouncement(703, mempool.snapshot()).orElseThrow();
      invoke(reservation, "commit");
      assertEquals(0, reads[0], "disabled: no clock or GC read on the commit path");
      assertTrue(lines.poll(300, java.util.concurrent.TimeUnit.MILLISECONDS) == null);
    } finally {
      com.zw3rk.bean.node.forge.ForgePhaseTimers.resetForTest();
    }
  }

  @Test
  void aHeldNotifierMonitorShowsUpInTheCommitWaitField() throws Exception {
    Mempool mempool = armedMempool(filled(32, 0x12));
    LeiosProducerService svc = phaseTimerService(mempool);
    svc.enableDemoWire();
    var lines = new java.util.concurrent.LinkedBlockingQueue<String>();
    com.zw3rk.bean.node.forge.ForgePhaseTimers.configureForTest(true, System::nanoTime, null);
    com.zw3rk.bean.node.forge.ForgePhaseTimers.tapLinesForTest(lines::add);
    try {
      var reservation = svc.reserveOverflowAnnouncement(704, mempool.snapshot()).orElseThrow();
      assertTrue(lines.poll(10, java.util.concurrent.TimeUnit.SECONDS) != null); // the prep line
      var field = LeiosProducerService.class.getDeclaredField("notifier");
      field.setAccessible(true);
      Object notifier = field.get(svc);
      var held = new java.util.concurrent.CountDownLatch(1);
      Thread holder =
          new Thread(
              () -> {
                synchronized (notifier) {
                  held.countDown();
                  try {
                    Thread.sleep(400);
                  } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                  }
                }
              });
      holder.start();
      assertTrue(held.await(10, java.util.concurrent.TimeUnit.SECONDS));
      invoke(reservation, "commit");
      holder.join();
      String line = lines.poll(10, java.util.concurrent.TimeUnit.SECONDS);
      assertTrue(line != null && line.contains("forge-eb-commit slot=704 "), String.valueOf(line));
      java.util.regex.Matcher m =
          java.util.regex.Pattern.compile(" notifierWait=([0-9.]+)").matcher(line);
      assertTrue(m.find(), line);
      assertTrue(Double.parseDouble(m.group(1)) >= 100.0, "wait field shows the hold: " + line);
      assertTrue(line.contains(" notifierHolder=unlabelled"), line);
    } finally {
      com.zw3rk.bean.node.forge.ForgePhaseTimers.resetForTest();
    }
  }

  private static LeiosProducerService plainService(Mempool mempool, byte[] p0) {
    return LeiosProducerService.build(
            0,
            LeiosTestStake.DEVNET_EPOCHS,
            LeiosTestStake.keyed(List.of(new PoolStake(p0, 100))),
            LeiosTestStake.operators(List.of(p0)),
            List.of(p0),
            PARAMS,
            mempool,
            new LeiosProducerStore())
        .orElseThrow();
  }

  private static LeiosProducerNotifier notifierOf(LeiosProducerService svc) throws Exception {
    var f = LeiosProducerService.class.getDeclaredField("notifier");
    f.setAccessible(true);
    return (LeiosProducerNotifier) f.get(svc);
  }

  private static byte[] ebIdOf(byte[] announcement) {
    CborReader r = new CborReader(MemorySegment.ofArray(announcement));
    r.readArrayHeader();
    return r.readByteString().toArray(ValueLayout.JAVA_BYTE);
  }

  /** E14 (c): a publish that fails after the RB appended, even with an Error, still commits. */
  @Test
  void theReservationStaysCommittedAfterASwallowedPublishFailure() throws Exception {
    for (Throwable failure :
        new Throwable[] {new IllegalStateException("synthetic"), new Error("synthetic error")}) {
      byte[] p0 = pool(1);
      Mempool mempool = armedMempool(filled(32, 0x20));
      LeiosProducerService svc = plainService(mempool, p0);
      svc.enableDemoWire();
      svc.setEbTxObserver(
          (slot, ebHash, txs) -> {
            if (failure instanceof Error e) {
              throw e;
            }
            throw (RuntimeException) failure;
          });
      var reservation = svc.reserveOverflowAnnouncement(810, mempool.snapshot()).orElseThrow();
      byte[] ebId = ebIdOf(reservation.encoded());
      LeiosProducerNotifier notifier = notifierOf(svc);
      assertFalse(notifier.isCommitted(ebId), "reserved, not yet committed");

      invoke(reservation, "commit"); // must not throw

      assertTrue(
          notifier.isCommitted(ebId),
          "the reservation commits after " + failure.getClass().getSimpleName());
      invoke(reservation, "abort"); // idempotent: cannot undo a committed reservation
      assertTrue(notifier.isCommitted(ebId));
    }
  }

  /** E14 (c): a failure while preparing the announcement releases the reservation it made. */
  @Test
  void aPreparationFailureAbortsTheReservation() throws Exception {
    byte[] p0 = pool(1);
    Mempool mempool = armedMempool(filled(32, 0x21));
    LeiosProducerService svc = plainService(mempool, p0);
    svc.enableDemoWire();
    boolean[] reserved = {false};
    // The phase-timer clock is read at every mark. Once the notifier has reserved the EB, the next
    // mark (inside the construction try-block) fails.
    com.zw3rk.bean.node.forge.ForgePhaseTimers.configureForTest(
        true,
        () -> {
          boolean inForge =
              StackWalker.getInstance()
                  .walk(
                      st ->
                          st.anyMatch(f -> f.getMethodName().equals("forgeUnpublished")));
          if (inForge) {
            reserved[0] = true;
          } else if (reserved[0]) {
            throw new IllegalStateException("synthetic preparation failure");
          }
          return System.nanoTime();
        },
        () -> 0L);
    try {
      assertThrows(
          IllegalStateException.class,
          () -> svc.reserveOverflowAnnouncement(820, mempool.snapshot()));
      assertEquals(0, notifierOf(svc).reservationCount(), "the failed preparation released it");
      assertEquals(0, svc.retainedEbAnnounceSlots());
      assertEquals(1, mempool.snapshot().size(), "the tx never left the mempool");
    } finally {
      com.zw3rk.bean.node.forge.ForgePhaseTimers.resetForTest();
    }
  }

  /** E14 (c): the announce slot and the demo store follow the COMMITTED retry, not the abort. */
  @Test
  void announceSlotAndDemoStoreFollowTheRetryCommit() throws Exception {
    byte[] p0 = pool(1);
    Mempool mempool = armedMempool(filled(32, 0x22));
    LeiosProducerService svc = plainService(mempool, p0);
    LeiosRelayStore demo = svc.enableDemoWire();

    var first = svc.reserveOverflowAnnouncement(830, mempool.snapshot()).orElseThrow();
    invoke(first, "abort");
    assertEquals(0, svc.retainedEbAnnounceSlots(), "an aborted attempt records no announce slot");

    var retry = svc.reserveOverflowAnnouncement(830, mempool.snapshot()).orElseThrow();
    byte[] hash = ebIdOf(retry.encoded());
    var point = new com.zw3rk.bean.network.protocols.leios.demo.DemoPoint(830, hash);
    assertEquals(0, svc.retainedEbAnnounceSlots(), "reserved, not yet committed");
    assertTrue(demo.block(point).isEmpty());

    invoke(retry, "commit");

    assertEquals(1, svc.retainedEbAnnounceSlots(), "the retry's commit records the announce slot");
    assertTrue(demo.block(point).isPresent(), "the demo store holds the retry's EB");
    assertTrue(demo.hasTxs(point));
  }

  /** W43-OPS-2: the offer counters are exported by name, from the demo relay store. */
  @Test
  void offerCountersAreExportedOnMetrics() {
    byte[] p0 = pool(1);
    LeiosProducerService svc = plainService(armedMempool(filled(32, 0x23)), p0);
    String off = svc.offerMetricsText();
    assertTrue(off.contains("# TYPE bean_leios_offers_sent_total counter"), off);
    assertTrue(off.contains("\nbean_leios_offers_held_by_lead_total 0\n"), off);
    LeiosRelayStore demo = svc.enableDemoWire();
    assertEquals(demo.offersSent(), 0);
    assertTrue(svc.offerMetricsText().contains("\nbean_leios_offers_sent_total 0\n"));
  }

  /** Reflectively reach the (private) commit/abort callbacks of a reservation. */
  private static void invoke(Object target, String method) {
    try {
      var m = target.getClass().getDeclaredMethod(method);
      m.setAccessible(true);
      m.invoke(target);
    } catch (ReflectiveOperationException e) {
      throw new AssertionError(e);
    }
  }

  @Test
  void anAbortedReservationLeavesNoEbNoOfferAndNoAnnounceSlot() {
    byte[] p0 = pool(1);
    Mempool mempool = armedMempool(filled(32, 0x0E));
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

    var reservation = svc.reserveOverflowAnnouncement(900, mempool.snapshot()).orElseThrow();
    byte[] announcement = reservation.encoded();
    CborReader r = new CborReader(MemorySegment.ofArray(announcement));
    r.readArrayHeader();
    byte[] announcedHash = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
    var point = new com.zw3rk.bean.network.protocols.leios.demo.DemoPoint(900, announcedHash);

    // Reserved, not yet appended: nothing is published or offered.
    assertTrue(store.poll(10).isEmpty(), "no BlockOffer before the RB appends");
    assertTrue(demo.block(point).isEmpty(), "no demo EB before the RB appends");

    invoke(reservation, "abort");

    assertTrue(store.poll(10).isEmpty(), "an aborted attempt leaves no offer");
    assertTrue(demo.block(point).isEmpty(), "an aborted attempt leaves no demo EB");
    assertTrue(!demo.hasTxs(point), "an aborted attempt leaves no demo closure");

    // The same slot re-reserved and committed publishes exactly once.
    var retry = svc.reserveOverflowAnnouncement(900, mempool.snapshot()).orElseThrow();
    invoke(retry, "commit");
    assertEquals(1, store.poll(10).size(), "the committed attempt is offered once");
  }

  @Test
  void producerWiringUsesTheTransactionalAnnouncementSource() throws Exception {
    String source =
        Files.readString(Path.of("src/main/java/com/zw3rk/bean/node/ProducerWiring.java"));
    int at = source.indexOf(".setLeiosAnnounceSource(");
    assertTrue(at >= 0, "producer must still install the Leios announcement source");
    String call = source.substring(at, source.indexOf("poolProducers.add", at));
    assertTrue(
        call.contains("LeiosAnnounceSource.transactional"),
        "byte-only wiring has no commit/abort lifecycle: " + call.replaceAll("\\s+", " "));
    assertTrue(
        call.contains("reserveOverflowAnnouncement"),
        "live wiring must reserve rather than destructively forge/remove");
  }
}
