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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoView;
import com.zw3rk.bean.consensus.utxo.UtxoPin;
import com.zw3rk.bean.consensus.utxo.UtxoPinInvalidatedException;
import com.zw3rk.bean.consensus.utxo.UtxoPinScanContendedException;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.MemPackTxOut;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.MultiForkUtxo;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.lang.foreign.MemorySegment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * HC21 Phase B, UTxO half: a {@link UtxoPin} taken from the production {@link MultiForkUtxoSink} at
 * point P answers {@code byTxIn}, {@code byAddress} and {@code wholeCbor} with exactly the bytes
 * the live {@link SnapshotUtxoLsm} served while its head was at P — forever, as upstream's held
 * forker does (ouroboros-consensus {@code 0ce94ef21} {@code V2.hs:467-477}, {@code
 * V2/InMemory.hs:95}): after {@code persistUpTo} settles past P (several times, over consumed,
 * produced and re-produced keys), after a rollback orphans P and a competing branch settles past
 * the fork point and past P's slot, through nested rollbacks, at the anchor and at the settled
 * point, and under concurrent folds and rollbacks. A store replacement it cannot follow (the deep
 * re-anchor's reset) makes it throw {@link UtxoPinInvalidatedException}, never answer wrongly.
 *
 * <p>Each pinned answer is compared byte for byte with the live answer recorded when the head was
 * at the pin's point. Real-shaped data: Conway blocks carrying real transaction bodies, a MemPack
 * snapshot table and the off-heap base the production boot builds (the {@link
 * MultiForkUtxoSinkTest} fixtures).
 */
final class MultiForkUtxoSinkPinTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final int NET = 0;
  private static final byte[] TAG0 =
      HEX.parseHex("001d60986cdecfc4f555a8605d621505a4a82c25c574f59fd0b79e2acdaf0200eedd01");
  private static final byte[] TAG2 =
      HEX.parseHex(
          "02015691d68ad87582fc89b9ac43fd0227cfa4108efb791b9987b290a9ba"
              + "85b06c5a4edd9c1b857a1b55106ee40191bb091025984a9d01000000f68597d600c99f00");
  private static final byte[] TAG0_CONWAY =
      MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG0), NET);
  private static final byte[] TAG2_CONWAY =
      MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG2), NET);
  private static final Transaction.Input BASE_A = new Transaction.Input(txid(0xAA), 0);
  private static final Transaction.Input BASE_B = new Transaction.Input(txid(0xBB), 1);
  private static final LedgerPoint BASE_POINT = new LedgerPoint(100, hashFor(100, 0));
  private static final int ADDRESSES = 5;

  // ------------------------------------------------------------------ the tests

  /**
   * On the selected chain: P stays exact while {@code persistUpTo} settles past it again and again
   * (a base key and earlier outputs consumed after P, new outputs produced after P).
   */
  @Test
  void aPinAnswersItsPointWhilePersistUpToSettlesPastIt(@TempDir Path dir) throws Exception {
    int k = 8;
    Model model = new Model(7);
    List<Block> before = model.blocks(1, 20, 0, Set.of(BASE_A));
    List<Block> after = model.blocks(21, 60, 0, Set.of(BASE_B));
    Queries q = Queries.over(model);
    try (Stack s = new Stack(dir, k, null)) {
      s.applyAll(before.subList(0, 10));
      s.sink.persistUpTo(105); // something is settled before P
      s.applyAll(before.subList(10, 20));
      LedgerPoint p = before.get(19).point();
      Answers atP = q.answers(s.lsm);
      UtxoPin pin = s.sink.pin(p).orElseThrow();
      q.assertAnswers(atP, pin, "right after the pin");
      for (int i = 0; i < after.size(); i += 5) {
        s.applyAll(after.subList(i, i + 5));
        s.sink.persistUpTo(after.get(i + 4).point().slot() - k);
        q.assertAnswers(atP, pin, "after block " + (21 + i + 4));
      }
      assertTrue(s.lsm.highestFlushedSlot() > p.slot() + 20, "settled well past P");
      assertFalse(Arrays.equals(atP.byTxIn(), q.answers(s.lsm).byTxIn()), "the live view moved on");
      assertTrue(pin.logEntries() > 0, "the settled writes past P were logged");
      assertTrue(pin.logBytes() > 0);
      assertEquals(1, s.sink.pinCount());
      assertEquals(pin.logEntries(), s.sink.pinLogEntries());
      assertEquals(pin.logBytes(), s.sink.pinLogBytes());
      pin.close();
    }
  }

  /**
   * Orphaned: pin P on branch A, roll back to the fork point F, follow a competing branch B that
   * re-includes some of A's transactions (re-produced keys, re-consumed inputs) and spends others
   * differently, and settle B past F and past P's slot. P keeps answering A's state; a fresh pin of
   * P is refused (hash-exact).
   */
  @Test
  void anOrphanedPinAnswersItsPointAfterTheCompetingBranchSettlesPastIt(@TempDir Path dir)
      throws Exception {
    int k = 8;
    Model main = new Model(11);
    List<Block> prefix = main.blocks(1, 15, 0, Set.of(BASE_A));
    Model branchB = main.fork(12);
    List<Block> branchA = main.blocks(16, 25, 1, Set.of(BASE_B));
    List<Block> competing = branchB.blocksReplaying(16, 45, 2, branchA, Set.of(BASE_B));
    Queries q = Queries.over(main, branchB);
    try (Stack s = new Stack(dir, k, null)) {
      s.applyAll(prefix);
      s.sink.persistUpTo(105);
      s.applyAll(branchA);
      LedgerPoint f = prefix.get(14).point();
      LedgerPoint p = branchA.get(9).point();
      Answers atP = q.answers(s.lsm);
      UtxoPin pin = s.sink.pin(p).orElseThrow();
      s.sink.rollbackTo(f);
      for (int i = 0; i < competing.size(); i += 5) {
        s.applyAll(competing.subList(i, i + 5));
        s.sink.persistUpTo(competing.get(i + 4).point().slot() - k);
        q.assertAnswers(atP, pin, "competing block " + (16 + i + 4));
      }
      assertTrue(s.lsm.highestFlushedSlot() > p.slot(), "B settled past P's slot");
      assertTrue(s.sink.pin(p).isEmpty(), "P is off the chain: a fresh pin is refused");
      assertTrue(pin.logEntries() > 0);
      pin.close();
      assertEquals(0, s.sink.pinCount());
    }
  }

  /**
   * HC21 F8.1, the realign twin of {@link
   * #anOrphanedPinAnswersItsPointAfterTheCompetingBranchSettlesPastIt}: the sink is cut back to F
   * by {@code realignTo} (a resume or recovery) instead of {@code rollbackTo}, and the competing
   * branch settles past P. The realign must lower the pins' thresholds as the rollback does
   * (without it B's settled writes at or below P's slot were taken for P's own).
   */
  @Test
  void anOrphanedPinAnswersItsPointAfterARealignAndTheCompetingBranchSettlesPastIt(
      @TempDir Path dir) throws Exception {
    int k = 8;
    Model main = new Model(11);
    List<Block> prefix = main.blocks(1, 15, 0, Set.of(BASE_A));
    Model branchB = main.fork(12);
    List<Block> branchA = main.blocks(16, 25, 1, Set.of(BASE_B));
    List<Block> competing = branchB.blocksReplaying(16, 45, 2, branchA, Set.of(BASE_B));
    Queries q = Queries.over(main, branchB);
    try (Stack s = new Stack(dir, k, null)) {
      s.applyAll(prefix);
      s.sink.persistUpTo(105);
      s.applyAll(branchA);
      LedgerPoint f = prefix.get(14).point();
      LedgerPoint p = branchA.get(9).point();
      Answers atP = q.answers(s.lsm);
      UtxoPin pin = s.sink.pin(p).orElseThrow();
      assertTrue(s.sink.realignTo(f), "fixture: the realign ran");
      for (int i = 0; i < competing.size(); i += 5) {
        s.applyAll(competing.subList(i, i + 5));
        s.sink.persistUpTo(competing.get(i + 4).point().slot() - k);
        q.assertAnswers(atP, pin, "competing block " + (16 + i + 4));
      }
      assertTrue(s.lsm.highestFlushedSlot() > p.slot(), "B settled past P's slot");
      assertTrue(s.sink.pin(p).isEmpty(), "P is off the chain: a fresh pin is refused");
      assertTrue(pin.logEntries() > 0);
      pin.close();
      assertEquals(0, s.sink.pinCount());
    }
  }

  /**
   * Nested: P on branch A is orphaned by a rollback to F1, Q on branch B is pinned, then a deeper
   * rollback to F2 &lt; F1 orphans both, and branch C settles past everything. Both pins stay
   * exact.
   */
  @Test
  void nestedRollbacksKeepEveryPinExact(@TempDir Path dir) throws Exception {
    int k = 8;
    Model m = new Model(21);
    List<Block> prefix = m.blocks(1, 10, 0, Set.of(BASE_A));
    Model atF2 = m.fork(22);
    List<Block> a1 = m.blocks(11, 15, 1, Set.of());
    Model atF1 = m.fork(23);
    List<Block> a2 = m.blocks(16, 20, 1, Set.of(BASE_B));
    List<Block> b = atF1.blocksReplaying(16, 25, 3, a2, Set.of());
    List<Block> c = atF2.blocksReplaying(11, 50, 4, a1, Set.of(BASE_B));
    Queries q = Queries.over(m, atF1, atF2);
    try (Stack s = new Stack(dir, k, null)) {
      s.applyAll(prefix);
      s.sink.persistUpTo(105);
      s.applyAll(a1);
      s.applyAll(a2);
      Answers atP = q.answers(s.lsm);
      UtxoPin pinP = s.sink.pin(a2.get(4).point()).orElseThrow();
      s.sink.rollbackTo(a1.get(4).point()); // F1
      s.applyAll(b);
      Answers atQ = q.answers(s.lsm);
      UtxoPin pinQ = s.sink.pin(b.get(9).point()).orElseThrow();
      s.sink.persistUpTo(108); // still below F2
      q.assertAnswers(atP, pinP, "P after B");
      q.assertAnswers(atQ, pinQ, "Q after B");
      s.sink.rollbackTo(prefix.get(9).point()); // F2
      for (int i = 0; i < c.size(); i += 5) {
        s.applyAll(c.subList(i, i + 5));
        s.sink.persistUpTo(c.get(i + 4).point().slot() - k);
        q.assertAnswers(atP, pinP, "P, C block " + (11 + i + 4));
        q.assertAnswers(atQ, pinQ, "Q, C block " + (11 + i + 4));
      }
      assertTrue(s.lsm.highestFlushedSlot() > b.get(9).point().slot(), "C settled past Q");
      pinP.close();
      pinQ.close();
    }
  }

  /** A pin at the anchor (before any block) and one at the settled point both stay exact. */
  @Test
  void pinsAtTheAnchorAndAtTheSettledPointStayExact(@TempDir Path dir) throws Exception {
    int k = 8;
    Model m = new Model(31);
    List<Block> blocks = m.blocks(1, 60, 0, Set.of(BASE_A, BASE_B));
    Queries q = Queries.over(m);
    try (Stack s = new Stack(dir, k, null)) {
      Answers atBase = q.answers(s.lsm);
      UtxoPin anchor = s.sink.pin(BASE_POINT).orElseThrow();
      s.applyAll(blocks.subList(0, 15));
      Answers atS = q.answers(s.lsm);
      LedgerPoint settled = blocks.get(14).point();
      s.applyAll(blocks.subList(15, 30));
      s.sink.persistUpTo(settled.slot());
      assertEquals(settled.slot(), s.lsm.highestFlushedSlot());
      UtxoPin atSettled = s.sink.pin(settled).orElseThrow(); // the settled handle
      q.assertAnswers(atS, atSettled, "the settled pin right after the fold");
      for (int i = 30; i < 60; i += 5) {
        s.applyAll(blocks.subList(i, i + 5));
        s.sink.persistUpTo(blocks.get(i + 4).point().slot() - k);
        q.assertAnswers(atBase, anchor, "anchor pin, block " + (i + 5));
        q.assertAnswers(atS, atSettled, "settled pin, block " + (i + 5));
      }
      anchor.close();
      atSettled.close();
    }
  }

  /**
   * Close drops the log at once (entries and bytes back to zero, the pin leaves the metrics) and
   * stops all logging work for it; a read after close fails.
   */
  @Test
  void closeDropsTheLogAndStopsTheLogging(@TempDir Path dir) throws Exception {
    int k = 8;
    Model m = new Model(41);
    List<Block> blocks = m.blocks(1, 60, 0, Set.of(BASE_A));
    Queries q = Queries.over(m);
    try (Stack s = new Stack(dir, k, null)) {
      s.applyAll(blocks.subList(0, 20));
      UtxoPin pin = s.sink.pin(blocks.get(19).point()).orElseThrow();
      s.applyAll(blocks.subList(20, 40));
      s.sink.persistUpTo(blocks.get(39).point().slot() - k);
      assertTrue(pin.logEntries() > 0, "crossed: the log holds priors");
      assertTrue(s.lsm.pinFoldKeysExamined() > 0);
      pin.close();
      pin.close(); // idempotent
      assertEquals(0, pin.logEntries());
      assertEquals(0, pin.logBytes());
      assertEquals(0, s.sink.pinCount());
      assertEquals(0, s.sink.pinLogEntries());
      assertEquals(0, s.sink.pinLogBytes());
      long examined = s.lsm.pinFoldKeysExamined();
      s.applyAll(blocks.subList(40, 60));
      s.sink.persistUpTo(blocks.get(59).point().slot() - k);
      assertEquals(examined, s.lsm.pinFoldKeysExamined(), "no logging work after close");
      assertThrows(IllegalStateException.class, () -> pin.byTxIn(q.txIns));
      assertThrows(IllegalStateException.class, () -> pin.byAddress(q.addressSets.get(0)));
      assertThrows(IllegalStateException.class, pin::wholeCbor);
    }
  }

  /**
   * No pin, no log work: folds with no pin, and folds below a held pin's point, examine nothing;
   * the first fold past the pin does (the positive control).
   */
  @Test
  void foldsNoPinReferencesDoNoLogWork(@TempDir Path dir) throws Exception {
    int k = 8;
    Model m = new Model(51);
    List<Block> blocks = m.blocks(1, 80, 0, Set.of(BASE_A, BASE_B));
    try (Stack s = new Stack(dir, k, null)) {
      for (int i = 0; i < 40; i += 5) {
        s.applyAll(blocks.subList(i, i + 5));
        s.sink.persistUpTo(blocks.get(i + 4).point().slot() - k);
      }
      assertTrue(s.lsm.highestFlushedSlot() > 120, "folds happened");
      assertEquals(0, s.lsm.pinFoldKeysExamined(), "no pin: no log work");
      UtxoPin pin = s.sink.pin(blocks.get(39).point()).orElseThrow();
      s.applyAll(blocks.subList(40, 45));
      s.sink.persistUpTo(blocks.get(38).point().slot()); // below the pin
      assertEquals(0, s.lsm.pinFoldKeysExamined(), "a fold below the pin: no log work");
      assertEquals(0, pin.logEntries());
      s.applyAll(blocks.subList(45, 80));
      s.sink.persistUpTo(blocks.get(79).point().slot() - k);
      assertTrue(s.lsm.pinFoldKeysExamined() > 0, "a fold past the pin logs (control)");
      pin.close();
    }
  }

  /**
   * The deep re-anchor ({@code DeepReanchorRederive}: sink rollback to the base, then {@code
   * SnapshotUtxoLsm.reset}) replaces the settled store in a way no log can follow: every read of an
   * open pin throws {@link UtxoPinInvalidatedException} and its log is gone.
   */
  @Test
  void aResetInvalidatesThePinInsteadOfAnsweringFromTheReplacedStore(@TempDir Path dir)
      throws Exception {
    int k = 8;
    Model m = new Model(61);
    List<Block> blocks = m.blocks(1, 40, 0, Set.of(BASE_A));
    Queries q = Queries.over(m);
    try (Stack s = new Stack(dir, k, null)) {
      s.applyAll(blocks.subList(0, 20));
      UtxoPin pin = s.sink.pin(blocks.get(19).point()).orElseThrow();
      s.applyAll(blocks.subList(20, 40));
      s.sink.persistUpTo(blocks.get(39).point().slot() - k);
      s.sink.rollbackTo(BASE_POINT);
      s.lsm.reset(BASE_POINT);
      assertThrows(UtxoPinInvalidatedException.class, () -> pin.byTxIn(q.txIns));
      assertThrows(UtxoPinInvalidatedException.class, () -> pin.byAddress(q.addressSets.get(0)));
      assertThrows(
          UtxoPinInvalidatedException.class, () -> pin.byAddress(q.addressSets.get(0), () -> true));
      assertThrows(UtxoPinInvalidatedException.class, pin::wholeCbor);
      assertEquals(0, pin.logEntries());
      assertEquals(0, s.sink.pinCount());
      pin.close(); // closing an invalidated pin is harmless
    }
  }

  /**
   * Pins never clamp {@code persistUpTo}: with the window bound on (the durable tip trailing by k,
   * no periodic caller) a long-held pin leaves the window, the frontier and the live view exactly
   * as without it, and its log stays within the keys written after it.
   */
  @Test
  void aHeldPinDoesNotClampTheWindowBound(@TempDir Path dir) throws Exception {
    int k = 8;
    Model m = new Model(71);
    List<Block> blocks = m.blocks(1, 200, 0, Set.of(BASE_A, BASE_B));
    Queries q = Queries.over(m);
    int keysAfterPin = m.keysTouchedFrom(12); // the pin is at block 11 (index 10)
    long[] withPin = runBounded(dir.resolve("pin"), k, blocks, q, 10, keysAfterPin);
    long[] withoutPin = runBounded(dir.resolve("none"), k, blocks, q, -1, 0);
    assertArrayEquals(withoutPin, withPin, "window depth, frontier and view unchanged by the pin");
    assertTrue(withPin[0] <= 2 * k, "the window stays within 2k, was " + withPin[0]);
    assertTrue(withPin[1] >= 100 + 200 - 2 * k, "the frontier follows, was " + withPin[1]);
  }

  /** {@code [maxDepth, flushedSlot, liveViewHash]} of one bounded run. */
  private static long[] runBounded(
      Path dir, int k, List<Block> blocks, Queries q, int pinAt, int keysAfterPin)
      throws Exception {
    long[] applied = {BASE_POINT.slot()};
    try (Stack s = new Stack(dir, k, () -> applied[0] - k)) {
      UtxoPin pin = null;
      Answers atP = null;
      int maxDepth = 0;
      for (int i = 0; i < blocks.size(); i++) {
        applied[0] = blocks.get(i).point().slot();
        s.apply(blocks.get(i));
        maxDepth = Math.max(maxDepth, s.sink.volatileDepth());
        if (i == pinAt) {
          atP = q.answers(s.lsm);
          pin = s.sink.pin(blocks.get(i).point()).orElseThrow();
        }
        if (pin != null && i % 50 == 0) {
          q.assertAnswers(atP, pin, "held pin, block " + (i + 1));
        }
      }
      if (pin != null) {
        q.assertAnswers(atP, pin, "held pin at the end");
        assertTrue(pin.logEntries() > 0);
        assertTrue(
            pin.logEntries() <= keysAfterPin,
            "the log holds at most the keys written after the pin: "
                + pin.logEntries()
                + " > "
                + keysAfterPin);
        pin.close();
      }
      return new long[] {
        maxDepth, s.lsm.highestFlushedSlot(), Arrays.hashCode(q.answers(s.lsm).byTxIn())
      };
    }
  }

  /**
   * Readers on many threads hammer two pins (one that a rollback later orphans) with every query
   * while the fold thread applies blocks, persists after every block and rolls back; every answer
   * equals the one recorded at its pin's point. Bounded by a timeout.
   */
  @Test
  void concurrentReadersAlwaysSeeThePinnedPointWhileTheFoldPersistsAndRollsBack(@TempDir Path dir)
      throws Exception {
    int k = 8;
    Model m = new Model(81);
    List<Block> prefix = m.blocks(1, 30, 0, Set.of(BASE_A));
    Model fork = m.fork(82);
    List<Block> orphan = m.blocks(31, 36, 1, Set.of(BASE_B));
    List<Block> rest = fork.blocksReplaying(31, 230, 2, orphan, Set.of(BASE_B));
    Queries q = Queries.over(m, fork);
    long[] applied = {BASE_POINT.slot()};
    try (Stack s = new Stack(dir, k, null)) {
      s.applyAll(prefix);
      Answers atP = q.answers(s.lsm);
      UtxoPin onChain = s.sink.pin(prefix.get(29).point()).orElseThrow();
      s.applyAll(orphan);
      Answers atO = q.answers(s.lsm);
      UtxoPin orphaned = s.sink.pin(orphan.get(5).point()).orElseThrow();
      AtomicBoolean stop = new AtomicBoolean();
      AtomicLong reads = new AtomicLong();
      AtomicLong contended = new AtomicLong();
      ConcurrentLinkedQueue<String> wrong = new ConcurrentLinkedQueue<>();
      List<Thread> readers = new ArrayList<>();
      for (int t = 0; t < 6; t++) {
        int seed = t;
        readers.add(
            Thread.ofPlatform()
                .start(
                    () -> {
                      Random r = new Random(seed);
                      while (!stop.get()) {
                        boolean first = r.nextBoolean();
                        UtxoPin pin = first ? onChain : orphaned;
                        Answers want = first ? atP : atO;
                        try {
                          String bad = q.check(want, pin, r.nextInt(3), r);
                          if (bad != null) {
                            wrong.add(bad);
                          }
                        } catch (UtxoPinScanContendedException e) {
                          // R3-2 "ask again" contract: a pinned scan that stays contended after
                          // PIN_SCAN_ATTEMPTS is a legitimate outcome; the client retries. Not a
                          // wrong answer, not a read.
                          contended.incrementAndGet();
                          continue;
                        } catch (RuntimeException e) {
                          StringBuilder chain = new StringBuilder(e.toString());
                          for (Throwable c = e.getCause(); c != null; c = c.getCause()) {
                            chain.append(" <- ").append(c);
                          }
                          for (StackTraceElement f : e.getStackTrace()) {
                            if (f.getClassName().startsWith("com.zw3rk")) {
                              chain.append("\n    at ").append(f);
                            }
                          }
                          wrong.add(chain.toString());
                        }
                        reads.incrementAndGet();
                      }
                    }));
      }
      assertTimeoutPreemptively(
          Duration.ofMinutes(3),
          () -> {
            s.sink.rollbackTo(prefix.get(29).point()); // orphans the second pin
            for (Block b : rest) {
              applied[0] = b.point().slot();
              s.apply(b);
              s.sink.persistUpTo(applied[0] - k);
            }
          });
      stop.set(true);
      for (Thread t : readers) {
        t.join(Duration.ofSeconds(30).toMillis());
      }
      assertTrue(wrong.isEmpty(), "wrong or failed pinned answers: " + wrong.peek());
      assertTrue(
          reads.get() > 50,
          "readers ran concurrently, reads = " + reads.get() + ", contended = " + contended.get());
      assertTrue(s.lsm.highestFlushedSlot() > orphan.get(5).point().slot());
      q.assertAnswers(atP, onChain, "on-chain pin at the end");
      q.assertAnswers(atO, orphaned, "orphaned pin at the end");
      onChain.close();
      orphaned.close();
    }
  }

  // ------------------------------------------------------------- the stack

  /**
   * A production-shaped UTxO stack: MemPack tables, off-heap base, LSM overlay, live view, sink.
   */
  private static final class Stack implements AutoCloseable {
    final RawUtxoStore base;
    final LsmUtxoStore overlay;
    final SnapshotUtxoLsm lsm;
    final MultiForkUtxoSink sink;

    Stack(Path dir, int k, LongSupplier durableTip) throws Exception {
      Files.createDirectories(dir);
      Path tables = writeTables(dir);
      base =
          RawUtxoStore.build(
              dir.resolve("base"),
              List.of(
                      new RawUtxoStore.Entry(txid(0xAA), 0, TAG0_CONWAY),
                      new RawUtxoStore.Entry(txid(0xBB), 1, TAG2_CONWAY))
                  .iterator());
      overlay = LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY);
      lsm =
          new SnapshotUtxoLsm(
              tables, NET, base, overlay, BASE_POINT, k, 1000, dir.resolve("overlay-point"));
      MultiForkUtxo forks = new MultiForkUtxo(lsm.settledBacking(), "main");
      sink = new MultiForkUtxoSink(forks, "main", lsm, BASE_POINT, k, 1000, durableTip);
    }

    void apply(Block b) {
      sink.applyBlock(b.point(), b.raw());
    }

    void applyAll(List<Block> blocks) {
      blocks.forEach(this::apply);
    }

    @Override
    public void close() throws Exception {
      overlay.close();
      base.close();
    }
  }

  // ------------------------------------------------------------- the chain model

  /** One generated block: its point, raw bytes and transaction body. */
  private record Block(LedgerPoint point, byte[] raw, byte[] body) {}

  /**
   * A deterministic chain generator over a model of the live UTxO. Every block carries one real
   * transaction spending 1–3 live inputs and creating 1–3 outputs over five addresses (the first
   * gets most, so its by-address answer outgrows the definite-map bound). {@link #fork} copies the
   * model so a competing branch grows from the same state.
   */
  private static final class Model {
    final Map<Transaction.Input, byte[]> live;
    final Random rnd;
    final Set<Transaction.Input> universe;
    final List<Set<Transaction.Input>> touchedPerBlock = new ArrayList<>();

    Model(long seed) {
      this.live = new LinkedHashMap<>();
      live.put(BASE_A, TAG0_CONWAY);
      live.put(BASE_B, TAG2_CONWAY);
      this.rnd = new Random(seed);
      this.universe = new LinkedHashSet<>(live.keySet());
    }

    private Model(Model from, long seed) {
      this.live = new LinkedHashMap<>(from.live);
      this.rnd = new Random(seed);
      this.universe = from.universe; // shared: every branch's keys are queried
      this.touchedPerBlock.addAll(from.touchedPerBlock);
    }

    Model fork(long seed) {
      return new Model(this, seed);
    }

    /** Blocks {@code from..to} (slot {@code 100 + n}), {@code mustSpend} in the first one. */
    List<Block> blocks(int from, int to, int branch, Set<Transaction.Input> mustSpend) {
      List<Block> out = new ArrayList<>();
      for (int n = from; n <= to; n++) {
        out.add(next(n, branch, n == from ? mustSpend : Set.of()));
      }
      return out;
    }

    /**
     * As {@link #blocks}, re-including every {@code replayEvery}-th transaction of {@code other}
     * whose inputs are all still live here (the same tx on two branches: re-produced keys).
     */
    List<Block> blocksReplaying(
        int from, int to, int branch, List<Block> other, Set<Transaction.Input> mustSpend) {
      List<Block> out = new ArrayList<>();
      int replay = 0;
      for (int n = from; n <= to; n++) {
        Block b = null;
        if ((n - from) % 2 == 0 && replay < other.size()) {
          b = replay(other.get(replay++).body(), n, branch);
        }
        out.add(b != null ? b : next(n, branch, n == from ? mustSpend : Set.of()));
      }
      return out;
    }

    private Block next(int n, int branch, Set<Transaction.Input> mustSpend) {
      List<Transaction.Input> spends = new ArrayList<>();
      for (Transaction.Input in : mustSpend) {
        if (live.containsKey(in)) {
          spends.add(in);
        }
      }
      List<Transaction.Input> keys = new ArrayList<>(live.keySet());
      keys.removeAll(List.of(BASE_A, BASE_B)); // base keys only when asked for
      int want = 1 + rnd.nextInt(3);
      while (spends.size() < want && !keys.isEmpty()) {
        Transaction.Input in = keys.remove(rnd.nextInt(keys.size()));
        if (!spends.contains(in)) {
          spends.add(in);
        }
      }
      if (spends.isEmpty()) {
        spends.add(keys.isEmpty() ? live.keySet().iterator().next() : keys.get(0));
      }
      List<byte[]> outs = new ArrayList<>();
      for (int i = 0, c = 1 + rnd.nextInt(3); i < c; i++) {
        int addr = rnd.nextInt(10) < 6 ? 0 : 1 + rnd.nextInt(ADDRESSES - 1);
        outs.add(conwayTxOut(address(addr), 1_000_000L + rnd.nextInt(5_000_000)));
      }
      return applyTx(txBody(spends, outs), n, branch);
    }

    private Block replay(byte[] body, int n, int branch) {
      for (Transaction.Input in : inputsOf(body)) {
        if (!live.containsKey(in)) {
          return null;
        }
      }
      return applyTx(body, n, branch);
    }

    private Block applyTx(byte[] body, int n, int branch) {
      byte[] id = ConwayTx.txId(body);
      Set<Transaction.Input> touched = new LinkedHashSet<>();
      for (Transaction.Input in : inputsOf(body)) {
        live.remove(in);
        touched.add(in);
      }
      List<byte[]> outs = outputsOf(body);
      for (int i = 0; i < outs.size(); i++) {
        Transaction.Input in = new Transaction.Input(id, i);
        live.put(in, outs.get(i));
        universe.add(in);
        touched.add(in);
      }
      touchedPerBlock.add(touched);
      long slot = 100L + n;
      return new Block(new LedgerPoint(slot, hashFor(slot, branch)), conwayBlockWithTx(body), body);
    }

    /** Distinct keys touched by blocks {@code fromBlock} (1-based) onwards. */
    int keysTouchedFrom(int fromBlock) {
      Set<Transaction.Input> all = new LinkedHashSet<>();
      for (int i = fromBlock - 1; i < touchedPerBlock.size(); i++) {
        all.addAll(touchedPerBlock.get(i));
      }
      return all.size();
    }
  }

  // ------------------------------------------------------------- queries

  /** The recorded answers of one view at one moment. */
  private record Answers(byte[] byTxIn, List<byte[]> byAddress, byte[] whole) {}

  /**
   * The query set: {@code byTxIn} over every key any branch ever creates (plus the base keys and a
   * never-created key), {@code byAddress} for each address alone, for all of them together, for the
   * base outputs' addresses and for an unused address, and {@code wholeCbor}.
   */
  private static final class Queries {
    final byte[] txIns;
    final List<byte[]> addressSets = new ArrayList<>();

    private Queries(Set<Transaction.Input> universe) {
      List<Transaction.Input> all = new ArrayList<>(universe);
      all.add(new Transaction.Input(txid(0xEE), 3));
      txIns = txInSetOf(all);
      List<byte[]> every = new ArrayList<>();
      for (int a = 0; a < ADDRESSES; a++) {
        addressSets.add(addrSet(List.of(address(a))));
        every.add(address(a));
      }
      addressSets.add(addrSet(every));
      addressSets.add(addrSet(List.of(addressOf(TAG0_CONWAY), addressOf(TAG2_CONWAY))));
      addressSets.add(addrSet(List.of(address(0x77))));
    }

    static Queries over(Model... models) {
      Set<Transaction.Input> universe = new LinkedHashSet<>();
      for (Model m : models) {
        universe.addAll(m.universe);
      }
      return new Queries(universe);
    }

    Answers answers(SnapshotUtxoView v) {
      List<byte[]> byAddress = new ArrayList<>();
      for (byte[] set : addressSets) {
        byAddress.add(v.byAddress(set));
      }
      return new Answers(v.byTxIn(txIns), byAddress, v.wholeCbor());
    }

    void assertAnswers(Answers want, UtxoPin pin, String when) {
      assertArrayEquals(want.byTxIn(), pin.byTxIn(txIns), "byTxIn " + when);
      for (int i = 0; i < addressSets.size(); i++) {
        assertArrayEquals(
            want.byAddress().get(i),
            pin.byAddress(addressSets.get(i)),
            "byAddress#" + i + " " + when);
        assertArrayEquals(
            want.byAddress().get(i),
            pin.byAddress(addressSets.get(i), () -> true),
            "byAddress(clientOpen)#" + i + " " + when);
      }
      assertArrayEquals(want.whole(), pin.wholeCbor(), "wholeCbor " + when);
    }

    /** One random query against {@code want}; a description of the mismatch, or null. */
    String check(Answers want, UtxoPin pin, int which, Random r) {
      return switch (which) {
        case 0 -> Arrays.equals(want.byTxIn(), pin.byTxIn(txIns)) ? null : "byTxIn";
        case 1 -> {
          int i = r.nextInt(addressSets.size());
          yield Arrays.equals(want.byAddress().get(i), pin.byAddress(addressSets.get(i)))
              ? null
              : "byAddress#" + i;
        }
        default -> Arrays.equals(want.whole(), pin.wholeCbor()) ? null : "wholeCbor";
      };
    }
  }

  // ------------------------------------------------------------- CBOR builders

  /** A raw Conway block [7, [header, [tx_body], [{}], {}, []]] carrying one transaction. */
  private static byte[] conwayBlockWithTx(byte[] txBody) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(bareHeader())
        .writeArrayHeader(1)
        .writeEncoded(txBody)
        .writeArrayHeader(1)
        .writeMapHeader(0)
        .writeMapHeader(0)
        .writeArrayHeader(0)
        .toByteArray();
  }

  /** A structurally valid Conway header (never read for UTxO), as in MultiForkUtxoSinkTest. */
  private static byte[] bareHeader() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1)
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeArrayHeader(2)
        .writeBytes(new byte[64])
        .writeBytes(new byte[80])
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeArrayHeader(4)
        .writeBytes(new byte[32])
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(new byte[64])
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(new byte[448])
        .toByteArray();
  }

  /** A tx body spending {@code spends} (key 0) and creating {@code outs} (key 1), fee 0. */
  private static byte[] txBody(List<Transaction.Input> spends, List<byte[]> outs) {
    CborWriter w = new CborWriter().writeMapHeader(3).writeUInt(0).writeArrayHeader(spends.size());
    for (Transaction.Input s : spends) {
      w.writeArrayHeader(2).writeBytes(s.txId()).writeUInt(s.index());
    }
    w.writeUInt(1).writeArrayHeader(outs.size());
    for (byte[] o : outs) {
      w.writeEncoded(o);
    }
    w.writeUInt(2).writeUInt(0);
    return w.toByteArray();
  }

  /** The inputs of a {@link #txBody}. */
  private static List<Transaction.Input> inputsOf(byte[] body) {
    CborReader r = new CborReader(MemorySegment.ofArray(body));
    r.readMapHeader();
    r.readUInt(); // 0
    long n = r.readArrayHeader();
    List<Transaction.Input> ins = new ArrayList<>();
    for (long i = 0; i < n; i++) {
      r.readArrayHeader();
      byte[] id = CborSegments.bytes(r.readByteString());
      ins.add(new Transaction.Input(id, r.readUInt()));
    }
    return ins;
  }

  /** The raw outputs of a {@link #txBody}. */
  private static List<byte[]> outputsOf(byte[] body) {
    CborReader r = new CborReader(MemorySegment.ofArray(body));
    r.readMapHeader();
    r.readUInt(); // 0
    r.skipValue();
    r.readUInt(); // 1
    long n = r.readArrayHeader();
    List<byte[]> outs = new ArrayList<>();
    for (long i = 0; i < n; i++) {
      outs.add(CborSegments.bytes(r.readRawItem()));
    }
    return outs;
  }

  private static byte[] txid(int fill) {
    byte[] id = new byte[32];
    Arrays.fill(id, (byte) fill);
    return id;
  }

  private static byte[] hashFor(long slot, int branch) {
    byte[] h = new byte[32];
    for (int i = 0; i < 8; i++) {
      h[i] = (byte) (slot >>> (8 * i));
    }
    h[8] = (byte) branch;
    return h;
  }

  /** The snapshot UTxO-HD {@code tables} map holding the two base entries. */
  private static Path writeTables(Path dir) throws Exception {
    CborWriter w = new CborWriter().writeArrayHeader(1).writeMapHeader(2);
    w.writeBytes(memPackTxIn(0xAA, 0)).writeBytes(TAG0);
    w.writeBytes(memPackTxIn(0xBB, 1)).writeBytes(TAG2);
    Path tables = dir.resolve("tables");
    Files.write(tables, w.toByteArray());
    return tables;
  }

  private static byte[] memPackTxIn(int fill, int ix) {
    byte[] key = new byte[34];
    Arrays.fill(key, 0, 32, (byte) fill);
    key[32] = (byte) (ix >>> 8);
    key[33] = (byte) ix;
    return key;
  }

  private static byte[] address(int n) {
    byte[] a = new byte[29];
    a[0] = 0x60;
    Arrays.fill(a, 1, 29, (byte) (0x10 + n));
    return a;
  }

  private static byte[] conwayTxOut(byte[] addr, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(addr)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  /** The address of a Conway TxOut, map or legacy array form. */
  private static byte[] addressOf(byte[] txOut) {
    CborReader r = new CborReader(MemorySegment.ofArray(txOut));
    if (r.peekMajorType() == 5) {
      long n = r.readMapHeader();
      for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
        if (r.readUInt() == 0) {
          return CborSegments.bytes(r.readByteString());
        }
        r.skipValue();
      }
      throw new IllegalStateException("no address");
    }
    r.readArrayHeader();
    return CborSegments.bytes(r.readByteString());
  }

  private static byte[] txInSetOf(List<Transaction.Input> ins) {
    CborWriter w = new CborWriter().writeTag(258).writeArrayHeader(ins.size());
    for (Transaction.Input in : ins) {
      w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index());
    }
    return w.toByteArray();
  }

  private static byte[] addrSet(List<byte[]> addrs) {
    CborWriter w = new CborWriter().writeTag(258).writeArrayHeader(addrs.size());
    addrs.forEach(w::writeBytes);
    return w.toByteArray();
  }
}
