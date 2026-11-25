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

import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.util.Optional;

/**
 * Forge-clock callbacks for one {@link ForgeLoop}. Defaults do nothing, so an unwired loop — and a
 * trace-off node, whose installer builds the payload only when the sink is on — does not allocate a
 * trace. Consensus does not depend on the observability API; the node installs one listener.
 *
 * <p>One {@link #leadershipCheckStarted} per {@code forgeSlotFor} entry. A {@code TIP_MOVED} retry
 * in that same entry does not start another check and does not decide leadership again. {@link
 * #didntAdopt} runs only after {@link #blockForged}.
 */
public interface ForgeTrace {

  /** No callbacks. The loop's default. */
  ForgeTrace NONE = new ForgeTrace() {};

  /** Slot leadership check began. One call per {@code forgeSlotFor} entry, at its start. */
  default void leadershipCheckStarted(long slot) {}

  /**
   * Leadership is known. {@code led} is true for a live lottery win and for a schedule-cache hit.
   * False is the not-leader verdict.
   */
  default void leadershipDecided(long slot, boolean led) {}

  /**
   * A leader slot returned before a block existed, and the site already had this reason string.
   * Bean text, not a Haskell {@code CannotForge} constructor.
   */
  default void cannotForge(long slot, String reason) {}

  /**
   * The block object exists, before the append. {@code prevHashOrNull} is null when the block
   * extends genesis; the installer maps that to the {@code GenesisHash} sentinel.
   */
  default void blockForged(long slot, byte[] hash, long blockNo, byte[] prevHashOrNull) {}

  /**
   * The append committed this block. {@code blockSize} is the Conway/Dijkstra header estimate
   * (raw header length + declared body size + 10), not {@code bodySize} and not the assembled
   * block length. Called before announce publish and before the push offer.
   */
  default void blockAdopted(long slot, byte[] hash, long blockSize) {}

  /** The append refused a block {@link #blockForged} already reported. Nothing is published. */
  default void didntAdopt(long slot, byte[] hash) {}

  /**
   * The mempool sync point the forge's snapshot was validated against: the hash of the ledger tip
   * the held set was reconciled with (empty at origin) and the slot it was judged for (the ticked
   * successor of that tip, 0 at origin) — upstream's {@code isTip}/{@code isSlotNo}.
   */
  record MempoolSyncPoint(byte[] tipHash, long tipSlot, long judgedSlot) {
    /** The origin form: empty hash, slot -1, judged slot 0 (upstream's ticked minimum). */
    public static MempoolSyncPoint origin() {
      return new MempoolSyncPoint(new byte[0], -1L, 0L);
    }
  }

  /**
   * The forge fixed its predecessor tip and proceeds to the body (upstream's
   * {@code TraceForgeTickedLedgerState}, traced after the tick, before the mempool snapshot).
   * {@code prevTip} is empty on a genesis child. One call per forge attempt.
   */
  default void tickedLedgerState(long slot, Optional<StoredBlock> prevTip) {}

  /**
   * The forge acquired its mempool snapshot (upstream's {@code TraceForgingMempoolSnapshot},
   * traced after the snapshot, before block assembly). Skipped when the sync point is unknown —
   * together with {@link #tickedLedgerState} for that attempt, never half-emitted.
   */
  default void mempoolSnapshot(
      long slot, Optional<StoredBlock> prevTip, MempoolSyncPoint sync) {}
}
