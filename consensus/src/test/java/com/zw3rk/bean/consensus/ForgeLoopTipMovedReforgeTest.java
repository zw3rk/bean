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
package com.zw3rk.bean.consensus;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Live loss 2026-10-28 (slot 866783): the previous slot's block arrived while bean built on the
 * older tip, the append refused (TIP_MOVED) and the led slot was lost. The forge must re-run the
 * slot on the new tip (bounded, only while the slot is open), through the full path, publishing
 * exactly one block.
 */
final class ForgeLoopTipMovedReforgeTest {

  private static final long SLOTS_PER_KES_PERIOD = 129_600;
  private static final Ratio ONE = Ratio.of(1, 1);
  private static final byte[] NONCE = bytes(4, 32);
  private static final long LED_SLOT = 111;

  /** Body supplier that lets a foreign block land on the tip on its first {@code moves} calls. */
  private static final class MovingTip {
    final ChainDb db;
    final int moves;
    long movedSlot = -1; // -1: slot 100 + n
    final AtomicInteger calls = new AtomicInteger();
    final List<byte[]> movedTo = new ArrayList<>();

    MovingTip(ChainDb db, int moves) {
      this.db = db;
      this.moves = moves;
    }

    List<RawTx> get() {
      int n = calls.incrementAndGet();
      if (n <= moves) {
        var tip = db.tip().orElseThrow();
        byte[] hash = bytes(100 + n, 32);
        assertTrue(
            db.addBlock(
                new ChainDb.Block(
                    tip.blockNo() + 1,
                    movedSlot >= 0 ? movedSlot : 100 + n,
                    hash,
                    tip.hash(),
                    new byte[] {1},
                    new byte[] {2})));
        movedTo.add(hash);
      }
      return List.of(tx());
    }
  }

  private static final class Reservations {
    final AtomicInteger made = new AtomicInteger();
    final AtomicInteger committed = new AtomicInteger();
    final AtomicInteger aborted = new AtomicInteger();

    ForgeLoop.LeiosAnnounceSource source() {
      return ForgeLoop.LeiosAnnounceSource.transactional(
          slot -> {
            made.incrementAndGet();
            return Optional.of(
                new ForgeLoop.LeiosAnnouncement(
                    bytes(7, 40), committed::incrementAndGet, aborted::incrementAndGet));
          });
    }
  }

  @Test
  void ledSlotIsReforgedOnTheNewTip(@TempDir Path dir) throws IOException {
    ForgeLoop loop = loop(dir);
    loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
    loop.setSlotStillOpen(s -> true);
    Reservations res = new Reservations();
    loop.setLeiosAnnounceSource(res.source());
    List<byte[]> pushed = new ArrayList<>();
    loop.setBlockPushSink((h, b) -> pushed.add(h));
    MovingTip mover = new MovingTip(loop.chainDb(), 1);

    ForgeLoop.Forged f = loop.forgeSlot(LED_SLOT, NONCE, ONE, ONE, mover::get).orElseThrow();

    assertEquals(ForgeLoop.OutcomeReason.FORGED, loop.lastDecision().reason());
    assertEquals(LED_SLOT, loop.lastDecision().slot());
    assertArrayEquals(mover.movedTo.get(0), f.prevHash(), "the block is built on the NEW tip");
    assertEquals(2, f.blockNo(), "height + 1 over the moved tip");
    assertArrayEquals(f.hash(), loop.chainDb().tip().orElseThrow().hash());
    assertEquals(1, pushed.size(), "exactly one block published for the slot");
    // (b) the first reservation is released; only the retry's is committed
    assertEquals(2, res.made.get());
    assertEquals(1, res.aborted.get());
    assertEquals(1, res.committed.get());
  }

  @Test
  void noReforgeOnceTheSlotHasEnded(@TempDir Path dir) throws IOException {
    ForgeLoop loop = loop(dir);
    loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
    loop.setSlotStillOpen(s -> false);
    MovingTip mover = new MovingTip(loop.chainDb(), 1);

    assertTrue(loop.forgeSlot(LED_SLOT, NONCE, ONE, ONE, mover::get).isEmpty());

    assertEquals(1, mover.calls.get(), "no second build");
    assertEquals(ForgeLoop.OutcomeReason.TIP_MOVED, loop.lastDecision().reason());
    assertEquals(LED_SLOT, loop.lastDecision().slot());
  }

  @Test
  void reforgeIsBoundedByTwoRetries(@TempDir Path dir) throws IOException {
    ForgeLoop loop = loop(dir);
    loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
    loop.setSlotStillOpen(s -> true);
    Reservations res = new Reservations();
    loop.setLeiosAnnounceSource(res.source());
    MovingTip mover = new MovingTip(loop.chainDb(), 100); // the tip never stops moving

    assertTrue(loop.forgeSlot(LED_SLOT, NONCE, ONE, ONE, mover::get).isEmpty());

    assertEquals(3, mover.calls.get(), "first attempt + two retries, no more");
    assertEquals(ForgeLoop.OutcomeReason.TIP_MOVED, loop.lastDecision().reason());
    assertEquals(3, res.aborted.get());
    assertEquals(0, res.committed.get());
  }

  @Test
  void secondRetryCanStillLand(@TempDir Path dir) throws IOException {
    ForgeLoop loop = loop(dir);
    loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
    loop.setSlotStillOpen(s -> true);
    MovingTip mover = new MovingTip(loop.chainDb(), 2);

    ForgeLoop.Forged f = loop.forgeSlot(LED_SLOT, NONCE, ONE, ONE, mover::get).orElseThrow();

    assertEquals(3, mover.calls.get());
    assertArrayEquals(mover.movedTo.get(1), f.prevHash());
    assertEquals(ForgeLoop.OutcomeReason.FORGED, loop.lastDecision().reason());
  }

  @Test
  void aVetoedRetryIsRecordedAsTipMovedAndPublishesNothing(@TempDir Path dir)
      throws IOException {
    ForgeLoop loop = loop(dir);
    loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
    loop.setSlotStillOpen(s -> true);
    AtomicInteger decisions = new AtomicInteger();
    loop.setForgeableGate(
        (slot, tip) ->
            decisions.incrementAndGet() == 1
                ? ForgeLoop.Verdict.forgeOn(tip)
                : ForgeLoop.Verdict.skip());
    Reservations res = new Reservations();
    loop.setLeiosAnnounceSource(res.source());
    List<byte[]> pushed = new ArrayList<>();
    loop.setBlockPushSink((h, b) -> pushed.add(h));
    MovingTip mover = new MovingTip(loop.chainDb(), 1);

    assertTrue(loop.forgeSlot(LED_SLOT, NONCE, ONE, ONE, mover::get).isEmpty());

    assertEquals(2, decisions.get(), "the retry consulted the gate");
    assertEquals(ForgeLoop.OutcomeReason.TIP_MOVED, loop.lastDecision().reason());
    assertEquals(LED_SLOT, loop.lastDecision().slot());
    assertEquals(0, pushed.size());
    assertEquals(1, res.made.get());
    assertEquals(1, res.aborted.get());
    assertEquals(0, res.committed.get());
  }

  @Test
  void anEmptyBodyRetryForgesAnEmptyBlockOnTheNewTip(@TempDir Path dir) throws IOException {
    ForgeLoop loop = loop(dir);
    loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
    loop.setSlotStillOpen(s -> true);
    AtomicInteger decisions = new AtomicInteger();
    loop.setForgeableGate(
        (slot, tip) ->
            decisions.incrementAndGet() == 1
                ? ForgeLoop.Verdict.forgeOn(tip)
                : ForgeLoop.Verdict.forgeEmptyOn(tip));
    MovingTip mover = new MovingTip(loop.chainDb(), 1);

    ForgeLoop.Forged f = loop.forgeSlot(LED_SLOT, NONCE, ONE, ONE, mover::get).orElseThrow();

    assertEquals(0, f.txCount(), "mempool not caught up to the new tip: an empty body");
    assertEquals(1, mover.calls.get(), "the retry did not draw a body");
    assertArrayEquals(mover.movedTo.get(0), f.prevHash());
    assertEquals(ForgeLoop.OutcomeReason.FORGED, loop.lastDecision().reason());
  }

  @Test
  void aTipAtTheLedSlotOrLaterIsNotRetried(@TempDir Path dir) throws IOException {
    for (long movedSlot : new long[] {LED_SLOT, LED_SLOT + 1}) {
      ForgeLoop loop = loop(dir.resolve("s" + movedSlot));
      loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
      loop.setSlotStillOpen(s -> true);
      MovingTip mover = new MovingTip(loop.chainDb(), 1);
      mover.movedSlot = movedSlot;

      assertTrue(loop.forgeSlot(LED_SLOT, NONCE, ONE, ONE, mover::get).isEmpty());

      assertEquals(1, mover.calls.get(), "a child needs a later slot than its parent");
      assertEquals(ForgeLoop.OutcomeReason.TIP_MOVED, loop.lastDecision().reason());
    }
  }

  @Test
  void noRetryWhenLessTimeIsLeftThanABuildTook(@TempDir Path dir) throws IOException {
    ForgeLoop loop = loop(dir);
    loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
    loop.setSlotStillOpen(s -> true);
    loop.setSlotRemainingNanos(s -> 0L);
    MovingTip mover = new MovingTip(loop.chainDb(), 1);

    assertTrue(loop.forgeSlot(LED_SLOT, NONCE, ONE, ONE, mover::get).isEmpty());

    assertEquals(1, mover.calls.get());
    assertEquals(ForgeLoop.OutcomeReason.TIP_MOVED, loop.lastDecision().reason());
  }

  @Test
  void noRetryWhenTheChainLevelRecheckRefuses(@TempDir Path dir) throws IOException {
    ForgeLoop loop = loop(dir);
    loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
    loop.setSlotStillOpen(s -> true);
    loop.setRetryRecheck(() -> false);
    MovingTip mover = new MovingTip(loop.chainDb(), 1);

    assertTrue(loop.forgeSlot(LED_SLOT, NONCE, ONE, ONE, mover::get).isEmpty());

    assertEquals(1, mover.calls.get());
    assertEquals(ForgeLoop.OutcomeReason.TIP_MOVED, loop.lastDecision().reason());
  }

  /**
   * E14 (d): a retry the forge refuses for a reason of its own keeps that label; only a refusal
   * that is really the moved tip stays TIP_MOVED.
   */
  @Test
  void aRetryRefusedForKesExpiryKeepsItsLabel(@TempDir Path dir) throws IOException {
    ForgeLoop loop = loop(dir);
    loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
    loop.setSlotStillOpen(s -> true);
    MovingTip mover = new MovingTip(loop.chainDb(), 1);

    // After the first attempt built, the key evolves past the led slot's period (a concurrent
    // warm-up): the retry's window re-check refuses it.
    assertTrue(
        loop.forgeSlot(
                LED_SLOT,
                NONCE,
                ONE,
                ONE,
                () -> {
                  List<RawTx> txs = mover.get();
                  if (mover.calls.get() == 1) {
                    loop.warmKesKey(SLOTS_PER_KES_PERIOD + 1);
                  }
                  return txs;
                })
            .isEmpty());

    assertEquals(ForgeLoop.OutcomeReason.KES_EXPIRED, loop.lastDecision().reason());
    assertEquals(LED_SLOT, loop.lastDecision().slot());
  }

  @Test
  void aRetryRefusedForTheEraKeepsItsLabel(@TempDir Path dir) throws IOException {
    ForgeLoop loop = loop(dir);
    loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
    loop.setSlotStillOpen(s -> true);
    MovingTip mover = new MovingTip(loop.chainDb(), 1);
    AtomicInteger major = new AtomicInteger(12);
    loop.setProtocolMajorSupplier(major::get);

    assertTrue(
        loop.forgeSlot(
                LED_SLOT,
                NONCE,
                ONE,
                ONE,
                () -> {
                  List<RawTx> txs = mover.get();
                  major.set(1); // the era stops being forgeable before the retry
                  return txs;
                })
            .isEmpty());

    assertEquals(ForgeLoop.OutcomeReason.ERA_NOT_FORGEABLE, loop.lastDecision().reason());
  }

  @Test
  void aRetryRefusedForBlockSizeKeepsItsLabel(@TempDir Path dir) throws IOException {
    ForgeLoop loop = loop(dir);
    loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
    loop.setSlotStillOpen(s -> true);
    MovingTip mover = new MovingTip(loop.chainDb(), 1);
    AtomicInteger limit = new AtomicInteger(0); // 0: unlimited
    loop.setMaxBlockBodySizeSupplier(limit::get);

    assertTrue(
        loop.forgeSlot(
                LED_SLOT,
                NONCE,
                ONE,
                ONE,
                () -> {
                  List<RawTx> txs = mover.get();
                  limit.set(1); // the limit shrinks (a parameter change) before the retry
                  return txs;
                })
            .isEmpty());

    assertEquals(ForgeLoop.OutcomeReason.BLOCK_TOO_LARGE, loop.lastDecision().reason());
  }

  private static ForgeLoop loop(Path dir) throws IOException {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    Vrf.KeyPair vrf = Vrf.keypairFromSeed(bytes(3, Vrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    ForgeLoop loop =
        new ForgeLoop(chainDb, vrf, coldVkey, opcert, kes, SLOTS_PER_KES_PERIOD, 12, 0);
    loop.setLeiosHeaderMode(LeiosHeaderMode.V2);
    return loop;
  }

  private static RawTx tx() {
    return new RawTx(cborBytes(0x10, 20), cborBytes(0x30, 12), null, true);
  }

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  private static byte[] cborBytes(int b, int n) {
    return new com.zw3rk.bean.cbor.CborWriter().writeBytes(bytes(b, n)).toByteArray();
  }
}
