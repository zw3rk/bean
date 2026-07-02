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
package com.zw3rk.bean.index.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.AccountingRelayCatchup;
import com.zw3rk.bean.index.AccountingRelayCatchup.Outcome;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.LedgerAccountingProjection;
import com.zw3rk.bean.index.ingest.ChainEvent;
import com.zw3rk.bean.index.ingest.ChainSyncFollower;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongUnaryOperator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (#60). Folding real mainnet ledger-accounting reached the current tip SLOT (191332736)
 * but with a DIFFERENT hash than the persisted index tip: the accounting's own relay connection saw
 * {@code 91d0be19…} while the index's N2N follow had settled {@code a9b57a9c…} — a normal
 * volatile-window <b>tip reorg</b>. The stage-2 {@link AccountingRelayCatchup} returned {@link
 * Outcome#DIVERGED}, and the bootstrap wiring degraded the projection, which then <b>froze one
 * block short forever</b>: a degraded projection drops every subsequent {@code ChainEventBus}
 * event, so the live follow (already subscribed) could never advance it (stale:true, ~1 block back,
 * permanently).
 *
 * <p>The fix hands off to the live follow instead of degrading on a <em>near-tip</em> divergence /
 * short landing ({@link AccountingRelayCatchup#recoverableViaLiveFollow}): the index chain is
 * authoritative, so the projection is left NON-degraded ({@link
 * LedgerAccountingProjection#handOffToLiveFollow}) and the live follow — delivering the INDEX's own
 * blocks — reconciles the residual reorg via its bounded {@link
 * LedgerAccountingProjection#rollbackTo} path (or a forward apply of the index tip block), carrying
 * the accounting to the index's EXACT tip and then tracking it live (stale:false). Only a
 * genuinely-unrecoverable outcome, or a divergence far below the tip, still degrades honestly.
 *
 * <p>Synthetic ground truth (CLAUDE.md): a scripted {@link ChainSyncFollower.BlockSource} (the very
 * seam the live follow uses; {@code N2nBlockSource} in production) drives the DIVERGED catch-up,
 * and the live follow is replayed as explicit {@code rollbackTo} / {@code apply} calls — no
 * network. The synthetic tip reorg is a same-height relay-fork block whose hash orders below the
 * index tip's, so the outcome is known by construction.
 */
final class Regression_60_diverged_at_tip_hands_off_to_live_follow {

  private static final long EPOCH = 100_000L; // one large epoch: keep the whole run settled in it
  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;
  private static final LongUnaryOperator EPOCH_OF = slot -> slot / EPOCH;
  private static final int WINDOW = 16; // the seeded projection's maxRollbackDepth (slots here)

  @TempDir Path dir;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
  }

  private static byte[] baseAddress(int stakeByte) {
    byte[] a = new byte[57];
    a[0] = 0x00;
    Arrays.fill(a, 1, 29, (byte) 0x11);
    Arrays.fill(a, 29, 57, (byte) stakeByte);
    return a;
  }

  private static Transaction produce(int txByte, int stakeByte, long coin) {
    return new Transaction(
        filled(32, txByte),
        List.of(),
        List.of(new Transaction.Output(baseAddress(stakeByte), Transaction.Value.ada(coin))),
        0L);
  }

  private static ConwayBlockBody.BlockTransaction btx(Transaction tx) {
    return new ConwayBlockBody.BlockTransaction(
        tx, new byte[0], new WitnessSet(List.of()), new byte[0], null, true);
  }

  private static IngestBlock block(long slot, int hashByte, long blockNo, Transaction... txs) {
    List<ConwayBlockBody.BlockTransaction> bts =
        Arrays.stream(txs)
            .map(Regression_60_diverged_at_tip_hands_off_to_live_follow::btx)
            .toList();
    return new IngestBlock(new IndexPoint(slot, filled(32, hashByte)), blockNo, bts, 9, 0);
  }

  /** A minimal ledger seeded at a settled epoch (empty snapshots + pots), so folds don't tick. */
  private static LedgerAccountingProjection seeded() {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 300L); // currentEpoch = 300
    ls.seedPots(new Pots(0L, MAX_SUPPLY, 0L));
    return new LedgerAccountingProjection(ls, EPOCH_OF, MAX_SUPPLY, WINDOW);
  }

  /** A scripted relay source that intersects at {@code from} and emits {@code events} in order. */
  private static ChainSyncFollower.BlockSource scripted(IndexPoint from, ChainEvent... events) {
    return (resumeFrom, sink) -> {
      assertEquals(Optional.of(from), resumeFrom, "relay fetch intersects at the settled tip");
      for (ChainEvent e : events) {
        sink.accept(e);
      }
    };
  }

  /**
   * Fold a contiguous settled prefix of {@code n} blocks (slots 30_001..30_000+n), the last one T'.
   */
  private static LedgerAccountingProjection foldedTo(int n) {
    LedgerAccountingProjection p = seeded();
    for (int i = 1; i <= n; i++) {
      p.apply(block(30_000 + i, 0x10 + i, i, produce(0x40 + i, 0x10 + i, 100L)));
    }
    return p;
  }

  // ---- the core regression: DIVERGED at the tip → hand off, live follow reaches the index tip
  // ----

  @Test
  void divergedAtTheTipHandsOffAndTheLiveFollowReconcilesToTheIndexTip() throws Exception {
    // Stage 1 folded a contiguous settled prefix up to T' = block 9 (slot 30_009). The index's own
    // N2N follow settled block 10 at slot 30_010 with hash a9…; the accounting's relay saw a
    // SIBLING
    // (fork) block at the same slot with hash 91… (91 < a9, so it orders below the index tip).
    LedgerAccountingProjection accounting = foldedTo(9);
    IndexPoint tPrime =
        new IndexPoint(30_009, filled(32, 0x19)); // block 9's point (relay intersect)
    IndexPoint indexTip = new IndexPoint(30_010, filled(32, 0xA9)); // the persisted index tip (a9…)
    IngestBlock forkAtTip =
        block(30_010, 0x91, 10, produce(0x91, 0x99, 100L)); // sibling of a9… (91…)
    IngestBlock relayPast =
        block(30_011, 0x92, 11, produce(0x92, 0x9A, 100L)); // past the index tip

    assertEquals(
        tPrime, accounting.tip().orElseThrow(), "pre-condition: settled fold landed at T'");

    // Stage 2: the relay streams its own fork — the same-height sibling then a block PAST the index
    // tip it never matched ⇒ DIVERGED. The sibling (91… < a9…) is folded; the past block trips the
    // divergence.
    AccountingRelayCatchup.Result relay =
        AccountingRelayCatchup.run(
            accounting,
            indexTip,
            scripted(
                tPrime,
                new ChainEvent.RollForward(forkAtTip),
                new ChainEvent.RollForward(relayPast)),
            dir.resolve("projections"));

    assertEquals(Outcome.DIVERGED, relay.outcome(), "the relay forked from the index tip");
    assertFalse(relay.reachedTip(), "the gap was not closed to the index tip");
    assertTrue(relay.checkpoint().isEmpty(), "no checkpoint on a divergence");
    assertEquals(
        forkAtTip.point(),
        accounting.tip().orElseThrow(),
        "the fold landed on the relay's same-height fork block (191332736-with-the-wrong-hash)");

    // The wiring's decision: a DIVERGED at/near the index tip is a reconcilable tip reorg.
    assertTrue(
        AccountingRelayCatchup.recoverableViaLiveFollow(
            relay.outcome(), accounting.tip(), indexTip, accounting.maxRollbackDepth()),
        "DIVERGED within the volatile window ⇒ hand off, do NOT degrade");

    // Hand off instead of degrading (the fix). Pre-fix the wiring called markDegraded here and the
    // projection froze one block short forever.
    accounting.handOffToLiveFollow();
    assertFalse(accounting.isDegraded(), "handed off — NOT frozen");

    // The live follow delivers the INDEX's own blocks. Its intersect rolls the cursor back to the
    // index tip (a9…), reconciling the relay fork: the accounting converges to the index's EXACT
    // tip.
    accounting.rollbackTo(indexTip);
    assertFalse(accounting.isDegraded(), "still healthy after the reconciling rollback");
    assertEquals(
        indexTip,
        accounting.tip().orElseThrow(),
        "converged to the INDEX's exact tip (a9…), not 91…");

    // …then it streams forward and the accounting tracks the tip live (stale:false), block by
    // block.
    IngestBlock indexNext =
        block(30_011, 0xAA, 11, produce(0xAA, 0xBB, 500L)); // the index's 30_011
    accounting.apply(indexNext);
    assertFalse(accounting.isDegraded(), "tracking the live tip, not frozen");
    assertEquals(indexNext.point(), accounting.tip().orElseThrow(), "advanced past the index tip");
    assertEquals(500L, accounting.utxoStakeOf(key(0xBB)), "the live-follow block folded");
  }

  @Test
  void divergedOneBlockShortHandsOffAndAForwardApplyReachesTheIndexTip() throws Exception {
    // The variant where the relay forked ABOVE the index tip's slot without folding a same-height
    // sibling: the accounting is left exactly one block short (at T' = block 9), and the live
    // follow's forward delivery of the index tip block (block 10) closes the residual gap.
    LedgerAccountingProjection accounting = foldedTo(9);
    IndexPoint tPrime = new IndexPoint(30_009, filled(32, 0x19));
    IndexPoint indexTip = new IndexPoint(30_010, filled(32, 0xA9)); // block 10, the index tip
    IngestBlock relayPast = block(30_012, 0xF2, 12, produce(0xF2, 0x9A, 100L)); // > the index tip

    AccountingRelayCatchup.Result relay =
        AccountingRelayCatchup.run(
            accounting,
            indexTip,
            scripted(tPrime, new ChainEvent.RollForward(relayPast)),
            dir.resolve("projections"));

    assertEquals(Outcome.DIVERGED, relay.outcome(), "the relay skipped the index tip → DIVERGED");
    assertEquals(0L, relay.folded(), "nothing folded — the relay's first block was past the tip");
    assertEquals(tPrime, accounting.tip().orElseThrow(), "left exactly one block short at T'");

    assertTrue(
        AccountingRelayCatchup.recoverableViaLiveFollow(
            relay.outcome(), accounting.tip(), indexTip, accounting.maxRollbackDepth()),
        "one block short of the index tip ⇒ reconcilable");
    accounting.handOffToLiveFollow();
    assertFalse(accounting.isDegraded(), "handed off — NOT frozen");

    // The live follow delivers the index's own tip block (block 10) forward: the gap closes and the
    // accounting reaches the index tip exactly (stale:false).
    IngestBlock indexTipBlock = block(30_010, 0xA9, 10, produce(0xA9, 0xCC, 300L));
    accounting.apply(indexTipBlock);
    assertFalse(accounting.isDegraded(), "reached the index tip, not frozen");
    assertEquals(indexTip, accounting.tip().orElseThrow(), "advanced to the index's exact tip");
    assertEquals(300L, accounting.utxoStakeOf(key(0xCC)), "the index tip block folded");
  }

  // ---- negative: a DIVERGED far below the tip is NOT reconcilable — still degrades honestly
  // -------

  @Test
  void divergedFarBelowTheTipStillDegradesHonestly() {
    LedgerAccountingProjection accounting = foldedTo(9);
    IndexPoint farTip = new IndexPoint(30_009 + 5_000, filled(32, 0xA9)); // 5000 slots ahead (≫ k)

    // A divergence whose residual gap exceeds the volatile window cannot be reconciled by the live
    // follow's bounded rollback journal — the wiring must degrade honestly, not hand off.
    assertFalse(
        AccountingRelayCatchup.recoverableViaLiveFollow(
            Outcome.DIVERGED, accounting.tip(), farTip, accounting.maxRollbackDepth()),
        "DIVERGED far below the tip (> maxRollbackDepth slots) ⇒ NOT recoverable");

    // So the wiring degrades — and a degraded projection stays frozen: it drops the index's blocks.
    accounting.markDegraded("relay catch-up did not reach index tip " + farTip + " (DIVERGED)");
    assertTrue(accounting.isDegraded(), "a far-below divergence degrades");
    accounting.apply(block(30_010, 0xA9, 10, produce(0xA9, 0xDD, 400L)));
    assertEquals(
        new IndexPoint(30_009, filled(32, 0x19)),
        accounting.tip().orElseThrow(),
        "frozen at T' — the degraded projection dropped the block");
    assertEquals(0L, accounting.utxoStakeOf(key(0xDD)), "nothing folded while degraded");

    // A genuinely-degraded projection is NEVER silently un-degraded via a hand-off.
    assertThrows(
        IllegalStateException.class,
        accounting::handOffToLiveFollow,
        "cannot hand a degraded projection off to the live follow");
  }

  // ---- negative: the terminal/error outcomes are never handed off (they degrade)
  // -----------------

  @Test
  void unrecoverableAndTerminalOutcomesAreNeverHandedOff() {
    LedgerAccountingProjection accounting = foldedTo(9);
    IndexPoint nearTip = new IndexPoint(30_010, filled(32, 0xA9)); // 1 slot ahead — near the tip

    // Even AT the tip, only DIVERGED / INCOMPLETE hand off; the terminal + error outcomes degrade.
    for (Outcome terminal :
        List.of(
            Outcome.INTERSECT_NOT_FOUND,
            Outcome.ROLLED_BACK_BELOW_FLOOR,
            Outcome.TIMED_OUT,
            Outcome.PEER_ERROR,
            Outcome.REACHED_TIP)) {
      assertFalse(
          AccountingRelayCatchup.recoverableViaLiveFollow(
              terminal, accounting.tip(), nearTip, accounting.maxRollbackDepth()),
          terminal + " is never handed off to the live follow");
    }

    // INCOMPLETE (a short landing) DOES hand off when near the tip (the relay's tip ≈ the index
    // tip).
    assertTrue(
        AccountingRelayCatchup.recoverableViaLiveFollow(
            Outcome.INCOMPLETE, accounting.tip(), nearTip, accounting.maxRollbackDepth()),
        "INCOMPLETE near the tip is reconcilable — hand off");

    // An empty projection tip (never folded) is never recoverable.
    assertFalse(
        AccountingRelayCatchup.recoverableViaLiveFollow(
            Outcome.DIVERGED, Optional.empty(), nearTip, accounting.maxRollbackDepth()),
        "no folded tip ⇒ nothing to hand off");
  }

  // ---- positive: REACHED_TIP is unchanged (no hand-off needed)
  // -----------------------------------

  @Test
  void reachedTipNeedsNoHandOff() {
    // REACHED_TIP closes the gap itself (and checkpoints); it must never be treated as a hand-off
    // case — the wiring's reachedTip() branch handles it, and the predicate declines it
    // defensively.
    LedgerAccountingProjection accounting = foldedTo(9);
    IndexPoint atTip = new IndexPoint(30_009, filled(32, 0x19)); // exactly the accounting tip
    assertFalse(
        AccountingRelayCatchup.recoverableViaLiveFollow(
            Outcome.REACHED_TIP, accounting.tip(), atTip, accounting.maxRollbackDepth()),
        "REACHED_TIP needs no hand-off (gap already closed)");
  }
}
