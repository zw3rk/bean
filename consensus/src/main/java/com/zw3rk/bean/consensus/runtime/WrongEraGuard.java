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
package com.zw3rk.bean.consensus.runtime;

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.ArrayDeque;
import java.util.concurrent.atomic.LongAdder;

/**
 * CN2: the wrong-era block verdict, one instance per folding tracker. The Hard Fork Combinator
 * never moves a chain back to an older era: a block whose era tag is older than the era the chain
 * has already entered fails {@code HardForkLedgerErrorWrongEra} ({@code ouroboros-consensus
 * Ouroboros/Consensus/HardFork/Combinator/Ledger.hs:254}) and is never applied. Bean decoded every
 * Conway or Dijkstra block through the same Conway-shaped routes, so a KES/VRF-valid stale Conway
 * block at a Dijkstra point was folded and its checkpoint committed.
 *
 * <p><b>The era floor.</b> The highest era arm of any block this guard saw folded on the current
 * chain, kept per point so {@link #rollbackTo} restores it. A block below the floor is wrong-era.
 * Era identity along one chain is monotone, so a legitimate era crossing (Conway then Dijkstra,
 * from genesis or at the Leios magic-164 fork) only ever raises the floor. The floor is learnt from
 * folded blocks, not from the enacted protocol major: a hard fork enacted at an epoch boundary
 * starts the new era one epoch later, so the major alone would wrongly refuse the Conway blocks of
 * the enacting epoch. After a snapshot boot the floor is unknown until a block is folded.
 *
 * <p><b>Count first (owner ruling 2026-12-06).</b> The refusal is new, so it is gated by {@code
 * -Dcardano.bean.wrongEra.enforce} (default off). Off, a wrong-era block is admitted and counted
 * ({@link #disagreements}) with a WARNING; on, it throws {@link WrongEraException} before the
 * caller mutates anything. Never flip the default without a clean history scan.
 */
public final class WrongEraGuard {

  /** Thrown when enforcement is on and a block's era is older than the floor. */
  public static final class WrongEraException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    WrongEraException(String message) {
      super(message);
    }
  }

  private static final System.Logger LOG = System.getLogger(WrongEraGuard.class.getName());

  /** Process-wide default of the gate; off until a clean scan lets the owner flip it. */
  public static final boolean ENFORCE_DEFAULT = Boolean.getBoolean("cardano.bean.wrongEra.enforce");

  /** Entries kept for rollback; far above any rollback depth (k = 2160 on mainnet). */
  private static final int WINDOW = 4096;

  /** Process-wide count of wrong-era blocks seen (admitted when off, refused when on). */
  private static final LongAdder TOTAL = new LongAdder();

  /** One folded block: its slot and the floor in force after it. */
  private record Entry(long slot, int floorAfter) {}

  private final boolean enforce;
  private final LongAdder disagreements = new LongAdder();
  private final ArrayDeque<Entry> window = new ArrayDeque<>();
  private int evictedFloor = -1;
  private long evictedSlot = -1;

  public WrongEraGuard() {
    this(ENFORCE_DEFAULT);
  }

  public WrongEraGuard(boolean enforce) {
    this.enforce = enforce;
  }

  /** Process-wide wrong-era disagreement count, for the status lines. */
  public static long totalDisagreements() {
    return TOTAL.sum();
  }

  /** Wrong-era blocks this guard saw. */
  public long disagreements() {
    return disagreements.sum();
  }

  /** The era arm of the highest era folded on this chain, or -1 when none is known. */
  public synchronized int floor() {
    return window.isEmpty() ? evictedFloor : window.peekLast().floorAfter();
  }

  /**
   * Judge {@code block} before any mutation. Throws {@link WrongEraException} when enforcing and
   * the block's era is older than the floor; otherwise counts and admits it.
   */
  public synchronized void check(LedgerPoint point, BlockView block) {
    int floor = floor();
    if (floor < 0 || arm(block) >= floor) {
      return;
    }
    disagreements.increment();
    TOTAL.increment();
    String msg =
        "wrong-era block at "
            + point
            + ": era arm "
            + arm(block)
            + " is older than the era this chain entered (arm "
            + floor
            + ") — HardForkLedgerErrorWrongEra";
    if (enforce) {
      throw new WrongEraException(msg);
    }
    LOG.log(System.Logger.Level.WARNING, msg + " [cardano.bean.wrongEra.enforce off: admitted]");
  }

  /** Record a block that folded and committed, raising the floor if its era is newer. */
  public synchronized void recordFolded(LedgerPoint point, BlockView block) {
    int floor = Math.max(floor(), arm(block));
    window.addLast(new Entry(point.slot(), floor));
    while (window.size() > WINDOW) {
      Entry e = window.removeFirst();
      evictedFloor = e.floorAfter();
      evictedSlot = e.slot();
    }
  }

  /** Forget every block above {@code point}; the floor falls back to the one in force there. */
  public synchronized void rollbackTo(LedgerPoint point) {
    while (!window.isEmpty() && window.peekLast().slot() > point.slot()) {
      window.removeLast();
    }
    if (window.isEmpty() && point.slot() < evictedSlot) {
      evictedFloor = -1; // rolled back past the retained window: the floor is unknown again
      evictedSlot = -1;
    }
  }

  private static int arm(BlockView block) {
    return block.era().map(com.zw3rk.bean.network.protocols.era.Era::blockArm).orElse(-1);
  }
}
